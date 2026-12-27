package me.insitu.files.core.domain.model

import me.insitu.files.core.domain.classify.ClassificationResult

typealias FileId = String
typealias SourceId = String
typealias ActionId = String
typealias RecycleId = String
typealias ConversationId = String

typealias InSituPaths = me.insitu.files.core.domain.InSituPaths

enum class ChannelType { L0, L1, L2, L3 }

enum class SourceAccessState { AVAILABLE, UNAUTHORIZED, UNAVAILABLE, DISABLED }

/** FR-210 八大一级虚拟分类，wire 值与数据库 CHECK 约束一致。 */
enum class VirtualCategory(val wire: String, val displayName: String) {
    APK("APK", "应用安装包"),
    ARCHIVE("ARCHIVE", "压缩包"),
    IMAGE("IMAGE", "图片"),
    VIDEO("VIDEO", "视频"),
    DOCUMENT("DOCUMENT", "文档"),
    MOD_RESOURCE("MOD_RESOURCE", "软件与游戏模组及运行资源"),
    AUDIO("AUDIO", "音频"),
    OTHER("OTHER", "其他");

    companion object {
        fun fromWire(value: String): VirtualCategory =
            entries.firstOrNull { it.wire == value } ?: OTHER
    }
}

/** 架构文档命名兼容别名，与 VirtualCategory 为同一枚举类型。 */
typealias PrimaryCategory = VirtualCategory

enum class FileState(val wire: String) {
    ACTIVE("active"), MOVED("moved"), MISSING("missing"), REPLACED("replaced"), RECYCLED("recycled");

    companion object {
        fun fromWire(value: String): FileState = entries.firstOrNull { it.wire == value } ?: MISSING
    }
}

enum class ResourceType(val wire: String) {
    MOD("mod"),
    PLUGIN("plugin"),
    RESOURCE_PACK("resource_pack"),
    DATA_PACK("data_pack"),
    OBB("obb"),
    OFFLINE_MODEL("offline_model"),
    FONT("font"),
    SOFTWARE_RESOURCE("software_resource"),
    UNKNOWN("unknown");

    companion object {
        fun fromWire(value: String): ResourceType = entries.firstOrNull { it.wire == value } ?: UNKNOWN
    }
}

enum class ConfidenceBand(val label: String) {
    HIGH("high"), MEDIUM("medium"), LOW("low");

    companion object {
        fun fromScore(score: Double): ConfidenceBand = when {
            score >= 0.80 -> HIGH
            score >= 0.50 -> MEDIUM
            else -> LOW
        }
    }
}

enum class AiRole(val wire: String) {
    LABELING("labeling"),
    CHAT("chat"),
    VISION("vision"),
    TRANSCRIPTION("transcription"),
    CLEANUP_RATING("cleanup_rating")
}

enum class ParseStatus {
    PENDING, PENDING_STABILITY, OK, PARTIAL, EMPTY, ENCRYPTED,
    CORRUPTED, UNSUPPORTED, TOO_LARGE, TIMEOUT, PERMISSION_DENIED,
    FAILED, IGNORED, OCR_UNAVAILABLE
}

enum class OutboundScope(val wire: String) {
    LOCAL_ONLY("LOCAL_ONLY"),
    PRIVATE_ENDPOINT("PRIVATE_ENDPOINT"),
    PUBLIC("PUBLIC");

    fun allowsEndpoint(target: me.insitu.files.core.domain.ai.TargetScope): Boolean = when (this) {
        PUBLIC -> true
        PRIVATE_ENDPOINT -> target != me.insitu.files.core.domain.ai.TargetScope.PUBLIC
        LOCAL_ONLY -> target == me.insitu.files.core.domain.ai.TargetScope.LOCAL
    }

    companion object {
        fun fromWire(value: String): OutboundScope = entries.firstOrNull { it.wire == value } ?: LOCAL_ONLY
    }
}

enum class PrivacyLayer { DIR, NAME_TYPE, CONTENT_REGEX }

enum class PrivacyPatternType { GLOB, KEYWORD_ANY, EXTENSION_PLUS_KEYWORD, REGEX, BUILTIN_ALGORITHM }

