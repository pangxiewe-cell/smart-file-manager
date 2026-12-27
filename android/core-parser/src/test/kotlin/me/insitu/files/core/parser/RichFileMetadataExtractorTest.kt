package me.insitu.files.core.parser

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** 纯 JVM 单测：路径链、文本摘要与真实临时 ZIP 中央目录预览（不触碰 Android 媒体/EXIF 分支）。 */
class RichFileMetadataExtractorTest {

    @TempDir
    lateinit var tempDir: File

    private val extractor = RichFileMetadataExtractor()

    @Test
    fun `path context skips storage emulated root and keeps last parent directories`() {
        val parent = File(tempDir, "storage/emulated/0/课程/高数")
        parent.mkdirs()
        val file = File(parent, "notes.md").apply { writeText("微积分复习", Charsets.UTF_8) }

        val result = extractor.extract(file, file.name, "md")

        assertEquals("课程/高数", result.dimensions["path_context"])
        assertTrue(result.summaryText.contains("路径:课程/高数"), result.summaryText)
        assertFalse(result.summaryText.contains("\n"))
        assertFalse(result.summaryText.contains("emulated"))
    }

    @Test
    fun `existing snippet takes priority and is flattened to single line`() {
        val file = File(tempDir, "plain.txt").apply { writeText("磁盘上的内容不应覆盖已有摘要", Charsets.UTF_8) }
        val result = extractor.extract(file, file.name, "txt", existingSnippet = "  微积分\n期末\t复习  ")

        assertEquals("微积分 期末 复习", result.dimensions["snippet"])
        assertTrue(result.summaryText.contains("摘要:微积分 期末 复习"))
    }

    @Test
    fun `text file reads first 2KB utf-8 and binary NUL content is skipped`() {
        val txt = File(tempDir, "notes.txt").apply { writeText("第一章 极限与连续\n" + "a".repeat(4000), Charsets.UTF_8) }
        val txtResult = extractor.extract(txt, txt.name, "txt")
        assertTrue(txtResult.dimensions["snippet"]!!.startsWith("第一章 极限与连续"), txtResult.summaryText)
        assertTrue(txtResult.dimensions["snippet"]!!.length <= 160)

        val binaryTxt = File(tempDir, "fake.txt").apply { writeBytes(byteArrayOf(0x41, 0x00, 0x42, 0x43)) }
        val binResult = extractor.extract(binaryTxt, binaryTxt.name, "txt")
        assertFalse(binResult.dimensions.containsKey("snippet"), binResult.summaryText)
    }

    @Test
    fun `real temp zip central directory lists up to 15 files ignoring directories and macosx`() {
        val zipFile = File(tempDir, "archive.zip")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("empty_dir/"))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("__MACOSX/._论文.pdf"))
            zos.write("junk".toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("docs/论文.pdf"))
            zos.write("pdf-body".toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("实验数据.xlsx"))
            zos.write("xlsx-body".toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            for (i in 1..20) {
                zos.putNextEntry(ZipEntry("extra_$i.txt"))
                zos.write(i.toString().toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }

        val result = extractor.extract(zipFile, zipFile.name, "zip")
        val zipDim = result.dimensions["zip_entries"].orEmpty()

        assertTrue(zipDim.contains("论文.pdf"), zipDim)
        assertTrue(zipDim.contains("实验数据.xlsx"), zipDim)
        assertFalse(zipDim.contains("__MACOSX"), zipDim)
        assertFalse(zipDim.contains("empty_dir"), zipDim)
        assertEquals(15, zipDim.split(", ").size, zipDim)
        assertTrue(result.summaryText.contains("压缩包内含:"), result.summaryText)

        // 损坏的 zip 也必须安全降级、绝不抛异常
        val broken = File(tempDir, "broken.zip").apply { writeText("not a zip file") }
        val brokenResult = extractor.extract(broken, broken.name, "zip")
        assertFalse(brokenResult.dimensions.containsKey("zip_entries"))
        assertTrue(brokenResult.summaryText.isNotBlank())
    }

    @Test
    fun `maxSummaryChars caps summary length and blank file still has path dimension`() {
        val f = File(tempDir, "课程/高数/a.zip").apply { parentFile!!.mkdirs() }
        val result = extractor.extract(f, f.name, "zip", maxSummaryChars = 12)
        assertEquals(12, result.summaryText.length)
        assertTrue(result.dimensions.containsKey("path_context"))
    }
}
