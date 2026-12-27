package me.insitu.files.core.domain.chat

import me.insitu.files.core.domain.model.FileId

data class ValidatedCitations(
    val cleanedText: String,
    val validFileIds: List<FileId>,
    val removedInvalidIds: List<FileId>,
    val absoluteClaimCorrected: Boolean,
    val fallbackToPureCards: Boolean,
    val notice: String? = null
)

interface CitationGuard {
    fun sanitize(replyText: String, allowedIds: Set<FileId>, anyToolResultTruncated: Boolean, toolResultCount: Long?): ValidatedCitations
}

/** 防幻觉引用后置校验器：剔除不在本地真实检索结果中的 [file:xxx] 引用并给出提示。 */
open class CitationValidator : CitationGuard {
    private val citationRegex = Regex("\\[file:([A-Za-z0-9_\\-]{1,64})\\]")
    private val absolutePhrases = listOf("只有这些文件", "只有这些", "全部就这些", "仅有以上", "仅此这些", "没有其他文件了", "就这些了")

    override fun sanitize(
        replyText: String,
        allowedIds: Set<FileId>,
        anyToolResultTruncated: Boolean,
        toolResultCount: Long?
    ): ValidatedCitations {
        val foundRefs = citationRegex.findAll(replyText).map { it.groupValues[1] }.toList()
        val valid = foundRefs.filter { it in allowedIds }.distinct()
        val invalid = foundRefs.filter { it !in allowedIds }.distinct()

        var cleaned = replyText.replace(citationRegex) { m ->
            if (m.groupValues[1] in allowedIds) m.value else ""
        }.replace(Regex("[ \\t]{2,}"), " ").replace(Regex(" *\\n *"), "\n").trim()

        var absoluteCorrected = false
        if (anyToolResultTruncated) {
            for (phrase in absolutePhrases) {
                if (phrase in cleaned) {
                    cleaned = cleaned.replace(phrase, "部分匹配结果（还有更多未全部展示）")
                    absoluteCorrected = true
                }
            }
        }

        val strippedMeaningless = cleaned.trim(' ', '\n', '。', '，', ':', '：').length < 2
        val fallback = foundRefs.isNotEmpty() && valid.isEmpty() && strippedMeaningless
        if (fallback) cleaned = "以下为本地检索结果："

        val notice = when {
            invalid.isNotEmpty() -> "已剔除 ${invalid.size} 个未在本次检索结果中核实的文件引用，请以本地文件卡片为准"
            absoluteCorrected -> "结果列表已截断，已修正「仅这些」绝对表述"
            else -> null
        }

        return ValidatedCitations(
            cleanedText = cleaned,
            validFileIds = valid,
            removedInvalidIds = invalid,
            absoluteClaimCorrected = absoluteCorrected,
            fallbackToPureCards = fallback,
            notice = notice
        )
    }

    fun sanitize(replyText: String, allowedIds: Set<FileId>): ValidatedCitations =
        sanitize(replyText, allowedIds, anyToolResultTruncated = false, toolResultCount = null)

    fun validate(
        replyText: String,
        allowedIds: Set<FileId>,
        anyToolResultTruncated: Boolean = false,
        toolResultCount: Long? = null
    ): ValidatedCitations = sanitize(replyText, allowedIds, anyToolResultTruncated, toolResultCount)
}

class DefaultCitationGuard : CitationValidator()
