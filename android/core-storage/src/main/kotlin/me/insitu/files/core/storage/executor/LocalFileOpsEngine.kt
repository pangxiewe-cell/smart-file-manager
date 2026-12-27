package me.insitu.files.core.storage.executor

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.insitu.files.core.domain.InSituPaths
import me.insitu.files.core.domain.exec.ConflictStrategy
import me.insitu.files.core.domain.model.ActionId
import me.insitu.files.core.domain.security.ExtractionLimits
import me.insitu.files.core.domain.security.ZipRejection
import me.insitu.files.core.domain.security.ZipSafetyInput
import me.insitu.files.core.domain.security.ZipSecurityValidator
import me.insitu.files.core.storage.util.Fingerprints
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.FileHeader

sealed interface LocalOpResult {
    data class Success(
        val path: String,
        val sizeBytes: Long,
        val sha256: String? = null,
        val recycleId: String? = null
    ) : LocalOpResult

    data class Skipped(val reason: String, val reasonCode: String) : LocalOpResult
    data class Failure(val reason: String, val reasonCode: String) : LocalOpResult
}

data class ExtractedFileResult(
    val path: String,
    val sizeBytes: Long,
    val sha256: String
)

data class ZipExtractionResult(
    val success: Boolean,
    val reasonCode: String?,
    val message: String,
    val extractedFiles: List<ExtractedFileResult> = emptyList(),
    val rejectedEntries: List<ZipRejection> = emptyList()
)

/**
 * 纯 JVM 本地物理操作引擎：跨卷安全复制、同卷原子改名、安全回收箱与安全 ZIP 解压。
 *
 * 设计约束：
 * - 本文件位于 `/executor/` 收口目录内，是全应用唯一允许出现底层写/移/删原语的层之一；
 * - 绝不使用 `REPLACE_EXISTING` 覆盖任何已有文件；
 * - 跨卷顺序严格为「临时名复制 → fsync → SHA-256 一致 → 原子改名到目标 → 删源」，
 *   任一步失败清理临时文件并保留源文件；
 * - ZIP 解压先整包过 `ZipSecurityValidator`，任一恶意条目或空间不足直接 0 写入拒绝；
 * - 密码仅以 `CharArray` 在栈上参数传递，绝不写入文件、日志或返回值。
 */
