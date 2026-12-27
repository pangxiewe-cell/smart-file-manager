package me.insitu.files.core.domain.chat

import me.insitu.files.core.domain.model.FileId
import me.insitu.files.core.domain.model.WorkingSetItem

data class WorkingSetSnapshot(
    val turnIndex: Int,
    val items: List<WorkingSetItem>,
    val lastSingleFileId: FileId?,
    val lastMentionedIdsInAssistantReply: List<FileId>,
    val userMentionedFileIds: List<FileId> = emptyList()
)

sealed interface ReferenceResolution {
    data class Resolved(
        val fileIds: List<FileId>,
        val explanation: String,
        val matchedByLlmOnly: Boolean = false
    ) : ReferenceResolution

    data class NeedsUserChoice(val candidates: List<FileBrief>, val reason: String) : ReferenceResolution
}

interface WorkingSetResolver {
    fun resolve(input: String, recentWorkingSets: List<WorkingSetSnapshot>): ReferenceResolution?
    fun bindOrdinalForModelRequestedIndex(indexOneBased: Int, currentSet: WorkingSetSnapshot): FileId?
}

open class DefaultWorkingSetResolver : WorkingSetResolver {

    override fun resolve(input: String, recentWorkingSets: List<WorkingSetSnapshot>): ReferenceResolution? {
        val sets = recentWorkingSets.take(3).sortedByDescending { it.turnIndex }
        val current = sets.firstOrNull()

        val ordinalMatches = ORDINAL_REGEX.findAll(input).toList()
        val hasExclude = "除了" in input || "除外" in input || "除开" in input
        val allKeyword = "全部" in input || "所有" in input || "它们" in input || ("都" in input && ("移动" in input || "删" in input || "移" in input))
        if (ordinalMatches.isNotEmpty() || (allKeyword && current != null && current.items.isNotEmpty())) {
            if (current == null || current.items.isEmpty()) {
                return ReferenceResolution.NeedsUserChoice(emptyList(), "当前会话还没有可引用的检索结果集，请先检索或点选文件")
            }
            if (allKeyword || hasExclude) {
                val excludedOrdinals = ordinalMatches.mapNotNull { parseChineseOrArabicNumber(it.groupValues[1]) }
                    .filter { it in 1..current.items.size }.toSet()
                val picked = if (excludedOrdinals.isEmpty()) current.items else current.items.filter { it.ordinal !in excludedOrdinals }
                if (picked.isEmpty()) return ReferenceResolution.NeedsUserChoice(emptyList(), "排除后没有剩余文件可操作")
                return ReferenceResolution.Resolved(picked.map { it.fileId }, "工作集全部 ${picked.size} 项（已排除序号 $excludedOrdinals）")
            }
            val ordinals = ordinalMatches.mapNotNull { parseChineseOrArabicNumber(it.groupValues[1]) }.distinct()
            if (ordinals.isEmpty()) return null
            val invalid = ordinals.filter { it !in 1..current.items.size }
            if (invalid.isNotEmpty()) {
                return ReferenceResolution.NeedsUserChoice(
                    candidates = emptyList(),
                    reason = "序号 ${invalid.joinToString(",")} 超出当前工作集范围（共 ${current.items.size} 项），请重新选择"
                )
            }
            val picked = ordinals.mapNotNull { ord -> current.items.firstOrNull { it.ordinal == ord } }
            return ReferenceResolution.Resolved(picked.map { it.fileId }, "按序号绑定工作集第 ${ordinals.joinToString("、")} 项")
        }

        if ("刚才那个" in input || "上一个" in input || "上一轮那个" in input) {
            val prev = sets.getOrNull(1)
            val candidates = when {
                prev == null -> emptyList()
                prev.lastSingleFileId != null -> listOf(prev.lastSingleFileId)
                prev.items.size == 1 -> listOf(prev.items.first().fileId)
                else -> prev.items.map { it.fileId }
            }
            if (candidates.size == 1) return ReferenceResolution.Resolved(candidates, "绑定上一轮唯一提及文件")
            if (candidates.isEmpty()) return null
            return ReferenceResolution.NeedsUserChoice(emptyList(), "上一轮涉及多个文件，请点选「刚才那个」具体指哪一个")
        }

        if (Regex("它(?!们)|这个文件|那个文件|这份文件|该文件").containsMatchIn(input)) {
            val lastSingle = current?.lastSingleFileId ?: sets.firstOrNull { it.lastSingleFileId != null }?.lastSingleFileId
            if (lastSingle != null) {
                val mentioned = sets.firstOrNull { it.turnIndex == current?.turnIndex }?.lastMentionedIdsInAssistantReply.orEmpty()
                if (mentioned.size <= 1) return ReferenceResolution.Resolved(listOf(lastSingle), "绑定最近唯一提及实体")
            }
            val curItems = current?.items.orEmpty()
            if (curItems.size == 1) return ReferenceResolution.Resolved(listOf(curItems.first().fileId), "当前工作集仅 1 项，按唯一项绑定")
            if (curItems.isNotEmpty()) {
                return ReferenceResolution.NeedsUserChoice(emptyList(), "当前存在多个候选文件，「它/这个」指代不明确，请点选具体文件")
            }
            return null
        }
        return null
    }

    override fun bindOrdinalForModelRequestedIndex(indexOneBased: Int, currentSet: WorkingSetSnapshot): FileId? =
        currentSet.items.firstOrNull { it.ordinal == indexOneBased }?.fileId

    private fun parseChineseOrArabicNumber(raw: String): Int? {
        raw.toIntOrNull()?.let { return it }
        val digits = mapOf('一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
        if (raw.length == 1) return digits[raw[0]]
        if (raw == "十") return 10
        if (raw.startsWith("十")) return 10 + (digits[raw.getOrNull(1)] ?: 0)
        if (raw.endsWith("十")) return (digits[raw.first()] ?: return null) * 10
        if (raw.contains('十')) {
            val parts = raw.split('十')
            if (parts.size == 2) return (digits[parts[0].firstOrNull()] ?: 1) * 10 + (digits[parts[1].firstOrNull()] ?: 0)
        }
        return null
    }

    companion object {
        val ORDINAL_REGEX = Regex("第\\s*([一二两三四五六七八九十\\d]{1,4})\\s*(?:个|项|条|号)?")
    }
}
