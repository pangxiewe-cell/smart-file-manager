package me.insitu.files.core.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import me.insitu.files.core.data.db.entities.ActionLogEntity
import me.insitu.files.core.data.db.entities.ActiveFileLockEntity
import me.insitu.files.core.data.db.entities.AiCacheEntity
import me.insitu.files.core.data.db.entities.AnnotationEntity
import me.insitu.files.core.data.db.entities.AppSignatureRuleEntity
import me.insitu.files.core.data.db.entities.ArchiveEntryEntity
import me.insitu.files.core.data.db.entities.BudgetReservationEntity
import me.insitu.files.core.data.db.entities.ContentBlobEntity
import me.insitu.files.core.data.db.entities.ContentSegmentEntity
import me.insitu.files.core.data.db.entities.ConversationEntity
import me.insitu.files.core.data.db.entities.FileEntity
import me.insitu.files.core.data.db.entities.FileMetadataExtEntity
import me.insitu.files.core.data.db.entities.MessageEntity
import me.insitu.files.core.data.db.entities.OutboundAuditLogEntity
import me.insitu.files.core.data.db.entities.PendingActionEntity
import me.insitu.files.core.data.db.entities.PendingActionItemEntity
import me.insitu.files.core.data.db.entities.PrivacyRuleEntity
import me.insitu.files.core.data.db.entities.RecycleBinEntity
import me.insitu.files.core.data.db.entities.ResidualCandidateEntity
import me.insitu.files.core.data.db.entities.ScanSourceEntity
import me.insitu.files.core.data.db.entities.StalledFragmentEntity
import me.insitu.files.core.data.db.entities.TokenUsageLedgerEntity
import me.insitu.files.core.data.db.entities.VirtualClassificationEntity
import me.insitu.files.core.data.db.entities.WorkingSetEntity
import me.insitu.files.core.domain.model.VirtualCategory

/**
 * 虚拟分类 wire 值大小写不敏感还原工具：
 * 同时兼容数据库存储的小写 wire（如 "image"）、大写 wire（"IMAGE"）以及枚举名，
 * 未知或空值统一兜底为 [VirtualCategory.OTHER]。
 */
object VirtualCategoryWire {
    fun fromWire(raw: String?): VirtualCategory {
        val key = raw?.trim().orEmpty()
        if (key.isEmpty()) return VirtualCategory.OTHER
        return VirtualCategory.entries.firstOrNull {
            it.wire.equals(key, ignoreCase = true) || it.name.equals(key, ignoreCase = true)
        } ?: VirtualCategory.OTHER
    }
}

/**
 * FTS5 源行投影（files + content_blobs + virtual_classifications + current annotation +
 * archive_entries 聚合 + file_metadata_ext），供 FtsRowBuilder 单点分词拼装。
 */
data class FtsSourceRow(
    val fileId: String,
    val displayName: String,
    val physicalPath: String,
    val alias: String,
    val bodyText: String,
    val ocrText: String,
    val aiRemark: String,
    val aiTagsJson: String,
    val userTagsJson: String,
    val auxTagsJson: String,
    val innerNames: String,
    val apkPackage: String?,
    val apkLabel: String?,
    val apkVersionName: String?,
    val sourceTag: String,
    val primaryCategory: String,
    val subCategory: String?,
    val hostAppDesc: String?,
    val fileState: String,
    val parseStatus: String
)

@Dao
interface ScanSourceDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(source: ScanSourceEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(sources: List<ScanSourceEntity>)

    @Query("SELECT * FROM scan_sources WHERE source_id = :sourceId LIMIT 1")
    suspend fun getById(sourceId: String): ScanSourceEntity?

    @Query("SELECT * FROM scan_sources ORDER BY created_at_ms ASC")
    suspend fun listAll(): List<ScanSourceEntity>

    @Query("SELECT * FROM scan_sources WHERE channel = :channel AND canonical_root_path = :canonicalRootPath LIMIT 1")
    suspend fun findByChannelAndRoot(channel: String, canonicalRootPath: String): ScanSourceEntity?

    @Query("UPDATE scan_sources SET status = :status, last_error = :lastError, updated_at_ms = :nowMs WHERE source_id = :sourceId")
    suspend fun updateStatus(sourceId: String, status: String, lastError: String?, nowMs: Long): Int

    @Query("UPDATE scan_sources SET last_scan_cursor = :cursor, last_scan_at_ms = :scanAtMs, updated_at_ms = :nowMs WHERE source_id = :sourceId")
    suspend fun updateScanCursor(sourceId: String, cursor: String?, scanAtMs: Long, nowMs: Long): Int

    @Query("DELETE FROM scan_sources WHERE source_id = :sourceId")
    suspend fun deleteById(sourceId: String): Int
}

