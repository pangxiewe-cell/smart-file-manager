package me.insitu.files.core.ui.component

import me.insitu.files.core.domain.model.ApkMeta
import me.insitu.files.core.domain.model.ArchiveEntryData
import me.insitu.files.core.domain.model.DuplicateGroup
import me.insitu.files.core.domain.model.FileRecord
import me.insitu.files.core.domain.model.FileState
import me.insitu.files.core.domain.model.ModEvidence
import me.insitu.files.core.domain.model.TorrentMeta
import me.insitu.files.core.domain.model.VirtualCategory
import me.insitu.files.core.domain.security.ZipRejection
import me.insitu.files.core.domain.security.ZipSafetyReport

/** Neutral source badge values aligned with docs/04 section 1.2.3 and download governance template A. */
enum class SourceBadge {
    WECHAT, QQ, DOWNLOAD, BAIDU_NETDISK, QUARK, ALIYUNPAN, THUNDER, PAN123, BT, ALBUM, INBOX, CUSTOM, NONE
}

fun sourceBadgeFromTag(sourceTag: String?, isInboxCopy: Boolean = false): SourceBadge {
    if (isInboxCopy) return SourceBadge.INBOX
    val tag = sourceTag.orEmpty().uppercase()
    return when {
        tag.contains("WECHAT") || tag.contains("WEIXIN") -> SourceBadge.WECHAT
        tag.contains("QQ") -> SourceBadge.QQ
        tag.contains("BAIDU") -> SourceBadge.BAIDU_NETDISK
        tag.contains("QUARK") -> SourceBadge.QUARK
        tag.contains("ALIYUN") || tag.contains("ALIPAN") -> SourceBadge.ALIYUNPAN
        tag.contains("THUNDER") || tag.contains("XUNLEI") -> SourceBadge.THUNDER
        tag.contains("123") -> SourceBadge.PAN123
        tag.contains("BT") || tag.contains("TORRENT") -> SourceBadge.BT
        tag.contains("ALBUM") || tag.contains("GALLERY") || tag.contains("DCIM") || tag.contains("CAMERA") -> SourceBadge.ALBUM
        tag.contains("INBOX") -> SourceBadge.INBOX
        tag.contains("DOWNLOAD") || tag.contains("BROWSER") -> SourceBadge.DOWNLOAD
        tag.isBlank() -> SourceBadge.NONE
        else -> SourceBadge.CUSTOM
    }
}

enum class ProtectionBadge {
    LOCAL_ONLY,
    MOD_PROTECTION,
    OLD_APK,
    STALE_DOWNLOAD_FRAGMENT,
    TORRENT_METADATA
}

enum class FileAction {
    PREVIEW,
    OPEN_WITH,
    SHARE,
    LOCATE,
    MOVE,
    EXTRACT,
    COMPARE_VERSIONS,
    VIEW_PROTECTION_EVIDENCE,
    MORE
}

enum class KeepReason {
    NONE,
    CANONICAL_PATH,
    NEWEST_MTIME,
    USER_TAG_OR_FAVORITE,
    PROTECTED_PRIORITY
}

data class DuplicatePathUi(
    val fileId: String,
    val physicalPath: String,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val sourceBadge: SourceBadge = SourceBadge.NONE,
    val isFavorite: Boolean = false,
    val protectionBadges: List<ProtectionBadge> = emptyList(),
    val protectReason: String? = null,
    val canSelectForDedup: Boolean = true,
    val recommendedKeep: Boolean = false,
    val keepReason: KeepReason = KeepReason.NONE
) {
    val isProtectedCopy: Boolean
        get() = !canSelectForDedup || isFavorite || protectionBadges.any {
            it == ProtectionBadge.MOD_PROTECTION || it == ProtectionBadge.LOCAL_ONLY
        }
}

data class DuplicateGroupUi(
    val count: Int,
    val paths: List<DuplicatePathUi>,
    val similarityScore: Double? = null,
    val isApproximate: Boolean = false
)

