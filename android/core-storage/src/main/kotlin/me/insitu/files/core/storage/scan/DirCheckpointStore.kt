package me.insitu.files.core.storage.scan

import java.util.concurrent.ConcurrentHashMap

/**
 * 增量扫描目录 mtime 检查点存储钩子：由 `:app` 可注入持久化实现；默认内存并发 Map 保持纯 JVM 兼容。
 */
interface DirCheckpointStore {
    fun get(key: String): Long?
    fun put(key: String, mtimeMs: Long)
}

class InMemoryDirCheckpointStore(
    private val backing: ConcurrentHashMap<String, Long> = ConcurrentHashMap()
) : DirCheckpointStore {
    override fun get(key: String): Long? = backing[key]
    override fun put(key: String, mtimeMs: Long) {
        backing[key] = mtimeMs
    }

    fun snapshot(): Map<String, Long> = backing.toMap()
}