@Dao
interface FileDao {
    @Update
    suspend fun updateFile(file: FileEntity): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertFile(file: FileEntity): Long

    @Query("SELECT * FROM files WHERE file_id = :fileId LIMIT 1")
    suspend fun getById(fileId: String): FileEntity?

    @Query("SELECT * FROM files WHERE physical_path = :path LIMIT 1")
    suspend fun findByPath(path: String): FileEntity?

    @Query("SELECT * FROM files WHERE physical_path = :path AND state IN ('active', 'moved') ORDER BY last_seen_at_ms DESC LIMIT 1")
    suspend fun findActiveByPath(path: String): FileEntity?

    @Query("SELECT * FROM files WHERE state IN ('active', 'moved') AND size_bytes = :sizeBytes ORDER BY mtime_ms DESC LIMIT :limit")
    suspend fun findRelocateCandidates(sizeBytes: Long, limit: Int): List<FileEntity>

    @Query(
        "UPDATE files SET physical_path = :newPath, content_uri = :newContentUri, " +
            "display_name = :newDisplayName, state = 'moved', missing_since_ms = NULL, " +
            "last_seen_at_ms = :nowMs WHERE file_id = :fileId AND state IN ('active', 'missing', 'moved')"
    )
    suspend fun applyRelocate(
        fileId: String,
        newPath: String,
        newContentUri: String?,
        newDisplayName: String,
        nowMs: Long
    ): Int

    @Query(
        "UPDATE files SET physical_path = :newPath, display_name = :newDisplayName, " +
            "state = 'moved', missing_since_ms = NULL, last_seen_at_ms = :nowMs " +
            "WHERE file_id = :fileId AND state IN ('active', 'missing', 'moved', 'replaced')"
    )
    suspend fun markMovedPath(fileId: String, newPath: String, newDisplayName: String, nowMs: Long): Int

    @Query("UPDATE files SET state = 'missing', missing_since_ms = :nowMs WHERE file_id = :fileId")
    suspend fun markMissing(fileId: String, nowMs: Long): Int

    @Query("UPDATE files SET state = :targetState, missing_since_ms = NULL, last_seen_at_ms = :nowMs WHERE file_id = :fileId")
    suspend fun markActive(fileId: String, targetState: String, nowMs: Long): Int

    @Query("UPDATE files SET state = :targetState WHERE file_id = :fileId")
    suspend fun updateState(fileId: String, targetState: String): Int

    @Query("UPDATE files SET user_tags_json = :tagsJson WHERE file_id = :fileId")
    suspend fun updateUserTags(fileId: String, tagsJson: String): Int

    @Query("UPDATE files SET is_favorite = :isFavorite WHERE file_id = :fileId")
    suspend fun updateFavorite(fileId: String, isFavorite: Boolean): Int

    /** 统一收件箱 + 收藏视图：活跃/已移动文件的收件箱副本或收藏项按 mtime 倒序分页。 */
    @Query(
        "SELECT * FROM files WHERE state IN ('active', 'moved') " +
            "AND (is_inbox_copy = 1 OR is_favorite = 1) " +
            "ORDER BY mtime_ms DESC LIMIT :limit OFFSET :offset"
    )
    suspend fun listInboxOrFavorites(limit: Int, offset: Int): List<FileEntity>

    @Query(
        "SELECT COUNT(*) FROM files WHERE state IN ('active', 'moved') " +
            "AND (is_inbox_copy = 1 OR is_favorite = 1)"
    )
    suspend fun countInboxOrFavorites(): Int

    @Query("UPDATE files SET is_favorite = :favorite WHERE file_id = :fileId")
    suspend fun setFavorite(fileId: String, favorite: Boolean): Int

    @Query("UPDATE files SET last_opened_at_ms = :openedAtMs WHERE file_id = :fileId")
    suspend fun updateLastOpened(fileId: String, openedAtMs: Long): Int

    @Query("SELECT * FROM files WHERE content_hash = :contentHash AND state IN ('active', 'moved') ORDER BY is_favorite DESC, mtime_ms DESC, file_id ASC")
    suspend fun listActiveByContentHash(contentHash: String): List<FileEntity>

