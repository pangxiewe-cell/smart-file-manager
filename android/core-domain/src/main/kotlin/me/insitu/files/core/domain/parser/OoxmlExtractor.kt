package me.insitu.files.core.domain.parser

import me.insitu.files.core.domain.model.ContentSegmentData
import me.insitu.files.core.domain.model.ParseStatus
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants

/**
 * 纯 JVM OOXML 文本提取器（ZipInputStream + JDK StAX，零 java.awt / 零 POI / 零 Android 依赖）。
 * 支持 DOCX 段落与表格、XLSX 共享字符串（sharedStrings）与工作表单元格、PPTX 幻灯片与备注页。
 */
class OoxmlExtractor : ContentExtractor {

    override val extractorId: String = "ooxml_stax"
    override val parserVersion: Int = 1

    override fun supports(probe: ProbeResult, extension: String): Boolean =
        extension.trimStart('.').lowercase() in setOf("docx", "xlsx", "pptx") ||
            probe.detectedFormat.uppercase() == "OOXML"

    override suspend fun extract(request: ExtractRequest): ExtractResult = try {
        val bytes = request.openStream().use { readBounded(it, request.maxBytesToRead) }
        extract(bytes, request.displayName, request.maxChars)
    } catch (e: Exception) {
        ExtractResult(
            status = ParseStatus.CORRUPTED,
            segments = emptyList(),
            fullTextForIndex = "",
            truncated = false,
            needsOcr = false,
            errorCode = "OOXML_PARSE_FAILED",
            errorMessage = e.message
        )
    }

    fun extract(bytes: ByteArray, displayName: String = "doc.docx", maxChars: Int = 500_000): ExtractResult =
        runExtract(bytes, maxChars)

    fun extract(input: InputStream, displayName: String = "doc.docx", maxChars: Int = 500_000): ExtractResult {
        val bytes = input.use { readBounded(it, 64L * 1024L * 1024L) }
        return runExtract(bytes, maxChars)
    }

    private fun runExtract(bytes: ByteArray, maxChars: Int): ExtractResult {
        return try {
            val entryNames = listZipNames(bytes)
            val segments = mutableListOf<ContentSegmentData>()
            var truncated = false
            var seq = 0

            fun appendSeg(kind: String, name: String, pageNo: Int?, rawText: String) {
                val clean = rawText.lineSequence().map { it.trimEnd() }.filter { it.isNotBlank() }.joinToString("\n").trim()
                if (clean.isEmpty()) return
                segments.add(ContentSegmentData(seq++, pageNo, null, kind, clean))
            }

            when {
                entryNames.contains("word/document.xml") -> {
                    val xml = readZipEntry(bytes, "word/document.xml")
                    appendSeg("DOCX", "document", 1, parseDocx(xml))
                }
                entryNames.any { it.startsWith("xl/") } -> {
                    val shared = if (entryNames.contains("xl/sharedStrings.xml")) parseSharedStrings(readZipEntry(bytes, "xl/sharedStrings.xml")) else emptyList()
                    val sheets = entryNames.filter { it.matches(Regex("xl/worksheets/sheet\\d+\\.xml")) }
                        .sortedBy { Regex("\\d+").find(it.substringAfterLast('/'))?.value?.toIntOrNull() ?: 0 }
                    sheets.take(50).forEachIndexed { idx, path ->
                        val raw = parseSheet(readZipEntry(bytes, path), shared)
                        appendSeg("XLSX_SHEET", path, idx + 1, raw)
                    }
                }
                entryNames.any { it.startsWith("ppt/slides/slide") } -> {
                    val slides = entryNames.filter { it.matches(Regex("ppt/slides/slide\\d+\\.xml")) }
                        .sortedBy { Regex("\\d+").find(it.substringAfterLast('/'))?.value?.toIntOrNull() ?: 0 }
                    slides.take(200).forEachIndexed { idx, path ->
                        appendSeg("PPTX_SLIDE", path, idx + 1, parsePresentationXml(readZipEntry(bytes, path)))
                    }
                    val notes = entryNames.filter { it.matches(Regex("ppt/notesSlides/notesSlide\\d+\\.xml")) }
                        .sortedBy { Regex("\\d+").find(it.substringAfterLast('/'))?.value?.toIntOrNull() ?: 0 }
                    notes.take(200).forEachIndexed { idx, path ->
                        appendSeg("PPTX_NOTES", path, idx + 1, parsePresentationXml(readZipEntry(bytes, path)))
                    }
                }
                else -> return ExtractResult(ParseStatus.UNSUPPORTED, emptyList(), "", false, false, errorCode = "NOT_OOXML")
            }

            var full = segments.joinToString("\n") { it.normalizedText }
            if (full.length > maxChars) {
                full = full.substring(0, maxChars)
                truncated = true
            }
            ExtractResult(
                status = if (truncated) ParseStatus.PARTIAL else ParseStatus.OK,
                segments = segments,
                fullTextForIndex = full,
                truncated = truncated,
                needsOcr = false
            )
        } catch (e: Exception) {
            ExtractResult(ParseStatus.CORRUPTED, emptyList(), "", false, false, errorCode = "OOXML_CORRUPTED", errorMessage = e.message)
        }
    }

