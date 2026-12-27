package me.insitu.files.core.domain.privacy

import com.google.re2j.Matcher
import me.insitu.files.core.domain.ai.AiMessage
import me.insitu.files.core.domain.ai.DesensitizeResult

data class DesensitizedText(
    val text: String,
    val countsByType: Map<String, Int>,
    val totalReplacements: Int,
    val truncatedChars: Int
)

class TextDesensitizer {
    private data class Span(val start: Int, val end: Int, val type: DetectorKind, val value: String)

    private enum class DetectorKind(val detectorId: String, val prefix: String, val priority: Int) {
        ID("CN_ID_CARD_18", "ID", 10),
        CARD("BANK_CARD_LUHN", "CARD", 20),
        PHONE("CN_PHONE_11", "PHONE", 30),
        EMAIL("EMAIL", "EMAIL", 40)
    }

    fun desensitize(text: String, maxScanChars: Int = 500_000): String = desensitizeDetailed(text, maxScanChars).text

    fun desensitizeDetailed(text: String, maxScanChars: Int = 500_000): DesensitizedText {
        require(maxScanChars > 0) { "maxScanChars must be positive" }
        val truncated = (text.length - maxScanChars).coerceAtLeast(0)
        val sample = if (truncated > 0) text.substring(0, maxScanChars) else text
        val mapping = LinkedHashMap<DetectorKind, MutableMap<String, String>>()
        val counts = LinkedHashMap<String, Int>()
        val result = replaceSample(sample, mapping, counts)
        return DesensitizedText(result, counts.toMap(), counts.values.sum(), truncated)
    }

    fun desensitize(messages: List<AiMessage>, maxScanChars: Int = 500_000): DesensitizeResult {
        require(maxScanChars > 0) { "maxScanChars must be positive" }
        val mapping = LinkedHashMap<DetectorKind, MutableMap<String, String>>()
        val counts = LinkedHashMap<String, Int>()
        var truncatedTotal = 0L
        val sanitized = messages.map { message ->
            val effectiveLimit = minOf(message.text.length, maxScanChars)
            truncatedTotal += (message.text.length - effectiveLimit).coerceAtLeast(0)
            message.copy(text = replaceSample(message.text.substring(0, effectiveLimit), mapping, counts))
        }
        return DesensitizeResult(sanitized, counts.toMap(), counts.values.sum(), truncatedTotal.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }

    private fun replaceSample(
        sample: String,
        mapping: MutableMap<DetectorKind, MutableMap<String, String>>,
        counts: MutableMap<String, Int>
    ): String {
        val spans = collectSpans(sample)
        if (spans.isEmpty()) return sample

        val counters = mutableMapOf<DetectorKind, Int>()
        for ((type, map) in mapping) counters[type] = map.size
        fun placeholderFor(span: Span): String {
            val map = mapping.getOrPut(span.type) { LinkedHashMap() }
            val existing = map[span.value]
            if (existing != null) return existing
            val next = (counters[span.type] ?: 0) + 1
            counters[span.type] = next
            val placeholder = "[${span.type.prefix}_$next]"
            map[span.value] = placeholder
            return placeholder
        }

        val replacements = spans.map { span -> span to placeholderFor(span) }.toMap()
        val sb = StringBuilder(sample.length)
        var cursor = 0
        for (span in spans) {
            sb.append(sample, cursor, span.start)
            sb.append(replacements.getValue(span))
            counts[span.type.detectorId] = (counts[span.type.detectorId] ?: 0) + 1
            cursor = span.end
        }
        sb.append(sample, cursor, sample.length)
        return sb.toString()
    }

    private fun collectSpans(text: String): List<Span> {
        val candidates = mutableListOf<Span>()
        candidates += findIdSpans(text)
        candidates += findCardSpans(text)
        candidates += findPhoneSpans(text)
        candidates += findEmailSpans(text)

        val selected = mutableListOf<Span>()
        val occupied = BooleanArray(text.length)
        for (span in candidates.sortedWith(compareBy<Span> { it.type.priority }.thenBy { it.start }.thenByDescending { it.end })) {
            var overlap = false
            for (i in span.start until span.end) {
                if (occupied[i]) { overlap = true; break }
            }
            if (!overlap) {
                selected.add(span)
                for (i in span.start until span.end) occupied[i] = true
            }
        }
        return selected.sortedBy { it.start }
    }

    private fun findIdSpans(text: String): List<Span> = buildList {
        val m = PrivacyFirewall.ID_CARD_PATTERN.matcher(text)
        while (m.find()) {
            if (boundaryOk(text, m, allowAdjacentLetter = false)) {
                val value = m.group()
                if (PrivacyFirewall.isValidChineseId18(value)) add(Span(m.start(), m.end(), DetectorKind.ID, value))
            }
        }
    }

    private fun findCardSpans(text: String): List<Span> = buildList {
        val m = PrivacyFirewall.BANK_CARD_PATTERN.matcher(text)
        while (m.find()) {
            if (boundaryOk(text, m, allowAdjacentLetter = true)) {
                val value = m.group()
                if (PrivacyFirewall.isValidLuhn(value)) add(Span(m.start(), m.end(), DetectorKind.CARD, value))
            }
        }
    }

    private fun findPhoneSpans(text: String): List<Span> = buildList {
        val m = PrivacyFirewall.PHONE_PATTERN.matcher(text)
        while (m.find()) {
            if (boundaryOk(text, m, allowAdjacentLetter = true)) {
                add(Span(m.start(), m.end(), DetectorKind.PHONE, m.group()))
            }
        }
    }

    private fun findEmailSpans(text: String): List<Span> = buildList {
        val m: Matcher = PrivacyFirewall.EMAIL_PATTERN.matcher(text)
        while (m.find()) add(Span(m.start(), m.end(), DetectorKind.EMAIL, m.group()))
    }

    private fun boundaryOk(text: String, m: Matcher, allowAdjacentLetter: Boolean): Boolean {
        val s = m.start()
        val e = m.end()
        val beforeOk = s == 0 || !text[s - 1].isDigit() && (allowAdjacentLetter || text[s - 1] !in listOf('X', 'x'))
        val afterOk = e >= text.length || !text[e].isDigit() && (allowAdjacentLetter || text[e] !in listOf('X', 'x'))
        return beforeOk && afterOk
    }
}
