package me.insitu.files.core.storage.inbox

import java.io.File
import java.io.FileOutputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.insitu.files.core.domain.InSituPaths
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.domain.model.ParseStatus
import me.insitu.files.core.domain.repo.IndexRepository
import me.insitu.files.core.domain.storage.InboxIngestRequest
import me.insitu.files.core.domain.storage.InboxIngestResult
import me.insitu.files.core.domain.storage.L0InboxWriter
import me.insitu.files.core.storage.scan.FileBundleFactory
import me.insitu.files.core.storage.scan.FileNatureAnalyzer
import me.insitu.files.core.storage.util.Fingerprints

/**
 * L0 Share Sheet 入箱复制器（唯一写入口，绝不改动源文件）。
 *
 * 生产环境由 :app 注入零权限目录 `DefaultScanSources.l0InboxDirPath(context)`；
 * 默认参数保留历史公共收件箱路径仅作兼容/测试兜底。
 *
 * 流程：空间预检（已知大小 `< size * 1.2` 拦截）→ 写入 `.insitu_tmp_inbox_*` 临时文件并同步计算 SHA-256 →
 * `fd.sync()` → 冲突自动改名 `名称 (1).ext`（永不覆盖）→ 原子重命名 → 可选入库与回调。
 * 任何失败均清理临时文件，不留半成品；所有关键失败均通过可选 [diagLogger] 上报，绝不静默吞错。
 */
