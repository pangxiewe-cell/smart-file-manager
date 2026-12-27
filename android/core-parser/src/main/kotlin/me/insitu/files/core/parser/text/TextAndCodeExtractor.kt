package me.insitu.files.core.parser.text

import me.insitu.files.core.domain.model.ContentSegmentData
import me.insitu.files.core.domain.model.ParseStatus
import me.insitu.files.core.domain.parser.ContentExtractor
import me.insitu.files.core.domain.parser.ExtractRequest
import me.insitu.files.core.domain.parser.ExtractResult
import me.insitu.files.core.domain.parser.ProbeResult
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * 纯文本 / 代码 / Markdown / JSON / YAML / CSV / 日志提取器。
 * 自动编码探测（UTF-8 / UTF-8 BOM / UTF-16 LE / UTF-16 BE / GBK / GB18030），
 * 1MB 截断标记 + NUL 字节二进制伪装拦截；零 Android 依赖、零联网。
 */
class TextAndCodeExtractor : ContentExtractor {

    override val extractorId: String = "text_code_encoding_probe"
    override val parserVersion: Int = 1

    data class DecodedText(val text: String, val charset: String)

    companion object {
        const val MAX_TEXT_READ_BYTES: Int = 1_048_576
        const val SEGMENT_CHARS: Int = 4_000
        const val TRUNCATION_MARKER: String = "\n[TRUNCATED: 仅索引前 1MB 内容]"

        private const val CODE_EXTS = "kt,kts,java,py,js,ts,tsx,jsx,c,cpp,h,hpp,go,rb,php,sh,bat,ps1,sql,gradle,protobuf"
        private val CODE_EXT_SET: Set<String> = CODE_EXTS.split(',').toSet()
        private val TEXT_EXT_SET: Set<String> = setOf(
            "txt", "md", "markdown", "csv", "tsv", "json", "jsonl", "xml", "yaml", "yml",
            "log", "html", "htm", "css", "ini", "toml", "conf", "cfg", "properties", "mcmeta", "srt", "vtt"
        ) + CODE_EXT_SET

        private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        private val UTF16LE_BOM = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        private val UTF16BE_BOM = byteArrayOf(0xFE.toByte(), 0xFF.toByte())

        private val GBK: Charset = Charset.forName("GBK")
        private val GB18030: Charset = Charset.forName("GB18030")

        fun supportsExtension(extension: String): Boolean =
            extension.trimStart('.').lowercase(Locale.ROOT) in TEXT_EXT_SET

        fun detectEncoding(bytes: ByteArray): String = decode(bytes).charset

        /** 严格解码；遇非法序列返回 null，保证编码探测不误判。 */
        fun decode(bytes: ByteArray): DecodedText {
            if (bytes.isEmpty()) return DecodedText("", "UTF-8")
            if (bytes.size >= 3 && bytes[0] == UTF8_BOM[0] && bytes[1] == UTF8_BOM[1] && bytes[2] == UTF8_BOM[2]) {
                tryDecode(bytes.copyOfRange(3, bytes.size), Charsets.UTF_8)?.let { return DecodedText(it, "UTF-8 BOM") }
            }
            if (bytes.size >= 2 && bytes[0] == UTF16LE_BOM[0] && bytes[1] == UTF16LE_BOM[1]) {
                tryDecode(bytes.copyOfRange(2, bytes.size), Charsets.UTF_16LE)?.let { return DecodedText(it, "UTF-16LE") }
            }
            if (bytes.size >= 2 && bytes[0] == UTF16BE_BOM[0] && bytes[1] == UTF16BE_BOM[1]) {
                tryDecode(bytes.copyOfRange(2, bytes.size), Charsets.UTF_16BE)?.let { return DecodedText(it, "UTF-16BE") }
            }

            val utf16Guess = detectUtf16WithoutBom(bytes)
            if (utf16Guess != null) {
                val cs = if (utf16Guess == "UTF-16LE") Charsets.UTF_16LE else Charsets.UTF_16BE
                tryDecode(bytes, cs)?.takeIf { decoded ->
                    decoded.take(256).none { c -> c.code < 32 && c != '\n' && c != '\r' && c != '\t' }
                }?.let { return DecodedText(it, utf16Guess) }
            }

            tryDecode(bytes, Charsets.UTF_8)?.let { return DecodedText(it, "UTF-8") }
            tryDecode(bytes, GBK)?.let { return DecodedText(it, "GBK") }
            tryDecode(bytes, GB18030)?.let { return DecodedText(it, "GB18030") }
            return DecodedText(String(bytes, Charsets.ISO_8859_1), "ISO-8859-1")
        }

        private fun detectUtf16WithoutBom(bytes: ByteArray): String? {
            val sampleLen = minOf(bytes.size, 512)
            if (sampleLen < 4 || sampleLen % 2 != 0) return null
            var evenNul = 0
            var oddNul = 0
            for (i in 0 until sampleLen) {
                if (bytes[i] == 0.toByte()) {
                    if (i % 2 == 0) evenNul++ else oddNul++
                }
            }
            val half = sampleLen / 2
            val minNuls = maxOf(2, (half * 0.20).toInt())
            return when {
                oddNul >= minNuls && evenNul <= half * 0.05 -> "UTF-16LE"
                evenNul >= minNuls && oddNul <= half * 0.05 -> "UTF-16BE"
                else -> null
            }
        }

        private fun tryDecode(bytes: ByteArray, charset: Charset): String? = try {
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }

        fun readBounded(input: InputStream, limitBytes: Int): Pair<ByteArray, Boolean> {
            val out = ByteArrayOutputStream(minOf(limitBytes, 64 * 1024))
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (total <= limitBytes) {
                val n = input.read(buf, 0, minOf(buf.size, limitBytes - total + 1))
                if (n < 0) break
                if (total + n > limitBytes) {
                    out.write(buf, 0, limitBytes - total)
                    return out.toByteArray() to true
                }
                out.write(buf, 0, n)
                total += n
            }
            return out.toByteArray() to false
        }

        private fun segmentKind(ext: String): String = when (ext) {
            "md", "markdown" -> "MARKDOWN"
            "json", "jsonl" -> "JSON"
            "yaml", "yml" -> "YAML"
            "csv", "tsv" -> "CSV"
            "log" -> "LOG"
            in CODE_EXT_SET -> "CODE"
            else -> "TEXT"
        }

        fun extractText(bytes: ByteArray, displayName: String, maxChars: Int = 500_000): ExtractResult {
            val ext = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val decoded = decode(bytes)
            val charset = decoded.charset

            // NUL 字节二进制伪装拦截：UTF-16 的 NUL 属于正常编码结构，其余编码出现 NUL 即拒绝。
            val isUtf16 = charset.startsWith("UTF-16")
            val nulCount = bytes.take(minOf(bytes.size, 8_192)).count { it == 0.toByte() }
            if (!isUtf16 && nulCount > 0) {
                return ExtractResult(
                    status = ParseStatus.IGNORED,
                    segments = emptyList(),
                    fullTextForIndex = "",
                    truncated = false,
                    needsOcr = false,
                    errorCode = "BINARY_DISGUISED_AS_TEXT",
                    errorMessage = "文本扩展名文件内容含 NUL 字节，疑似二进制伪装"
                )
            }

            val normalized = decoded.text.replace("\r\n", "\n").replace('\r', '\n')
            val controlChars = normalized.take(8_192).count { c ->
                (c.code < 32 && c != '\n' && c != '\r' && c != '\t') || c == '\uFFFD'
            }
            if (controlChars > maxOf(4, normalized.take(8_192).length / 10)) {
                return ExtractResult(
                    status = ParseStatus.IGNORED,
                    segments = emptyList(),
                    fullTextForIndex = "",
                    truncated = false,
                    needsOcr = false,
                    errorCode = "BINARY_DISGUISED_AS_TEXT",
                    errorMessage = "文本扩展名文件含大量不可打印控制字符"
                )
            }

            val cleanLines = normalized.lineSequence().map { it.trimEnd() }.toList()
            if (cleanLines.isEmpty() || cleanLines.all { it.isBlank() }) {
                return ExtractResult(
                    status = ParseStatus.EMPTY,
                    segments = emptyList(),
                    fullTextForIndex = "",
                    truncated = false,
                    needsOcr = false,
                    errorCode = "TEXT_EMPTY",
                    errorMessage = "文本内容为空"
                )
            }

            val kind = segmentKind(ext)
            val segments = mutableListOf<ContentSegmentData>()
            val sb = StringBuilder()
            fun flushSegment() {
                val text = sb.toString().trim()
                if (text.isNotEmpty()) segments.add(ContentSegmentData(segments.size, null, null, kind, text))
                sb.setLength(0)
            }
            for (line in cleanLines) {
                if (sb.isNotEmpty() && sb.length + line.length + 1 > SEGMENT_CHARS) flushSegment()
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(line)
            }
            flushSegment()

            val limit = maxChars.coerceAtLeast(1)
            val joined = segments.joinToString("\n") { it.normalizedText }
            val truncatedByChars = joined.length > limit || bytes.size > MAX_TEXT_READ_BYTES
            var full = joined.take(limit)
            if (truncatedByChars) full += TRUNCATION_MARKER
            return ExtractResult(
                status = if (truncatedByChars) ParseStatus.PARTIAL else ParseStatus.OK,
                segments = segments,
                fullTextForIndex = full,
                truncated = truncatedByChars,
                needsOcr = false,
                errorCode = null,
                errorMessage = null,
                parserVersion = 1
            )
        }
    }

