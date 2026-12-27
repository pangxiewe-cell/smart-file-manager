package me.insitu.files.core.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import me.insitu.files.core.data.db.entities.CustomCategoryEntity
import me.insitu.files.core.data.db.entities.FileCustomCategoryEntity
import me.insitu.files.core.data.db.entities.FileEntity
import me.insitu.files.core.data.db.entities.FileRelationEntity
import me.insitu.files.core.data.db.entities.TagPrototypeEntity

/**
 * 自定义多级分类、文件绑定、关系图与本地原型的 Room 访问器。
 * 使用抽象 DAO 类承载 @Transaction 组合方法，避免 Room 2.7 KSP 在收集
 * 接口默认方法/父接口方法时出现递归栈溢出；对外暴露的 DAO API 保持不变。
 */
@Dao
abstract class CustomCategoryDao {

    @Query("SELECT * FROM custom_categories ORDER BY sort_order ASC, category_path ASC")
    abstract suspend fun listAllCategories(): List<CustomCategoryEntity>

    @Query("SELECT * FROM custom_categories ORDER BY sort_order ASC, category_path ASC")
    abstract fun observeAllCategories(): Flow<List<CustomCategoryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertCategory(category: CustomCategoryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertCategories(categories: List<CustomCategoryEntity>)

    /** 删除分类节点及其所有子分类、绑定与原型（单事务，避免半删状态）。 */
    @Transaction
    open suspend fun deleteCategoryAndBindings(categoryPath: String) {
        deleteCategoryTree(categoryPath)
        deleteBindingsForCategoryTree(categoryPath)
        deletePrototypesForCategoryTree(categoryPath)
    }

    @Query("DELETE FROM custom_categories WHERE category_path = :categoryPath OR category_path LIKE :categoryPath || '/%'")
    abstract suspend fun deleteCategoryTree(categoryPath: String): Int

    @Query("DELETE FROM file_custom_categories WHERE category_path = :categoryPath OR category_path LIKE :categoryPath || '/%'")
    abstract suspend fun deleteBindingsForCategoryTree(categoryPath: String): Int

    @Query("DELETE FROM tag_prototypes WHERE category_path = :categoryPath OR category_path LIKE :categoryPath || '/%'")
    abstract suspend fun deletePrototypesForCategoryTree(categoryPath: String): Int

    @Query(
        "SELECT f.* FROM files f " +
            "INNER JOIN file_custom_categories fcc ON fcc.file_id = f.file_id " +
            "WHERE fcc.category_path = :categoryPath AND fcc.status = 'ACCEPTED' " +
            "AND f.state IN ('active', 'moved') " +
            "ORDER BY f.mtime_ms DESC, f.file_id ASC LIMIT :limit OFFSET :offset"
    )
    abstract suspend fun listFilesInCategory(categoryPath: String, limit: Int, offset: Int): List<FileEntity>

    @Query("SELECT * FROM file_custom_categories WHERE file_id = :fileId ORDER BY category_path ASC")
    abstract suspend fun listCategoriesForFile(fileId: String): List<FileCustomCategoryEntity>

    @Query(
        "SELECT category_path FROM file_custom_categories " +
            "WHERE file_id = :fileId AND status = 'ACCEPTED' ORDER BY category_path ASC"
    )
    abstract suspend fun listAcceptedCategoryPathsForFile(fileId: String): List<String>

    @Query("SELECT * FROM file_custom_categories WHERE file_id = :fileId AND category_path = :categoryPath LIMIT 1")
    abstract suspend fun getBinding(fileId: String, categoryPath: String): FileCustomCategoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertBinding(binding: FileCustomCategoryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertBindings(bindings: List<FileCustomCategoryEntity>)

    @Query("DELETE FROM file_custom_categories WHERE file_id = :fileId AND category_path = :categoryPath")
    abstract suspend fun deleteBinding(fileId: String, categoryPath: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertRelations(relations: List<FileRelationEntity>)

    @Query(
        "SELECT * FROM file_relations " +
            "WHERE src_file_id = :fileId OR dst_file_id = :fileId " +
            "ORDER BY weight DESC, src_file_id ASC, dst_file_id ASC"
    )
    abstract suspend fun listRelationsForFile(fileId: String): List<FileRelationEntity>

    @Query("SELECT * FROM tag_prototypes ORDER BY category_path ASC")
    abstract suspend fun listAllPrototypes(): List<TagPrototypeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertPrototype(prototype: TagPrototypeEntity)
}
