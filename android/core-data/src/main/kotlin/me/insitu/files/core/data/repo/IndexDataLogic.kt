package me.insitu.files.core.data.repo

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.insitu.files.core.data.db.dao.FtsSourceRow
import me.insitu.files.core.domain.search.CjkBigramTokenizer

/** 合法 JSON 字符串数组的编解码与合并（供实体 JSON 列使用，永不产生非法 JSON）。 */
object JsonArrays {
    private val json = Json { isLenient = false }

    fun parse(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val element = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: return emptyList()
        val array = element as? JsonArray ?: return emptyList()
        return array.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.filter { it.isNotBlank() }
    }

    fun encode(items: List<String>): String {
        val distinct = items.filter { it.isNotBlank() }.distinct()
        return JsonArray(distinct.map { JsonPrimitive(it) }).toString()
    }

    /** 自动分类重算时只增不减非冲突辅助标签；手工标签独立存于 user_tags_json。 */
    fun merge(existingJson: String?, incomingJson: String?): String {
        val merged = LinkedHashSet<String>()
        merged.addAll(parse(existingJson))
        merged.addAll(parse(incomingJson))
        return encode(merged.toList())
    }

    fun joinForIndex(rawJson: String?): String = parse(rawJson).distinct().joinToString(" ")
}

/** 多副本折叠、去重选择与 FTS 可见性纯逻辑（无 Android / Room 依赖，便于纯 JVM 单测）。 */
data class CollapseCandidate(
    val fileId: String,
    val contentHash: String?,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val isFavorite: Boolean,
    val isInboxCopy: Boolean,
    val manualOverride: Boolean
)

data class CollapsedGroupResult(
    val representative: CollapseCandidate,
    val groupKey: String,
    val copyCount: Int,
    val wastedBytes: Long
)

object CollapseLogic {
    const val RECENT_DEDUP_WINDOW_MS: Long = 7L * 24L * 60L * 60L * 1000L

    fun groupKey(fileId: String, contentHash: String?): String =
        if (contentHash.isNullOrBlank()) "id:$fileId" else "hash:$contentHash"

    fun wastedBytes(copyCount: Int, sizeBytes: Long): Long =
        if (copyCount <= 1) 0L else (copyCount - 1).toLong() * sizeBytes

    /** 仅 active/moved 且非 PENDING_STABILITY 的行进入 files_fts。 */
    fun isFtsVisible(state: String, parseStatus: String): Boolean =
        state in setOf("active", "moved") && parseStatus != "PENDING_STABILITY"

    /**
     * 代表行优先级：收藏 > manual_override > 收件箱副本 > mtime 新 > file_id 小。
     * content_hash 为空时按 id 独立分组，绝不把不同文件误并。
     */
    val REPRESENTATIVE_ORDER: Comparator<CollapseCandidate> =
        compareBy<CollapseCandidate> { if (it.isFavorite) 0 else 1 }
            .thenBy { if (it.manualOverride) 0 else 1 }
            .thenBy { if (it.isInboxCopy) 0 else 1 }
            .thenByDescending { it.mtimeMs }
            .thenBy { it.fileId }

    fun collapse(candidates: List<CollapseCandidate>): List<CollapsedGroupResult> {
        val grouped = LinkedHashMap<String, MutableList<CollapseCandidate>>()
        for (c in candidates) {
            grouped.getOrPut(groupKey(c.fileId, c.contentHash)) { mutableListOf() }.add(c)
        }
        return grouped.map { (key, members) ->
            val ordered = members.sortedWith(REPRESENTATIVE_ORDER)
            val rep = ordered.first()
            CollapsedGroupResult(
                representative = rep,
                groupKey = key,
                copyCount = ordered.size,
                wastedBytes = wastedBytes(ordered.size, rep.sizeBytes)
            )
        }.sortedWith(compareByDescending<CollapsedGroupResult> { it.representative.mtimeMs }.thenBy { it.groupKey })
    }

    fun canSelectForDedup(
        isFavorite: Boolean,
        protectedFlag: Boolean,
        sensitiveFlag: Boolean,
        mtimeMs: Long,
        nowMs: Long,
        hasActiveLock: Boolean
    ): Boolean {
        if (isFavorite || protectedFlag || sensitiveFlag || hasActiveLock) return false
        return nowMs - mtimeMs >= RECENT_DEDUP_WINDOW_MS
    }

