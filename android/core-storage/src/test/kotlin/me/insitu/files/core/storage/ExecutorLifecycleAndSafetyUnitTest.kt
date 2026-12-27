package me.insitu.files.core.storage

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import me.insitu.files.core.domain.InSituPaths
import me.insitu.files.core.domain.exec.ActionCreator
import me.insitu.files.core.domain.exec.ConflictStrategy
import me.insitu.files.core.domain.exec.PendingActionCreateRequest
import me.insitu.files.core.domain.exec.PendingActionType
import me.insitu.files.core.domain.exec.PendingItemDraft
import me.insitu.files.core.domain.exec.SnapshotCheck
import me.insitu.files.core.domain.model.ActionId
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.domain.model.FileId
import me.insitu.files.core.domain.model.PendingActionItem
import me.insitu.files.core.domain.model.PendingActionState
import me.insitu.files.core.storage.executor.InMemoryPendingActionStore
import me.insitu.files.core.storage.executor.InMemoryRecycleBinStore
import me.insitu.files.core.storage.executor.LocalFileOpsEngine
import me.insitu.files.core.storage.executor.PendingActionRecord
import me.insitu.files.core.storage.executor.PendingActionStore
import me.insitu.files.core.storage.executor.RecycleBinState
import me.insitu.files.core.storage.executor.SafeFileExecutorImpl
import me.insitu.files.core.storage.scan.FileBundleFactory
import me.insitu.files.core.storage.util.Fingerprints
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 两阶段 PendingAction 生命周期、锁、冲突防覆盖、空间预检、中断对账与保护红线的纯 JVM 单元测试。
 */
class ExecutorLifecycleAndSafetyUnitTest {

    @TempDir
    lateinit var tempDir: File

    private fun sha256(file: File): String = Fingerprints.sha256Hex(file)

    private class TraceableIndexRepository : FakeIndexRepository() {
        val acquired = ArrayList<List<FileId>>()
        val released = ArrayList<ActionId>()
        override suspend fun acquireFileLocks(actionId: ActionId, fileIds: List<FileId>): List<FileId> {
            acquired.add(fileIds)
            return super.acquireFileLocks(actionId, fileIds)
        }
        override suspend fun releaseFileLocks(actionId: ActionId) {
            released.add(actionId)
            super.releaseFileLocks(actionId)
        }
    }

    private suspend fun seedBundle(repo: FakeIndexRepository, file: File): String {
        val bundle = FileBundleFactory.buildForNew(
            entryPath = file.absolutePath, displayName = file.name, sizeBytes = file.length(),
            mtimeMs = file.lastModified(), volumeId = Fingerprints.defaultVolumeIdForPath(file.absolutePath),
            inode = null, quickXxhash64 = Fingerprints.quickXxhash64Hex(file), contentHash = sha256(file),
            channel = ChannelType.L1, sourceId = "src", sourceTag = "test", headBytes = FileBundleFactory.readHead(file)
        )
        repo.upsertFileBundle(bundle)
        return bundle.fileId
    }

    private fun draftOf(file: File, target: String? = null, fileId: String? = null): PendingItemDraft =
        PendingItemDraft(
            fileId = fileId, sourcePath = file.absolutePath, targetPath = target,
            conflictStrategy = ConflictStrategy.AUTO_RENAME,
            sizeBytes = file.length(), mtimeMs = file.lastModified()
        )

    private fun executorOf(
        indexRepo: FakeIndexRepository? = null,
        engine: LocalFileOpsEngine = LocalFileOpsEngine(),
        pendingStore: PendingActionStore = InMemoryPendingActionStore(),
        recycleStore: InMemoryRecycleBinStore = InMemoryRecycleBinStore(),
        clockMs: () -> Long = { System.currentTimeMillis() },
        retainDays: Int = InSituPaths.RECYCLE_DEFAULT_RETAIN_DAYS
    ): SafeFileExecutorImpl = SafeFileExecutorImpl(
        context = null, indexRepository = indexRepo, engine = engine,
        pendingStore = pendingStore, recycleStore = recycleStore,
        clockMs = clockMs, retainDays = retainDays
    )

