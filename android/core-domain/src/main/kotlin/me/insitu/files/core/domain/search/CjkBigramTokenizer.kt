package me.insitu.files.core.domain.search

import java.text.Normalizer

object CjkBigramTokenizer {

    private fun Int.isHan(): Boolean =
        (this in 0x4E00..0x9FFF) || (this in 0x3400..0x4DBF) ||
            (this in 0xF900..0xFAFF) || (this in 0x20000..0x2A6DF)

    private data class Segment(val isHan: Boolean, val text: String)

    private fun splitSegments(text: String): List<Segment> {
        val segments = mutableListOf<Segment>()
        val current = StringBuilder()
        var currentIsHan: Boolean? = null

        fun flush() {
            val kind = currentIsHan
            if (current.isNotEmpty() && kind != null) {
                segments.add(Segment(kind, current.toString()))
            }
            current.setLength(0)
        }

        for (cp in text.codePoints().toArray()) {
            val ch = cp.toChar()
            val isHan = cp.isHan()
            val isDelimiter = !isHan && (ch.isWhitespace() || ch in "\"()*^")
            if (isDelimiter || (currentIsHan != null && currentIsHan != isHan)) {
                flush()
            }
            if (isDelimiter) {
                currentIsHan = null
            } else {
                current.appendCodePoint(cp)
                currentIsHan = isHan
            }
        }
        flush()
        return segments
    }

    private fun bigrams(chars: List<String>): List<String> =
        (0 until chars.size - 1).map { i -> chars[i] + chars[i + 1] }

    fun tokenizeForIndex(rawText: String): String {
        val normalized = Normalizer.normalize(rawText, Normalizer.Form.NFC)
        val mainTokens = StringBuilder()
        val tailUnigrams = LinkedHashSet<String>()

        for (seg in splitSegments(normalized)) {
            if (seg.isHan) {
                val chars = seg.text.codePoints().toArray().map { String(Character.toChars(it)) }
                if (chars.size == 1) {
                    mainTokens.append(chars[0]).append(' ')
                    tailUnigrams.add(chars[0])
                } else {
                    bigrams(chars).forEach { bg -> mainTokens.append(bg).append(' ') }
                    chars.forEach { tailUnigrams.add(it) }
                }
            } else {
                seg.text.lowercase()
                    .split(Regex("[^a-z0-9_.\\-]+"))
                    .filter { it.isNotBlank() }
                    .forEach { word -> mainTokens.append(word).append(' ') }
            }
        }
        tailUnigrams.forEach { u -> mainTokens.append(u).append(' ') }
        return mainTokens.toString().trim()
    }

    fun tokenize(rawText: String): String = tokenizeForIndex(rawText)

    private fun quoteToken(token: String): String = "\"" + token.replace("\"", "\"\"") + "\""

    private fun quotePhrase(tokens: List<String>): String =
        tokens.joinToString(separator = " ", prefix = "\"", postfix = "\"") { token ->
            token.replace("\"", "\"\"")
        }

    fun buildMatchQuery(rawQuery: String): String? {
        val text = Normalizer.normalize(rawQuery, Normalizer.Form.NFC).trim()
        if (text.isEmpty()) return null
        val positive = mutableListOf<String>()
        val negative = mutableListOf<String>()

        for (rawToken in text.split(Regex("\\s+")).filter { it.isNotBlank() }) {
            val isNegative = rawToken.startsWith("-") && rawToken.length > 1
            val body = if (isNegative) rawToken.drop(1) else rawToken
            for (seg in splitSegments(body)) {
                val expr: String? = if (seg.isHan) {
                    val chars = seg.text.codePoints().toArray().map { String(Character.toChars(it)) }
                    when (chars.size) {
                        1 -> quoteToken(chars[0])
                        else -> quotePhrase(bigrams(chars))
                    }
                } else {
                    val words = seg.text.lowercase()
                        .split(Regex("[^a-z0-9_.\\-]+"))
                        .filter { it.isNotBlank() }
                        .take(8)
                    if (words.isEmpty()) null else words.joinToString(" AND ") { quoteToken(it.take(64)) }
                }
                if (expr != null) {
                    if (isNegative) negative.add(expr) else positive.add(expr)
                }
            }
        }
        if (positive.isEmpty()) return null
        val posExpr = positive.joinToString(" AND ")
        return if (negative.isNotEmpty()) "$posExpr NOT (${negative.joinToString(" OR ")})" else posExpr
    }

    fun buildFtsQuery(rawQuery: String): String? = buildMatchQuery(rawQuery)
}
