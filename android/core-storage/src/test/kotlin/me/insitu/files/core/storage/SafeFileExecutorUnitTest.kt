package me.insitu.files.core.storage

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.insitu.files.core.domain.InSituPaths
import me.insitu.files.core.domain.exec.ActionCreator
import me.insitu.files.core.domain.exec.ConflictStrategy
import me.insitu.files.core.domain.exec.PendingActionCreateRequest
import me.insitu.files.core.domain.exec.PendingActionType
import me.insitu.files.core.domain.exec.PendingItemDraft
import me.insitu.files.core.domain.exec.SnapshotCheck
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.domain.model.FileRecord
import me.insitu.files.core.domain.model.PendingActionState
import me.insitu.files.core.domain.model.RelocateResult
import me.insitu.files.core.domain.model.ScanSourceSpec
import me.insitu.files.core.domain.model.SourceAccessState
import me.insitu.files.core.domain.repo.IndexRepository
import me.insitu.files.core.domain.storage.ScanMode
import me.insitu.files.core.storage.channel.L1DirectStorageAdapter
import me.insitu.files.core.storage.executor.ActionAuditLogger
import me.insitu.files.core.storage.executor.EphemeralPasswordVault
import me.insitu.files.core.storage.executor.InMemoryActionAuditLogger
import me.insitu.files.core.storage.executor.InMemoryPendingActionStore
import me.insitu.files.core.storage.executor.InMemoryRecycleBinStore
import me.insitu.files.core.storage.executor.LocalFileOpsEngine
import me.insitu.files.core.storage.executor.RecycleBinState
import me.insitu.files.core.storage.executor.SafeFileExecutorImpl
import me.insitu.files.core.storage.scan.FileBundleFactory
import me.insitu.files.core.storage.scan.InMemoryScannerCatalog
import me.insitu.files.core.storage.scan.IncrementalScannerImpl
import me.insitu.files.core.storage.scan.OnDemandRelocatorImpl
import me.insitu.files.core.storage.scan.StabilityGateImpl
import me.insitu.files.core.storage.util.Fingerprints
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * `SafeFileExecutor` 纯 JVM JUnit 5 单元测试（`@TempDir` 真实读写文件系统）。
 *
 * 覆盖 TASK-06C 验收矩阵全部 7 项核心场景，外加：
 * - 密码 ZIP 仅内存解密且执行后密码句柄销毁、零明文落库；
 * - 快照 mtime 变化触发整单 `FAILED` 0 项写入；
 * - 过期令牌 `EXPIRED` 与 `idempotencyKey` 三连击幂等防重；
 * - 外部移动/重命名/删除/原位替换的 `active/moved/missing/replaced` 状态自愈。
 */
class SafeFileExecutorUnitTest {

    @TempDir
    lateinit var tempDir: File

    private fun sha256(file: File): String = Fingerprints.sha256Hex(file)

    private fun makeExecutor(
        indexRepo: IndexRepository? = null,
        engine: LocalFileOpsEngine = LocalFileOpsEngine(),
        clock: () -> Long = { System.currentTimeMillis() },
        audit: ActionAuditLogger = InMemoryActionAuditLogger()
    ): SafeFileExecutorImpl = SafeFileExecutorImpl(
        context = null,
        indexRepository = indexRepo,
        engine = engine,
        pendingStore = InMemoryPendingActionStore(),
        recycleStore = InMemoryRecycleBinStore(),
        passwordVault = EphemeralPasswordVault(),
        auditLogger = audit,
        clockMs = clock
    )

    private fun draftOf(file: File, target: String? = null, protectLocked: Boolean = false, fileId: String? = null): PendingItemDraft =
        PendingItemDraft(
            fileId = fileId,
            sourcePath = file.absolutePath,
            targetPath = target,
            conflictStrategy = ConflictStrategy.AUTO_RENAME,
            sizeBytes = file.length(),
            mtimeMs = file.lastModified(),
            protectLocked = protectLocked
        )