    @Test
    fun `01 pending action acquires and releases locks and cancel never touches files`() = runBlocking {
        val source = File(tempDir, "lock/doc.txt").apply { parentFile!!.mkdirs(); writeText("LOCKED_DOC") }
        val repo = TraceableIndexRepository()
        val fileId = seedBundle(repo, source)
        val executor = executorOf(indexRepo = repo)

        val req = PendingActionCreateRequest(
            actionType = PendingActionType.MOVE,
            creator = ActionCreator.USER_MANUAL,
            items = listOf(draftOf(source, File(tempDir, "lock_out/doc.txt").absolutePath, fileId)),
            idempotencyKey = "lock-cancel-1"
        )
        val preview = executor.createPendingAction(req)
        assertTrue(preview.canExecute)
        assertEquals(1, repo.acquired.size)
        assertEquals(listOf(fileId), repo.acquired.first())
        assertTrue(repo.released.isEmpty(), "Pending 阶段文件锁必须保持持有")
        assertTrue(source.isFile, "创建 Pending 阶段 0 物理写")

        // 相同 idempotencyKey 重复创建必须返回同一 actionId，不重复加锁。
        assertEquals(preview.actionId, executor.createPendingAction(req).actionId)
        assertEquals(1, repo.acquired.size)

        assertTrue(executor.cancelPendingAction(preview.actionId))
        assertEquals(listOf(preview.actionId), repo.released)
        assertFalse(executor.cancelPendingAction(preview.actionId), "重复取消应返回 false")

        val outcome = executor.confirmAndExecute(preview.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals(PendingActionState.CANCELLED.name, outcome.finalState)
        assertEquals(0, outcome.executedCount)
        assertTrue(source.isFile)
        assertFalse(File(tempDir, "lock_out/doc.txt").exists())
    }

    @Test
    fun `02 same volume move conflict auto renames without overwriting`() = runBlocking {
        val source = File(tempDir, "case2/report.pdf").apply { parentFile!!.mkdirs(); writeText("NEW_CONTENT") }
        val targetDir = File(tempDir, "case2_out").apply { mkdirs() }
        val existing = File(targetDir, "report.pdf").apply { writeText("KEEP_EXISTING") }
        val executor = executorOf()

        val preview = executor.createPendingAction(
            PendingActionCreateRequest(
                actionType = PendingActionType.MOVE,
                creator = ActionCreator.USER_MANUAL,
                items = listOf(draftOf(source, File(targetDir, "report.pdf").absolutePath)),
                idempotencyKey = "move-conflict-1"
            )
        )
        val outcome = executor.confirmAndExecute(preview.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals("DONE", outcome.finalState)
        val result = File(outcome.items.first().resultPath!!)
        assertEquals("report (1).pdf", result.name)
        assertEquals("NEW_CONTENT", result.readText())
        assertEquals("KEEP_EXISTING", existing.readText())
        assertFalse(source.exists())
    }

    @Test
    fun `03 cross volume verified move deletes source and undo restores it`() = runBlocking {
        val source = File(tempDir, "volA/payload.bin").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(48 * 1024) { (it * 17 % 251).toByte() })
        }
        val originalSha = sha256(source)
        val target = File(tempDir, "volB/payload.bin").absolutePath
        val engine = LocalFileOpsEngine(crossVolumeDetector = { _, _ -> true })
        val executor = executorOf(engine = engine)

        val preview = executor.createPendingAction(
            PendingActionCreateRequest(
                actionType = PendingActionType.MOVE,
                creator = ActionCreator.USER_MANUAL,
                items = listOf(draftOf(source, target)),
                idempotencyKey = "cross-ok-1"
            )
        )
        val outcome = executor.confirmAndExecute(preview.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals("DONE", outcome.finalState)
        assertFalse(source.exists(), "跨卷校验成功后必须删除源文件")
        assertTrue(File(target).isFile)
        assertEquals(originalSha, sha256(File(target)))
        assertTrue(source.parentFile!!.listFiles { f -> f.name.startsWith(InSituPaths.TMP_DIR_PREFIX) }.isNullOrEmpty())

        val undo = executor.undo(preview.actionId)
        assertEquals("DONE", undo.finalState)
        assertTrue(source.isFile)
        assertEquals(originalSha, sha256(source))
        assertFalse(File(target).exists())
    }

    @Test
    fun `04 zip extraction prechecks 1 point 1x free space and rejects with zero writes`() = runBlocking {
        val payload = ByteArray(16 * 1024) { (it % 97).toByte() }
        val zip = File(tempDir, "space.zip")
        ZipOutputStream(zip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("data.bin"))
            zos.write(payload)
            zos.closeEntry()
        }
        val targetDir = File(tempDir, "space_out")
        val lowSpaceEngine = LocalFileOpsEngine(freeSpaceProvider = { 1_000L })
        val direct = lowSpaceEngine.extractZip(zip.absolutePath, targetDir.absolutePath, "act_low_space")
        assertFalse(direct.success)
        assertEquals("INSUFFICIENT_SPACE", direct.reasonCode)
        assertFalse(targetDir.exists(), "空间不足时连目标目录都不应创建")
        assertTrue(direct.rejectedEntries.any { it.reasonCode == "INSUFFICIENT_SPACE" })

        val executor = executorOf(engine = lowSpaceEngine)
        val preview = executor.createPendingAction(
            PendingActionCreateRequest(
                actionType = PendingActionType.EXTRACT_ZIP,
                creator = ActionCreator.USER_MANUAL,
                items = listOf(draftOf(zip, targetDir.absolutePath)),
                idempotencyKey = "zip-space-1"
            )
        )
        val outcome = executor.confirmAndExecute(preview.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals("FAILED", outcome.finalState)
        assertTrue(outcome.items.first().errorMessage.orEmpty().contains("INSUFFICIENT_SPACE"))
        assertFalse(targetDir.exists())
    }

    @Test
    fun `05 zip bomb and symlink entries are rejected with zero writes`() = runBlocking {
        val bombZip = File(tempDir, "bomb.zip")
        ZipOutputStream(bombZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("harmless.txt"))
            zos.write("ok".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("zeroes.bin"))
            zos.write(ByteArray(2 * 1024 * 1024))
            zos.closeEntry()
        }
        val bombEngine = LocalFileOpsEngine()
        val bombTarget = File(tempDir, "bomb_out")
        val bombResult = bombEngine.extractZip(bombZip.absolutePath, bombTarget.absolutePath, "act_bomb")
        assertFalse(bombResult.success)
        assertEquals("ZIP_BOMB_RATIO", bombResult.reasonCode)
        assertFalse(bombTarget.exists())

        val linkZip = File(tempDir, "symlink.zip")
        // JDK 17 ZipEntry 无 setUnixMode：直接构造标准 ZIP 头，将 0xA1FF（S_IFLNK|0777）写入中央目录外部属性。
        writeSymlinkZip(linkZip, "link/to_escape", "/etc/passwd")
        val linkTarget = File(tempDir, "link_out")
        val linkResult = bombEngine.extractZip(linkZip.absolutePath, linkTarget.absolutePath, "act_link")
        assertFalse(linkResult.success)
        assertEquals("LINK_ENTRY_REJECTED", linkResult.reasonCode)
        assertFalse(linkTarget.exists())
    }