data class FileCardData(
    val fileId: String,
    val state: FileState = FileState.ACTIVE,
    val displayName: String,
    val originalName: String? = null,
    val physicalPath: String,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val sourceBadge: SourceBadge = SourceBadge.NONE,
    val duplicateGroup: DuplicateGroupUi? = null,
    val protectionBadges: List<ProtectionBadge> = emptyList(),
    val isFavorite: Boolean = false,
    val protectReason: String? = null,
    val availActions: Set<FileAction> = DEFAULT_ACTIONS,
    val pendingActionId: String? = null,
    val mimeType: String? = null,
    val categoryHint: VirtualCategory? = null,
    val isTorrent: Boolean = false,
    val isBtSeedingDir: Boolean = false,
    val sourceUnavailable: Boolean = false,
    val lastIndexedAtMs: Long? = null,
    val customCategoryPaths: List<String> = emptyList()
) {
    val isSelectionLocked: Boolean
        get() = isFavorite || protectionBadges.any {
            it == ProtectionBadge.MOD_PROTECTION || it == ProtectionBadge.LOCAL_ONLY
        }

    val isOpenDisabled: Boolean
        get() = state == FileState.MISSING || sourceUnavailable

    companion object {
        val DEFAULT_ACTIONS: Set<FileAction> = setOf(
            FileAction.PREVIEW,
            FileAction.OPEN_WITH,
            FileAction.SHARE,
            FileAction.LOCATE,
            FileAction.MORE
        )
    }
}

fun categoryForExtension(extension: String): VirtualCategory {
    val ext = extension.trimStart('.').lowercase()
    return when (ext) {
        "apk", "apks", "xapk", "apkm" -> VirtualCategory.APK
        "zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "torrent" -> VirtualCategory.ARCHIVE
        "png", "jpg", "jpeg", "gif", "webp", "heic", "bmp" -> VirtualCategory.IMAGE
        "mp4", "mkv", "mov", "avi", "webm", "3gp", "m4v" -> VirtualCategory.VIDEO
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv", "json", "xml", "log", "epub" -> VirtualCategory.DOCUMENT
        "obb", "gguf", "onnx", "safetensors", "ggml", "mcpack", "mcworld", "mcaddon", "mcmeta", "pak", "vpk", "ttf", "otf", "ttc", "so", "dex" -> VirtualCategory.MOD_RESOURCE
        "mp3", "m4a", "wav", "flac", "aac", "ogg", "opus", "amr" -> VirtualCategory.AUDIO
        else -> VirtualCategory.OTHER
    }
}

fun defaultActionsFor(record: FileRecord): Set<FileAction> {
    val actions = LinkedHashSet<FileAction>()
    actions.add(FileAction.PREVIEW)
    if (!record.isInboxCopy && record.fileState == FileState.ACTIVE) actions.add(FileAction.OPEN_WITH)
    actions.add(FileAction.SHARE)
    actions.add(FileAction.LOCATE)
    val ext = record.extension.trimStart('.').lowercase()
    if (ext == "torrent") {
        actions.add(FileAction.PREVIEW)
    } else {
        if (!record.isInboxCopy) actions.add(FileAction.MOVE)
        if (ext == "zip") actions.add(FileAction.EXTRACT)
        if (ext in setOf("apk", "apks", "xapk")) actions.add(FileAction.COMPARE_VERSIONS)
    }
    if (record.protectedFlag) actions.add(FileAction.VIEW_PROTECTION_EVIDENCE)
    actions.add(FileAction.MORE)
    return actions
}

fun defaultProtectionBadgesFor(record: FileRecord): List<ProtectionBadge> {
    val badges = mutableListOf<ProtectionBadge>()
    if (record.sensitiveFlag) badges.add(ProtectionBadge.LOCAL_ONLY)
    if (record.protectedFlag) badges.add(ProtectionBadge.MOD_PROTECTION)
    val ext = record.extension.trimStart('.').lowercase()
    if (ext == "torrent") badges.add(ProtectionBadge.TORRENT_METADATA)
    return badges
}

