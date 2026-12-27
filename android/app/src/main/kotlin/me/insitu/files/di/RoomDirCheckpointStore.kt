package me.insitu.files.di

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.insitu.files.core.data.db.InSituDatabase
import me.insitu.files.core.data.db.entities.DirScanCheckpointEntity
import me.insitu.files.core.data.diag.InSituDiagLog
import me.insitu.files.core.storage.scan.DirCheckpointStore

/**
 * 目录 mtime 检查点的 Room 持久化实现：
 * - get/put 同步命中内存 ConcurrentHashMap，不阻塞扫描遍历线程；
 * - 首次读取时在 Dispatchers.IO 懒加载全量检查点，putIfAbsent 不覆盖加载期间的新写入；
 * - put 合并脏键并按短防抖批量落库（扫描结束后 200ms 内完成 flush），下次增量扫描直接命中内存跳过未变目录。
 *
 * 表字段约定：dir_path 存扫描器检查点键（"dir:<sourceId>:<path>"），last_scan_at_ms 存目录 mtime 检查值。
 */
class RoomDirCheckpointStore(
    private val db: InSituDatabase
) : DirCheckpointStore {

    private val cache = ConcurrentHashMap<String, Long>()
    private val dirty = ConcurrentHashMap<String, Long>()
    private val preloadStarted = AtomicBoolean(false)
    private val flushScheduled = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun get(key: String): Long? {
        ensurePreloadStarted()
        return cache[key]
    }

    override fun put(key: String, mtimeMs: Long) {
        if (key.isBlank()) return
        ensurePreloadStarted()
        cache[key] = mtimeMs
        dirty[key] = mtimeMs
        scheduleFlush()
    }

    /** 立即将内存中未落盘的脏检查点写入 Room（扫描收尾或单测可直接调用）。 */
    suspend fun flush() = withContext(Dispatchers.IO) {
        val batch = HashMap<String, Long>()
        for ((key, value) in dirty) {
            if (dirty.remove(key, value)) batch[key] = value
        }
        if (batch.isEmpty()) return@withContext
        val now = System.currentTimeMillis()
        try {
            for (chunk in batch.entries.chunked(UPSERT_CHUNK_SIZE)) {
                val entities = chunk.map { (key, mtime) ->
                    DirScanCheckpointEntity(
                        dirPath = key,
                        lastScanAtMs = mtime,
                        fileCount = 0,
                        scanCursor = null,
                        updatedAtMs = now
                    )
                }
                db.dirCheckpointDao().upsertCheckpoints(entities)
            }
        } catch (ce: CancellationException) {
            for ((key, value) in batch) dirty.putIfAbsent(key, value)
            throw ce
        } catch (t: Throwable) {
            for ((key, value) in batch) dirty.putIfAbsent(key, value)
            InSituDiagLog.warn(InSituDiagLog.TAG_DB, "dir checkpoint batch flush failed (non-fatal)", t)
        }
    }

    /** 清空内存与 Room 中的全部目录检查点，供深度重扫强制全量遍历。 */
    suspend fun clear() = withContext(Dispatchers.IO) {
        db.dirCheckpointDao().clearCheckpoints()
        cache.clear()
        dirty.clear()
    }

    private fun ensurePreloadStarted() {
        if (!preloadStarted.compareAndSet(false, true)) return
        scope.launch {
            try {
                val saved = db.dirCheckpointDao().getAllCheckpoints()
                for (entity in saved) {
                    cache.putIfAbsent(entity.dirPath, entity.lastScanAtMs)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                InSituDiagLog.warn(InSituDiagLog.TAG_DB, "dir checkpoint preload failed (non-fatal)", t)
            }
        }
    }

    private fun scheduleFlush() {
        if (!flushScheduled.compareAndSet(false, true)) return
        scope.launch {
            try {
                delay(FLUSH_DEBOUNCE_MS)
                flush()
            } finally {
                flushScheduled.set(false)
                if (dirty.isNotEmpty()) scheduleFlush()
            }
        }
    }

    companion object {
        private const val FLUSH_DEBOUNCE_MS: Long = 200L
        private const val UPSERT_CHUNK_SIZE: Int = 200
    }
}
