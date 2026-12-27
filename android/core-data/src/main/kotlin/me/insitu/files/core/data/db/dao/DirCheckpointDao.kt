package me.insitu.files.core.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import me.insitu.files.core.data.db.entities.DirScanCheckpointEntity

/** 增量目录扫描检查点访问器：支持断点续扫与全量清空。 */
@Dao
interface DirCheckpointDao {

    @Query("SELECT * FROM dir_scan_checkpoints ORDER BY dir_path ASC")
    suspend fun getAllCheckpoints(): List<DirScanCheckpointEntity>

    @Query("SELECT * FROM dir_scan_checkpoints WHERE dir_path = :dirPath LIMIT 1")
    suspend fun getByPath(dirPath: String): DirScanCheckpointEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCheckpoint(checkpoint: DirScanCheckpointEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCheckpoints(checkpoints: List<DirScanCheckpointEntity>)

    @Query("DELETE FROM dir_scan_checkpoints")
    suspend fun clearCheckpoints()
}
