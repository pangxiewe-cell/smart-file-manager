package me.insitu.files.core.data.db.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * M1 本地闭环 Room 实体集合（与 docs/03 第 2.2 节 SQLite DDL v1 基线一一对应）。
 * `files_fts` 为原生 FTS5 虚拟表，由 InSituDatabase 的建表回调显式创建，不声明为 Room @Entity。
 */

@Entity(
    tableName = "scan_sources",
    indices = [
        Index(value = ["channel", "canonical_root_path"], unique = true, name = "idx_scan_sources_channel_canon"),
        Index(value = ["status"], name = "idx_scan_sources_status")
    ]
)
data class ScanSourceEntity(
    @PrimaryKey @ColumnInfo(name = "source_id") val sourceId: String,
    @ColumnInfo(name = "name") val name: String,
    @ColumnInfo(name = "channel") val channel: String,
    @ColumnInfo(name = "root_uri") val rootUri: String,
    @ColumnInfo(name = "canonical_root_path") val canonicalRootPath: String? = null,
    @ColumnInfo(name = "template_id") val templateId: String? = null,
    @ColumnInfo(name = "source_tag") val sourceTag: String = "CUSTOM",
    @ColumnInfo(name = "enabled") val enabled: Boolean = true,
    @ColumnInfo(name = "max_depth") val maxDepth: Int = 8,
    @ColumnInfo(name = "max_file_size_bytes") val maxFileSizeBytes: Long = 2_147_483_648L,
    @ColumnInfo(name = "include_globs_json") val includeGlobsJson: String = "[]",
    @ColumnInfo(name = "exclude_globs_json") val excludeGlobsJson: String = "[]",
    @ColumnInfo(name = "status") val status: String = "AVAILABLE",
    @ColumnInfo(name = "last_scan_cursor") val lastScanCursor: String? = null,
    @ColumnInfo(name = "last_scan_at_ms") val lastScanAtMs: Long? = null,
    @ColumnInfo(name = "last_error") val lastError: String? = null,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long
)

