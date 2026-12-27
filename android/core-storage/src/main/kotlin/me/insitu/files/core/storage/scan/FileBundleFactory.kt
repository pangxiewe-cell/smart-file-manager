package me.insitu.files.core.storage.scan

import me.insitu.files.core.domain.classify.ClassificationInput
import me.insitu.files.core.domain.classify.DefaultVirtualClassifierEngine
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.domain.model.FileIndexBundle
import me.insitu.files.core.domain.model.FileRecord
import me.insitu.files.core.domain.model.FileState
import me.insitu.files.core.domain.model.ParseStatus
import me.insitu.files.core.domain.parser.MagicFileProbe
import me.insitu.files.core.domain.parser.ProbeResult
import me.insitu.files.core.domain.parser.ProbeSource
import me.insitu.files.core.storage.util.Fingerprints
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * 由扫描/入箱元数据构造领域 `FileIndexBundle`（纯 Kotlin，不执行物理写）。
 */
object FileBundleFactory {
    private val classifier = DefaultVirtualClassifierEngine()

    fun buildForNew(
        entryPath: String,
        displayName: String,
        sizeBytes: Long,
        mtimeMs: Long,
        volumeId: String,
        inode: Long?,
        quickXxhash64: String?,
        contentHash: String?,
        channel: ChannelType,
        sourceId: String?,
        sourceTag: String,
        templateId: String? = null,
        contentUri: String? = null,
        isInboxCopy: Boolean = false,
        state: FileState = FileState.ACTIVE,
        parseStatus: ParseStatus = ParseStatus.PENDING,
        headBytes: ByteArray = ByteArray(0),
        nowMs: Long = System.currentTimeMillis(),
        natureAnalyzer: FileNatureAnalyzer? = null
    ): FileIndexBundle {
        val fileId = UUID.randomUUID().toString()
        return build(
            fileId = fileId,
            path = entryPath,
            displayName = displayName,
            sizeBytes = sizeBytes,
            mtimeMs = mtimeMs,
            volumeId = volumeId,
            inode = inode,
            quickXxhash64 = quickXxhash64,
            contentHash = contentHash,
            channel = channel,
            sourceId = sourceId,
            sourceTag = sourceTag,
            templateId = templateId,
            contentUri = contentUri,
            isInboxCopy = isInboxCopy,
            state = state,
            contentVersion = 1L,
            parseStatus = parseStatus,
            headBytes = headBytes,
            existingProtectedFlag = null,
            natureAnalyzer = natureAnalyzer
        )
    }

    fun buildFromExisting(
        existing: FileRecord,
        newPath: String,
        displayName: String,
        sizeBytes: Long,
        mtimeMs: Long,
        inode: Long?,
        quickXxhash64: String?,
        contentHash: String?,
        contentUri: String?,
        state: FileState,
        incrementVersion: Boolean,
        parseStatus: ParseStatus = existing.parseStatus,
        sourceId: String? = existing.sourceId,
        sourceTag: String = existing.sourceTag,
        headBytes: ByteArray = ByteArray(0),
        natureAnalyzer: FileNatureAnalyzer? = null
    ): FileIndexBundle = build(
        fileId = existing.fileId,
        path = newPath,
        displayName = displayName,
        sizeBytes = sizeBytes,
        mtimeMs = mtimeMs,
        volumeId = Fingerprints.defaultVolumeIdForPath(newPath),
        inode = inode ?: existing.inode,
        quickXxhash64 = quickXxhash64 ?: existing.quickXxhash64,
        contentHash = contentHash ?: if (!incrementVersion) existing.contentHash else null,
        channel = existing.channel,
        sourceId = sourceId,
        sourceTag = sourceTag,
        templateId = null,
        contentUri = contentUri ?: existing.contentUri,
        isInboxCopy = existing.isInboxCopy,
        state = state,
        contentVersion = existing.contentVersion + if (incrementVersion) 1L else 0L,
        parseStatus = parseStatus,
        headBytes = headBytes,
        existingProtectedFlag = existing.protectedFlag,
        existingSensitiveFlag = existing.sensitiveFlag,
        existingFavoriteFlag = existing.isFavorite,
        natureAnalyzer = natureAnalyzer
    )

