package me.insitu.files.core.domain

import kotlinx.coroutines.runBlocking
import me.insitu.files.core.domain.model.PrimaryCategory
import me.insitu.files.core.domain.parser.BencodeParser
import me.insitu.files.core.domain.parser.ExtractRequest
import me.insitu.files.core.domain.parser.OoxmlExtractor
import me.insitu.files.core.domain.parser.ProbeResult
import me.insitu.files.core.domain.search.CjkBigramTokenizer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class T5BencodeOoxmlCjkTest {

    private val parser = BencodeParser()

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    private fun sha1Hex(b: ByteArray) = MessageDigest.getInstance("SHA-1").digest(b).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun bStr(s: String): ByteArray = bStr(s.toByteArray(Charsets.UTF_8))
    private fun bStr(b: ByteArray): ByteArray = "${b.size}:".toByteArray(Charsets.US_ASCII) + b
    private fun bInt(v: Long): ByteArray = "i${v}e".toByteArray(Charsets.US_ASCII)
    private fun bList(items: List<ByteArray>): ByteArray = byteArrayOf('l'.code.toByte()) + items.fold(ByteArray(0)) { a, b -> a + b } + byteArrayOf('e'.code.toByte())
    private fun bDict(entries: List<Pair<String, ByteArray>>): ByteArray {
        val sorted = entries.sortedBy { it.first.toByteArray(Charsets.ISO_8859_1).joinToString("") { b -> "%03d".format(b.toInt() and 0xFF) } }
        return byteArrayOf('d'.code.toByte()) + sorted.fold(ByteArray(0)) { a, (k, v) -> a + bStr(k) + v } + byteArrayOf('e'.code.toByte())
    }

    @Test
    fun `known single file vector info hash matches exact slice and announce url never exposed`() {
        val hex = "64383a616e6e6f756e636531363a687474703a2f2f747261636b65722f61343a696e666f64363a6c656e677468693565343a6e616d65383a746573742e7478746565"
        val raw = hexToBytes(hex)
        val res = parser.parse(raw, "test.torrent")
        assertTrue(res.success, "Expected parse success, got ${res.errorMessage}")
        val meta = res.metadata!!
        assertEquals("test.txt", meta.name)
        assertEquals(5L, meta.totalBytes)
        assertEquals("e7b43e531e2312e940b271bb90f10d0f35e2df92", meta.infoHashSha1Hex)
        assertTrue(meta.hasAnnounce)
        assertEquals(1, meta.files.size)
        assertFalse(meta.toString().contains("tracker"))

        // 领域输出对象及其字符串表示绝不包含 announce URL 内容
        val exported = mapOf("name" to meta.name, "hash" to meta.infoHashSha1Hex, "files" to meta.files.map { it.innerPath })
        assertFalse(exported.toString().contains("http://"))
        assertFalse(exported.toString().contains("tracker"))
    }

    @Test
    fun `multi file torrent sanitizes dot-dot and nested separators and computes exact sha1 of info slice`() {
        val innerF1 = bList(listOf(bStr(".."), bStr("正常目录"), bStr("中文文档.pdf")))
        val innerF2 = bList(listOf(bStr("sub\\deep"), bStr(".."), bStr("图.png")))
        val files = bList(listOf(
            bDict(listOf("length" to bInt(1_000), "path" to innerF1)),
            bDict(listOf("length" to bInt(2_000), "path" to innerF2))
        ))
        val infoSlice = bDict(listOf(
            "name" to bStr("资料合集"),
            "piece length" to bInt(262144),
            "files" to files,
            "private" to bInt(1)
        ))
        val root = byteArrayOf('d'.code.toByte()) +
            bStr("announce") + bStr("http://tracker.private.example/announce") +
            bStr("info") + infoSlice +
            byteArrayOf('e'.code.toByte())

        val res = parser.parse(root, "合集.torrent")
        assertTrue(res.success, "parse failed: ${res.errorMessage}")
        val meta = res.metadata!!
        assertEquals("资料合集", meta.name)
        assertEquals(3_000L, meta.totalBytes)
        assertEquals(2, meta.fileCount)
        assertEquals(sha1Hex(infoSlice), meta.infoHashSha1Hex)
        assertTrue(meta.isPrivate)
        assertTrue(meta.hasAnnounce)
        for (f in meta.files) {
            assertFalse(f.innerPath.split('/').contains(".."))
            assertFalse(f.innerPath.contains('\\'))
            assertFalse(f.innerPath.contains("http://"))
        }
        assertTrue(meta.files.any { it.innerPath == "正常目录/中文文档.pdf" })
        assertTrue(meta.files.any { it.innerPath.endsWith("图.png") })
        assertFalse(meta.toString().contains("tracker.private.example"))
    }

    @Test
    fun `malformed truncated noncanonical integers and depth over 64 rejected safely`() {
        val cases = listOf(
            "d4:infod6:lengthi5e".toByteArray(), // 截断
            "d4:infod6:lengthi05ee e".toByteArray(), // 前导零
            ("d4:infod6:length" + "i-0e" + "4:name1:aee").toByteArray(), // 负零
            ("d4:infod6:lengthi1e4:name1:aee" + "EXTRA").toByteArray(), // 尾部垃圾
            ("l".repeat(70) + "0:" + "e".repeat(70)).toByteArray(), // 深度 70 > 64
            ("d1:x" + "l".repeat(75) + "e".repeat(75) + "e").toByteArray() // 嵌套深度超 64
        )
        for ((idx, bytes) in cases.withIndex()) {
            val res = parser.parse(bytes, "bad$idx.torrent")
            assertFalse(res.success, "Malformed case $idx must fail safely")
        }
        // 深度恰好 64 以内合法字典可正常处理（根深度 0，63 层包装）
        val okDepth = ("d1:x" + "l".repeat(60) + "0:" + "e".repeat(60) + "e").toByteArray()
        // 根是字典但无 info -> 返回受控失败而非异常崩溃
        val res = parser.parse(okDepth, "depth60.torrent")
        assertFalse(res.success)
        assertTrue(res.errorCode != null)
    }

    private fun zipOf(files: Map<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((path, content) in files) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun `ooxml docx table xlsx shared strings and pptx notes extracted purely`() = runBlocking {
        val wNs = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\""
        val docx = zipOf(mapOf(
            "word/document.xml" to "<w:document $wNs><w:body><w:p><w:r><w:t>季度报销说明</w:t></w:r></w:p><w:tbl><w:tr><w:tc><w:p><w:r><w:t>表格项目甲</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>金额壹佰</w:t></w:r></w:p></w:tc></w:tr></w:tbl></w:body></w:document>"
        ))
        val ext = OoxmlExtractor()
        val docxOut = ext.extract(docx, "报销.docx")
        assertTrue(docxOut.status.name in setOf("OK", "PARTIAL"), "docx status ${docxOut.status} ${docxOut.errorMessage}")
        assertTrue(docxOut.fullTextForIndex.contains("季度报销说明"))
        assertTrue(docxOut.fullTextForIndex.contains("表格项目甲"))
        assertTrue(docxOut.fullTextForIndex.contains("金额壹佰"))

        val xlsx = zipOf(mapOf(
            "xl/sharedStrings.xml" to "<sst><si><t>共享字符串标题</t></si><si><t>差旅发票合计</t></si></sst>",
            "xl/worksheets/sheet1.xml" to "<worksheet><sheetData><row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\" t=\"s\"><v>1</v></c><c r=\"C1\" t=\"inlineStr\"><is><t>内联备注值</t></is></c></row></sheetData></worksheet>"
        ))
        val xlsxOut = ext.extract(xlsx, "表.xlsx")
        assertEquals("OK", xlsxOut.status.name, "xlsx error ${xlsxOut.errorMessage}")
        for (s in listOf("共享字符串标题", "差旅发票合计", "内联备注值")) {
            assertTrue(xlsxOut.fullTextForIndex.contains(s), "xlsx missing $s in ${xlsxOut.fullTextForIndex}")
        }

        val aNs = "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\""
        val pNs = "xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\""
        val pptx = zipOf(mapOf(
            "ppt/slides/slide1.xml" to "<p:sld $pNs $aNs><p:cSld><a:t>第一章节封面标题</a:t></p:cSld></p:sld>",
            "ppt/notesSlides/notesSlide1.xml" to "<p:notes $pNs $aNs><a:t>这里是演讲者备注重点</a:t></p:notes>"
        ))
        val pptxOut = ext.extract(pptx, "演示.pptx")
        assertEquals("OK", pptxOut.status.name, "pptx error ${pptxOut.errorMessage}")
        assertTrue(pptxOut.fullTextForIndex.contains("第一章节封面标题"))
        assertTrue(pptxOut.fullTextForIndex.contains("这里是演讲者备注重点"))

        // 走 ContentExtractor 接口契约
        val req = ExtractRequest("f1", "报销.docx", docx.size.toLong(), null, ProbeResult("OOXML", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "504b0304", false, false, PrimaryCategory.DOCUMENT, true, false)) { docx.inputStream() }
        val contractOut = ext.extract(req)
        assertTrue(contractOut.fullTextForIndex.contains("表格项目甲"))

        // 纯 JVM 源码无 java.awt 引用
        assertFalse(OoxmlExtractor::class.java.declaredMethods.any { it.toString().contains("java.awt") })
    }

    @Test
    fun `cjk bigram index and query match precisely and fts special chars escaped`() {
        val tokenizer = CjkBigramTokenizer
        val indexed = tokenizer.tokenizeForIndex("2026年报销发票汇总.pdf")
        val tokens = indexed.split(" ")
        assertTrue(tokens.contains("发票"))
        assertEquals(tokens.indexOf("发票") + 1, tokens.indexOf("票汇"), "Bigrams must be position-adjacent before unigram tail")

        assertEquals("\"发票\"", tokenizer.buildMatchQuery("发票"))
        assertEquals("\"发票 票报 报销\"", tokenizer.buildMatchQuery("发票报销"))
        assertEquals("\"发票\" NOT (\"测试\")", tokenizer.buildMatchQuery("发票 -测试"))
        assertEquals(null, tokenizer.buildMatchQuery("-测试"))
        assertEquals(null, tokenizer.buildMatchQuery("   "))

        val trickyQueries = listOf(
            "\"发票\"", "发票* NEAR 报销", "-发票", "NEAR/3", "报告\" OR \"1", "发票 (报销)* -\"-\""
        )
        for (q in trickyQueries) {
            val expr = tokenizer.buildMatchQuery(q) ?: continue
            // 移除所有双引号字面量后，剩余只能有 AND / NOT / 括号 / 空白
            val outsideQuotes = expr.replace(Regex("\"(?:[^\"]|\"\")*\""), " ")
            val stripped = outsideQuotes.replace("AND", "").replace("NOT", "").replace("(", "").replace(")", "").replace(Regex("\\s+"), "")
            assertEquals("", stripped, "Unsafe FTS5 bare syntax leaked for query '$q': expr='$expr' outside='$outsideQuotes'")
            // 引号本身必须成对
            assertEquals(0, expr.count { it == '"' } % 2, "Unbalanced quotes in $expr")
        }
    }
}