@Entity(
    tableName = "files",
    foreignKeys = [
        ForeignKey(
            entity = ScanSourceEntity::class,
            parentColumns = ["source_id"],
            childColumns = ["source_id"],
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [
        Index(value = ["physical_path"], unique = true, name = "idx_files_physical_path_unique"),
        Index(value = ["state"], name = "idx_files_state"),
        Index(value = ["content_hash"], name = "idx_files_content_hash"),
        Index(value = ["volume_id", "inode"], name = "idx_files_volume_inode"),
        Index(value = ["size_bytes", "quick_xxhash64"], name = "idx_files_size_quickhash"),
        Index(value = ["source_tag"], name = "idx_files_source_tag"),
        Index(value = ["mtime_ms"], name = "idx_files_mtime"),
        Index(value = ["source_id"], name = "idx_files_source_id"),
        Index(value = ["parse_status"], name = "idx_files_parse_status")
    ]
)
data class FileEntity(
    @PrimaryKey @ColumnInfo(name = "file_id") val fileId: String,
    @ColumnInfo(name = "physical_path") val physicalPath: String,
    @ColumnInfo(name = "display_name") val displayName: String,
    @ColumnInfo(name = "extension") val extension: String = "",
    @ColumnInfo(name = "mime_type") val mimeType: String? = null,
    @ColumnInfo(name = "magic_type") val magicType: String? = null,
    @ColumnInfo(name = "extension_mismatch") val extensionMismatch: Boolean = false,
    @ColumnInfo(name = "content_uri") val contentUri: String? = null,
    @ColumnInfo(name = "volume_id") val volumeId: String,
    @ColumnInfo(name = "inode") val inode: Long? = null,
    @ColumnInfo(name = "size_bytes") val sizeBytes: Long,
    @ColumnInfo(name = "mtime_ms") val mtimeMs: Long,
    @ColumnInfo(name = "quick_xxhash64") val quickXxhash64: String? = null,
    @ColumnInfo(name = "content_hash") val contentHash: String? = null,
    @ColumnInfo(name = "sha256") val sha256: String? = null,
    @ColumnInfo(name = "simhash64") val simhash64: String? = null,
    @ColumnInfo(name = "state") val state: String = "active",
    @ColumnInfo(name = "content_version") val contentVersion: Long = 1L,
    @ColumnInfo(name = "source_id") val sourceId: String? = null,
    @ColumnInfo(name = "channel") val channel: String,
    @ColumnInfo(name = "source_tag") val sourceTag: String = "OTHER",
    @ColumnInfo(name = "is_inbox_copy") val isInboxCopy: Boolean = false,
    @ColumnInfo(name = "sensitive_flag") val sensitiveFlag: Boolean = false,
    @ColumnInfo(name = "protected_flag") val protectedFlag: Boolean = false,
    @ColumnInfo(name = "protect_reason") val protectReason: String? = null,
    @ColumnInfo(name = "is_favorite") val isFavorite: Boolean = false,
    @ColumnInfo(name = "user_tags_json") val userTagsJson: String = "[]",
    @ColumnInfo(name = "parse_status") val parseStatus: String = "PENDING",
    @ColumnInfo(name = "stability_pending_since_ms") val stabilityPendingSinceMs: Long? = null,
    @ColumnInfo(name = "stability_observed_mtime_ms") val stabilityObservedMtimeMs: Long? = null,
    @ColumnInfo(name = "parse_error_code") val parseErrorCode: String? = null,
    @ColumnInfo(name = "parse_retry_count") val parseRetryCount: Int = 0,
    @ColumnInfo(name = "missing_since_ms") val missingSinceMs: Long? = null,
    @ColumnInfo(name = "last_opened_at_ms") val lastOpenedAtMs: Long? = null,
    @ColumnInfo(name = "first_seen_at_ms") val firstSeenAtMs: Long,
    @ColumnInfo(name = "last_seen_at_ms") val lastSeenAtMs: Long
)

@Entity(tableName = "content_blobs")
data class ContentBlobEntity(
    @PrimaryKey @ColumnInfo(name = "content_hash") val contentHash: String,
    @ColumnInfo(name = "normalized_text") val normalizedText: String = "",
    @ColumnInfo(name = "ocr_text") val ocrText: String = "",
    @ColumnInfo(name = "normalized_sha256") val normalizedSha256: String? = null,
    @ColumnInfo(name = "char_count") val charCount: Int = 0,
    @ColumnInfo(name = "truncated") val truncated: Boolean = false,
    @ColumnInfo(name = "needs_ocr") val needsOcr: Boolean = false,
    @ColumnInfo(name = "parse_state") val parseState: String = "OK",
    @ColumnInfo(name = "parser_version") val parserVersion: Int = 1,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long
)

@Entity(
    tableName = "virtual_classifications",
    foreignKeys = [
        ForeignKey(
            entity = FileEntity::class,
            parentColumns = ["file_id"],
            childColumns = ["file_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["primary_category", "sub_category"], name = "idx_vc_primary_sub"),
        Index(value = ["manual_override"], name = "idx_vc_manual_override"),
        Index(value = ["resource_type"], name = "idx_vc_resource_type")
    ]
)
data class VirtualClassificationEntity(
    @PrimaryKey @ColumnInfo(name = "file_id") val fileId: String,
    @ColumnInfo(name = "primary_category") val primaryCategory: String,
    @ColumnInfo(name = "sub_category") val subCategory: String? = null,
    @ColumnInfo(name = "aux_tags_json") val auxTagsJson: String = "[]",
    @ColumnInfo(name = "resource_type") val resourceType: String = "unknown",
    @ColumnInfo(name = "host_app_desc") val hostAppDesc: String? = null,
    @ColumnInfo(name = "recognition_source") val recognitionSource: String = "rule",
    @ColumnInfo(name = "confidence") val confidence: Double = 1.0,
    @ColumnInfo(name = "matched_rules_json") val matchedRulesJson: String = "[]",
    @ColumnInfo(name = "evidence_json") val evidenceJson: String = "[]",
    @ColumnInfo(name = "manual_override") val manualOverride: Boolean = false,
    @ColumnInfo(name = "protection_unlocked_by_user") val protectionUnlockedByUser: Boolean = false,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long
)

@Entity(
    tableName = "file_metadata_ext",
    foreignKeys = [
        ForeignKey(
            entity = FileEntity::class,
            parentColumns = ["file_id"],
            childColumns = ["file_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["apk_package"], name = "idx_ext_apk_package"),
        Index(value = ["apk_install_state"], name = "idx_ext_apk_state"),
        Index(value = ["torrent_info_hash"], name = "idx_ext_torrent_infohash")
    ]
)
data class FileMetadataExtEntity(
    @PrimaryKey @ColumnInfo(name = "file_id") val fileId: String,
    @ColumnInfo(name = "apk_package") val apkPackage: String? = null,
    @ColumnInfo(name = "apk_version_name") val apkVersionName: String? = null,
    @ColumnInfo(name = "apk_version_code") val apkVersionCode: Long? = null,
    @ColumnInfo(name = "apk_min_sdk") val apkMinSdk: Int? = null,
    @ColumnInfo(name = "apk_target_sdk") val apkTargetSdk: Int? = null,
    @ColumnInfo(name = "apk_label") val apkLabel: String? = null,
    @ColumnInfo(name = "apk_format_kind") val apkFormatKind: String? = null,
    @ColumnInfo(name = "apk_install_state") val apkInstallState: String? = null,
    @ColumnInfo(name = "archive_entry_count") val archiveEntryCount: Int? = null,
    @ColumnInfo(name = "archive_uncompressed_bytes") val archiveUncompressedBytes: Long? = null,
    @ColumnInfo(name = "archive_features_json") val archiveFeaturesJson: String = "[]",
    @ColumnInfo(name = "exif_json") val exifJson: String? = null,
    @ColumnInfo(name = "media_duration_ms") val mediaDurationMs: Long? = null,
    @ColumnInfo(name = "media_width") val mediaWidth: Int? = null,
    @ColumnInfo(name = "media_height") val mediaHeight: Int? = null,
    @ColumnInfo(name = "torrent_meta_json") val torrentMetaJson: String? = null,
    @ColumnInfo(name = "torrent_info_hash") val torrentInfoHash: String? = null,
    @ColumnInfo(name = "torrent_total_bytes") val torrentTotalBytes: Long? = null,
    @ColumnInfo(name = "torrent_file_count") val torrentFileCount: Int? = null
)

@Entity(
    tableName = "archive_entries",
    foreignKeys = [
        ForeignKey(
            entity = FileEntity::class,
            parentColumns = ["file_id"],
            childColumns = ["file_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["file_id"], name = "idx_archive_file_id"),
        Index(value = ["inner_name"], name = "idx_archive_inner_name"),
        Index(value = ["file_id", "entry_kind", "inner_path"], unique = true, name = "idx_archive_file_kind_path")
    ]
)
data class ArchiveEntryEntity(
    @PrimaryKey @ColumnInfo(name = "entry_id") val entryId: String,
    @ColumnInfo(name = "file_id") val fileId: String,
    @ColumnInfo(name = "entry_kind") val entryKind: String = "ZIP_ENTRY",
    @ColumnInfo(name = "inner_path") val innerPath: String,
    @ColumnInfo(name = "inner_name") val innerName: String,
    @ColumnInfo(name = "uncompressed_size") val uncompressedSize: Long = 0L,
    @ColumnInfo(name = "compressed_size") val compressedSize: Long = 0L,
    @ColumnInfo(name = "crc32") val crc32: Long? = null,
    @ColumnInfo(name = "is_dir") val isDir: Boolean = false,
    @ColumnInfo(name = "feature_hit") val featureHit: String? = null
)

@Entity(
    tableName = "content_segments",
    foreignKeys = [
        ForeignKey(
            entity = ContentBlobEntity::class,
            parentColumns = ["content_hash"],
            childColumns = ["content_hash"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["content_hash"], name = "idx_segments_content_hash"),
        Index(value = ["origin_file_id"], name = "idx_segments_origin_file")
    ]
)
data class ContentSegmentEntity(
    @PrimaryKey @ColumnInfo(name = "segment_id") val segmentId: String,
    @ColumnInfo(name = "content_hash") val contentHash: String,
    @ColumnInfo(name = "origin_file_id") val originFileId: String? = null,
    @ColumnInfo(name = "seq") val seq: Int,
    @ColumnInfo(name = "page_no") val pageNo: Int? = null,
    @ColumnInfo(name = "timestamp_ms") val timestampMs: Long? = null,
    @ColumnInfo(name = "kind") val kind: String = "TEXT",
    @ColumnInfo(name = "normalized_text") val normalizedText: String
)

@Entity(
    tableName = "annotations",
    foreignKeys = [
        ForeignKey(
            entity = FileEntity::class,
            parentColumns = ["file_id"],
            childColumns = ["file_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["file_id", "is_current"], name = "idx_annotations_file_current"),
        Index(value = ["content_hash"], name = "idx_annotations_content_hash")
    ]
)
data class AnnotationEntity(
    @PrimaryKey @ColumnInfo(name = "annotation_id") val annotationId: String,
    @ColumnInfo(name = "file_id") val fileId: String,
    @ColumnInfo(name = "content_hash") val contentHash: String? = null,
    @ColumnInfo(name = "content_version") val contentVersion: Long,
    @ColumnInfo(name = "role") val role: String = "labeling",
    @ColumnInfo(name = "alias") val alias: String? = null,
    @ColumnInfo(name = "remark") val remark: String = "",
    @ColumnInfo(name = "tags_json") val tagsJson: String = "[]",
    @ColumnInfo(name = "importance") val importance: Int = 0,
    @ColumnInfo(name = "clean_score") val cleanScore: Double? = null,
    @ColumnInfo(name = "content_sha256") val contentSha256: String? = null,
    @ColumnInfo(name = "model") val model: String? = null,
    @ColumnInfo(name = "prompt_version") val promptVersion: String? = null,
    @ColumnInfo(name = "schema_version") val schemaVersion: String = "1",
    @ColumnInfo(name = "is_manual") val isManual: Boolean = false,
    @ColumnInfo(name = "is_current") val isCurrent: Boolean = true,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long
)

@Entity(
    tableName = "ai_cache",
    indices = [
        Index(value = ["task_type", "model"], name = "idx_ai_cache_task_model"),
        Index(value = ["expires_at_ms"], name = "idx_ai_cache_expires")
    ]
)
data class AiCacheEntity(
    @PrimaryKey @ColumnInfo(name = "cache_key") val cacheKey: String,
    @ColumnInfo(name = "response_json") val responseJson: String,
    @ColumnInfo(name = "token_cost") val tokenCost: Int = 0,
    @ColumnInfo(name = "model") val model: String,
    @ColumnInfo(name = "task_type") val taskType: String,
    @ColumnInfo(name = "prompt_version") val promptVersion: String,
    @ColumnInfo(name = "schema_version") val schemaVersion: String,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
    @ColumnInfo(name = "expires_at_ms") val expiresAtMs: Long? = null
)

@Entity(
    tableName = "conversations",
    indices = [Index(value = ["updated_at_ms"], name = "idx_conversations_updated")]
)
data class ConversationEntity(
    @PrimaryKey @ColumnInfo(name = "conv_id") val convId: String,
    @ColumnInfo(name = "title") val title: String,
    @ColumnInfo(name = "pinned") val pinned: Boolean = false,
    @ColumnInfo(name = "last_model") val lastModel: String? = null,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long
)

@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["conv_id"],
            childColumns = ["conv_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["conv_id", "created_at_ms"], name = "idx_messages_conv_time")]
)
data class MessageEntity(
    @PrimaryKey @ColumnInfo(name = "msg_id") val msgId: String,
    @ColumnInfo(name = "conv_id") val convId: String,
    @ColumnInfo(name = "role") val role: String,
    @ColumnInfo(name = "content") val content: String = "",
    @ColumnInfo(name = "tool_calls_json") val toolCallsJson: String? = null,
    @ColumnInfo(name = "tool_result_json") val toolResultJson: String? = null,
    @ColumnInfo(name = "result_refs_json") val resultRefsJson: String = "[]",
    @ColumnInfo(name = "token_input") val tokenInput: Int = 0,
    @ColumnInfo(name = "token_output") val tokenOutput: Int = 0,
    @ColumnInfo(name = "is_estimated") val isEstimated: Boolean = true,
    @ColumnInfo(name = "cost_est_micros") val costEstMicros: Long? = null,
    @ColumnInfo(name = "model") val model: String? = null,
    @ColumnInfo(name = "status") val status: String = "DONE",
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long
)

@Entity(
    tableName = "working_sets",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["conv_id"],
            childColumns = ["conv_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["conv_id", "turn_index"], unique = true, name = "idx_working_sets_conv_turn")]
)
data class WorkingSetEntity(
    @PrimaryKey @ColumnInfo(name = "set_id") val setId: String,
    @ColumnInfo(name = "conv_id") val convId: String,
    @ColumnInfo(name = "turn_index") val turnIndex: Int,
    @ColumnInfo(name = "items_json") val itemsJson: String = "[]",
    @ColumnInfo(name = "last_single_file_id") val lastSingleFileId: String? = null,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long
)

@Entity(
    tableName = "pending_actions",
    indices = [
        Index(value = ["idempotency_key"], unique = true, name = "idx_pending_idempotency_unique"),
        Index(value = ["state"], name = "idx_pending_state"),
        Index(value = ["batch_id"], name = "idx_pending_batch"),
        Index(value = ["expires_at_ms"], name = "idx_pending_expires")
    ]
)
data class PendingActionEntity(
    @PrimaryKey @ColumnInfo(name = "action_id") val actionId: String,
    @ColumnInfo(name = "action_type") val actionType: String,
    @ColumnInfo(name = "creator") val creator: String,
    @ColumnInfo(name = "requires_pending") val requiresPending: Boolean = true,
    @ColumnInfo(name = "state") val state: String = "PENDING",
    @ColumnInfo(name = "idempotency_key") val idempotencyKey: String,
    @ColumnInfo(name = "batch_id") val batchId: String? = null,
    @ColumnInfo(name = "undo_of_action_id") val undoOfActionId: String? = null,
    @ColumnInfo(name = "total_count") val totalCount: Int = 0,
    @ColumnInfo(name = "total_bytes") val totalBytes: Long = 0L,
    @ColumnInfo(name = "payload_json") val payloadJson: String = "{}",
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long,
    @ColumnInfo(name = "expires_at_ms") val expiresAtMs: Long,
    @ColumnInfo(name = "confirmed_at_ms") val confirmedAtMs: Long? = null,
    @ColumnInfo(name = "finished_at_ms") val finishedAtMs: Long? = null
)

@Entity(
    tableName = "pending_action_items",
    foreignKeys = [
        ForeignKey(
            entity = PendingActionEntity::class,
            parentColumns = ["action_id"],
            childColumns = ["action_id"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = FileEntity::class,
            parentColumns = ["file_id"],
            childColumns = ["file_id"],
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [
        Index(value = ["action_id", "ordinal"], unique = true, name = "idx_pai_action_ordinal"),
        Index(value = ["file_id"], name = "idx_pai_file_id")
    ]
)
data class PendingActionItemEntity(
    @PrimaryKey @ColumnInfo(name = "item_id") val itemId: String,
    @ColumnInfo(name = "action_id") val actionId: String,
    @ColumnInfo(name = "ordinal") val ordinal: Int,
    @ColumnInfo(name = "file_id") val fileId: String? = null,
    @ColumnInfo(name = "source_path") val sourcePath: String,
    @ColumnInfo(name = "target_path") val targetPath: String? = null,
    @ColumnInfo(name = "size_bytes") val sizeBytes: Long = 0L,
    @ColumnInfo(name = "mtime_ms") val mtimeMs: Long = 0L,
    @ColumnInfo(name = "content_hash") val contentHash: String? = null,
    @ColumnInfo(name = "quick_xxhash64") val quickXxhash64: String? = null,
    @ColumnInfo(name = "conflict_strategy") val conflictStrategy: String = "AUTO_RENAME",
    @ColumnInfo(name = "item_state") val itemState: String = "PENDING",
    @ColumnInfo(name = "result_path") val resultPath: String? = null,
    @ColumnInfo(name = "recycle_id") val recycleId: String? = null,
    @ColumnInfo(name = "error_message") val errorMessage: String? = null,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long
)

@Entity(
    tableName = "active_file_locks",
    foreignKeys = [
        ForeignKey(
            entity = FileEntity::class,
            parentColumns = ["file_id"],
            childColumns = ["file_id"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = PendingActionEntity::class,
            parentColumns = ["action_id"],
            childColumns = ["action_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["action_id"], name = "idx_active_locks_action")]
)
data class ActiveFileLockEntity(
    @PrimaryKey @ColumnInfo(name = "file_id") val fileId: String,
    @ColumnInfo(name = "action_id") val actionId: String,
    @ColumnInfo(name = "locked_at_ms") val lockedAtMs: Long
)

@Entity(
    tableName = "recycle_bin",
    foreignKeys = [
        ForeignKey(
            entity = PendingActionEntity::class,
            parentColumns = ["action_id"],
            childColumns = ["action_id"],
            onDelete = ForeignKey.RESTRICT
        ),
        ForeignKey(
            entity = FileEntity::class,
            parentColumns = ["file_id"],
            childColumns = ["file_id"],
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [
        Index(value = ["trash_path"], unique = true, name = "idx_recycle_trash_path_unique"),
        Index(value = ["state", "retain_until_ms"], name = "idx_recycle_state_retain"),
        Index(value = ["action_id"], name = "idx_recycle_action"),
        Index(value = ["file_id"], name = "idx_recycle_file")
    ]
)
data class RecycleBinEntity(
    @PrimaryKey @ColumnInfo(name = "recycle_id") val recycleId: String,
    @ColumnInfo(name = "action_id") val actionId: String,
    @ColumnInfo(name = "file_id") val fileId: String? = null,
    @ColumnInfo(name = "original_path") val originalPath: String,
    @ColumnInfo(name = "trash_path") val trashPath: String,
    @ColumnInfo(name = "volume_id") val volumeId: String,
    @ColumnInfo(name = "original_name") val originalName: String,
    @ColumnInfo(name = "size_bytes") val sizeBytes: Long,
    @ColumnInfo(name = "sha256") val sha256: String? = null,
    @ColumnInfo(name = "content_hash") val contentHash: String? = null,
    @ColumnInfo(name = "deleted_at_ms") val deletedAtMs: Long,
    @ColumnInfo(name = "retain_until_ms") val retainUntilMs: Long,
    @ColumnInfo(name = "state") val state: String = "IN_BIN",
    @ColumnInfo(name = "restored_path") val restoredPath: String? = null
)

@Entity(
    tableName = "action_logs",
    indices = [
        Index(value = ["created_at_ms"], name = "idx_action_logs_created"),
        Index(value = ["action_id"], name = "idx_action_logs_action"),
        Index(value = ["action_type", "created_at_ms"], name = "idx_action_logs_type_time")
    ]
)
data class ActionLogEntity(
    @PrimaryKey @ColumnInfo(name = "log_id") val logId: String,
    @ColumnInfo(name = "action_id") val actionId: String? = null,
    @ColumnInfo(name = "item_id") val itemId: String? = null,
    @ColumnInfo(name = "undo_of_action_id") val undoOfActionId: String? = null,
    @ColumnInfo(name = "action_type") val actionType: String,
    @ColumnInfo(name = "trigger_source") val triggerSource: String,
    @ColumnInfo(name = "event_kind") val eventKind: String = "FILE_OP",
    @ColumnInfo(name = "file_id") val fileId: String? = null,
    @ColumnInfo(name = "source_path") val sourcePath: String? = null,
    @ColumnInfo(name = "target_path") val targetPath: String? = null,
    @ColumnInfo(name = "result") val result: String,
    @ColumnInfo(name = "error_reason") val errorReason: String? = null,
    @ColumnInfo(name = "bytes_affected") val bytesAffected: Long = 0L,
    @ColumnInfo(name = "cross_volume") val crossVolume: Boolean = false,
    @ColumnInfo(name = "channel") val channel: String = "PATH",
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
    @ColumnInfo(name = "tz_offset_min") val tzOffsetMin: Int = 0
)

@Entity(
    tableName = "privacy_rules",
    indices = [Index(value = ["layer", "enabled"], name = "idx_privacy_layer_enabled")]
)
data class PrivacyRuleEntity(
    @PrimaryKey @ColumnInfo(name = "rule_id") val ruleId: String,
    @ColumnInfo(name = "layer") val layer: String,
    @ColumnInfo(name = "name") val name: String,
    @ColumnInfo(name = "pattern_type") val patternType: String,
    @ColumnInfo(name = "patterns_json") val patternsJson: String = "[]",
    @ColumnInfo(name = "extensions_json") val extensionsJson: String = "[]",
    @ColumnInfo(name = "builtin_detector") val builtinDetector: String? = null,
    @ColumnInfo(name = "outbound_scope") val outboundScope: String = "LOCAL_ONLY",
    @ColumnInfo(name = "builtin") val builtin: Boolean = false,
    @ColumnInfo(name = "locked_public") val lockedPublic: Boolean = false,
    @ColumnInfo(name = "enabled") val enabled: Boolean = true,
    @ColumnInfo(name = "priority") val priority: Int = 100,
    @ColumnInfo(name = "max_scan_chars") val maxScanChars: Int = 500_000,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long
)

@Entity(
    tableName = "outbound_audit_logs",
    indices = [
        Index(value = ["created_at_ms"], name = "idx_outbound_created"),
        Index(value = ["role", "created_at_ms"], name = "idx_outbound_role_time"),
        Index(value = ["model", "created_at_ms"], name = "idx_outbound_model_time")
    ]
)
data class OutboundAuditLogEntity(
    @PrimaryKey @ColumnInfo(name = "audit_id") val auditId: String,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
    @ColumnInfo(name = "target_kind") val targetKind: String,
    @ColumnInfo(name = "host") val host: String? = null,
    @ColumnInfo(name = "provider_id") val providerId: String? = null,
    @ColumnInfo(name = "provider_name") val providerName: String? = null,
    @ColumnInfo(name = "model") val model: String? = null,
    @ColumnInfo(name = "role") val role: String,
    @ColumnInfo(name = "purpose") val purpose: String,
    @ColumnInfo(name = "related_file_id") val relatedFileId: String? = null,
    @ColumnInfo(name = "conv_id") val convId: String? = null,
    @ColumnInfo(name = "payload_chars") val payloadChars: Int = 0,
    @ColumnInfo(name = "est_tokens") val estTokens: Int = 0,
    @ColumnInfo(name = "actual_tokens") val actualTokens: Int? = null,
    @ColumnInfo(name = "is_estimated") val isEstimated: Boolean = true,
    @ColumnInfo(name = "desensitize_counts_json") val desensitizeCountsJson: String = "{}",
    @ColumnInfo(name = "privacy_decision") val privacyDecision: String,
    @ColumnInfo(name = "matched_rule_ids_json") val matchedRuleIdsJson: String = "[]",
    @ColumnInfo(name = "http_status") val httpStatus: Int? = null,
    @ColumnInfo(name = "error_type") val errorType: String? = null,
    @ColumnInfo(name = "latency_ms") val latencyMs: Long = 0L,
    @ColumnInfo(name = "cache_hit") val cacheHit: Boolean = false,
    @ColumnInfo(name = "result") val result: String,
    @ColumnInfo(name = "retry_count") val retryCount: Int = 0
)

@Entity(
    tableName = "token_usage_ledger",
    primaryKeys = ["period_type", "period_key", "scope"]
)
data class TokenUsageLedgerEntity(
    @ColumnInfo(name = "period_type") val periodType: String,
    @ColumnInfo(name = "period_key") val periodKey: String,
    @ColumnInfo(name = "scope") val scope: String,
    @ColumnInfo(name = "reserved_tokens") val reservedTokens: Long = 0L,
    @ColumnInfo(name = "used_tokens") val usedTokens: Long = 0L,
    @ColumnInfo(name = "limit_tokens") val limitTokens: Long,
    @ColumnInfo(name = "warn_notified") val warnNotified: Boolean = false,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long
)

@Entity(
    tableName = "budget_reservations",
    indices = [Index(value = ["state", "expires_at_ms"], name = "idx_budget_res_state")]
)
data class BudgetReservationEntity(
    @PrimaryKey @ColumnInfo(name = "reservation_id") val reservationId: String,
    @ColumnInfo(name = "scope") val scope: String,
    @ColumnInfo(name = "day_key") val dayKey: String,
    @ColumnInfo(name = "month_key") val monthKey: String,
    @ColumnInfo(name = "reserved_tokens") val reservedTokens: Long,
    @ColumnInfo(name = "state") val state: String = "RESERVED",
    @ColumnInfo(name = "audit_id") val auditId: String? = null,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
    @ColumnInfo(name = "expires_at_ms") val expiresAtMs: Long
)

@Entity(
    tableName = "app_signature_rules",
    indices = [
        Index(value = ["rule_kind", "enabled"], name = "idx_sig_rules_kind"),
        Index(value = ["package_name"], name = "idx_sig_rules_pkg")
    ]
)
data class AppSignatureRuleEntity(
    @PrimaryKey @ColumnInfo(name = "rule_id") val ruleId: String,
    @ColumnInfo(name = "rule_kind") val ruleKind: String,
    @ColumnInfo(name = "package_name") val packageName: String? = null,
    @ColumnInfo(name = "dir_pattern") val dirPattern: String? = null,
    @ColumnInfo(name = "signature_json") val signatureJson: String,
    @ColumnInfo(name = "priority") val priority: Int = 100,
    @ColumnInfo(name = "enabled") val enabled: Boolean = true,
    @ColumnInfo(name = "pack_version") val packVersion: String = "builtin"
)

@Entity(
    tableName = "residual_candidates",
    foreignKeys = [
        ForeignKey(
            entity = AppSignatureRuleEntity::class,
            parentColumns = ["rule_id"],
            childColumns = ["rule_id"],
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [
        Index(value = ["path"], unique = true, name = "idx_residual_path_unique"),
        Index(value = ["rule_id"], name = "idx_residual_rule_id"),
        Index(value = ["package_name"], name = "idx_residual_pkg"),
        Index(value = ["confidence", "has_user_assets"], name = "idx_residual_conf")
    ]
)
data class ResidualCandidateEntity(
    @PrimaryKey @ColumnInfo(name = "candidate_id") val candidateId: String,
    @ColumnInfo(name = "rule_id") val ruleId: String? = null,
    @ColumnInfo(name = "path") val path: String,
    @ColumnInfo(name = "package_name") val packageName: String,
    @ColumnInfo(name = "app_label") val appLabel: String? = null,
    @ColumnInfo(name = "confidence") val confidence: String,
    @ColumnInfo(name = "size_bytes") val sizeBytes: Long = 0L,
    @ColumnInfo(name = "file_count") val fileCount: Int = 0,
    @ColumnInfo(name = "has_user_assets") val hasUserAssets: Boolean = false,
    @ColumnInfo(name = "asset_summary_json") val assetSummaryJson: String = "{}",
    @ColumnInfo(name = "matched_evidence_json") val matchedEvidenceJson: String = "[]",
    @ColumnInfo(name = "channel") val channel: String = "L1",
    @ColumnInfo(name = "default_checked") val defaultChecked: Boolean = false,
    @ColumnInfo(name = "protected_flag") val protectedFlag: Boolean = false,
    @ColumnInfo(name = "last_scanned_at_ms") val lastScannedAtMs: Long
)

@Entity(
    tableName = "stalled_fragments",
    indices = [
        Index(value = ["path"], unique = true, name = "idx_stalled_fragments_path_unique"),
        Index(value = ["mtime_ms"], name = "idx_stalled_fragments_mtime"),
        Index(value = ["parent_dir"], name = "idx_stalled_fragments_parent")
    ]
)
data class StalledFragmentEntity(
    @PrimaryKey @ColumnInfo(name = "fragment_id") val fragmentId: String,
    @ColumnInfo(name = "path") val path: String,
    @ColumnInfo(name = "volume_id") val volumeId: String,
    @ColumnInfo(name = "parent_dir") val parentDir: String,
    @ColumnInfo(name = "fragment_ext") val fragmentExt: String,
    @ColumnInfo(name = "client_hint") val clientHint: String = "UNKNOWN",
    @ColumnInfo(name = "size_bytes") val sizeBytes: Long,
    @ColumnInfo(name = "mtime_ms") val mtimeMs: Long,
    @ColumnInfo(name = "last_seen_at_ms") val lastSeenAtMs: Long
)