    @Query("SELECT * FROM files WHERE file_id IN (:fileIds)")
    suspend fun listByIds(fileIds: List<String>): List<FileEntity>

    @Query("DELETE FROM files WHERE file_id = :fileId")
    suspend fun deleteById(fileId: String): Int

    @Query(
        "SELECT COUNT(*) FROM files f WHERE f.state IN ('active', 'moved') " +
            "AND f.parse_status <> 'PENDING_STABILITY' " +
            "AND NOT EXISTS (SELECT 1 FROM recycle_bin rb WHERE rb.file_id = f.file_id AND rb.state = 'IN_BIN')"
    )
    suspend fun countFtsVisible(): Int

    @Query(
        "SELECT * FROM files f WHERE f.state IN ('active', 'moved') " +
            "AND f.parse_status <> 'PENDING_STABILITY' " +
            "AND NOT EXISTS (SELECT 1 FROM recycle_bin rb WHERE rb.file_id = f.file_id AND rb.state = 'IN_BIN') " +
            "ORDER BY f.mtime_ms DESC, f.file_id ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun listFtsVisible(limit: Int, offset: Int): List<FileEntity>

    @Query(
        "SELECT f.* FROM files f " +
            "INNER JOIN virtual_classifications vc ON vc.file_id = f.file_id " +
            "WHERE f.state IN ('active', 'moved') " +
            "AND f.parse_status <> 'PENDING_STABILITY' " +
            "AND NOT EXISTS (SELECT 1 FROM recycle_bin rb WHERE rb.file_id = f.file_id AND rb.state = 'IN_BIN') " +
            "AND vc.primary_category = :categoryWire COLLATE NOCASE " +
            "ORDER BY f.mtime_ms DESC, f.file_id ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun listVisibleByCategory(categoryWire: String, limit: Int, offset: Int): List<FileEntity>

    @Query(
        "SELECT * FROM files f WHERE f.state IN ('active', 'moved') " +
            "AND f.parse_status <> 'PENDING_STABILITY' " +
            "AND NOT EXISTS (SELECT 1 FROM recycle_bin rb WHERE rb.file_id = f.file_id AND rb.state = 'IN_BIN') " +
            "AND (f.display_name LIKE '%' || :query || '%' OR f.physical_path LIKE '%' || :query || '%') " +
            "ORDER BY f.mtime_ms DESC LIMIT :limit"
    )
    suspend fun searchVisibleByNameOrPath(query: String, limit: Int): List<FileEntity>
}

@Dao
interface ClassificationDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(classification: VirtualClassificationEntity)

    @Query("SELECT * FROM virtual_classifications WHERE file_id = :fileId LIMIT 1")
    suspend fun getByFileId(fileId: String): VirtualClassificationEntity?

    @Query("SELECT * FROM virtual_classifications WHERE file_id IN (:fileIds)")
    suspend fun listByFileIds(fileIds: List<String>): List<VirtualClassificationEntity>

    @Query("UPDATE virtual_classifications SET manual_override = :manualOverride, updated_at_ms = :nowMs WHERE file_id = :fileId")
    suspend fun updateManualOverride(fileId: String, manualOverride: Boolean, nowMs: Long): Int

    @Query(
        "UPDATE virtual_classifications SET protection_unlocked_by_user = :unlocked, updated_at_ms = :nowMs " +
            "WHERE file_id = :fileId AND primary_category = 'MOD_RESOURCE'"
    )
    suspend fun updateProtectionUnlocked(fileId: String, unlocked: Boolean, nowMs: Long): Int

    @Query(
        "SELECT vc.primary_category AS primaryCategory, COUNT(*) AS fileCount, " +
            "COALESCE(SUM(f.size_bytes), 0) AS totalBytes " +
            "FROM virtual_classifications vc JOIN files f ON f.file_id = vc.file_id " +
            "WHERE f.state IN ('active', 'moved') " +
            "AND NOT EXISTS (SELECT 1 FROM recycle_bin rb WHERE rb.file_id = f.file_id AND rb.state = 'IN_BIN') " +
            "GROUP BY vc.primary_category ORDER BY vc.primary_category ASC"
    )
    suspend fun aggregateByPrimaryCategory(): List<CategoryAggregateRow>

    @Query(
        "SELECT vc.primary_category AS primaryCategory, vc.sub_category AS subCategory, " +
            "COUNT(*) AS fileCount, COALESCE(SUM(f.size_bytes), 0) AS totalBytes " +
            "FROM virtual_classifications vc JOIN files f ON f.file_id = vc.file_id " +
            "WHERE f.state IN ('active', 'moved') " +
            "AND NOT EXISTS (SELECT 1 FROM recycle_bin rb WHERE rb.file_id = f.file_id AND rb.state = 'IN_BIN') " +
            "GROUP BY vc.primary_category, vc.sub_category " +
            "ORDER BY vc.primary_category ASC, vc.sub_category ASC"
    )
    suspend fun aggregateByPrimaryAndSubCategory(): List<SubCategoryAggregateRow>
}

/** 8 大一级虚拟分类聚合统计行。 */
data class CategoryAggregateRow(
    val primaryCategory: String,
    val fileCount: Int,
    val totalBytes: Long
)

data class SubCategoryAggregateRow(
    val primaryCategory: String,
    val subCategory: String?,
    val fileCount: Int,
    val totalBytes: Long
)

@Dao
interface MetadataExtDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(ext: FileMetadataExtEntity)