    @Test
    fun `06 recycle expiry purge and interrupted move reconciliation run through controlled channels`() = runBlocking {
        var fakeNow = 1_700_000_000_000L
        val source = File(tempDir, "expire/old.log").apply { parentFile!!.mkdirs(); writeText("EXPIRE_ME") }
        val repo = FakeIndexRepository()
        val fileId = seedBundle(repo, source)
        val executor = executorOf(indexRepo = repo, clockMs = { fakeNow }, retainDays = 7)

        val preview = executor.createPendingAction(
            PendingActionCreateRequest(
                actionType = PendingActionType.RECYCLE,
                creator = ActionCreator.USER_MANUAL,
                items = listOf(draftOf(source, fileId = fileId)),
                idempotencyKey = "expire-recycle-1"
            )
        )
        assertEquals("DONE", executor.confirmAndExecute(preview.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH).finalState)
        val rec = executor.listRecycleRecords().single()
        assertEquals(RecycleBinState.IN_BIN, rec.state)
        assertEquals(0, executor.purgeExpiredRecycleEntries(), "未到期条目不得被清理")
        assertTrue(File(rec.trashPath).isFile)

        fakeNow += 8L * 86_400_000L
        assertEquals(1, executor.purgeExpiredRecycleEntries())
        assertFalse(File(rec.trashPath).exists())
        assertEquals(RecycleBinState.PURGED, executor.listRecycleRecords().single().state)
        assertEquals("missing", repo.getFile(fileId)?.state)

        // 模拟进程被杀时残留的 EXECUTING 移动：两侧哈希一致则补删源并收敛终态。
        val staleSource = File(tempDir, "interrupted/src.dat").apply { parentFile!!.mkdirs(); writeText("SAME_DATA") }
        val staleTarget = File(tempDir, "interrupted/dst.dat").apply { writeText("SAME_DATA") }
        val prefill = InMemoryPendingActionStore()
        val staleActionId = "act_stale_exec"
        val staleDraft = draftOf(staleSource, staleTarget.absolutePath)
        prefill.insert(
            PendingActionRecord(
                action = me.insitu.files.core.domain.model.PendingAction(
                    actionId = staleActionId,
                    actionType = PendingActionType.MOVE,
                    creator = ActionCreator.USER_MANUAL,
                    state = PendingActionState.EXECUTING,
                    idempotencyKey = "stale-exec-1",
                    items = listOf(
                        PendingActionItem(
                            itemId = "item_0",
                            sourcePath = staleDraft.sourcePath,
                            targetPath = staleDraft.targetPath,
                            sizeBytes = staleDraft.sizeBytes,
                            mtimeMs = staleDraft.mtimeMs
                        )
                    ),
                    createdAtMs = fakeNow,
                    expiresAtMs = fakeNow + 60_000L
                ),
                drafts = listOf(staleDraft)
            )
        )
        val traceRepo = TraceableIndexRepository()
        val reconcileExecutor = executorOf(indexRepo = traceRepo, pendingStore = prefill, clockMs = { fakeNow })
        assertEquals(1, reconcileExecutor.reconcileInterruptedActions())
        assertFalse(staleSource.exists(), "中断移动两侧哈希一致时应补删源")
        assertEquals("SAME_DATA", staleTarget.readText())
        assertEquals(PendingActionState.PARTIAL_FAILED, reconcileExecutor.getPendingRecord(staleActionId)?.action?.state)
        assertTrue(traceRepo.released.contains(staleActionId))
    }