    private fun build(
        fileId: String,
        path: String,
        displayName: String,
        sizeBytes: Long,
        mtimeMs: Long,
        volumeId: String,
        inode: Long?,
        quickXxhash64: String?,
        contentHash: String?,
        channel: ChannelType,
        sourceId: String?,
        sourceTag: String,
        templateId: String?,
        contentUri: String?,
        isInboxCopy: Boolean,
        state: FileState,
        contentVersion: Long,
        parseStatus: ParseStatus,
        headBytes: ByteArray,
        existingProtectedFlag: Boolean?,
        existingSensitiveFlag: Boolean = false,
        existingFavoriteFlag: Boolean = false,
        natureAnalyzer: FileNatureAnalyzer? = null
    ): FileIndexBundle {
        val ext = Fingerprints.extensionOf(displayName)
        val parent = File(path).parent.orEmpty()
        val analysis = runCatching {
            natureAnalyzer?.analyze(
                path = path,
                displayName = displayName,
                sizeBytes = sizeBytes,
                extension = ext,
                relativeParentDir = parent,
                sourceTag = sourceTag,
                templateId = templateId,
                headBytes = headBytes
            )
        }.getOrNull()
        val probe = analysis?.probe ?: probeFromHead(displayName, ext, sizeBytes, headBytes)
        val classification = analysis?.classification ?: classifier.classifyLocal(
            ClassificationInput(
                fileId = fileId,
                displayName = displayName,
                extension = ext,
                relativeParentDir = parent,
                sourceTag = sourceTag,
                templateId = templateId,
                probe = probe
            ),
            emptyList()
        )
        val protectedFlag = (existingProtectedFlag ?: false) || classification.protectedFlag
        val record = FileRecord(
            fileId = fileId,
            physicalPath = path,
            contentUri = contentUri,
            displayName = displayName,
            extension = ext,
            magicType = probe.detectedFormat,
            sizeBytes = sizeBytes,
            mtimeMs = mtimeMs,
            volumeId = volumeId,
            inode = inode,
            quickXxhash64 = quickXxhash64,
            contentHash = contentHash,
            state = state.wire,
            contentVersion = contentVersion,
            channel = channel,
            sourceId = sourceId,
            sourceTag = sourceTag.lowercase(Locale.ROOT),
            isInboxCopy = isInboxCopy,
            sensitiveFlag = existingSensitiveFlag,
            protectedFlag = protectedFlag,
            isFavorite = existingFavoriteFlag,
            parseStatus = parseStatus
        )
        return FileIndexBundle(
            fileId = fileId,
            file = record,
            classification = classification,
            metadataExt = analysis?.metadataExt,
            archiveEntries = analysis?.archiveEntries.orEmpty(),
            replaceArchiveEntries = analysis?.archiveEntries?.isNotEmpty() == true
        )
    }

    private fun probeFromHead(displayName: String, ext: String, sizeBytes: Long, headBytes: ByteArray): ProbeResult {
        if (headBytes.isEmpty()) {
            val isApk = ext in setOf("apk", "apks", "xapk")
            return ProbeResult(
                detectedFormat = when {
                    isApk -> "APK_ZIP"
                    ext == "zip" -> "ZIP"
                    ext == "torrent" -> "TORRENT_CANDIDATE"
                    else -> "EXT_ONLY"
                },
                mimeType = when {
                    isApk -> "application/vnd.android.package-archive"
                    ext == "zip" -> "application/zip"
                    else -> "application/octet-stream"
                },
                magicHex = "",
                extensionMismatch = false,
                isEncrypted = false,
                primaryCategory = me.insitu.files.core.domain.model.PrimaryCategory.OTHER,
                isArchiveContainer = ext == "zip",
                isApkFamily = isApk
            )
        }
        return MagicFileProbe.probe(
            object : ProbeSource {
                override val sizeBytes: Long get() = sizeBytes
                override fun readSlice(offset: Long, length: Int): ByteArray {
                    val start = offset.toInt().coerceIn(0, headBytes.size)
                    val end = (start + length).coerceIn(start, headBytes.size)
                    return headBytes.copyOfRange(start, end)
                }
                override fun sha256(): String = Fingerprints.sha256Hex(headBytes)
                override fun xxhash64Hex(): String = Fingerprints.xxHash64Hex(headBytes)
                override fun quickXxhash64Hex(): String = Fingerprints.xxHash64Hex(headBytes)
            },
            displayName
        )
    }

    fun readHead(file: File, maxBytes: Int = 4096): ByteArray = runCatching {
        if (!file.isFile) return ByteArray(0)
        java.io.FileInputStream(file).use { input ->
            val out = ByteArray(maxBytes)
            val read = input.read(out)
            if (read <= 0) ByteArray(0) else out.copyOf(read)
        }
    }.getOrDefault(ByteArray(0))
}