    @Query("SELECT * FROM file_metadata_ext WHERE file_id = :fileId LIMIT 1")
    suspend fun getByFileId(fileId: String): FileMetadataExtEntity?

    @Query("SELECT * FROM file_metadata_ext WHERE apk_package = :packageName")
    suspend fun listByApkPackage(packageName: String): List<FileMetadataExtEntity>

    @Query("SELECT * FROM file_metadata_ext WHERE torrent_info_hash = :infoHash")
    suspend fun listByTorrentInfoHash(infoHash: String): List<FileMetadataExtEntity>
}

@Dao
interface ArchiveEntryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(entries: List<ArchiveEntryEntity>)

    @Query("DELETE FROM archive_entries WHERE file_id = :fileId")
    suspend fun deleteByFileId(fileId: String): Int

    @Query("SELECT * FROM archive_entries WHERE file_id = :fileId ORDER BY is_dir DESC, inner_path ASC LIMIT :limit OFFSET :offset")
    suspend fun listByFile(fileId: String, limit: Int, offset: Int): List<ArchiveEntryEntity>

    @Query("SELECT COUNT(*) FROM archive_entries WHERE file_id = :fileId")
    suspend fun countByFile(fileId: String): Int

    @Query("SELECT * FROM archive_entries WHERE file_id = :fileId AND inner_path = :innerPath LIMIT 1")
    suspend fun findByPath(fileId: String, innerPath: String): ArchiveEntryEntity?
}

@Dao
interface ContentBlobDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(blob: ContentBlobEntity)

    @Query("SELECT * FROM content_blobs WHERE content_hash = :contentHash LIMIT 1")
    suspend fun getByHash(contentHash: String): ContentBlobEntity?

    @Query("DELETE FROM content_blobs WHERE content_hash = :contentHash AND NOT EXISTS (SELECT 1 FROM files f WHERE f.content_hash = :contentHash)")
    suspend fun deleteIfUnreferenced(contentHash: String): Int

    @Query("SELECT COUNT(*) FROM content_blobs")
    suspend fun count(): Int
}

@Dao
interface ContentSegmentDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(segments: List<ContentSegmentEntity>)

    @Query("DELETE FROM content_segments WHERE content_hash = :contentHash")
    suspend fun deleteByContentHash(contentHash: String): Int

    @Query("SELECT * FROM content_segments WHERE content_hash = :contentHash ORDER BY seq ASC")
    suspend fun listByContentHash(contentHash: String): List<ContentSegmentEntity>

    @Query("SELECT COUNT(*) FROM content_segments WHERE content_hash = :contentHash")
    suspend fun countByContentHash(contentHash: String): Int
}

@Dao
interface AnnotationDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(annotation: AnnotationEntity)

    @Query("UPDATE annotations SET is_current = 0 WHERE file_id = :fileId AND is_manual = :isManual AND is_current = 1")
    suspend fun markNonCurrent(fileId: String, isManual: Int): Int

    @Query("SELECT * FROM annotations WHERE file_id = :fileId AND is_current = 1 ORDER BY is_manual DESC, created_at_ms DESC LIMIT 1")
    suspend fun getCurrent(fileId: String): AnnotationEntity?

    @Query("SELECT * FROM annotations WHERE file_id = :fileId ORDER BY created_at_ms DESC")
    suspend fun listByFile(fileId: String): List<AnnotationEntity>

    @Query("SELECT * FROM annotations WHERE annotation_id = :annotationId LIMIT 1")
    suspend fun getById(annotationId: String): AnnotationEntity?

    @Query("SELECT COUNT(*) FROM annotations WHERE file_id = :fileId AND is_manual = 1 AND is_current = 1")
    suspend fun countCurrentManual(fileId: String): Int
}