    @Test
    fun `07 bt keep seeding and system directory paths are hard rejected`() = runBlocking {
        val seedingDir = File(tempDir, "BT/Seeding").apply { mkdirs() }
        val torrentData = File(seedingDir, "ubuntu.iso").apply { writeBytes(ByteArray(1024) { 0x5A }) }
        val engine = LocalFileOpsEngine(btKeepSeedingRoots = listOf(seedingDir.absolutePath))
        val btExecutor = executorOf(engine = engine)

        val btPreview = btExecutor.createPendingAction(
            PendingActionCreateRequest(
                actionType = PendingActionType.RECYCLE,
                creator = ActionCreator.CLEAN_RULE,
                items = listOf(draftOf(torrentData)),
                idempotencyKey = "bt-protect-1"
            )
        )
        val btOutcome = btExecutor.confirmAndExecute(btPreview.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals("FAILED", btOutcome.finalState)
        assertTrue(btOutcome.items.first().errorMessage.orEmpty().contains("PROTECTED_BT_SEEDING"))
        assertTrue(torrentData.isFile)
        assertTrue(engine.isBtKeepSeedingPath(torrentData.absolutePath))

        val systemFile = File(tempDir, "system/app/protected.apk").apply { parentFile!!.mkdirs(); writeText("SYS") }
        val sysPreview = btExecutor.createPendingAction(
            PendingActionCreateRequest(
                actionType = PendingActionType.MOVE,
                creator = ActionCreator.AI_CHAT,
                items = listOf(draftOf(systemFile, File(tempDir, "out/protected.apk").absolutePath)),
                idempotencyKey = "sys-protect-1"
            )
        )
        val sysOutcome = btExecutor.confirmAndExecute(sysPreview.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals("FAILED", sysOutcome.finalState)
        assertTrue(sysOutcome.items.first().errorMessage.orEmpty().contains("PROTECTED_SYSTEM_DIR"))
        assertTrue(systemFile.isFile)
    }

    @Test
    fun `08 cross volume hook failure leaves zero temp files and untouched source`() = runBlocking {
        val source = File(tempDir, "hook/source.dat").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(4096) { 3 }) }
        val target = File(tempDir, "hook_out/source.dat").absolutePath
        val failingEngine = LocalFileOpsEngine(
            crossVolumeDetector = { _, _ -> true },
            crossVolumeCopyHookForTest = { _, tmp -> assertTrue(tmp.delete(), "模拟临时副本丢失") }
        )
        val executor = executorOf(engine = failingEngine)
        val preview = executor.createPendingAction(
            PendingActionCreateRequest(
                actionType = PendingActionType.MOVE,
                creator = ActionCreator.USER_MANUAL,
                items = listOf(draftOf(source, target)),
                idempotencyKey = "hook-fail-1"
            )
        )
        val outcome = executor.confirmAndExecute(preview.actionId, SnapshotCheck.STRICT_ABORT_ON_MISMATCH)
        assertEquals("FAILED", outcome.finalState)
        assertTrue(source.isFile)
        assertFalse(File(target).exists())
    }