    override fun supports(probe: ProbeResult, extension: String): Boolean {
        val ext = extension.trimStart('.').lowercase(Locale.ROOT)
        if (probe.detectedFormat in setOf(
                "ZIP", "APK_ZIP", "APKS_ZIP", "XAPK_ZIP", "JAR_ZIP", "OOXML", "RAR4", "RAR5",
                "7Z", "TAR", "GZIP", "PDF", "PNG", "JPEG", "WEBP", "GIF", "AVIF", "MP4", "M4A",
                "OLE2", "ELF", "GGUF", "ONNX", "TTF", "OTF", "TORRENT"
            )
        ) return false
        return probe.detectedFormat == "TEXT" || supportsExtension(ext)
    }

    override suspend fun extract(request: ExtractRequest): ExtractResult = try {
        val (bytes, truncatedByBytes) = request.openStream().use {
            readBounded(it, minOf(request.maxBytesToRead.toInt().coerceAtLeast(1), MAX_TEXT_READ_BYTES))
        }
        val result = extractText(bytes, request.displayName, request.maxChars)
        if (truncatedByBytes) {
            result.copy(
                status = ParseStatus.PARTIAL,
                truncated = true,
                fullTextForIndex = if (result.fullTextForIndex.endsWith(TRUNCATION_MARKER)) {
                    result.fullTextForIndex
                } else result.fullTextForIndex + TRUNCATION_MARKER
            )
        } else result
    } catch (e: Exception) {
        ExtractResult(
            status = ParseStatus.FAILED,
            segments = emptyList(),
            fullTextForIndex = "",
            truncated = false,
            needsOcr = false,
            errorCode = "TEXT_READ_FAILED",
            errorMessage = e.message
        )
    }
}