/**
 * 仅承担 FTS 源行投影；files_fts 虚拟表的写入/删除/查询统一经 FtsIndexStore
 * 在 Room 事务作用域内用预编译语句完成（避免 Room 对 FTS5 虚表的静态校验限制）。
 */
@Dao
interface FtsDao {
    @Query(
        "SELECT f.file_id AS fileId, f.display_name AS displayName, f.physical_path AS physicalPath, " +
            "COALESCE((SELECT a.alias FROM annotations a WHERE a.file_id = f.file_id AND a.is_current = 1 " +
            "ORDER BY a.is_manual DESC, a.created_at_ms DESC LIMIT 1), '') AS alias, " +
            "COALESCE(cb.normalized_text, '') AS bodyText, " +
            "COALESCE(cb.ocr_text, '') AS ocrText, " +
            "COALESCE((SELECT a.remark FROM annotations a WHERE a.file_id = f.file_id AND a.is_current = 1 " +
            "ORDER BY a.is_manual DESC, a.created_at_ms DESC LIMIT 1), '') AS aiRemark, " +
            "COALESCE((SELECT a.tags_json FROM annotations a WHERE a.file_id = f.file_id AND a.is_current = 1 " +
            "ORDER BY a.is_manual DESC, a.created_at_ms DESC LIMIT 1), '[]') AS aiTagsJson, " +
            "f.user_tags_json AS userTagsJson, " +
            "COALESCE(vc.aux_tags_json, '[]') AS auxTagsJson, " +
            "COALESCE((SELECT GROUP_CONCAT(ae.inner_name, ' ') FROM archive_entries ae " +
            "WHERE ae.file_id = f.file_id AND ae.is_dir = 0), '') AS innerNames, " +
            "me.apk_package AS apkPackage, me.apk_label AS apkLabel, me.apk_version_name AS apkVersionName, " +
            "f.source_tag AS sourceTag, COALESCE(vc.primary_category, 'OTHER') AS primaryCategory, " +
            "vc.sub_category AS subCategory, vc.host_app_desc AS hostAppDesc, " +
            "f.state AS fileState, f.parse_status AS parseStatus " +
            "FROM files f " +
            "LEFT JOIN content_blobs cb ON cb.content_hash = f.content_hash " +
            "LEFT JOIN virtual_classifications vc ON vc.file_id = f.file_id " +
            "LEFT JOIN file_metadata_ext me ON me.file_id = f.file_id " +
            "WHERE f.file_id = :fileId LIMIT 1"
    )
    suspend fun loadFtsSourceRow(fileId: String): FtsSourceRow?
}

@Dao
interface PendingActionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(action: PendingActionEntity)

    @Query("SELECT * FROM pending_actions WHERE action_id = :actionId LIMIT 1")
    suspend fun getById(actionId: String): PendingActionEntity?

    @Query("SELECT * FROM pending_actions WHERE idempotency_key = :idempotencyKey LIMIT 1")
    suspend fun findByIdempotencyKey(idempotencyKey: String): PendingActionEntity?

    @Query("UPDATE pending_actions SET state = :state, updated_at_ms = :nowMs WHERE action_id = :actionId")
    suspend fun updateState(actionId: String, state: String, nowMs: Long): Int

    @Query("UPDATE pending_actions SET state = :state, updated_at_ms = :nowMs, confirmed_at_ms = :confirmedAtMs WHERE action_id = :actionId")
    suspend fun markConfirmed(actionId: String, state: String, confirmedAtMs: Long, nowMs: Long): Int

    @Query("UPDATE pending_actions SET state = :state, updated_at_ms = :nowMs, finished_at_ms = :finishedAtMs WHERE action_id = :actionId")
    suspend fun markFinished(actionId: String, state: String, finishedAtMs: Long, nowMs: Long): Int

    @Query("SELECT * FROM pending_actions WHERE state IN ('PENDING', 'CONFIRMED') AND expires_at_ms <= :nowMs ORDER BY created_at_ms ASC")
    suspend fun listExpired(nowMs: Long): List<PendingActionEntity>

    @Query("SELECT * FROM pending_actions WHERE state = 'EXECUTING' ORDER BY created_at_ms ASC")
    suspend fun listExecuting(): List<PendingActionEntity>

    @Query("SELECT * FROM pending_actions ORDER BY created_at_ms DESC LIMIT :limit OFFSET :offset")
    suspend fun listRecent(limit: Int, offset: Int): List<PendingActionEntity>
}