    fun dedupProtectReason(
        isFavorite: Boolean,
        protectedFlag: Boolean,
        sensitiveFlag: Boolean,
        mtimeMs: Long,
        nowMs: Long,
        hasActiveLock: Boolean
    ): String? = when {
        protectedFlag -> "受保护文件（模组/依赖资源），禁止批量去重清理"
        sensitiveFlag -> "敏感文件，禁止批量去重清理"
        isFavorite -> "已收藏文件，默认保留"
        hasActiveLock -> "文件正存在于未终结的待确认操作中"
        nowMs - mtimeMs < RECENT_DEDUP_WINDOW_MS -> "最近 7 天内修改，暂不参与去重清理"
        else -> null
    }

    fun nextContentVersion(
        existingContentHash: String?,
        incomingContentHash: String?,
        existingVersion: Long,
        incomingVersion: Long
    ): Long {
        val incoming = incomingVersion.coerceAtLeast(1L)
        if (existingContentHash != null && incomingContentHash != null && existingContentHash != incomingContentHash) {
            return if (incoming <= existingVersion) existingVersion + 1L else incoming
        }
        return maxOf(existingVersion.coerceAtLeast(1L), incoming)
    }
}

data class FtsTokenRow(
    val fileId: String,
    val title: String,
    val alias: String,
    val pathText: String,
    val bodyText: String,
    val ocrText: String,
    val aiRemark: String,
    val aiTags: String,
    val userTags: String,
    val auxTags: String,
    val innerNames: String,
    val apkMeta: String,
    val sourceText: String
)

/** 单点拼装 files_fts 行（全库唯一入口，杜绝漏字段与漏分词）。 */
object FtsRowBuilder {
    fun build(row: FtsSourceRow): FtsTokenRow {
        val aiTagsText = JsonArrays.joinForIndex(row.aiTagsJson)
        val userTagsText = JsonArrays.joinForIndex(row.userTagsJson)
        val auxTagsText = JsonArrays.joinForIndex(row.auxTagsJson)
        val apkMetaText = listOfNotNull(
            row.apkPackage,
            row.apkLabel,
            row.apkVersionName
        ).joinToString(" ")
        val sourceText = listOfNotNull(
            row.sourceTag,
            row.primaryCategory,
            row.subCategory,
            row.hostAppDesc
        ).joinToString(" ")
        return FtsTokenRow(
            fileId = row.fileId,
            title = CjkBigramTokenizer.tokenizeForIndex(row.displayName),
            alias = CjkBigramTokenizer.tokenizeForIndex(row.alias.orEmpty()),
            pathText = CjkBigramTokenizer.tokenizeForIndex(row.physicalPath),
            bodyText = CjkBigramTokenizer.tokenizeForIndex(row.bodyText.orEmpty()),
            ocrText = CjkBigramTokenizer.tokenizeForIndex(row.ocrText.orEmpty()),
            aiRemark = CjkBigramTokenizer.tokenizeForIndex(row.aiRemark.orEmpty()),
            aiTags = CjkBigramTokenizer.tokenizeForIndex(aiTagsText),
            userTags = CjkBigramTokenizer.tokenizeForIndex(userTagsText),
            auxTags = CjkBigramTokenizer.tokenizeForIndex(auxTagsText),
            innerNames = CjkBigramTokenizer.tokenizeForIndex(row.innerNames.orEmpty()),
            apkMeta = CjkBigramTokenizer.tokenizeForIndex(apkMetaText),
            sourceText = CjkBigramTokenizer.tokenizeForIndex(sourceText)
        )
    }
}

data class FtsSearchSpec(
    val matchExpr: String,
    val sql: String,
    val args: Array<Any?>
)

