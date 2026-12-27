package me.insitu.files.core.data.db.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import me.insitu.files.core.data.db.entities.UserPreferenceEntity

@Dao
interface UserPreferenceDao {

    @Upsert
    suspend fun upsert(entity: UserPreferenceEntity)

    @Query("SELECT * FROM user_preferences ORDER BY updated_at_ms DESC LIMIT :limit")
    suspend fun listAll(limit: Int = 100): List<UserPreferenceEntity>

    @Query("SELECT * FROM user_preferences WHERE kind = :kind ORDER BY updated_at_ms DESC LIMIT :limit")
    suspend fun listByKind(kind: String, limit: Int = 50): List<UserPreferenceEntity>

    @Query(
        "SELECT * FROM user_preferences WHERE key_topic LIKE '%' || :query || '%' " +
            "OR rule_text LIKE '%' || :query || '%' " +
            "OR target_category_path LIKE '%' || :query || '%' " +
            "ORDER BY updated_at_ms DESC LIMIT :limit"
    )
    suspend fun search(query: String, limit: Int = 30): List<UserPreferenceEntity>

    @Query("DELETE FROM user_preferences WHERE pref_id = :prefId")
    suspend fun deleteById(prefId: String): Int

    @Query("DELETE FROM user_preferences WHERE kind = :kind AND key_topic = :keyTopic")
    suspend fun deleteByKindAndTopic(kind: String, keyTopic: String): Int
}