    private fun listZipNames(bytes: ByteArray): Set<String> {
        val names = mutableSetOf<String>()
        var count = 0
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                if (++count > 20_000) break
                names.add(e.name)
                zis.closeEntry()
            }
        }
        return names
    }

    private fun readZipEntry(bytes: ByteArray, target: String, maxBytes: Int = 16 * 1024 * 1024): ByteArray {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                if (e.name == target) {
                    return readBounded(zis, maxBytes.toLong())
                }
                zis.closeEntry()
            }
        }
        throw IllegalArgumentException("Zip entry not found: $target")
    }

    private fun readBounded(stream: InputStream, limit: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > limit) throw IllegalArgumentException("Entry exceeds size bound")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun newXmlFactory(): XMLInputFactory {
        val f = XMLInputFactory.newFactory()
        runCatching { f.setProperty(XMLInputFactory.SUPPORT_DTD, false) }
        runCatching { f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false) }
        return f
    }

    private fun parseDocx(xml: ByteArray): String {
        val sb = StringBuilder()
        val reader = newXmlFactory().createXMLStreamReader(ByteArrayInputStream(xml))
        var inText = false
        var rowHasCell = false
        try {
            while (reader.hasNext()) {
                when (reader.next()) {
                    XMLStreamConstants.START_ELEMENT -> {
                        when (reader.localName) {
                            "tbl" -> sb.append("\n")
                            "tr" -> { rowHasCell = false; sb.append('\n') }
                            "tc" -> { if (rowHasCell) sb.append('\t'); rowHasCell = true }
                            "p" -> if (sb.isNotEmpty() && sb.last() != '\n' && sb.last() != '\t') sb.append('\n')
                            "t" -> inText = true
                        }
                    }
                    XMLStreamConstants.CHARACTERS -> if (inText) sb.append(reader.text)
                    XMLStreamConstants.END_ELEMENT -> {
                        when (reader.localName) {
                            "t" -> inText = false
                            "p" -> sb.append('\n')
                            "tc" -> Unit
                            "tr" -> sb.append('\n')
                        }
                    }
                }
            }
        } finally {
            reader.close()
        }
        return sb.toString()
    }

    private fun parseSharedStrings(xml: ByteArray): List<String> {
        val strings = mutableListOf<String>()
        val current = StringBuilder()
        val reader = newXmlFactory().createXMLStreamReader(ByteArrayInputStream(xml))
        var inSi = false
        var inT = false
        try {
            while (reader.hasNext()) {
                when (reader.next()) {
                    XMLStreamConstants.START_ELEMENT -> when (reader.localName) {
                        "si" -> { inSi = true; current.setLength(0) }
                        "t" -> if (inSi) inT = true
                    }
                    XMLStreamConstants.CHARACTERS -> if (inT) current.append(reader.text)
                    XMLStreamConstants.END_ELEMENT -> when (reader.localName) {
                        "t" -> inT = false
                        "si" -> { strings.add(current.toString()); inSi = false }
                    }
                }
            }
        } finally {
            reader.close()
        }
        return strings
    }

    private fun parseSheet(xml: ByteArray, sharedStrings: List<String>): String {
        val sb = StringBuilder()
        val reader = newXmlFactory().createXMLStreamReader(ByteArrayInputStream(xml))
        var cellType = ""
        var inV = false
        var inIsT = false
        val cellValue = StringBuilder()
        var rows = 0
        try {
            while (reader.hasNext()) {
                when (reader.next()) {
                    XMLStreamConstants.START_ELEMENT -> when (reader.localName) {
                        "row" -> { rows++; if (rows > 10_000) return sb.toString() }
                        "c" -> {
                            cellType = reader.getAttributeValue(null, "t") ?: ""
                            cellValue.setLength(0)
                        }
                        "v" -> inV = true
                        "t" -> inIsT = true
                    }
                    XMLStreamConstants.CHARACTERS -> if (inV || inIsT) cellValue.append(reader.text)
                    XMLStreamConstants.END_ELEMENT -> when (reader.localName) {
                        "v" -> inV = false
                        "t" -> inIsT = false
                        "c" -> {
                            val rawVal = cellValue.toString().trim()
                            val resolved = when (cellType) {
                                "s" -> rawVal.toIntOrNull()?.let { idx -> sharedStrings.getOrNull(idx) } ?: rawVal
                                "inlineStr" -> cellValue.toString()
                                else -> rawVal
                            }
                            if (resolved.isNotBlank()) sb.append(resolved.replace(Regex("\\s+"), " ")).append('\t')
                        }
                        "row" -> sb.append('\n')
                    }
                }
            }
        } finally {
            reader.close()
        }
        return sb.toString()
    }

    private fun parsePresentationXml(xml: ByteArray): String {
        val sb = StringBuilder()
        val reader = newXmlFactory().createXMLStreamReader(ByteArrayInputStream(xml))
        var inT = false
        try {
            while (reader.hasNext()) {
                when (reader.next()) {
                    XMLStreamConstants.START_ELEMENT -> if (reader.localName == "t") inT = true
                    XMLStreamConstants.CHARACTERS -> if (inT) sb.append(reader.text).append(' ')
                    XMLStreamConstants.END_ELEMENT -> if (reader.localName == "t") {
                        inT = false
                        sb.append('\n')
                    }
                }
            }
        } finally {
            reader.close()
        }
        return sb.toString()
    }
}
