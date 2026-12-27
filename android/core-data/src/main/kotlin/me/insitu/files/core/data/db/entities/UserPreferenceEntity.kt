package me.insitu.files.core.data.db.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 持久化用户偏好记忆表：记录用户对分类规则、目录策略、命名风格与通用习惯的偏好，
 * 100% 本地存储，供本地规则匹配与 BYOK 提示词组装复用。
 */
@Entity(
    tableName = "user_preferences",
    indices = [
        Index(value = ["kind", "updated_at_ms"]),
        Index(value = ["key_topic"])
    ]
)
data class UserPreferenceEntity(
    @PrimaryKey @ColumnInfo(name = "pref_id") val prefId: String,
    /** CLASSIFICATION_RULE / DIRECTORY_POLICY / NAMING_STYLE / GENERAL */
    @ColumnInfo(name = "kind") val kind: String,
    @ColumnInfo(name = "key_topic") val keyTopic: String,
    @ColumnInfo(name = "rule_text") val ruleText: String,
    @ColumnInfo(name = "target_category_path", defaultValue = "''") val targetCategoryPath: String = "",
    @ColumnInfo(name = "weight", defaultValue = "1.0") val weight: Double = 1.0,
    @ColumnInfo(name = "source", defaultValue = "'USER'") val source: String = "USER",
    @ColumnInfo(name = "updated_at_ms", defaultValue = "0") val updatedAtMs: Long = 0L
)
