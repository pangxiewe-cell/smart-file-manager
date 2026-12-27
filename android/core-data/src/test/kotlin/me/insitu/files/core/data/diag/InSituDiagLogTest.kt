package me.insitu.files.core.data.diag

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 纯本地诊断日志单测：RingBuffer 上限、自动脱敏、滚动文件截断、导出报告与清空。
 */
class InSituDiagLogTest {

    @TempDir
    lateinit var tempDir: File

    private fun logFile(): File = File(tempDir, "logs/insitu_diag.log")

    @Test
    fun `diag log masks secrets writes file exports report and clears`() {
        InSituDiagLog.init(tempDir)
        InSituDiagLog.clear()

        InSituDiagLog.info("APP", "扫描启动 sources=2")
        InSituDiagLog.error(
            "DB",
            "数据库失败 api_key=sk-live-secret-123456 password: p@ssw0rd Bearer abc.def.ghi",
            IllegalStateException("boom token=secret-value")
        )

        val entries = InSituDiagLog.entries.value
        assertEquals(2, entries.size)
        assertEquals("INFO", entries[0].level)
        assertEquals("ERROR", entries[1].level)
        assertEquals("DB", entries[1].tag)
        assertTrue(entries[1].errorSummary.orEmpty().contains("IllegalStateException"))
        assertTrue(entries[1].stackSummary.orEmpty().isNotBlank())

        val report = InSituDiagLog.exportReport("device: test-phone\nAndroid 15")
        assertTrue(report.contains("原位 · InSitu 诊断报告"))
        assertTrue(report.contains("device: test-phone"))
        assertTrue(report.contains("扫描启动 sources=2"))
        assertTrue(report.contains("数据库失败"))
        assertTrue(report.contains("IllegalStateException"))
        assertFalse(report.contains("sk-live-secret-123456"))
        assertFalse(report.contains("p@ssw0rd"))
        assertFalse(report.contains("abc.def.ghi"))
        assertFalse(report.contains("secret-value"))
        assertTrue(report.contains("***"))

        InSituDiagLog.flushIo()
        val file = logFile()
        assertTrue(file.isFile, "diagnostic log file should be created")
        val fileText = file.readText(Charsets.UTF_8)
        assertTrue(fileText.contains("扫描启动 sources=2"))
        assertFalse(fileText.contains("sk-live-secret-123456"))
        assertFalse(fileText.contains("p@ssw0rd"))

        InSituDiagLog.clear()
        assertTrue(InSituDiagLog.entries.value.isEmpty())
        assertEquals("", file.readText(Charsets.UTF_8))
    }

    @Test
    fun `diag log ring buffer caps at 300 entries and rolling file truncates above 512kb`() {
        InSituDiagLog.init(tempDir)
        InSituDiagLog.clear()

        val payload = "x".repeat(600)
        repeat(1_400) { index ->
            InSituDiagLog.log("INFO", "APP", "$index:$payload")
        }

        val entries = InSituDiagLog.entries.value
        assertEquals(InSituDiagLog.MAX_ENTRIES, entries.size)
        assertTrue(entries.last().message.startsWith("1399:"))
        assertFalse(entries.any { it.message.startsWith("0:") })

        InSituDiagLog.flushIo()
        val file = logFile()
        assertTrue(file.isFile)
        assertTrue(
            file.length() <= InSituDiagLog.MAX_FILE_BYTES,
            "log file must be truncated to <= 512KB, actual=${file.length()}"
        )
        assertTrue(file.length() > 0L)
        val text = file.readText(Charsets.UTF_8)
        assertTrue(text.contains("1399:"), "tail of rolling log should keep the latest entries")
        assertFalse(text.contains("0:$payload"), "oldest entries should be dropped after rolling")

        InSituDiagLog.clear()
    }
}