/** FTS5 查询 SQL 拼装（不含 LIKE，MATCH 命中倒排索引，bm25 权重列序与 files_fts 声明列序一致）。 */
object FtsQuerySql {
    const val SEARCH_SQL: String =
        "SELECT f.file_id AS fileId, f.physical_path AS physicalPath, f.display_name AS displayName, " +
            "f.size_bytes AS sizeBytes, f.mtime_ms AS mtimeMs, " +
            "bm25(files_fts, 0.0, 3.0, 3.0, 0.5, 1.0, 1.0, 1.5, 2.0, 2.0, 2.0, 2.0, 2.0, 1.0) AS rankScore, " +
            "snippet(files_fts, 4, '[', ']', '…', 24) AS bodySnippet " +
            "FROM files_fts " +
            "JOIN files f ON f.file_id = files_fts.file_id " +
            "WHERE files_fts MATCH ? " +
            "AND f.state IN ('active', 'moved') " +
            "AND NOT EXISTS (SELECT 1 FROM recycle_bin rb WHERE rb.file_id = f.file_id AND rb.state = 'IN_BIN') " +
            "ORDER BY rankScore ASC, f.mtime_ms DESC LIMIT ? OFFSET ?"

    const val COLLAPSED_SEARCH_SQL: String =
        "WITH matched AS (" +
            " SELECT f.file_id AS fileId, f.content_hash AS contentHash, f.physical_path AS physicalPath," +
            " f.display_name AS displayName, f.size_bytes AS sizeBytes, f.mtime_ms AS mtimeMs," +
            " f.source_tag AS sourceTag, f.is_favorite AS isFavorite, f.protected_flag AS protectedFlag," +
            " f.sensitive_flag AS sensitiveFlag, vc.primary_category AS primaryCategory," +
            " vc.sub_category AS subCategory, vc.manual_override AS manualOverride," +
            " bm25(files_fts, 0.0, 3.0, 3.0, 0.5, 1.0, 1.0, 1.5, 2.0, 2.0, 2.0, 2.0, 2.0, 1.0) AS rankScore," +
            " CASE WHEN f.content_hash IS NULL OR f.content_hash = '' THEN 'id:' || f.file_id ELSE 'hash:' || f.content_hash END AS groupKey" +
            " FROM files_fts JOIN files f ON f.file_id = files_fts.file_id" +
            " JOIN virtual_classifications vc ON vc.file_id = f.file_id" +
            " WHERE files_fts MATCH ? AND f.state IN ('active', 'moved')" +
            " AND NOT EXISTS (SELECT 1 FROM recycle_bin rb WHERE rb.file_id = f.file_id AND rb.state = 'IN_BIN')" +
            "), all_counts AS (" +
            " SELECT CASE WHEN f.content_hash IS NULL OR f.content_hash = '' THEN 'id:' || f.file_id ELSE 'hash:' || f.content_hash END AS groupKey," +
            " COUNT(*) AS fullCopyCount FROM files f WHERE f.state IN ('active', 'moved') AND f.content_hash IS NOT NULL AND f.content_hash <> '' GROUP BY groupKey" +
            "), ranked AS (" +
            " SELECT m.*, COALESCE(c.fullCopyCount, 1) AS copyCount," +
            " (COALESCE(c.fullCopyCount, 1) - 1) * m.sizeBytes AS wastedBytes," +
            " ROW_NUMBER() OVER (PARTITION BY m.groupKey ORDER BY m.rankScore ASC, m.isFavorite DESC, m.mtimeMs DESC, m.fileId ASC) AS rn" +
            " FROM matched m LEFT JOIN all_counts c ON c.groupKey = m.groupKey" +
            ") SELECT fileId AS representativeFileId, contentHash, groupKey, primaryCategory, subCategory," +
            " displayName, physicalPath AS representativePath, sizeBytes, copyCount, wastedBytes," +
            " mtimeMs, sourceTag, protectedFlag, sensitiveFlag, isFavorite, rankScore" +
            " FROM ranked WHERE rn = 1 ORDER BY rankScore ASC, mtimeMs DESC LIMIT ? OFFSET ?"

    fun buildSearchSpec(rawQuery: String, limit: Int, offset: Int, collapsed: Boolean = false): FtsSearchSpec? {
        val matchExpr = CjkBigramTokenizer.buildMatchQuery(rawQuery) ?: return null
        val safeLimit = limit.coerceAtLeast(0)
        val safeOffset = offset.coerceAtLeast(0)
        return FtsSearchSpec(
            matchExpr = matchExpr,
            sql = if (collapsed) COLLAPSED_SEARCH_SQL else SEARCH_SQL,
            args = arrayOf<Any?>(matchExpr, safeLimit, safeOffset)
        )
    }
}
