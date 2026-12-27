package me.insitu.files.core.storage

import java.io.File
import me.insitu.files.core.domain.model.ActionId
import me.insitu.files.core.domain.model.ArchiveEntryData
import me.insitu.files.core.domain.model.CollapsedFileGroup
import me.insitu.files.core.domain.model.FileCopyItem
import me.insitu.files.core.domain.model.FileId
import me.insitu.files.core.domain.model.FileIndexBundle
import me.insitu.files.core.domain.model.FileRecord
import me.insitu.files.core.domain.model.MetadataExtData
import me.insitu.files.core.domain.model.PrimaryCategory
import me.insitu.files.core.domain.repo.IndexRepository

/**
 * 纯 JVM 内存 `IndexRepository` 假实现：行为对齐 `IndexStore` 的关键语义
 * （路径占用冲突返回 false、missing/recycled 移出活跃查找、移动只改路径不动收藏与标签）。
 */
open class FakeIndexRepository : IndexRepository {
    private val lock = Any()
    private val files = LinkedHashMap<String, FileRecord>()
    val bundlesById = HashMap<String, FileIndexBundle>()
    val tagsByFileId = HashMap<String, List<String>>()
    val remarksByFileId = HashMap<String, String>()
    private val locks = HashMap<String, List<FileId>>()

    fun snapshotAll(): List<FileRecord> = synchronized(lock) { files.values.toList() }

    private fun norm(p: String): String = runCatching { File(p).canonicalPath }.getOrDefault(p)

    override suspend fun upsertFileBundle(bundle: FileIndexBundle) {
        synchronized(lock) {
            val existing = files[bundle.fileId]
            val merged = bundle.file.copy(
                isFavorite = existing?.isFavorite ?: bundle.file.isFavorite,
                protectedFlag = (existing?.protectedFlag ?: false) || bundle.file.protectedFlag,
                sensitiveFlag = (existing?.sensitiveFlag ?: false) || bundle.file.sensitiveFlag
            )
            files[bundle.fileId] = merged
            bundlesById[bundle.fileId] = bundle
            val updatedTags = bundle.updatedUserTags
            if (updatedTags != null) tagsByFileId[bundle.fileId] = updatedTags
        }
    }

    override suspend fun setFileStateWithFts(fileId: FileId, targetState: String) {
        synchronized(lock) {
            files[fileId] = files[fileId]?.copy(state = targetState) ?: return
        }
    }

    override suspend fun getFile(fileId: FileId): FileRecord? = synchronized(lock) { files[fileId] }

    override suspend fun findActiveByPath(path: String): FileRecord? = synchronized(lock) {
        val target = norm(path)
        files.values.firstOrNull {
            norm(it.physicalPath) == target && (it.state == "active" || it.state == "moved")
        }
    }

    override suspend fun findRelocateCandidates(sizeBytes: Long, limit: Int): List<FileRecord> = synchronized(lock) {
        files.values.filter { it.sizeBytes == sizeBytes && it.state in setOf("missing", "active", "moved") }.take(limit)
    }

    override suspend fun applyRelocateInTx(fileId: FileId, newPath: String, newContentUri: String?, nowMs: Long): Boolean = synchronized(lock) {
        val existing = files[fileId] ?: return false
        val targetNorm = norm(newPath)
        val occupant = files.values.firstOrNull { it.fileId != fileId && norm(it.physicalPath) == targetNorm && (it.state == "active" || it.state == "moved") }
        if (occupant != null) return false
        files[fileId] = existing.copy(
            physicalPath = newPath,
            contentUri = newContentUri ?: existing.contentUri,
            displayName = File(newPath).name
        )
        true
    }

    override suspend fun markMissingInTx(fileId: FileId, nowMs: Long) {
        synchronized(lock) {
            files[fileId] = files[fileId]?.copy(state = "missing") ?: return
        }
    }

    override suspend fun markMovedPairInTx(oldFileId: FileId, newEntryFileIdToDiscard: FileId?, newPath: String, nowMs: Long): Boolean = synchronized(lock) {
        val old = files[oldFileId] ?: return false
        val targetNorm = norm(newPath)
        val occupant = files.values.firstOrNull {
            it.fileId != oldFileId && it.fileId != newEntryFileIdToDiscard &&
                norm(it.physicalPath) == targetNorm && (it.state == "active" || it.state == "moved")
        }
        if (occupant != null) return false
        if (newEntryFileIdToDiscard != null && newEntryFileIdToDiscard != oldFileId) files.remove(newEntryFileIdToDiscard)
        files[oldFileId] = old.copy(physicalPath = newPath, displayName = File(newPath).name, state = "moved")
        true
    }

    override suspend fun listCollapsedByCategory(category: PrimaryCategory?, sourceTag: String?, subCategory: String?, limit: Int, offset: Int): List<CollapsedFileGroup> = emptyList()

    override suspend fun listCopies(contentHash: String?, anchorFileId: FileId?): List<FileCopyItem> = emptyList()

    override suspend fun getMetadataExt(fileId: FileId): MetadataExtData? = null

    override suspend fun listArchiveEntries(fileId: FileId, limit: Int, offset: Int): List<ArchiveEntryData> = emptyList()

    override suspend fun countInRecycleBin(): Int = synchronized(lock) { files.values.count { it.state == "recycled" } }

    override suspend fun acquireFileLocks(actionId: ActionId, fileIds: List<FileId>): List<FileId> {
        synchronized(lock) { locks[actionId] = fileIds }
        return fileIds
    }

    override suspend fun releaseFileLocks(actionId: ActionId) {
        synchronized(lock) { locks.remove(actionId) }
    }
}