data class PrivacyRule(
    val ruleId: String,
    val layer: PrivacyLayer,
    val name: String,
    val patternType: PrivacyPatternType,
    val patterns: List<String> = emptyList(),
    val extensions: List<String> = emptyList(),
    val builtinDetector: String? = null,
    val outboundScope: OutboundScope = OutboundScope.LOCAL_ONLY,
    val builtin: Boolean = false,
    val lockedPublic: Boolean = false,
    val allowPublicChange: Boolean = true,
    val enabled: Boolean = true,
    val priority: Int = 100,
    val maxScanChars: Int = 500_000
) {
    val isLockedToNonPublic: Boolean
        get() = lockedPublic || !allowPublicChange
}

data class FileRecord(
    val fileId: FileId,
    val physicalPath: String,
    val contentUri: String?,
    val displayName: String,
    val extension: String,
    val magicType: String?,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val volumeId: String,
    val inode: Long?,
    val quickXxhash64: String?,
    val contentHash: String?,
    val state: String,
    val contentVersion: Long,
    val channel: ChannelType,
    val sourceId: SourceId?,
    val sourceTag: String,
    val isInboxCopy: Boolean,
    val sensitiveFlag: Boolean,
    val protectedFlag: Boolean,
    val isFavorite: Boolean,
    val parseStatus: ParseStatus
) {
    val fileState: FileState get() = FileState.fromWire(state)
}

data class DuplicateGroup(
    val groupId: String,
    val count: Int,
    val paths: List<String>,
    val totalWastedBytes: Long = 0L,
    val recommendedKeepPath: String? = null
)

data class ModEvidence(
    val hostApp: String? = null,
    val evidenceItems: List<String>,
    val matchedRuleIds: List<String> = emptyList(),
    val confidence: Double,
    val protectedByDefault: Boolean = true
)

data class ApkMeta(
    val packageName: String,
    val versionName: String?,
    val versionCode: Long?,
    val minSdk: Int? = null,
    val targetSdk: Int? = null,
    val label: String? = null,
    val formatKind: String = "APK",
    val installState: String? = null
)

data class TorrentMetaFile(val innerPath: String, val sizeBytes: Long)

data class TorrentMeta(
    val name: String,
    val totalBytes: Long,
    val files: List<TorrentMetaFile>,
    val infoHashSha1Hex: String? = null,
    val fileCount: Int = files.size
)

data class PendingAction(
    val actionId: ActionId,
    val actionType: me.insitu.files.core.domain.exec.PendingActionType,
    val creator: me.insitu.files.core.domain.exec.ActionCreator,
    val state: PendingActionState,
    val idempotencyKey: String,
    val items: List<PendingActionItem> = emptyList(),
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val confirmedAtMs: Long? = null,
    val finishedAtMs: Long? = null,
    val batchId: String? = null,
    val undoOfActionId: ActionId? = null
)

data class PendingActionItem(
    val itemId: String,
    val fileId: FileId? = null,
    val sourcePath: String,
    val targetPath: String? = null,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val contentHash: String? = null,
    val conflictStrategy: me.insitu.files.core.domain.exec.ConflictStrategy = me.insitu.files.core.domain.exec.ConflictStrategy.AUTO_RENAME,
    val protectLocked: Boolean = false,
    val itemState: String = "PENDING"
)

enum class PendingActionState {
    PENDING, CONFIRMED, CANCELLED, EXPIRED, EXECUTING, DONE, PARTIAL_FAILED, FAILED, UNDONE
}

data class ScanSourceSpec(
    val sourceId: SourceId,
    val name: String,
    val channel: ChannelType,
    val rootUri: String,
    val canonicalRootPath: String?,
    val templateId: String?,
    val sourceTag: String,
    val enabled: Boolean,
    val maxDepth: Int,
    val maxFileSizeBytes: Long,
    val includeGlobs: List<String>,
    val excludeGlobs: List<String>,
    val status: SourceAccessState
)

data class FileLocation(
    val canonicalPath: String,
    val volumeId: String,
    val channel: ChannelType,
    val contentUri: String? = null,
    val documentId: String? = null,
    val inode: Long? = null
)