@Dao
interface PendingActionItemDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertItems(items: List<PendingActionItemEntity>)

    @Query("SELECT * FROM pending_action_items WHERE action_id = :actionId ORDER BY ordinal ASC")
    suspend fun listByAction(actionId: String): List<PendingActionItemEntity>

    @Query("SELECT * FROM pending_action_items WHERE item_id = :itemId LIMIT 1")
    suspend fun getById(itemId: String): PendingActionItemEntity?

    @Query(
        "UPDATE pending_action_items SET item_state = :itemState, result_path = :resultPath, " +
            "recycle_id = :recycleId, error_message = :errorMessage, updated_at_ms = :nowMs WHERE item_id = :itemId"
    )
    suspend fun updateItemResult(
        itemId: String,
        itemState: String,
        resultPath: String?,
        recycleId: String?,
        errorMessage: String?,
        nowMs: Long
    ): Int

    @Query("SELECT COUNT(*) FROM pending_action_items WHERE action_id = :actionId AND item_state = :itemState")
    suspend fun countByState(actionId: String, itemState: String): Int
}

@Dao
interface ActiveFileLockDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(lock: ActiveFileLockEntity): Long

    @Query("SELECT * FROM active_file_locks WHERE file_id IN (:fileIds)")
    suspend fun listByFileIds(fileIds: List<String>): List<ActiveFileLockEntity>

    @Query("SELECT * FROM active_file_locks WHERE file_id = :fileId LIMIT 1")
    suspend fun getByFileId(fileId: String): ActiveFileLockEntity?

    @Query("SELECT file_id FROM active_file_locks WHERE action_id = :actionId")
    suspend fun listFileIdsByAction(actionId: String): List<String>

    @Query("DELETE FROM active_file_locks WHERE action_id = :actionId")
    suspend fun deleteByActionId(actionId: String): Int

    @Query("DELETE FROM active_file_locks WHERE file_id = :fileId AND action_id = :actionId")
    suspend fun deleteOne(fileId: String, actionId: String): Int

    @Query("SELECT COUNT(*) FROM active_file_locks")
    suspend fun count(): Int
}

@Dao
interface RecycleBinDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: RecycleBinEntity)

    @Query("SELECT * FROM recycle_bin WHERE recycle_id = :recycleId LIMIT 1")
    suspend fun getById(recycleId: String): RecycleBinEntity?

    @Query("SELECT COUNT(*) FROM recycle_bin WHERE state = 'IN_BIN'")
    suspend fun countInBin(): Int

    @Query("SELECT COALESCE(SUM(size_bytes), 0) FROM recycle_bin WHERE state = 'IN_BIN'")
    suspend fun sumBytesInBin(): Long

    @Query("SELECT * FROM recycle_bin WHERE state = 'IN_BIN' ORDER BY deleted_at_ms DESC LIMIT :limit OFFSET :offset")
    suspend fun listInBin(limit: Int, offset: Int): List<RecycleBinEntity>

    @Query("SELECT * FROM recycle_bin WHERE state = 'IN_BIN' AND retain_until_ms <= :nowMs ORDER BY retain_until_ms ASC")
    suspend fun listExpired(nowMs: Long): List<RecycleBinEntity>

    @Query("UPDATE recycle_bin SET state = :state, restored_path = :restoredPath WHERE recycle_id = :recycleId")
    suspend fun updateState(recycleId: String, state: String, restoredPath: String?): Int
}

@Dao
interface ActionLogDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(log: ActionLogEntity)

    @Query("SELECT * FROM action_logs ORDER BY created_at_ms DESC LIMIT :limit OFFSET :offset")
    suspend fun listRecent(limit: Int, offset: Int): List<ActionLogEntity>

    @Query("SELECT * FROM action_logs WHERE action_id = :actionId ORDER BY created_at_ms ASC")
    suspend fun listByAction(actionId: String): List<ActionLogEntity>

    @Query("SELECT COUNT(*) FROM action_logs WHERE action_type = :actionType")
    suspend fun countByType(actionType: String): Int
}