    // ------------------------------------------------------------------
    // ① 受保护模组硬拒绝（执行器独立层拦截，绕过 UI 也无效）
    // ------------------------------------------------------------------
    @Test
    fun `01 protected mod file is hard rejected even when UI marks unlocked`() = runBlocking {
        val modFile = File(tempDir, "game/mods/core-pack.jar").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(4096) { 0x42 })
        }
        val repo = FakeIndexRepository()
        val indexed = FileBundleFactory.buildForNew(
            entryPath = modFile.absolutePath, displayName = modFile.name, sizeBytes = modFile.length(),
            mtimeMs = modFile.lastModified(), volumeId = Fingerprints.defaultVolumeIdForPath(modFile.absolutePath),
            inode = null, quickXxhash64 = Fingerprints.quickXxhash64Hex(modFile), contentHash = sha256(modFile),
            channel = ChannelType.L1, sourceId = "test_src", sourceTag = "test", headBytes = FileBundleFactory.readHead(modFile)
        )
        // 写入一条 protectedFlag=true 的索引记录（对应模组/运行资源保护锁）
        repo.upsertFileBundle(indexed)
        val fid = indexed.fileId
        val protectedRecord = indexed.file.copy(protectedFlag = true)
        val directRepo = object : me.insitu.files.core.domain.repo.IndexRepository by repo {
            override suspend fun getFile(fileId: String): FileRecord? = protectedRecord.takeIf { it.fileId == fileId } ?: repo.getFile(fileId)
            override suspend fun findActiveByPath(path: String): FileRecord? =
                if (normPath(path) == normPath(modFile.absolutePath)) protectedRecord else repo.findActiveByPath(path)
        }

        val target = File(tempDir, "cleaned/moved.jar").absolutePath
        val auditLogger = InMemoryActionAuditLogger()
        val executor = makeExecutor(indexRepo = directRepo, audit = auditLogger)

        // 调用方恶意或意外传 protectLocked = false 且 fileId = null（绕过 UI 勾选状态）
        val preview = executor.createPendingAction(
            PendingActionCreateRequest(
                actionType = PendingActionType.MOVE,
                creator = ActionCreator.AI_CHAT,
                items = listOf(draftOf(modFile, target, protectLocked = false, fileId = fid)),
                idempotencyKey = "prot-move-1"
            )
        )
        assertFalse(preview.canExecute, "纯受保护条目预览必须禁用确认按钮")
        assertEquals(false, preview.items.first().selectable)

        val outcome = executor.confirmAndExecute(preview.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals("FAILED", outcome.finalState)
        assertEquals(0, outcome.executedCount)
        assertTrue(outcome.items.first().errorMessage.orEmpty().contains("REJECTED_PROTECTED"))
        assertTrue(modFile.isFile && modFile.length() == 4096L, "受保护文件必须原封不动留在原处")
        assertFalse(File(target).exists(), "受保护文件绝不能产生目标文件")
        assertTrue(auditLogger.snapshot().any { it.eventKind == "PROTECTION_BLOCK" || it.result == "REJECTED_PROTECTED" })

        // protectLocked = true 显式草稿标记同样硬拒绝（RECYCLE 动作）
        val previewRecycle = executor.createPendingAction(
            PendingActionCreateRequest(
                actionType = PendingActionType.RECYCLE,
                creator = ActionCreator.CLEAN_RULE,
                items = listOf(draftOf(modFile, protectLocked = true)),
                idempotencyKey = "prot-recycle-1"
            )
        )
        val recycleOutcome = executor.confirmAndExecute(previewRecycle.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals("FAILED", recycleOutcome.finalState)
        assertTrue(modFile.exists())
    }

    private fun normPath(p: String): String = runCatching { File(p).canonicalPath }.getOrDefault(p)

    // ------------------------------------------------------------------
    // ② 同卷移动与 Undo
    // ------------------------------------------------------------------
    @Test
    fun `02 same volume move then undo restores original path`() = runBlocking {
        val source = File(tempDir, "in/a_document.txt").apply {
            parentFile!!.mkdirs()
            writeText("原位 InSitu same-volume move content")
        }
        val expectedSha = sha256(source)
        val target = File(tempDir, "archive/a_document.txt").absolutePath
        val executor = makeExecutor()

        val preview = executor.createPendingAction(
            PendingActionCreateRequest(
                actionType = PendingActionType.MOVE,
                creator = ActionCreator.USER_MANUAL,
                items = listOf(draftOf(source, target)),
                idempotencyKey = "same-vol-move-1"
            )
        )
        assertTrue(preview.canExecute)
        assertTrue(source.exists(), "创建 Pending 阶段严禁触碰物理文件")

        val outcome = executor.confirmAndExecute(preview.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals("DONE", outcome.finalState)
        assertEquals(1, outcome.executedCount)
        assertFalse(source.exists())
        val movedFile = File(outcome.items.first().resultPath!!)
        assertTrue(movedFile.isFile)
        assertEquals(expectedSha, sha256(movedFile))

        // 幂等三连击：再次 confirm 不重复执行、不生成 ` (1)` 副本
        val repeat = executor.confirmAndExecute(preview.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals(outcome, repeat)
        assertEquals(1, File(target).parentFile!!.listFiles()!!.size)

        val undo = executor.undo(preview.actionId)
        assertEquals("DONE", undo.finalState)
        assertEquals(preview.actionId, undo.undoOfActionId)
        assertTrue(source.isFile)
        assertEquals(expectedSha, sha256(source))
        assertFalse(File(target).exists())
        assertEquals(PendingActionState.UNDONE, executor.getPendingRecord(preview.actionId)?.action?.state)
    }

    // ------------------------------------------------------------------
    // ③ 跨卷复制校验失败不丢源（SHA-256 不等即清理临时文件并保留源）
    // ------------------------------------------------------------------
    @Test
    fun `03 cross volume copy verification failure never loses source`() = runBlocking {
        val source = File(tempDir, "src/cross.bin").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(128 * 1024) { (it % 251).toByte() })
        }
        val originalSha = sha256(source)
        val target = File(tempDir, "other_volume/cross.bin").absolutePath

        // 模拟跨卷复制途中块损坏（长度相同但字节被改写）：专门检验 SHA-256 校验而非仅长度校验
        val faultyEngine = LocalFileOpsEngine(
            crossVolumeDetector = { _, _ -> true },
            crossVolumeCopyHookForTest = { _, tmpCopy ->
                val bytes = tmpCopy.readBytes()
                bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0xFF).toByte()
                tmpCopy.writeBytes(bytes)
            }
        )
        val executor = makeExecutor(engine = faultyEngine)
        val preview = executor.createPendingAction(
            PendingActionCreateRequest(
                actionType = PendingActionType.MOVE,
                creator = ActionCreator.USER_MANUAL,
                items = listOf(draftOf(source, target)),
                idempotencyKey = "cross-fail-1"
            )
        )
        val outcome = executor.confirmAndExecute(preview.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals("FAILED", outcome.finalState)
        assertTrue(outcome.items.first().errorMessage.orEmpty().contains("CROSS_VOLUME_VERIFY_FAILED"))
        assertTrue(source.isFile, "跨卷校验失败源文件必须完整保留")
        assertEquals(originalSha, sha256(source))
        assertFalse(File(target).exists())
        val leftoverTmp = source.parentFile!!.listFiles { f -> f.name.startsWith(InSituPaths.TMP_DIR_PREFIX) }.orEmpty()
        assertEquals(0, leftoverTmp.size, "失败后不得残留 .insitu_tmp_ 临时半成品")
    }

    // ------------------------------------------------------------------
    // ④ Zip-Slip 攻击包 100% 拦截 0 写入
    // ------------------------------------------------------------------
    @Test
    fun `04 zip slip malicious archive is fully rejected with zero writes`() = runBlocking {
        val zipFile = File(tempDir, "evil.zip")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("safe/readme.txt"))
            zos.write("harmless looking".toByteArray())
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("../../escaped_outside.txt"))
            zos.write("pwned".toByteArray())
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("/absolute_root.txt"))
            zos.write("abs".toByteArray())
            zos.closeEntry()
        }
        val targetDir = File(tempDir, "extract_out")
        val targetDirPath = targetDir.absolutePath
        val executor = makeExecutor()

        val preview = executor.createPendingAction(
            PendingActionCreateRequest(
                actionType = PendingActionType.EXTRACT_ZIP,
                creator = ActionCreator.USER_MANUAL,
                items = listOf(draftOf(zipFile, targetDirPath)),
                idempotencyKey = "zipslip-1"
            )
        )
        val outcome = executor.confirmAndExecute(preview.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals("FAILED", outcome.finalState)
        val err = outcome.items.first().errorMessage.orEmpty()
        assertTrue(err.contains("ZIP_SLIP_ESCAPE") || err.contains("ABSOLUTE_PATH"), "错误信息应包含具体拦截原因码：$err")
        assertTrue(!targetDir.exists() || targetDir.listFiles().isNullOrEmpty(), "恶意 ZIP 必须 0 文件写入目标目录")
        assertFalse(File(tempDir, "escaped_outside.txt").exists())
        assertFalse(File(tempDir.parentFile, "escaped_outside.txt").exists())
        assertFalse(File(tempDir.parentFile.parentFile, "escaped_outside.txt").exists())
    }

    // ------------------------------------------------------------------
    // ⑤ 正常 ZIP 解压 SHA-256 一致 + 冲突不覆盖 + 密码仅内存不落盘
    // ------------------------------------------------------------------
    @Test
    fun `05 normal zip extraction matches sha256 and preserves existing conflicts`() = runBlocking {
        val contentA = ByteArray(80 * 1024) { (it * 31 % 127).toByte() }
        val contentB = "中文路径说明文档内容-原位".repeat(100).toByteArray(Charsets.UTF_8)
        val sourceDir = File(tempDir, "zip_src").apply { mkdirs() }
        val fileA = File(sourceDir, "report.pdf").apply { writeBytes(contentA) }
        val fileB = File(sourceDir, "说明.txt").apply { writeBytes(contentB) }

        val zipFile = File(tempDir, "normal.zip")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("docs/"))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("docs/report.pdf"))
            zos.write(contentA)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("docs/说明.txt"))
            zos.write(contentB)
            zos.closeEntry()
        }
        assertTrue(fileA.length() > 0 && fileB.length() > 0)

        // 目标目录预置同名文件，验证绝不覆盖而是自动改名 `report (1).pdf`
        val targetDir = File(tempDir, "unzipped")
        File(targetDir, "docs").mkdirs()
        val preExisting = File(targetDir, "docs/report.pdf").apply { writeText("KEEP_ME_ORIGINAL") }

        val zipShaBefore = sha256(zipFile)
        val executor = makeExecutor()
        val preview = executor.createPendingAction(
            PendingActionCreateRequest(
                actionType = PendingActionType.EXTRACT_ZIP,
                creator = ActionCreator.USER_MANUAL,
                items = listOf(draftOf(zipFile, targetDir.absolutePath)),
                idempotencyKey = "zip-ok-1"
            )
        )
        val outcome = executor.confirmAndExecute(preview.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals("DONE", outcome.finalState, "解压应成功：${outcome.message} ${outcome.items}")

        val extractedA = File(targetDir, "docs/report (1).pdf")
        val extractedB = File(targetDir, "docs/说明.txt")
        assertTrue(extractedA.isFile, "冲突应改名为 report (1).pdf")
        assertTrue(extractedB.isFile)
        assertEquals(Fingerprints.sha256Hex(contentA), sha256(extractedA))
        assertEquals(Fingerprints.sha256Hex(contentB), sha256(extractedB))
        assertEquals("KEEP_ME_ORIGINAL", preExisting.readText(), "原有冲突文件绝不被覆盖")
        assertEquals(zipShaBefore, sha256(zipFile), "原压缩包内容不被修改")

        // 密码 ZIP 测试：密码仅经内存句柄传递，用完销毁，存储与结果中均不出现密码明文
        val secretPayload = "TOP_SECRET_BODY_98765".toByteArray(Charsets.UTF_8)
        val plainForZip = File(tempDir, "secret_payload.txt").apply { writeBytes(secretPayload) }
        val pwdZip = File(tempDir, "encrypted.zip")
        val password = "Ins1tu!Pwd2026".toCharArray()
        val params = ZipParameters().apply {
            setFileNameInZip("inner/secret.txt")
            setEncryptFiles(true)
            setEncryptionMethod(EncryptionMethod.AES)
        }
        ZipFile(pwdZip).apply { setPassword(password) }.addFile(plainForZip, params)

        val vault = EphemeralPasswordVault()
        val handle = vault.put(password)
        val pwdExecutor = SafeFileExecutorImpl(
            engine = LocalFileOpsEngine(),
            passwordVault = vault
        )
        val pwdTarget = File(tempDir, "pwd_out").absolutePath
        val pwdPreview = pwdExecutor.createPendingAction(
            PendingActionCreateRequest(
                actionType = PendingActionType.EXTRACT_ZIP,
                creator = ActionCreator.USER_MANUAL,
                items = listOf(draftOf(pwdZip, pwdTarget)),
                idempotencyKey = "zip-pwd-1",
                zipPasswordEphemeralHandle = handle
            )
        )
        val pwdOutcome = pwdExecutor.confirmAndExecute(pwdPreview.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals("DONE", pwdOutcome.finalState, "密码正确应解压成功：${pwdOutcome.items}")
        assertEquals(0, vault.handleCount(), "执行完成后密码内存句柄必须清零销毁")
        val extractedSecret = File(pwdTarget, "inner/secret.txt")
        assertTrue(extractedSecret.isFile)
        assertEquals(Fingerprints.sha256Hex(secretPayload), sha256(extractedSecret))
        assertFalse(pwdOutcome.toString().contains("Ins1tu!Pwd2026"))
        assertFalse(pwdExecutor.getPendingRecord(pwdPreview.actionId)?.action.toString().contains("Ins1tu!Pwd2026"))
    }

    // ------------------------------------------------------------------
    // ⑥ 回收箱软删除与恢复（原路径占用自动改名不覆盖）
    // ------------------------------------------------------------------
    @Test
    fun `06 recycle bin soft delete and restore with conflict rename`() = runBlocking {
        val file = File(tempDir, "notes/original.md").apply {
            parentFile!!.mkdirs()
            writeText("RECYCLE_ME_CONTENT_V1")
        }
        val originalSha = sha256(file)
        val repo = FakeIndexRepository()
        val bundle = FileBundleFactory.buildForNew(
            entryPath = file.absolutePath, displayName = file.name, sizeBytes = file.length(), mtimeMs = file.lastModified(),
            volumeId = Fingerprints.defaultVolumeIdForPath(file.absolutePath), inode = null, quickXxhash64 = null,
            contentHash = originalSha, channel = ChannelType.L1, sourceId = "src", sourceTag = "t", headBytes = file.readBytes()
        )
        repo.upsertFileBundle(bundle)
        val executor = makeExecutor(indexRepo = repo)

        val preview = executor.createPendingAction(
            PendingActionCreateRequest(
                actionType = PendingActionType.RECYCLE,
                creator = ActionCreator.USER_MANUAL,
                items = listOf(draftOf(file, fileId = bundle.fileId)),
                idempotencyKey = "recycle-1"
            )
        )
        val outcome = executor.confirmAndExecute(preview.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals("DONE", outcome.finalState)
        val recycleId = outcome.items.first().recycleId
        assertNotNull(recycleId)
        assertFalse(file.exists(), "软删除后原路径应腾空")
        val recycleRecords = executor.listRecycleRecords().filter { it.state == RecycleBinState.IN_BIN }
        assertEquals(1, recycleRecords.size)
        val trashFile = File(recycleRecords.first().trashPath)
        assertTrue(trashFile.isFile)
        assertTrue(trashFile.parentFile!!.name == InSituPaths.RECYCLE_DIR_NAME, "回收文件必须在 .insitu_recycle 内")
        assertEquals("recycled", repo.getFile(bundle.fileId)!!.state)

        // 原路径放入新文件 -> 恢复时必须冲突改名而不覆盖新文件
        val occupant = File(file.absolutePath).apply { writeText("NEW_OCCUPANT_DONOT_OVERWRITE") }
        val restoredOutcome = executor.restoreFromRecycleBin(recycleId!!)
        assertEquals("DONE", restoredOutcome.finalState, "恢复失败：${restoredOutcome.items}")
        val restoredPath = restoredOutcome.items.first().resultPath!!
        assertTrue(restoredPath.endsWith("original (1).md"), "冲突恢复应改名 original (1).md，实际：$restoredPath")
        assertEquals("NEW_OCCUPANT_DONOT_OVERWRITE", occupant.readText())
        assertEquals(originalSha, sha256(File(restoredPath)))
        assertEquals("active", repo.getFile(bundle.fileId)!!.state)
        assertTrue(executor.listRecycleRecords().all { it.state != RecycleBinState.IN_BIN })
    }

    // ------------------------------------------------------------------
    // ⑦ 外部挪动后即时找回（以及扫描器 moved / missing / replaced 自愈）
    // ------------------------------------------------------------------
    @Test
    fun `07 external move is found on demand and scanner heals states`() = runBlocking {
        val rootDir = File(tempDir, "vol_root").apply { mkdirs() }
        val oldDir = File(rootDir, "alpha").apply { mkdirs() }
        val newDir = File(rootDir, "beta").apply { mkdirs() }
        val original = File(oldDir, "game_config.dat").apply { writeBytes(ByteArray(20_000) { (it % 13).toByte() }) }
        // 让 mtime 超出稳定窗口，首次扫描即可直接入库
        original.setLastModified(System.currentTimeMillis() - 120_000L)

        val repo = FakeIndexRepository()
        val catalog = InMemoryScannerCatalog(
            initialSources = listOf(
                ScanSourceSpec(
                    sourceId = "src_l1", name = "测试源", channel = ChannelType.L1,
                    rootUri = rootDir.absolutePath, canonicalRootPath = rootDir.absolutePath,
                    templateId = null, sourceTag = "test", enabled = true, maxDepth = 4,
                    maxFileSizeBytes = 0L, includeGlobs = emptyList(), excludeGlobs = emptyList(),
                    status = SourceAccessState.AVAILABLE
                )
            )
        )
        val l1 = L1DirectStorageAdapter(context = null)
        val adapters = listOf(l1)
        val scanner = IncrementalScannerImpl(
            indexRepository = repo,
            adapters = adapters,
            catalog = catalog,
            stabilityGate = StabilityGateImpl(),
            onDemandRelocator = OnDemandRelocatorImpl(repo, adapters, catalog, monotonicMs = { System.nanoTime() / 1_000_000L })
        )

        val scan1 = scanner.scan(listOf("src_l1"), ScanMode.FULL).toList()
        assertTrue(scan1.last().finished)
        val recordAfterFirst = repo.snapshotAll().firstOrNull { it.displayName == "game_config.dat" }
        assertNotNull(recordAfterFirst, "首次扫描应直接收录已稳定文件")
        val fileId = recordAfterFirst!!.fileId
        repo.tagsByFileId[fileId] = listOf("游戏配置", "重要")
        repo.remarksByFileId[fileId] = "AI备注：勿删"

        // 外部移动并重命名
        val moved = File(newDir, "renamed_config.dat")
        Files.move(original.toPath(), moved.toPath(), StandardCopyOption.ATOMIC_MOVE)

        // 点击瞬间按指纹/文件名即时找回（不走完整扫描）
        val relocate = scanner.relocateOnDemand(fileId, budgetMs = 5_000L)
        assertTrue(relocate is RelocateResult.Found, "即时找回应命中新路径，实际：$relocate")
        assertEquals(normPath(moved.absolutePath), normPath((relocate as RelocateResult.Found).newPath))
        assertEquals(fileId, repo.getFile(fileId)?.fileId)
        assertEquals(listOf("游戏配置", "重要"), repo.tagsByFileId[fileId], "找回后原标签必须无损继承")
        assertEquals("AI备注：勿删", repo.remarksByFileId[fileId])

        // 再次外部移动（不经 OnDemand），验证 IncrementalScanner 配对自愈 moved 状态
        val moved2 = File(rootDir, "moved_again.dat")
        Files.move(moved.toPath(), moved2.toPath())
        scanner.scan(listOf("src_l1"), ScanMode.INCREMENTAL).toList()
        val healed = repo.getFile(fileId)
        assertNotNull(healed)
        assertEquals(normPath(moved2.absolutePath), normPath(healed!!.physicalPath))
        assertEquals(1, repo.snapshotAll().count { it.displayName == "moved_again.dat" })
        assertEquals(1, repo.snapshotAll().count { normPath(it.physicalPath) == normPath(moved2.absolutePath) })

        // 外部删除 -> missing（标注仍保留在 fileId 上）
        assertTrue(moved2.delete())
        scanner.scan(listOf("src_l1"), ScanMode.INCREMENTAL).toList()
        assertEquals("missing", repo.getFile(fileId)?.state)

        // 缺失记录的原路径被不同内容的新文件占用 -> replaced 旧身份，新内容以新身份入库
        val replacement = File(moved2.absolutePath)
        replacement.writeBytes(ByteArray(31_337) { 0x77 })
        replacement.setLastModified(System.currentTimeMillis() - 120_000L)
        scanner.scan(listOf("src_l1"), ScanMode.INCREMENTAL).toList()
        assertEquals("replaced", repo.getFile(fileId)?.state)
        val newIdentity = repo.findActiveByPath(replacement.absolutePath)
        assertNotNull(newIdentity)
        assertTrue(newIdentity!!.fileId != fileId, "不同内容的新占用者应拥有新 fileId")
    }

    // ------------------------------------------------------------------
    // 附加：快照不一致整单中止 & 过期令牌 & 取消
    // ------------------------------------------------------------------
    @Test
    fun `08 snapshot mismatch aborts whole batch and expired token never executes`() = runBlocking {
        var fakeNow = System.currentTimeMillis()
        val f1 = File(tempDir, "f1.txt").apply { writeText("content-1") }
        val f2 = File(tempDir, "f2.txt").apply { writeText("content-2") }
        val executor = makeExecutor(clock = { fakeNow })

        val preview = executor.createPendingAction(
            PendingActionCreateRequest(
                actionType = PendingActionType.MOVE,
                creator = ActionCreator.USER_MANUAL,
                items = listOf(draftOf(f1, File(tempDir, "out/f1.txt").absolutePath), draftOf(f2, File(tempDir, "out/f2.txt").absolutePath)),
                idempotencyKey = "snap-batch-1"
            )
        )
        // 创建 Pending 后外部篡改 f2 内容
        f2.writeText("content-2-tampered-and-longer")
        val outcome = executor.confirmAndExecute(preview.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals("FAILED", outcome.finalState)
        assertEquals(0, outcome.executedCount)
        assertTrue(f1.isFile && File(tempDir, "out/f1.txt").exists().not(), "快照不一致必须整单中止，f1 也不能被移动")

        // 过期测试
        val p2 = executor.createPendingAction(
            PendingActionCreateRequest(
                actionType = PendingActionType.MOVE,
                creator = ActionCreator.USER_MANUAL,
                items = listOf(draftOf(f1, File(tempDir, "exp/f1.txt").absolutePath)),
                idempotencyKey = "expire-1",
                ttlMs = 1_000L
            )
        )
        fakeNow += 5_000L
        val expiredOutcome = executor.confirmAndExecute(p2.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals("EXPIRED", expiredOutcome.finalState)
        assertTrue(f1.isFile)
        assertEquals(PendingActionState.EXPIRED, executor.getPendingRecord(p2.actionId)?.action?.state)
    }
}
