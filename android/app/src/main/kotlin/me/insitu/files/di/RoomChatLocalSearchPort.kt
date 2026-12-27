package me.insitu.files.di

import androidx.room.useReaderConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.insitu.files.core.ai.ChatLocalSearchPort
import me.insitu.files.core.ai.LocalSearchResult
import me.insitu.files.core.data.db.FtsIndexStore
import me.insitu.files.core.data.db.FtsSearchHitRow
import me.insitu.files.core.data.db.InSituDatabase
import me.insitu.files.core.data.repo.FtsQuerySql
import me.insitu.files.core.domain.chat.FileBrief
import me.insitu.files.core.domain.chat.LocalSearchFilter
import me.insitu.files.core.domain.model.FileRecord
import me.insitu.files.core.domain.model.VirtualCategory
import me.insitu.files.core.domain.repo.IndexRepository

/**
 * 对话 0-Token 本地快路径的 Room/FTS5 实现：
 * - 有关键词时走 files_fts 原生 MATCH（含中文二元分词），经 IndexRepository.getFile 回查主表；
 * - 无关键词时走 IndexRepository 分类/来源折叠查询，回查代表文件；
 * - 分类、APK 安装态等结构化条件由 virtual_classifications / file_metadata_ext 补齐；
 * - 命中结果页的压缩包内部文件名由 archive_entries 提供 snippet，全程只读，零外发。
 */
class RoomChatLocalSearchPort(
    private val db: InSituDatabase,
    private val indexRepository: IndexRepository
) : ChatLocalSearchPort {

    private val ftsStore = FtsIndexStore()

    override suspend fun search(filter: LocalSearchFilter): LocalSearchResult = withContext(Dispatchers.IO) {
        val safeLimit = filter.limit.coerceIn(0, MAX_LIMIT)
        val safeOffset = filter.offset.coerceAtLeast(0)
        if (safeLimit == 0) return@withContext LocalSearchResult(emptyList(), 0L, false)

        val keyword = filter.keywordQuery?.trim()?.takeIf { it.isNotEmpty() }
        var candidateCapped = false
        val candidates = if (keyword != null) {
            val spec = FtsQuerySql.buildSearchSpec(keyword, FETCH_LIMIT, 0)
            val hits = if (spec != null) {
                db.useReaderConnection { connection -> ftsStore.search(connection, spec) }
            } else {
                db.fileDao().searchVisibleByNameOrPath(keyword, FETCH_LIMIT).map { entity ->
                    FtsSearchHitRow(
                        fileId = entity.fileId,
                        physicalPath = entity.physicalPath,
                        displayName = entity.displayName,
                        sizeBytes = entity.sizeBytes,
                        mtimeMs = entity.mtimeMs,
                        rankScore = 0.0,
                        bodySnippet = ""
                    )
                }
            }
            candidateCapped = hits.size >= FETCH_LIMIT
            hits.mapNotNull { hit ->
                indexRepository.getFile(hit.fileId)?.let { record ->
                    Candidate(record, hit.bodySnippet.takeIf { it.isNotBlank() })
                }
            }
        } else {
            val groups = indexRepository.listCollapsedByCategory(
                category = filter.category,
                sourceTag = filter.sourceTag,
                subCategory = null,
                limit = FETCH_LIMIT,
                offset = 0
            )
            candidateCapped = groups.size >= FETCH_LIMIT
            groups.mapNotNull { group ->
                indexRepository.getFile(group.representativeFileId)?.let { Candidate(it, null) }
            }
        }
        if (candidates.isEmpty()) {
            return@withContext LocalSearchResult(emptyList(), 0L, candidateCapped)
        }

        val ids = candidates.map { it.record.fileId }
        val classifications = db.classificationDao().listByFileIds(ids).associateBy { it.fileId }
        val metadataByFileId = if (filter.apkInstallState != null) {
            ids.associate { id -> id to db.metadataExtDao().getByFileId(id) }
        } else {
            emptyMap()
        }
        val extSet = filter.extFilter.map { it.trimStart('.').lowercase() }.filter { it.isNotEmpty() }.toSet()
        val sourceTagFilter = filter.sourceTag?.trim()?.takeIf { it.isNotEmpty() }
        val categoryWire = filter.category?.wire
        val mtimeAfterMs = filter.mtimeAfterMs
        val mtimeBeforeMs = filter.mtimeBeforeMs
        val minSizeBytes = filter.minSizeBytes
        val maxSizeBytes = filter.maxSizeBytes

        val matched = candidates.asSequence().filter { candidate ->
            val record = candidate.record
            val ext = record.extension.ifBlank { record.displayName.substringAfterLast('.', "") }
                .trimStart('.').lowercase()
            (record.state == "active" || record.state == "moved") &&
                (categoryWire == null ||
                    classifications[record.fileId]?.primaryCategory?.equals(categoryWire, ignoreCase = true) == true) &&
                (sourceTagFilter == null || record.sourceTag.equals(sourceTagFilter, ignoreCase = true)) &&
                (mtimeAfterMs == null || record.mtimeMs >= mtimeAfterMs) &&
                (mtimeBeforeMs == null || record.mtimeMs < mtimeBeforeMs) &&
                (minSizeBytes == null || record.sizeBytes >= minSizeBytes) &&
                (maxSizeBytes == null || record.sizeBytes <= maxSizeBytes) &&
                (extSet.isEmpty() || ext in extSet) &&
                (filter.apkInstallState == null ||
                    metadataByFileId[record.fileId]?.apkInstallState?.equals(filter.apkInstallState, ignoreCase = true) == true)
        }.let { sequence ->
            if (filter.sortMtimeDesc) {
                sequence.sortedByDescending { it.record.mtimeMs }
            } else {
                sequence
            }
        }.toList()

        val page = matched.drop(safeOffset).take(safeLimit)
        val briefs = page.map { candidate ->
            val record = candidate.record
            FileBrief(
                fileId = record.fileId,
                title = record.displayName,
                path = record.physicalPath,
                sizeBytes = record.sizeBytes,
                mtimeMs = record.mtimeMs,
                category = VirtualCategory.fromWire(classifications[record.fileId]?.primaryCategory.orEmpty()),
                sensitiveFlag = record.sensitiveFlag,
                protectedFlag = record.protectedFlag,
                snippet = candidate.snippet ?: archiveEntrySnippet(record.fileId, keyword)
            )
        }
        LocalSearchResult(
            files = briefs,
            totalCount = matched.size.toLong(),
            truncated = candidateCapped || matched.size > safeOffset + page.size
        )
    }

    /** 压缩包内部文件名命中时，为对话卡片提供可读来源提示；无命中返回 null。 */
    private suspend fun archiveEntrySnippet(fileId: String, keyword: String?): String? {
        if (keyword == null) return null
        val entries = db.archiveEntryDao().listByFile(fileId, ARCHIVE_SNIPPET_LIMIT, 0)
        val hit = entries.firstOrNull { it.innerName.contains(keyword, ignoreCase = true) } ?: return null
        return "压缩包内含: ${hit.innerPath}"
    }

    private data class Candidate(
        val record: FileRecord,
        val snippet: String?
    )

    companion object {
        private const val FETCH_LIMIT: Int = 500
        private const val MAX_LIMIT: Int = 100
        private const val ARCHIVE_SNIPPET_LIMIT: Int = 200
    }
}