@Dao
interface PrivacyRuleDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(rules: List<PrivacyRuleEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rule: PrivacyRuleEntity)

    @Query("SELECT * FROM privacy_rules ORDER BY layer ASC, priority ASC")
    suspend fun listAll(): List<PrivacyRuleEntity>

    @Query("SELECT * FROM privacy_rules WHERE enabled = 1 ORDER BY priority ASC")
    suspend fun listEnabled(): List<PrivacyRuleEntity>

    @Query("SELECT * FROM privacy_rules WHERE rule_id = :ruleId LIMIT 1")
    suspend fun getById(ruleId: String): PrivacyRuleEntity?

    @Query("SELECT rule_id FROM privacy_rules")
    suspend fun listIds(): List<String>

    @Query("DELETE FROM privacy_rules WHERE rule_id IN (:ruleIds)")
    suspend fun deleteByIds(ruleIds: List<String>): Int

    @Query("DELETE FROM privacy_rules WHERE builtin = 0 AND rule_id NOT IN (:keepIds)")
    suspend fun deleteNonBuiltinNotIn(keepIds: List<String>): Int
}

@Dao
interface AiCacheDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: AiCacheEntity)

    @Query("SELECT * FROM ai_cache WHERE cache_key = :cacheKey LIMIT 1")
    suspend fun getByKey(cacheKey: String): AiCacheEntity?

    @Query("DELETE FROM ai_cache WHERE expires_at_ms IS NOT NULL AND expires_at_ms <= :nowMs")
    suspend fun purgeExpired(nowMs: Long): Int

    @Query("SELECT COUNT(*) FROM ai_cache")
    suspend fun count(): Int
}

@Dao
interface OutboundAuditDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(log: OutboundAuditLogEntity)

    @Query("SELECT * FROM outbound_audit_logs ORDER BY created_at_ms DESC LIMIT :limit OFFSET :offset")
    suspend fun listRecent(limit: Int, offset: Int): List<OutboundAuditLogEntity>

    @Query("SELECT COUNT(*) FROM outbound_audit_logs WHERE created_at_ms >= :sinceMs")
    suspend fun countSince(sinceMs: Long): Int
}

@Dao
interface BudgetLedgerDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLedger(entry: TokenUsageLedgerEntity)

    @Query("SELECT * FROM token_usage_ledger WHERE period_type = :periodType AND period_key = :periodKey AND scope = :scope LIMIT 1")
    suspend fun getLedger(periodType: String, periodKey: String, scope: String): TokenUsageLedgerEntity?

    @Query(
        "UPDATE token_usage_ledger SET reserved_tokens = :reservedTokens, updated_at_ms = :nowMs " +
            "WHERE period_type = :periodType AND period_key = :periodKey AND scope = :scope"
    )
    suspend fun updateReserved(
        periodType: String,
        periodKey: String,
        scope: String,
        reservedTokens: Long,
        nowMs: Long
    ): Int

    @Query(
        "UPDATE token_usage_ledger SET reserved_tokens = :reservedTokens, used_tokens = :usedTokens, " +
            "warn_notified = :warnNotified, updated_at_ms = :nowMs " +
            "WHERE period_type = :periodType AND period_key = :periodKey AND scope = :scope"
    )
    suspend fun settle(
        periodType: String,
        periodKey: String,
        scope: String,
        reservedTokens: Long,
        usedTokens: Long,
        warnNotified: Boolean,
        nowMs: Long
    ): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertReservation(reservation: BudgetReservationEntity)

    @Query("SELECT * FROM budget_reservations WHERE reservation_id = :reservationId LIMIT 1")
    suspend fun getReservation(reservationId: String): BudgetReservationEntity?

    @Query("UPDATE budget_reservations SET state = :state, audit_id = :auditId WHERE reservation_id = :reservationId")
    suspend fun updateReservationState(reservationId: String, state: String, auditId: String?): Int

    @Query("SELECT * FROM budget_reservations WHERE state = 'RESERVED' AND expires_at_ms <= :nowMs")
    suspend fun listExpiredReservations(nowMs: Long): List<BudgetReservationEntity>

    @Query("SELECT * FROM budget_reservations WHERE state = 'RESERVED'")
    suspend fun listActiveReservations(): List<BudgetReservationEntity>
}