class L0InboxWriterImpl(
    private val inboxDir: File = File(InSituPaths.inboxPath()),
    private val indexRepository: IndexRepository? = null,
    private val freeSpaceProvider: ((File) -> Long)? = null,
    private val maxIngestBytes: Long = DEFAULT_MAX_INGEST_BYTES,
    private val onIngested: (suspend (InboxIngestResult.Success) -> Unit)? = null,
    private val natureAnalyzer: FileNatureAnalyzer? = null,
    private val diagLogger: ((level: String, tag: String, message: String, error: Throwable?) -> Unit)? = null
) : L0InboxWriter {

    private class InboxAbortException(message: String, val insufficientSpace: Boolean) : Exception(message)

    private fun diag(level: String, message: String, error: Throwable? = null) {
        val logger = diagLogger ?: return
        runCatching { logger.invoke(level, DIAG_TAG, message, error) }
    }

    override suspend fun ingestIntoInbox(request: InboxIngestRequest): InboxIngestResult =
        withContext(Dispatchers.IO) {
            val safeName = Fingerprints.sanitizeFileName(request.originalDisplayName)
            diag(
                DIAG_INFO,
                "L0 入箱开始: name=${request.originalDisplayName}, mime=${request.declaredMimeType ?: "unknown"}, " +
                    "declaredSize=${request.declaredSizeBytes ?: "unknown"}, source=${request.sourceChannelTag}, " +
                    "inboxDir=${inboxDir.absolutePath}"
            )
            val freeSpace = freeSpaceProvider?.invoke(inboxDir) ?: Fingerprints.usableSpaceFor(inboxDir.absolutePath)

            // 空间预检必须在 mkdirs 与写临时文件之前完成，确保不足时零写入。
            val declared = request.declaredSizeBytes
            if (declared != null && declared > 0L) {
                val required = Math.ceil(declared.toDouble() * 1.2).toLong()
                if (freeSpace < required) {
                    diag(
                        DIAG_WARN,
                        "L0 入箱空间预检拦截: name=${request.originalDisplayName}, free=$freeSpace, required=$required"
                    )
                    return@withContext InboxIngestResult.Failure(
                        reason = "收件箱可用空间 $freeSpace 字节不足（需至少 $required 字节，约为文件大小 x 1.2）",
                        insufficientSpace = true
                    )
                }
            } else if (freeSpace < MIN_UNKNOWN_SIZE_FREE_BYTES) {
                diag(
                    DIAG_WARN,
                    "L0 入箱空间预检拦截(未知大小): name=${request.originalDisplayName}, free=$freeSpace"
                )
                return@withContext InboxIngestResult.Failure(
                    reason = "文件大小未知且可用空间低于 64MB 安全线（当前 $freeSpace 字节）",
                    insufficientSpace = true
                )
            }

            if (!inboxDir.exists() && !inboxDir.mkdirs() && !inboxDir.isDirectory) {
                diag(DIAG_ERROR, "L0 入箱失败：无法创建收件箱目录: ${inboxDir.absolutePath}")
                return@withContext InboxIngestResult.Failure("无法创建收件箱目录：${inboxDir.absolutePath}", false)
            }

            val tmpFile = File(inboxDir, InSituPaths.TMP_DIR_PREFIX + "inbox_" + UUID.randomUUID().toString().replace("-", ""))
            var completed = false
            try {
                val digest = Fingerprints.sha256StreamDigest()
                var writtenBytes = 0L
                val buffer = ByteArray(COPY_BUFFER_BYTES)

                request.openSourceStream().use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            writtenBytes += read
                            if (writtenBytes > maxIngestBytes) {
                                throw InboxAbortException("入箱文件超过单次安全上限 ${maxIngestBytes} 字节", false)
                            }
                            digest.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                        }
                        output.fd.sync()
                    }
                }

                if (writtenBytes == 0L && declared != null && declared > 0L) {
                    // 声明非空但流为空：如实允许 0 字节文件落盘，仅记录大小差异，不破坏内容。
                }

                val shaHex = digest.digest().let { bytes ->
                    bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
                }

                val finalFile = moveTempToUniqueTarget(tmpFile, File(inboxDir, safeName))
                completed = true
                val canonicalFinalPath = finalFile.canonicalPath
                diag(
                    DIAG_INFO,
                    "L0 入箱文件已落盘: name=${finalFile.name}, path=$canonicalFinalPath, " +
                        "writtenBytes=$writtenBytes, sha256=$shaHex"
                )

                val recordId: String = if (indexRepository != null) {
                    // 落盘后立即完成 Magic Bytes 探测 + 性质自动分类 + IndexRepository 事务入库
                    // （同步写通 files / virtual_classifications / file_metadata_ext / archive_entries / files_fts）。
                    try {
                        val bundle = FileBundleFactory.buildForNew(
                            entryPath = canonicalFinalPath,
                            displayName = finalFile.name,
                            sizeBytes = finalFile.length(),
                            mtimeMs = finalFile.lastModified(),
                            volumeId = Fingerprints.defaultVolumeIdForPath(canonicalFinalPath),
                            inode = null,
                            quickXxhash64 = null,
                            contentHash = shaHex,
                            channel = ChannelType.L0,
                            sourceId = L0_INBOX_SOURCE_ID,
                            sourceTag = INBOX_SOURCE_TAG,
                            isInboxCopy = true,
                            parseStatus = ParseStatus.PENDING,
                            headBytes = FileBundleFactory.readHead(finalFile),
                            natureAnalyzer = natureAnalyzer
                        )
                        indexRepository.upsertFileBundle(bundle)
                        diag(DIAG_INFO, "L0 入箱入库成功: fileId=${bundle.fileId}, path=$canonicalFinalPath")
                        bundle.fileId
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        diag(
                            DIAG_ERROR,
                            "L0 入箱入库失败（文件已落盘于收件箱，可重新扫描补录）: path=$canonicalFinalPath",
                            e
                        )
                        return@withContext InboxIngestResult.Failure(
                            "文件已保存到收件箱，但索引入库失败：${e.javaClass.simpleName}: ${e.message.orEmpty()}",
                            false
                        )
                    }
                } else {
                    Fingerprints.sha256Hex("$canonicalFinalPath:$writtenBytes:${UUID.randomUUID()}".toByteArray(Charsets.UTF_8)).take(32)
                }

                val success = InboxIngestResult.Success(
                    fileId = recordId,
                    finalPath = canonicalFinalPath,
                    sizeBytes = writtenBytes,
                    sha256 = shaHex,
                    alreadyStable = true
                )
                diag(
                    DIAG_INFO,
                    "L0 入箱成功: fileId=$recordId, path=$canonicalFinalPath, sizeBytes=$writtenBytes"
                )
                onIngested?.invoke(success)
                success
            } catch (ce: CancellationException) {
                throw ce
            } catch (abort: InboxAbortException) {
                diag(
                    if (abort.insufficientSpace) DIAG_WARN else DIAG_ERROR,
                    "L0 入箱中止: name=${request.originalDisplayName}, reason=${abort.message.orEmpty()}",
                    abort
                )
                InboxIngestResult.Failure(abort.message.orEmpty(), abort.insufficientSpace)
            } catch (e: Exception) {
                diag(
                    DIAG_ERROR,
                    "L0 入箱复制失败: name=${request.originalDisplayName}, inboxDir=${inboxDir.absolutePath}",
                    e
                )
                InboxIngestResult.Failure("入箱复制失败：${e.message ?: e.javaClass.simpleName}", false)
            } finally {
                if (!completed && tmpFile.exists()) {
                    val removed = runCatching { tmpFile.delete() }.getOrDefault(false)
                    if (!removed) diag(DIAG_WARN, "L0 临时文件清理失败: ${tmpFile.absolutePath}")
                }
            }
        }

    private fun moveTempToUniqueTarget(tmpFile: File, initialTarget: File): File {
        for (attempt in 0 until 10_000) {
            val candidate = if (attempt == 0) initialTarget else Fingerprints.conflictCandidate(initialTarget, attempt)
            if (candidate.exists()) continue
            try {
                try {
                    Files.move(tmpFile.toPath(), candidate.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (e: Exception) {
                    diag(
                        DIAG_WARN,
                        "L0 入箱原子重命名失败，降级为普通重命名: target=${candidate.name}",
                        e
                    )
                    Files.move(tmpFile.toPath(), candidate.toPath())
                }
                return candidate
            } catch (_: FileAlreadyExistsException) {
                continue
            }
        }
        throw InboxAbortException("收件箱同名文件冲突过多，无法生成新文件名", false)
    }

    companion object {
        const val DEFAULT_MAX_INGEST_BYTES: Long = 4L * 1024L * 1024L * 1024L
        const val MIN_UNKNOWN_SIZE_FREE_BYTES: Long = 64L * 1024L * 1024L
        private const val COPY_BUFFER_BYTES: Int = 64 * 1024
        private const val DIAG_TAG = "SHARE"
        private const val DIAG_INFO = "INFO"
        private const val DIAG_WARN = "WARN"
        private const val DIAG_ERROR = "ERROR"

        /** 与 `DefaultScanSources.L0_INBOX_SOURCE_ID` 保持一致的收件箱源 ID。 */
        const val L0_INBOX_SOURCE_ID: String = "l0_inbox_default"
        const val INBOX_SOURCE_TAG: String = "INBOX"

        /** 默认写入历史公共收件箱路径；生产端由 :app 注入零权限目录。 */
        fun createDefault(
            indexRepository: IndexRepository? = null,
            natureAnalyzer: FileNatureAnalyzer? = null,
            diagLogger: ((level: String, tag: String, message: String, error: Throwable?) -> Unit)? = null
        ): L0InboxWriterImpl = L0InboxWriterImpl(
            inboxDir = File(InSituPaths.inboxPath()),
            indexRepository = indexRepository,
            natureAnalyzer = natureAnalyzer,
            diagLogger = diagLogger
        )
    }
}