fun FileRecord.toFileCardData(
    originalName: String? = null,
    duplicateGroup: DuplicateGroupUi? = null,
    protectionBadges: List<ProtectionBadge> = defaultProtectionBadgesFor(this),
    availActions: Set<FileAction> = defaultActionsFor(this),
    pendingActionId: String? = null,
    isBtSeedingDir: Boolean = false,
    lastIndexedAtMs: Long? = null
): FileCardData = FileCardData(
    fileId = fileId,
    state = fileState,
    displayName = displayName,
    originalName = originalName,
    physicalPath = physicalPath,
    sizeBytes = sizeBytes,
    mtimeMs = mtimeMs,
    sourceBadge = sourceBadgeFromTag(sourceTag, isInboxCopy),
    duplicateGroup = duplicateGroup,
    protectionBadges = protectionBadges,
    isFavorite = isFavorite,
    protectReason = null,
    availActions = availActions,
    pendingActionId = pendingActionId,
    categoryHint = categoryForExtension(extension),
    isTorrent = extension.trimStart('.').equals("torrent", ignoreCase = true),
    isBtSeedingDir = isBtSeedingDir,
    lastIndexedAtMs = lastIndexedAtMs
)

fun DuplicateGroup.toDuplicateGroupUi(
    fallbackSizeBytes: Long = 0L,
    fallbackMtimeMs: Long = 0L,
    sourceBadge: SourceBadge = SourceBadge.NONE
): DuplicateGroupUi {
    val keepPath = recommendedKeepPath
    val copies = paths.mapIndexed { index, path ->
        val keep = when {
            keepPath != null -> path == keepPath
            else -> index == 0
        }
        DuplicatePathUi(
            fileId = path,
            physicalPath = path,
            sizeBytes = fallbackSizeBytes,
            mtimeMs = fallbackMtimeMs,
            sourceBadge = sourceBadge,
            recommendedKeep = keep,
            keepReason = if (keep) KeepReason.CANONICAL_PATH else KeepReason.NONE
        )
    }
    return DuplicateGroupUi(
        count = maxOf(count, copies.size),
        paths = copies,
        similarityScore = null,
        isApproximate = false
    )
}

enum class CategoryTileState { LOADING, READY, DEGRADED, EMPTY }

enum class CategorySubViewKind { INFOGRAPHIC, TORRENT, OLD_APK, PENDING_CONFIRM }

data class CategorySubViewBadge(
    val kind: CategorySubViewKind,
    val count: Int
)

data class CategoryTileData(
    val category: VirtualCategory,
    val itemCount: Int = 0,
    val totalSizeBytes: Long = 0L,
    val subViewBadges: List<CategorySubViewBadge> = emptyList(),
    val protectedCount: Int = 0,
    val state: CategoryTileState = CategoryTileState.READY
)

enum class RelocateAction {
    UPDATE_INDEX_AND_OPEN,
    UPDATE_INDEX_ONLY,
    NOT_NOW,
    ACKNOWLEDGE,
    REPARSE_AND_OPEN,
    REPARSE_LATER,
    RESCAN,
    RESTORE_FROM_INBOX,
    REMOVE_FROM_INDEX,
    REAUTHORIZE
}

sealed interface RelocateFeedbackState {
    val fileId: String
    val displayName: String

    data class Found(
        override val fileId: String,
        override val displayName: String,
        val oldPath: String,
        val newPath: String
    ) : RelocateFeedbackState

    data class BackInPlace(
        override val fileId: String,
        override val displayName: String,
        val path: String
    ) : RelocateFeedbackState

    data class ContentUpdated(
        override val fileId: String,
        override val displayName: String,
        val path: String
    ) : RelocateFeedbackState

    data class NotFound(
        override val fileId: String,
        override val displayName: String,
        val oldPath: String,
        val lastIndexedAtMs: Long? = null
    ) : RelocateFeedbackState

    data class SourceUnavailable(
        override val fileId: String,
        override val displayName: String,
        val path: String
    ) : RelocateFeedbackState
}

data class ModEvidenceUi(
    val fileId: String,
    val displayName: String,
    val physicalPath: String,
    val evidence: ModEvidence,
    val sensitive: Boolean = false
)