data class DiscoveredEntry(
    val location: FileLocation,
    val displayName: String,
    val extension: String,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val inode: Long?,
    val sourceId: SourceId?,
    val sourceTag: String,
    val templateId: String? = null,
    val quickXxhash64: String? = null
) {
    val physicalPath: String get() = location.canonicalPath
}

data class FileStat(
    val sizeBytes: Long,
    val mtimeMs: Long,
    val isDirectory: Boolean,
    val inode: Long? = null
)

data class ContentBlobData(
    val contentHash: String,
    val normalizedText: String,
    val ocrText: String,
    val truncated: Boolean,
    val needsOcr: Boolean,
    val parseState: ParseStatus,
    val parserVersion: Int
)

data class ContentSegmentData(
    val seq: Int,
    val pageNo: Int?,
    val timestampMs: Long?,
    val kind: String,
    val normalizedText: String
)

data class ArchiveEntryData(
    val entryKind: String,
    val innerPath: String,
    val innerName: String,
    val uncompressedSize: Long,
    val compressedSize: Long,
    val crc32: Long?,
    val isDir: Boolean,
    val featureHit: String?
)

data class MetadataExtData(
    val apkPackage: String? = null,
    val apkVersionName: String? = null,
    val apkVersionCode: Long? = null,
    val apkMinSdk: Int? = null,
    val apkTargetSdk: Int? = null,
    val apkLabel: String? = null,
    val apkFormatKind: String? = null,
    val apkInstallState: String? = null,
    val archiveEntryCount: Int? = null,
    val archiveUncompressedBytes: Long? = null,
    val archiveFeatures: List<String> = emptyList(),
    val exifJson: String? = null,
    val mediaDurationMs: Long? = null,
    val mediaWidth: Int? = null,
    val mediaHeight: Int? = null,
    val torrentInfoHash: String? = null,
    val torrentTotalBytes: Long? = null,
    val torrentFileCount: Int? = null,
    val torrentMetaJson: String? = null
)

data class AnnotationDraft(
    val annotationId: String,
    val role: AiRole,
    val alias: String?,
    val remark: String,
    val tags: List<String>,
    val importance: Int,
    val cleanScore: Double?,
    val model: String?,
    val promptVersion: String?,
    val schemaVersion: String,
    val isManual: Boolean
)

data class FileIndexBundle(
    val fileId: FileId,
    val file: FileRecord,
    val classification: ClassificationResult,
    val contentBlob: ContentBlobData? = null,
    val contentSegments: List<ContentSegmentData> = emptyList(),
    val metadataExt: MetadataExtData? = null,
    val archiveEntries: List<ArchiveEntryData> = emptyList(),
    val replaceArchiveEntries: Boolean = false,
    val newAnnotation: AnnotationDraft? = null,
    val updatedUserTags: List<String>? = null
)

data class WorkingSetItem(val fileId: FileId, val title: String, val path: String, val ordinal: Int)

sealed interface RelocateResult {
    data class Found(val newPath: String, val openUri: String, val ambiguousCopies: Int = 1) : RelocateResult
    data object NotFound : RelocateResult
    data class BudgetExceeded(val retryBudgetMs: Long) : RelocateResult
}

sealed interface OpenTargetResult {
    data class Ready(val fileId: FileId, val openUri: String, val displayName: String, val mimeType: String?, val wasRelocated: Boolean) : OpenTargetResult
    data class Missing(val fileId: FileId) : OpenTargetResult
    data class Blocked(val fileId: FileId, val reason: String) : OpenTargetResult
}

data class CollapsedFileGroup(
    val representativeFileId: String,
    val contentHash: String?,
    val groupKey: String,
    val primaryCategory: String,
    val subCategory: String?,
    val displayName: String,
    val representativePath: String,
    val sizeBytes: Long,
    val copyCount: Int,
    val wastedBytes: Long,
    val mtimeMs: Long,
    val sourceTag: String,
    val protectedFlag: Boolean,
    val sensitiveFlag: Boolean,
    val isFavorite: Boolean
)

data class FileCopyItem(
    val fileId: String,
    val physicalPath: String,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val sourceTag: String,
    val isFavorite: Boolean,
    val protectedFlag: Boolean,
    val canSelectForDedup: Boolean,
    val protectReason: String?
)
