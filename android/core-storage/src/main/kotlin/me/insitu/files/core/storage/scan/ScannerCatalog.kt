package me.insitu.files.core.storage.scan

import me.insitu.files.core.domain.model.FileRecord
import me.insitu.files.core.domain.model.ScanSourceSpec
import me.insitu.files.core.domain.model.SourceId
import me.insitu.files.core.domain.storage.StalledFragmentRecord

/**
 * 扫描器源目录与残片台账接口：解耦 `:core-data` 具体 Room DAO，由 `:app` 注入实现。
 * 默认提供纯 JVM 线程安全的 `InMemoryScannerCatalog` 供本地闭环与单元测试使用。
 */
interface ScannerCatalog {
    suspend fun getSources(sourceIds: List<SourceId>? = null): List<ScanSourceSpec>
    suspend fun listKnownFiles(sourceId: SourceId): List<FileRecord>
    suspend fun recordKnownFile(record: FileRecord)
    suspend fun removeKnownFile(fileId: String) {}

    suspend fun recordFragment(fragment: StalledFragmentRecord)
    suspend fun listFragments(): List<StalledFragmentRecord>
    suspend fun removeFragments(fragmentIds: Collection<String>)
}

class InMemoryScannerCatalog(initialSources: List<ScanSourceSpec> = emptyList()) : ScannerCatalog {
    private val lock = Any()
    private val sources = LinkedHashMap<String, ScanSourceSpec>()
    private val knownFiles = LinkedHashMap<String, FileRecord>()
    private val fragments = LinkedHashMap<String, StalledFragmentRecord>()

    init {
        initialSources.forEach { sources[it.sourceId] = it }
    }

    fun upsertSource(source: ScanSourceSpec) {
        synchronized(lock) { sources[source.sourceId] = source }
    }

    override suspend fun getSources(sourceIds: List<SourceId>?): List<ScanSourceSpec> = synchronized(lock) {
        val all = sources.values.toList()
        if (sourceIds == null) all else all.filter { it.sourceId in sourceIds.toSet() }
    }

    override suspend fun listKnownFiles(sourceId: SourceId): List<FileRecord> = synchronized(lock) {
        knownFiles.values.filter { it.sourceId == sourceId }
    }

    override suspend fun recordKnownFile(record: FileRecord) {
        synchronized(lock) { knownFiles[record.fileId] = record }
    }

    override suspend fun removeKnownFile(fileId: String) {
        synchronized(lock) { knownFiles.remove(fileId) }
    }

    override suspend fun recordFragment(fragment: StalledFragmentRecord) {
        synchronized(lock) { fragments[fragment.fragmentId] = fragment }
    }

    override suspend fun listFragments(): List<StalledFragmentRecord> = synchronized(lock) {
        fragments.values.toList()
    }

    override suspend fun removeFragments(fragmentIds: Collection<String>) {
        synchronized(lock) {
            val ids = fragmentIds.toSet()
            fragments.keys.removeAll(ids)
        }
    }
}