data class ArchiveEntryUi(
    val innerPath: String,
    val innerName: String,
    val uncompressedSize: Long,
    val compressedSize: Long = 0L,
    val isDir: Boolean = false,
    val featureHit: String? = null
)

fun ArchiveEntryData.toArchiveEntryUi(): ArchiveEntryUi = ArchiveEntryUi(
    innerPath = innerPath,
    innerName = innerName,
    uncompressedSize = uncompressedSize,
    compressedSize = compressedSize,
    isDir = isDir,
    featureHit = featureHit
)

fun TorrentMeta.toArchiveEntries(): List<ArchiveEntryUi> = files.map { file ->
    ArchiveEntryUi(
        innerPath = file.innerPath,
        innerName = file.innerPath.substringAfterLast('/'),
        uncompressedSize = file.sizeBytes,
        compressedSize = 0L,
        isDir = false,
        featureHit = null
    )
}

data class ConflictRenameUi(
    val originalName: String,
    val renamedName: String
)

enum class ArchiveFormatSupport { P0_ZIP_NATIVE, P1_RAR_7Z_OPEN_ONLY }

data class ArchivePreviewData(
    val archiveName: String,
    val physicalPath: String,
    val archiveSizeBytes: Long,
    val entries: List<ArchiveEntryUi>,
    val isTorrent: Boolean = false,
    val torrentMeta: TorrentMeta? = null,
    val suggestedTargetDir: String? = null,
    val availableFreeBytes: Long? = null,
    val requiredFreeBytes: Long? = null,
    val safetyReport: ZipSafetyReport? = null,
    val extraRisks: List<ZipRejection> = emptyList(),
    val internalModHint: Boolean = false,
    val modEvidence: ModEvidence? = null,
    val encrypted: Boolean = false,
    val passwordError: Boolean = false,
    val unsupportedEncryptionNote: String? = null,
    val conflictMappings: List<ConflictRenameUi> = emptyList(),
    val unsupportedFormat: ArchiveFormatSupport? = null
) {
    val zipSlipRejections: List<ZipRejection>
        get() {
            val fromReport = safetyReport?.rejectedEntries.orEmpty().filter { it.reasonCode != "INSUFFICIENT_SPACE" }
            return (fromReport + extraRisks).distinctBy { it.rawName to it.reasonCode }
        }

    val isZipSlipRejected: Boolean
        get() = safetyReport?.let { !it.isAllowed && zipSlipRejections.isNotEmpty() } ?: extraRisks.isNotEmpty()
}

enum class ApkCompareStatus {
    NOT_INSTALLED,
    SAME_VERSION,
    OLD_VERSION,
    NEWER_INSTALLED,
    UNKNOWN,
    PERMISSION_DEGRADED
}

data class ApkCompareData(
    val displayName: String,
    val physicalPath: String,
    val meta: ApkMeta? = null,
    val sizeBytes: Long,
    val abi: String? = null,
    val status: ApkCompareStatus = ApkCompareStatus.UNKNOWN,
    val installedVersionName: String? = null,
    val installedVersionCode: Long? = null,
    val parseFailed: Boolean = false,
    val canSendToCleanPreview: Boolean = false
) {
    val isSplitPackage: Boolean
        get() = meta?.formatKind?.uppercase() in setOf("APKS", "XAPK") ||
            displayName.endsWith(".apks", ignoreCase = true) ||
            displayName.endsWith(".xapk", ignoreCase = true)

    val effectiveStatus: ApkCompareStatus
        get() = if (parseFailed) ApkCompareStatus.UNKNOWN else status
}

/** Read-only image preview payload decoded locally from physicalPath or contentUri. */
data class ImagePreviewData(
    val displayName: String,
    val physicalPath: String,
    val fileId: String? = null,
    val mimeType: String? = null,
    val sizeBytes: Long? = null,
    val contentUri: String? = null
)

/** Read-only text/code/log preview payload; caller reads content locally on IO and passes text here. */
data class TextPreviewData(
    val displayName: String,
    val physicalPath: String,
    val text: String,
    val fileId: String? = null,
    val mimeType: String? = null,
    val truncated: Boolean = false
)
