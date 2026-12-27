package me.insitu.files.core.domain.repo

import me.insitu.files.core.domain.model.ActionId
import me.insitu.files.core.domain.model.ArchiveEntryData
import me.insitu.files.core.domain.model.CollapsedFileGroup
import me.insitu.files.core.domain.model.FileCopyItem
import me.insitu.files.core.domain.model.FileId
import me.insitu.files.core.domain.model.FileIndexBundle
import me.insitu.files.core.domain.model.FileRecord
import me.insitu.files.core.domain.model.MetadataExtData
import me.insitu.files.core.domain.model.PrimaryCategory

interface IndexRepository {
    suspend fun upsertFileBundle(bundle: FileIndexBundle)

    /** 批量入库默认实现：保持所有 fake/mock 仓储源码兼容，真实仓储在单事务内提交整批。 */
    suspend fun upsertFileBundlesBatch(bundles: List<FileIndexBundle>) {
        for (b in bundles) upsertFileBundle(b)
    }

    /** 批量读取已有主分类（fileId -> primaryCategory.wire），默认空表。 */
    suspend fun listPrimaryCategoriesByFileIds(fileIds: Collection<String>): Map<String, String> = emptyMap()

    suspend fun setFileStateWithFts(fileId: FileId, targetState: String)
    suspend fun getFile(fileId: FileId): FileRecord?
    suspend fun findActiveByPath(path: String): FileRecord?
    suspend fun findRelocateCandidates(sizeBytes: Long, limit: Int): List<FileRecord>
    suspend fun applyRelocateInTx(fileId: FileId, newPath: String, newContentUri: String?, nowMs: Long): Boolean
    suspend fun markMissingInTx(fileId: FileId, nowMs: Long)
    suspend fun markMovedPairInTx(oldFileId: FileId, newEntryFileIdToDiscard: FileId?, newPath: String, nowMs: Long): Boolean
    suspend fun listCollapsedByCategory(
        category: PrimaryCategory?,
        sourceTag: String?,
        subCategory: String?,
        limit: Int,
        offset: Int
    ): List<CollapsedFileGroup>
    suspend fun listCopies(contentHash: String?, anchorFileId: FileId?): List<FileCopyItem>
    suspend fun getMetadataExt(fileId: FileId): MetadataExtData?
    suspend fun listArchiveEntries(fileId: FileId, limit: Int, offset: Int): List<ArchiveEntryData>
    suspend fun countInRecycleBin(): Int
    suspend fun acquireFileLocks(actionId: ActionId, fileIds: List<FileId>): List<FileId>
    suspend fun releaseFileLocks(actionId: ActionId)
}
