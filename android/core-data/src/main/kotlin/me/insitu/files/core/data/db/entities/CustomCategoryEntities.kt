package me.insitu.files.core.data.db.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Wave 2A：自定义多级分类、文件关系图、本地标签原型与目录扫描检查点实体。
 * 所有表均由 InSituDatabaseFactory.MIGRATION_1_2 以相同列名/索引创建，
 * 以保证 Room 2.7 SQLiteDriver 迁移后 schema 校验一致。
 */

@Entity(
    tableName = "custom_categories",
    indices = [
        Index(value = ["parent_path"], name = "idx_custom_categories_parent"),
        Index(value = ["sort_order"], name = "idx_custom_categories_sort")
    ]
)
data class CustomCategoryEntity(
    @PrimaryKey @ColumnInfo(name = "category_path") val categoryPath: String,
    @ColumnInfo(name = "parent_path") val parentPath: String? = null,
    @ColumnInfo(name = "display_name") val displayName: String,
    @ColumnInfo(name = "memory_hint") val memoryHint: String = "",
    @ColumnInfo(name = "created_by") val createdBy: String = "USER",
    @ColumnInfo(name = "sort_order") val sortOrder: Int = 0,
    @ColumnInfo(name = "file_count") val fileCount: Int = 0,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long = 0L
)

@Entity(
    tableName = "file_custom_categories",
    primaryKeys = ["file_id", "category_path"],
    indices = [
        Index(value = ["category_path", "status"], name = "idx_fcc_category_status"),
        Index(value = ["file_id"], name = "idx_fcc_file_id")
    ]
)
data class FileCustomCategoryEntity(
    @ColumnInfo(name = "file_id") val fileId: String,
    @ColumnInfo(name = "category_path") val categoryPath: String,
    @ColumnInfo(name = "source") val source: String,
    @ColumnInfo(name = "confidence") val confidence: Double = 0.0,
    @ColumnInfo(name = "memory_note") val memoryNote: String = "",
    @ColumnInfo(name = "status") val status: String = "ACCEPTED",
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long = 0L
)

@Entity(
    tableName = "file_relations",
    primaryKeys = ["src_file_id", "dst_file_id"],
    indices = [
        Index(value = ["dst_file_id"], name = "idx_file_relations_dst"),
        Index(value = ["relation_type"], name = "idx_file_relations_type")
    ]
)
data class FileRelationEntity(
    @ColumnInfo(name = "src_file_id") val srcFileId: String,
    @ColumnInfo(name = "dst_file_id") val dstFileId: String,
    @ColumnInfo(name = "relation_type") val relationType: String,
    @ColumnInfo(name = "weight") val weight: Double = 0.0,
    @ColumnInfo(name = "reason") val reason: String = ""
)

@Entity(tableName = "tag_prototypes")
data class TagPrototypeEntity(
    @PrimaryKey @ColumnInfo(name = "category_path") val categoryPath: String,
    @ColumnInfo(name = "keyword_weights_json") val keywordWeightsJson: String = "{}",
    @ColumnInfo(name = "ext_weights_json") val extWeightsJson: String = "{}",
    @ColumnInfo(name = "source_weights_json") val sourceWeightsJson: String = "{}",
    @ColumnInfo(name = "positive_count") val positiveCount: Int = 0,
    @ColumnInfo(name = "negative_count") val negativeCount: Int = 0,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long = 0L
)

@Entity(tableName = "dir_scan_checkpoints")
data class DirScanCheckpointEntity(
    @PrimaryKey @ColumnInfo(name = "dir_path") val dirPath: String,
    @ColumnInfo(name = "last_scan_at_ms") val lastScanAtMs: Long = 0L,
    @ColumnInfo(name = "file_count") val fileCount: Int = 0,
    @ColumnInfo(name = "scan_cursor") val scanCursor: String? = null,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long = 0L
)