    private fun writeSymlinkZip(zip: File, entryName: String, linkTarget: String) {
        val nameBytes = entryName.toByteArray(Charsets.UTF_8)
        val data = linkTarget.toByteArray(Charsets.UTF_8)
        val crc = CRC32().apply { update(data) }.value.toInt()

        val local = ByteBuffer.allocate(30 + nameBytes.size + data.size).order(ByteOrder.LITTLE_ENDIAN)
        local.putInt(0x04034b50)          // local file header signature
        local.putShort(20)                // version needed
        local.putShort(0)                 // flags
        local.putShort(0)                 // STORED
        local.putShort(0)                 // mod time
        local.putShort(0x0021)            // mod date 1980-01-01
        local.putInt(crc)
        local.putInt(data.size)
        local.putInt(data.size)
        local.putShort(nameBytes.size.toShort())
        local.putShort(0)                 // extra length
        local.put(nameBytes)
        local.put(data)

        val central = ByteBuffer.allocate(46 + nameBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        central.putInt(0x02014b50)        // central directory signature
        central.putShort(((3 shl 8) or 20).toShort()) // version made by: Unix (3), ZIP 2.0
        central.putShort(20)
        central.putShort(0)
        central.putShort(0)
        central.putShort(0)
        central.putShort(0x0021)
        central.putInt(crc)
        central.putInt(data.size)
        central.putInt(data.size)
        central.putShort(nameBytes.size.toShort())
        central.putShort(0)
        central.putShort(0)
        central.putShort(0)
        central.putShort(0)
        central.putInt(0xA1FF shl 16)     // external attributes: S_IFLNK | 0777
        central.putInt(0)                 // local header offset
        central.put(nameBytes)

        val eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
        eocd.putInt(0x06054b50)           // end of central directory
        eocd.putShort(0)
        eocd.putShort(0)
        eocd.putShort(1)
        eocd.putShort(1)
        eocd.putInt(central.capacity())
        eocd.putInt(local.capacity())
        eocd.putShort(0)

        zip.writeBytes(local.array() + central.array() + eocd.array())
    }
}