class LocalFileOpsEngine(
    private val crossVolumeDetector: ((source: File, target: File) -> Boolean)? = null,
    private val crossVolumeCopyHookForTest: ((source: File, tempCopy: File) -> Unit)? = null,
    private val btKeepSeedingRoots: List<String> = emptyList(),
    private val freeSpaceProvider: ((String) -> Long)? = null
) {
    private val zipValidator = ZipSecurityValidator()

    fun isSystemProtectedPath(path: String): Boolean {
        val norm = path.replace('\\', '/').lowercase(Locale.ROOT).let {
            if (it.endsWith('/')) it else "$it/"
        }
        return SYSTEM_PROTECTED_SEGMENTS.any { seg -> norm.startsWith(seg) || norm.contains(seg) } ||
            norm.matches(Regex("^[a-z]:/windows/.*"))
    }

    fun isBtKeepSeedingPath(path: String): Boolean {
        if (btKeepSeedingRoots.isEmpty()) return false
        val canonical = canonicalOrAbsolute(path)
        return btKeepSeedingRoots.any { root ->
            val r = canonicalOrAbsolute(root).trimEnd('/', '\\')
            canonical.equals(r, ignoreCase = true) || canonical.startsWith(r + File.separator, ignoreCase = true)
        }
    }

    fun isProtectedSystemOrSeeding(path: String): Boolean =
        isSystemProtectedPath(path) || isBtKeepSeedingPath(path)

    /** 回收箱所在根：目标路径所属卷根下的 `.insitu_recycle`。 */
    fun recycleDirForPath(path: String): File {
        val volRoot = Fingerprints.defaultVolumeRootForPath(path)
        return File(volRoot, InSituPaths.RECYCLE_DIR_NAME)
    }

    suspend fun moveFile(
        sourcePath: String,
        targetPath: String,
        actionId: ActionId,
        conflictStrategy: ConflictStrategy = ConflictStrategy.AUTO_RENAME,
        expectedSize: Long? = null,
        expectedMtimeMs: Long? = null,
        expectedSha256: String? = null,
        forceCrossVolume: Boolean = false
    ): LocalOpResult = withContext(Dispatchers.IO) {
        val source = File(sourcePath)
        if (!source.exists()) {
            return@withContext LocalOpResult.Failure("源文件不存在：$sourcePath", "SOURCE_MISSING")
        }
        val snapshotFailure = verifySnapshot(source, expectedSize, expectedMtimeMs, expectedSha256)
        if (snapshotFailure != null) return@withContext snapshotFailure

        val rawTarget = File(targetPath)
        if (isSystemProtectedPath(source.absolutePath)) {
            return@withContext LocalOpResult.Failure("系统目录内文件禁止移动", "PROTECTED_SYSTEM_PATH")
        }
        if (rawTarget.isDirectory && rawTarget.exists()) {
            // 若调用方传入目录目标，落入该目录下保持原名。
            val destInDir = File(rawTarget, source.name)
            return@withContext doMove(source, destInDir, actionId, conflictStrategy, forceCrossVolume)
        }
        doMove(source, rawTarget, actionId, conflictStrategy, forceCrossVolume)
    }

    suspend fun moveToRecycle(
        sourcePath: String,
        recycleRootDir: File? = null,
        recycleId: String = newRecycleId(),
        expectedSize: Long? = null,
        expectedMtimeMs: Long? = null,
        expectedSha256: String? = null
    ): LocalOpResult = withContext(Dispatchers.IO) {
        val source = File(sourcePath)
        if (!source.isFile) {
            return@withContext LocalOpResult.Failure("待回收文件不存在：$sourcePath", "SOURCE_MISSING")
        }
        val snapshotFailure = verifySnapshot(source, expectedSize, expectedMtimeMs, expectedSha256)
        if (snapshotFailure != null) return@withContext snapshotFailure
        if (isSystemProtectedPath(source.absolutePath)) {
            return@withContext LocalOpResult.Failure("系统目录内文件禁止移入回收箱", "PROTECTED_SYSTEM_PATH")
        }

        val root = recycleRootDir ?: recycleDirForPath(sourcePath)
        val sha = Fingerprints.sha256Hex(source)
        if (!root.exists() && !root.mkdirs() && !root.isDirectory) {
            return@withContext LocalOpResult.Failure("无法创建回收箱目录：${root.absolutePath}", "RECYCLE_DIR_CREATE_FAILED")
        }
        val safeName = Fingerprints.sanitizeFileName(source.name)
        val trash = File(root, "${recycleId}_$safeName")
        if (trash.exists()) {
            return@withContext LocalOpResult.Failure("回收箱目标名冲突", "RECYCLE_TARGET_COLLISION")
        }

        val moved = doMove(source, trash, "rec${recycleId.takeLast(24)}", ConflictStrategy.SKIP, forceCrossVolume = false)
        return@withContext when (moved) {
            is LocalOpResult.Success -> LocalOpResult.Success(
                path = moved.path,
                sizeBytes = moved.sizeBytes,
                sha256 = sha,
                recycleId = recycleId
            )
            is LocalOpResult.Skipped -> LocalOpResult.Failure(moved.reason, moved.reasonCode)
            is LocalOpResult.Failure -> moved
        }
    }

    suspend fun restoreRecycleTrash(
        trashPath: String,
        recycleRootDir: File,
        originalPath: String,
        conflictStrategy: ConflictStrategy = ConflictStrategy.AUTO_RENAME
    ): LocalOpResult = withContext(Dispatchers.IO) {
        if (!isInsideDir(trashPath, recycleRootDir)) {
            return@withContext LocalOpResult.Failure("回收箱物理路径越出 .insitu_recycle 边界", "RECYCLE_PATH_ESCAPE")
        }
        val trash = File(trashPath)
        if (!trash.isFile) {
            return@withContext LocalOpResult.Failure("回收箱内文件已不存在（可能已被清理）", "TRASH_MISSING")
        }
        val originalTarget = File(originalPath)
        if (originalTarget.isDirectory && originalTarget.exists()) {
            return@withContext LocalOpResult.Failure("原路径已被同名目录占用", "ORIGINAL_OCCUPIED_BY_DIR")
        }
        doMove(trash, originalTarget, "rst" + UUID.randomUUID().toString().replace("-", "").take(24), conflictStrategy, forceCrossVolume = false)
    }

    suspend fun purgeRecycleTrash(trashPath: String, recycleRootDir: File): LocalOpResult = withContext(Dispatchers.IO) {
        if (!isInsideDir(trashPath, recycleRootDir)) {
            return@withContext LocalOpResult.Failure("拒绝清理非回收箱路径：$trashPath", "RECYCLE_PATH_ESCAPE")
        }
        val trash = File(trashPath)
        if (!trash.exists()) {
            return@withContext LocalOpResult.Success(trashPath, 0L)
        }
        try {
            Files.delete(trash.toPath())
            LocalOpResult.Success(trashPath, 0L)
        } catch (e: Exception) {
            LocalOpResult.Failure("清理回收箱文件失败：${e.message}", "PURGE_FAILED")
        }
    }

    /**
     * 清理中断遗留的 `.insitu_tmp_` 孤儿临时文件（仅删临时文件，绝不触碰正式文件）。
     */
    suspend fun cleanupOrphanTempFiles(searchRoot: File, olderThanMs: Long, nowMs: Long): Int = withContext(Dispatchers.IO) {
        if (!searchRoot.exists() || !searchRoot.canRead()) return@withContext 0
        var removed = 0
        val queue = ArrayDeque<File>()
        queue.addLast(searchRoot)
        while (queue.isNotEmpty()) {
            val dir = queue.removeFirst()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                if (child.isDirectory && !child.name.startsWith(InSituPaths.TMP_DIR_PREFIX)) {
                    if (!isSystemProtectedPath(child.absolutePath) && child.name != InSituPaths.RECYCLE_DIR_NAME) {
                        queue.addLast(child)
                    }
                } else if (child.isFile && child.name.startsWith(InSituPaths.TMP_DIR_PREFIX)) {
                    if (nowMs - child.lastModified() >= olderThanMs) {
                        if (runCatching { Files.delete(child.toPath()) }.isSuccess) removed++
                    }
                }
            }
        }
        removed
    }

    suspend fun extractZip(
        zipPath: String,
        targetDirPath: String,
        actionId: ActionId,
        password: CharArray? = null,
        limits: ExtractionLimits = ExtractionLimits(),
        conflictStrategy: ConflictStrategy = ConflictStrategy.AUTO_RENAME,
        expectedSize: Long? = null,
        expectedMtimeMs: Long? = null
    ): ZipExtractionResult = withContext(Dispatchers.IO) {
        val zipFileOnDisk = File(zipPath)
        if (!zipFileOnDisk.isFile || !zipFileOnDisk.canRead()) {
            return@withContext ZipExtractionResult(false, "ZIP_NOT_FOUND", "压缩包不存在或不可读：$zipPath")
        }
        val snapshotFailure = verifySnapshot(zipFileOnDisk, expectedSize, expectedMtimeMs, null)
        if (snapshotFailure != null) {
            return@withContext ZipExtractionResult(false, snapshotFailure.reasonCode, snapshotFailure.reason)
        }

        val targetDir = File(targetDirPath)
        val targetCanonical = try {
            targetDir.canonicalFile
        } catch (e: Exception) {
            return@withContext ZipExtractionResult(false, "TARGET_DIR_INVALID", "目标目录路径无效：${e.message}")
        }

        val zip = ZipFile(zipFileOnDisk)
        if (password != null && password.isNotEmpty()) {
            zip.setPassword(password)
        }
        val headers: List<FileHeader> = try {
            val encrypted = zip.isEncrypted
            if (encrypted && (password == null || password.isEmpty())) {
                return@withContext ZipExtractionResult(false, "PASSWORD_REQUIRED", "压缩包已加密，需要提供密码（密码仅在内存使用，不落盘）")
            }
            zip.fileHeaders ?: emptyList()
        } catch (e: Exception) {
            return@withContext ZipExtractionResult(false, "ZIP_HEADER_READ_FAILED", "读取 ZIP 目录失败：${e.message}")
        }

        val safetyInputs = headers.map { h ->
            ZipSafetyInput(
                rawName = h.fileName.orEmpty(),
                uncompressedSize = h.uncompressedSize,
                compressedSize = h.compressedSize,
                isDirectory = h.isDirectory,
                unixModeBits = unixModeBitsOf(h)
            )
        }

        // 先校验再 mkdirs：空间按目标最近存在父目录计算，恶意包/空间不足时连目标目录都不创建。
        val availableSpace = freeSpaceProvider?.invoke(targetCanonical.absolutePath)
            ?: Fingerprints.usableSpaceFor(targetCanonical.absolutePath)
        val report = zipValidator.validateArchive(safetyInputs, targetCanonical.absolutePath, availableSpace, limits)
        if (!report.isAllowed) {
            val firstReason = report.rejectedEntries.firstOrNull()
            val code = firstReason?.reasonCode ?: "ZIP_SAFETY_REJECTED"
            val msg = if (report.rejectedEntries.isNotEmpty()) {
                report.rejectedEntries.take(3).joinToString("；") { "${it.reasonCode}: ${it.reason}" }
            } else {
                "ZIP 整包安全校验未通过"
            }
            return@withContext ZipExtractionResult(
                success = false,
                reasonCode = code,
                message = "ZIP 已拦截（0 字节写入）：$msg",
                extractedFiles = emptyList(),
                rejectedEntries = report.rejectedEntries
            )
        }

        val headerByName = HashMap<String, FileHeader>()
        for (h in headers) headerByName[h.fileName] = h

        val baseCanonicalPath = targetCanonical.canonicalPath
        val createdFiles = ArrayList<File>()
        val createdDirs = ArrayList<File>()
        val results = ArrayList<ExtractedFileResult>()

        try {
            if (!targetDir.exists() && !targetDir.mkdirs() && !targetDir.isDirectory) {
                return@withContext ZipExtractionResult(false, "TARGET_DIR_CREATE_FAILED", "无法创建解压目标目录：$targetDirPath")
            }
            for (plan in report.safeEntries) {
                val dest = File(targetDir, plan.safeRelativePath)
                val destCanonical = dest.canonicalFile
                val inside = destCanonical.path == baseCanonicalPath ||
                    destCanonical.path.startsWith(baseCanonicalPath + File.separator)
                if (!inside) {
                    throw SecurityException("Canonical escape during extraction: ${plan.safeRelativePath}")
                }

                if (plan.isDirectory) {
                    if (!dest.exists()) {
                        dest.mkdirs()
                        createdDirs.add(dest)
                    }
                    continue
                }

                if (conflictStrategy == ConflictStrategy.SKIP && dest.exists()) {
                    continue
                }
                val header = headerByName[plan.rawName]
                    ?: throw IOException("Missing FileHeader for ${plan.rawName}")

                // 先写到同目录下的 `.insitu_tmp_` 临时文件，fsync 后再无覆盖原子改名。
                val finalDest = resolveNonExistingTarget(dest, conflictStrategy)
                    ?: throw IOException("Target already exists and conflict strategy is SKIP: $dest")

                // 无显式目录条目的 ZIP（如仅含 `inner/secret.txt`）也需先建父目录再写临时文件。
                val parentDir = destCanonical.parentFile
                    ?: throw IOException("Invalid extraction parent for ${plan.safeRelativePath}")
                if (!parentDir.exists()) {
                    val missingParents = generateSequence(parentDir) { it.parentFile }
                        .takeWhile { it.canonicalPath.startsWith(baseCanonicalPath + File.separator) }
                        .filter { !it.exists() }
                        .toList()
                    if (!parentDir.mkdirs() && !parentDir.isDirectory) {
                        throw IOException("无法创建解压子目录：${parentDir.absolutePath}")
                    }
                    createdDirs.addAll(missingParents)
                }
                val tmp = File(parentDir, InSituPaths.TMP_DIR_PREFIX + actionId + "_" + results.size)
                var committed = false
                try {
                    val digest = Fingerprints.sha256StreamDigest()
                    zip.getInputStream(header).use { input ->
                        FileOutputStream(tmp).use { output ->
                            val buf = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n == 0) continue
                                total += n
                                if (total > limits.maxSingleFileBytes || (plan.uncompressedSize >= 0L && total > plan.uncompressedSize)) {
                                    throw IOException("Entry exceeded declared uncompressed size: ${plan.rawName}")
                                }
                                output.write(buf, 0, n)
                                digest.update(buf, 0, n)
                            }
                            output.fd.sync()
                            if (total != plan.uncompressedSize) {
                                throw IOException("Entry uncompressed size mismatch (${plan.rawName}): got $total expected ${plan.uncompressedSize}")
                            }
                        }
                    }
                    moveWithoutOverwrite(tmp, finalDest)
                    committed = true
                    val shaHex = digestHexOfFile(finalDest)
                    createdFiles.add(finalDest)
                    results.add(ExtractedFileResult(finalDest.absolutePath, finalDest.length(), shaHex))
                } finally {
                    if (!committed && tmp.exists()) {
                        runCatching { Files.deleteIfExists(tmp.toPath()) }
                    }
                }
            }

            ZipExtractionResult(
                success = true,
                reasonCode = null,
                message = "成功解压 ${results.size} 个文件",
                extractedFiles = results.toList(),
                rejectedEntries = emptyList()
            )
        } catch (e: Exception) {
            // 失败回滚：删除本次已写出的全部正式文件与空目录，不留半成品。
            for (f in createdFiles.asReversed()) {
                runCatching { Files.deleteIfExists(f.toPath()) }
            }
            for (d in createdDirs.sortedByDescending { it.absolutePath.length }) {
                runCatching { d.delete() }
            }
            val msg = e.message.orEmpty()
            val isPasswordIssue = msg.contains("password", ignoreCase = true) ||
                msg.contains("wrong", ignoreCase = true) ||
                e.javaClass.simpleName.contains("ZipException") && password != null
            ZipExtractionResult(
                success = false,
                reasonCode = if (isPasswordIssue) "PASSWORD_INCORRECT" else "ZIP_EXTRACT_FAILED",
                message = if (isPasswordIssue) "ZIP 密码错误或压缩数据损坏，已回滚所有已解压文件（密码未落盘）" else "解压失败已回滚（0 残留）：$msg",
                extractedFiles = emptyList(),
                rejectedEntries = emptyList()
            )
        }
    }

    // ---------------------------------------------------------------------
    // 内部物理原语
    // ---------------------------------------------------------------------

    private fun doMove(
        source: File,
        rawTarget: File,
        actionId: String,
        conflictStrategy: ConflictStrategy,
        forceCrossVolume: Boolean
    ): LocalOpResult {
        if (source.absoluteFile.canonicalPath == rawTarget.absoluteFile.canonicalPath) {
            return LocalOpResult.Skipped("源路径与目标路径相同", "SAME_PATH")
        }
        val cross = forceCrossVolume || isCrossVolume(source, rawTarget)
        val sourceSize = source.length()
        return try {
            if (!cross) {
                val finalDest = resolveNonExistingTarget(rawTarget, conflictStrategy)
                    ?: return LocalOpResult.Skipped("目标已存在，按 SKIP 策略跳过：${rawTarget.absolutePath}", "TARGET_EXISTS_SKIPPED")
                finalDest.parentFile?.let { parent ->
                    if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                        return LocalOpResult.Failure("无法创建目标目录：${parent.absolutePath}", "TARGET_PARENT_CREATE_FAILED")
                    }
                }
                moveWithoutOverwrite(source, finalDest)
                if (!finalDest.exists() || finalDest.length() != sourceSize) {
                    LocalOpResult.Failure("同卷移动后目标校验失败", "POST_MOVE_VERIFY_FAILED")
                } else {
                    LocalOpResult.Success(finalDest.absolutePath, sourceSize)
                }
            } else {
                doCrossVolumeMove(source, rawTarget, actionId, conflictStrategy, sourceSize)
            }
        } catch (e: Exception) {
            LocalOpResult.Failure("文件移动失败：${e.message}", "MOVE_FAILED")
        }
    }

    private fun doCrossVolumeMove(
        source: File,
        rawTarget: File,
        actionId: String,
        conflictStrategy: ConflictStrategy,
        sourceSize: Long
    ): LocalOpResult {
        // actionId 仅用于临时文件名；为兼容未校验的外部 actionId 做安全过滤。
        val safeActionTag = actionId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(80).ifBlank { "cross" }
        val parent = source.parentFile ?: File(".")
        var tmp: File? = null
        var counter = 0
        while (true) {
            val suffix = if (counter == 0) "" else "_$counter"
            val candidate = File(parent, InSituPaths.tmpDirName(safeActionTag).take(150) + suffix)
            if (!candidate.exists()) {
                tmp = candidate
                break
            }
            counter++
            if (counter > 10_000) return LocalOpResult.Failure("临时文件名冲突过多", "TMP_NAME_EXHAUSTED")
        }
        val tempFile: File = tmp ?: return LocalOpResult.Failure("无法分配临时文件", "TMP_ALLOC_FAILED")

        return try {
            val sourceMtime = source.lastModified()
            val srcSha = Fingerprints.sha256Hex(source)
            FileInputStream(source).use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n > 0) output.write(buf, 0, n)
                    }
                    output.fd.sync()
                }
            }

            crossVolumeCopyHookForTest?.invoke(source, tempFile)

            val tmpSha = Fingerprints.sha256Hex(tempFile)
            if (tempFile.length() != sourceSize || !tmpSha.equals(srcSha, ignoreCase = true)) {
                runCatching { Files.deleteIfExists(tempFile.toPath()) }
                return LocalOpResult.Failure(
                    "跨卷临时副本校验不一致（SHA-256 不匹配），已删除临时文件并保留源文件",
                    "CROSS_VOLUME_VERIFY_FAILED"
                )
            }

            val finalDest = resolveNonExistingTarget(rawTarget, conflictStrategy)
            if (finalDest == null) {
                runCatching { Files.deleteIfExists(tempFile.toPath()) }
                return LocalOpResult.Skipped("目标已存在，按 SKIP 策略跳过", "TARGET_EXISTS_SKIPPED")
            }
            finalDest.parentFile?.let { p ->
                if (!p.exists() && !p.mkdirs() && !p.isDirectory) {
                    runCatching { Files.deleteIfExists(tempFile.toPath()) }
                    return LocalOpResult.Failure("无法创建目标目录：${p.absolutePath}", "TARGET_PARENT_CREATE_FAILED")
                }
            }

            moveWithoutOverwrite(tempFile, finalDest)
            if (sourceMtime > 0L) finalDest.setLastModified(sourceMtime)
            if (!finalDest.exists() || finalDest.length() != sourceSize || !Fingerprints.sha256Hex(finalDest).equals(srcSha, ignoreCase = true)) {
                runCatching { Files.deleteIfExists(finalDest.toPath()) }
                return LocalOpResult.Failure("跨卷目标文件落盘校验失败，已回滚目标并保留源文件", "CROSS_VOLUME_TARGET_VERIFY_FAILED")
            }

            try {
                Files.delete(source.toPath())
            } catch (e: Exception) {
                // 删源失败必须回滚刚生成的新目标，确保不会出现“双份文件+误报已移动”。
                runCatching { Files.deleteIfExists(finalDest.toPath()) }
                return LocalOpResult.Failure("删除源文件失败，已回滚新目标副本：${e.message}", "SOURCE_DELETE_FAILED")
            }
            fsyncDirectoryQuietly(parent)
            LocalOpResult.Success(finalDest.absolutePath, sourceSize, srcSha)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tempFile.toPath()) }
            LocalOpResult.Failure("跨卷复制异常，已清理临时文件并保留源文件：${e.message}", "CROSS_VOLUME_IO_FAILED")
        }
    }

    /**
     * 对账中断的跨卷移动（docs/03 3.6.3）：目标已存在且与源 SHA-256 一致时补删源完成移动；
     * 两者不一致时绝不删目标；源不存在时绝不新建副本。
     */
    suspend fun completeInterruptedMove(sourcePath: String, targetPath: String): LocalOpResult = withContext(Dispatchers.IO) {
        val source = File(sourcePath)
        val target = File(targetPath)
        if (target.isFile && !source.exists()) {
            return@withContext LocalOpResult.Success(target.absolutePath, target.length(), Fingerprints.sha256Hex(target))
        }
        if (!source.isFile || !target.isFile) {
            return@withContext LocalOpResult.Failure("中断移动两侧文件状态不完整，保持原样", "INTERRUPTED_INCOMPLETE")
        }
        val srcSha = Fingerprints.sha256Hex(source)
        val dstSha = Fingerprints.sha256Hex(target)
        if (srcSha.equals(dstSha, ignoreCase = true) && source.length() == target.length()) {
            try {
                Files.delete(source.toPath())
                return@withContext LocalOpResult.Success(target.absolutePath, target.length(), dstSha)
            } catch (e: Exception) {
                return@withContext LocalOpResult.Failure("补删源文件失败：${e.message}", "SOURCE_DELETE_FAILED")
            }
        }
        LocalOpResult.Failure("源与目标哈希不一致，保留两侧文件不删", "INTERRUPTED_HASH_DIFF")
    }

    private fun moveWithoutOverwrite(source: File, target: File) {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath())
        } catch (_: UnsupportedOperationException) {
            Files.move(source.toPath(), target.toPath())
        }
    }

    private fun resolveNonExistingTarget(target: File, strategy: ConflictStrategy): File? {
        if (!target.exists()) return target
        if (strategy == ConflictStrategy.SKIP) return null
        for (index in 1..10_000) {
            val candidate = Fingerprints.conflictCandidate(target, index)
            if (!candidate.exists()) return candidate
        }
        throw IOException("Too many conflicting files for ${target.absolutePath}")
    }

    private fun isCrossVolume(source: File, target: File): Boolean {
        crossVolumeDetector?.let { return it(source, target) }
        val srcAndroidVol = androidVolumePrefix(source.absolutePath)
        val dstAndroidVol = androidVolumePrefix(target.absolutePath)
        if (srcAndroidVol != null && dstAndroidVol != null) {
            return srcAndroidVol != dstAndroidVol
        }
        val srcRoot = source.absoluteFile.toPath().root?.toString().orEmpty()
        val dstRoot = target.absoluteFile.toPath().root?.toString().orEmpty()
        if (!srcRoot.equals(dstRoot, ignoreCase = true)) return true
        val srcStore = runCatching {
            Files.getFileStore(Fingerprints.nearestExistingDir(source).toPath()).name()
        }.getOrNull()
        val dstStore = runCatching {
            Files.getFileStore(Fingerprints.nearestExistingDir(target).toPath()).name()
        }.getOrNull()
        return srcStore != null && dstStore != null && srcStore != dstStore
    }

    private fun androidVolumePrefix(path: String): String? {
        val norm = path.replace('\\', '/')
        if (!norm.startsWith("/storage/")) return null
        val parts = norm.split('/').filter { it.isNotEmpty() }
        if (parts.size < 3) return "/storage"
        return "/" + parts.take(3).joinToString("/")
    }

    private fun verifySnapshot(
        file: File,
        expectedSize: Long?,
        expectedMtimeMs: Long?,
        expectedSha256: String?
    ): LocalOpResult.Failure? {
        if (expectedSize != null && file.length() != expectedSize) {
            return LocalOpResult.Failure(
                "快照大小不一致（当前 ${file.length()}，期望 $expectedSize）",
                "SNAPSHOT_MISMATCH"
            )
        }
        if (expectedMtimeMs != null && file.lastModified() != expectedMtimeMs) {
            return LocalOpResult.Failure("快照 mtime 已变化（可能正在下载写入）", "SNAPSHOT_MISMATCH")
        }
        if (!expectedSha256.isNullOrBlank()) {
            val actual = Fingerprints.sha256Hex(file)
            if (!actual.equals(expectedSha256, ignoreCase = true)) {
                return LocalOpResult.Failure("快照 SHA-256 不一致", "SNAPSHOT_MISMATCH")
            }
        }
        return null
    }

    private fun unixModeBitsOf(header: FileHeader): Int? {
        val attr = header.externalFileAttributes ?: return null
        if (attr.size < 4) return null
        val mode = ((attr[3].toInt() and 0xFF) shl 8) or (attr[2].toInt() and 0xFF)
        return if (mode == 0) null else mode
    }

    private fun isInsideDir(candidatePath: String, dir: File): Boolean {
        return try {
            val base = dir.canonicalPath
            val candidate = File(candidatePath).canonicalPath
            candidate.startsWith(base + File.separator) && File(candidate).parentFile != null
        } catch (_: Exception) {
            false
        }
    }

    private fun canonicalOrAbsolute(path: String): String =
        runCatching { File(path).canonicalPath }.getOrDefault(File(path).absolutePath)

    private fun digestHexOfFile(file: File): String = Fingerprints.sha256Hex(file)

    private fun fsyncDirectoryQuietly(dir: File) {
        runCatching {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { channel -> channel.force(true) }
        }
    }

    companion object {
        fun newRecycleId(): String = "rc_" + UUID.randomUUID().toString().replace("-", "")

        private val SYSTEM_PROTECTED_SEGMENTS = listOf(
            "/system/", "/vendor/", "/product/", "/system_ext/", "/odm/", "/oem/",
            "/proc/", "/sys/", "/dev/", "/apex/"
        )
    }
}