@Dao
interface AppSignatureRuleDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(rules: List<AppSignatureRuleEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rule: AppSignatureRuleEntity)

    @Query("SELECT * FROM app_signature_rules WHERE rule_kind = :ruleKind AND enabled = 1 ORDER BY priority ASC")
    suspend fun listEnabledByKind(ruleKind: String): List<AppSignatureRuleEntity>

    @Query("SELECT * FROM app_signature_rules ORDER BY rule_kind ASC, priority ASC")
    suspend fun listAll(): List<AppSignatureRuleEntity>

    @Query("SELECT * FROM app_signature_rules WHERE rule_id = :ruleId LIMIT 1")
    suspend fun getById(ruleId: String): AppSignatureRuleEntity?

    @Query("SELECT rule_id FROM app_signature_rules WHERE rule_kind = :ruleKind")
    suspend fun listIdsByKind(ruleKind: String): List<String>

    @Query("DELETE FROM app_signature_rules WHERE rule_kind = :ruleKind AND rule_id NOT IN (:keepIds)")
    suspend fun deleteByKindNotIn(ruleKind: String, keepIds: List<String>): Int

    @Query("DELETE FROM app_signature_rules WHERE rule_kind = :ruleKind")
    suspend fun deleteByKind(ruleKind: String): Int
}

@Dao
interface ResidualCandidateDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<ResidualCandidateEntity>)

    @Query("SELECT * FROM residual_candidates ORDER BY confidence ASC, size_bytes DESC LIMIT :limit OFFSET :offset")
    suspend fun list(limit: Int, offset: Int): List<ResidualCandidateEntity>

    @Query("SELECT * FROM residual_candidates WHERE package_name = :packageName ORDER BY path ASC")
    suspend fun listByPackage(packageName: String): List<ResidualCandidateEntity>

    @Query("DELETE FROM residual_candidates WHERE candidate_id = :candidateId")
    suspend fun deleteById(candidateId: String): Int
}

@Dao
interface StalledFragmentDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<StalledFragmentEntity>)

    @Query("SELECT * FROM stalled_fragments WHERE mtime_ms <= :cutoffMs ORDER BY mtime_ms ASC LIMIT :limit")
    suspend fun listOlderThan(cutoffMs: Long, limit: Int): List<StalledFragmentEntity>

    @Query("SELECT COALESCE(SUM(size_bytes), 0) FROM stalled_fragments WHERE mtime_ms <= :cutoffMs")
    suspend fun sumBytesOlderThan(cutoffMs: Long): Long

    @Query("SELECT COUNT(*) FROM stalled_fragments WHERE mtime_ms <= :cutoffMs")
    suspend fun countOlderThan(cutoffMs: Long): Int

    @Query("SELECT * FROM stalled_fragments WHERE path = :path LIMIT 1")
    suspend fun getByPath(path: String): StalledFragmentEntity?

    @Query("DELETE FROM stalled_fragments WHERE path IN (:paths)")
    suspend fun deleteByPaths(paths: List<String>): Int
}

@Dao
interface ConversationDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(conversation: ConversationEntity)

    @Query("SELECT * FROM conversations ORDER BY pinned DESC, updated_at_ms DESC LIMIT :limit OFFSET :offset")
    suspend fun list(limit: Int, offset: Int): List<ConversationEntity>

    @Query("SELECT * FROM conversations WHERE conv_id = :convId LIMIT 1")
    suspend fun getById(convId: String): ConversationEntity?

    @Query("DELETE FROM conversations WHERE conv_id = :convId")
    suspend fun deleteById(convId: String): Int
}

@Dao
interface MessageDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: MessageEntity)

    @Query("SELECT * FROM messages WHERE conv_id = :convId ORDER BY created_at_ms ASC")
    suspend fun listByConversation(convId: String): List<MessageEntity>

    @Query("DELETE FROM messages WHERE msg_id = :msgId")
    suspend fun deleteById(msgId: String): Int
}

@Dao
interface WorkingSetDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(workingSet: WorkingSetEntity)

    @Query("SELECT * FROM working_sets WHERE conv_id = :convId AND turn_index = :turnIndex LIMIT 1")
    suspend fun findByConvAndTurn(convId: String, turnIndex: Int): WorkingSetEntity?

    @Query("SELECT * FROM working_sets WHERE conv_id = :convId ORDER BY turn_index DESC LIMIT 1")
    suspend fun findLatestByConv(convId: String): WorkingSetEntity?
}
