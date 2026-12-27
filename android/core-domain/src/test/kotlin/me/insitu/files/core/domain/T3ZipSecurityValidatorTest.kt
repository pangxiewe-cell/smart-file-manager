package me.insitu.files.core.domain

import me.insitu.files.core.domain.security.ExtractionLimits
import me.insitu.files.core.domain.security.ZipSafetyInput
import me.insitu.files.core.domain.security.ZipSafetyValidator
import me.insitu.files.core.domain.security.ZipSecurityValidator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class T3ZipSecurityValidatorTest {

    private val validator = ZipSecurityValidator()

    private fun entry(name: String, size: Long = 1024, compressed: Long = 512, dir: Boolean = false, mode: Int? = null) =
        ZipSafetyInput(name, size, compressed, dir, mode)

    @Test
    fun `zip slip absolute traversal and windows backslash paths all blocked`() {
        val attacks = listOf(
            "../evil.txt",
            "/etc/passwd",
            "a/../../b",
            "..\\..\\x",
            "a\\..\\..\\escape.dll",
            "C:\\Windows\\system32\\cmd.exe",
            "D:evil.txt",
            "//server/share/payload",
            "normal/./../../outside",
            "\u0000hidden",
            "con.txt"
        )
        for (name in attacks) {
            val report = validator.validateArchive(listOf(entry(name)), "/target/dir", Long.MAX_VALUE)
            assertFalse(report.isAllowed, "Attack entry should be rejected: $name")
            assertTrue(report.safeEntries.isEmpty(), "Rejected archive must return zero safe entries")
            assertTrue(report.rejectedEntries.isNotEmpty())
            assertNull(ZipSafetyValidator.validateSingleEntry(entry(name), ExtractionLimits()).first)
        }
        // 内部 .. 但不越过根目录可安全规范化
        val internalParent = validator.validateSingleEntry(entry("a/../b.txt"))
        assertEquals(null, internalParent.second)
        assertEquals("b.txt", internalParent.first?.safeRelativePath)
    }

    @Test
    fun `symlink and hardlink special entries rejected`() {
        val symlinkMode = 0xA1FF
        val charDeviceMode = 0x21B6
        val fifoMode = 0x61A4
        for (mode in listOf(symlinkMode, charDeviceMode, fifoMode, 0x6000, 0x2000)) {
            val report = ZipSafetyValidator.validateArchive(listOf(entry("link.sh", 100, 50, mode = mode)), "/t", Long.MAX_VALUE)
            assertFalse(report.isAllowed, "Special mode $mode must be rejected")
            assertEquals("LINK_ENTRY_REJECTED", report.rejectedEntries.first().reasonCode)
        }
    }

    @Test
    fun `compression ratio over 100x and total uncompressed cap and space precheck block`() {
        // 100MB 原始 / 512KB 压缩 ≈ 200x
        val bombRatio = ZipSafetyValidator.validateArchive(
            listOf(entry("bomb.bin", 100L * 1024 * 1024, 512L * 1024)), "/t", Long.MAX_VALUE
        )
        assertFalse(bombRatio.isAllowed)
        assertTrue(bombRatio.rejectedEntries.any { it.reasonCode == "ZIP_BOMB_RATIO" })

        // 单文件超阈值
        val tooBigSingle = ZipSafetyValidator.validateArchive(
            listOf(entry("huge.bin", 3L * 1024 * 1024 * 1024, 1024)), "/t", Long.MAX_VALUE
        )
        assertFalse(tooBigSingle.isAllowed)
        assertEquals("SINGLE_FILE_TOO_LARGE", tooBigSingle.rejectedEntries.first().reasonCode)

        // 总展开体积超上限（自定义 100MB 上限，两个 60MB 文件）
        val limits = ExtractionLimits(maxTotalUncompressedBytes = 100L * 1024 * 1024, maxCompressionRatio = 10_000.0)
        val totalExceeded = ZipSafetyValidator.validateArchive(
            listOf(entry("a.bin", 60L * 1024 * 1024, 50L * 1024 * 1024), entry("b.bin", 60L * 1024 * 1024, 50L * 1024 * 1024)),
            "/t", Long.MAX_VALUE, limits
        )
        assertFalse(totalExceeded.isAllowed)
        assertEquals("TOTAL_SIZE_LIMIT", totalExceeded.rejectedEntries.first().reasonCode)

        // 可用空间 < 预估 x 1.1
        val spaceShort = ZipSafetyValidator.validateArchive(
            listOf(entry("normal.bin", 10_000L, 5_000L)), "/t", availableFreeBytes = 10_500L
        )
        assertFalse(spaceShort.isAllowed)
        assertEquals("INSUFFICIENT_SPACE", spaceShort.rejectedEntries.first().reasonCode)
        assertEquals(11_000L, spaceShort.requiredFreeBytes)
    }

    @Test
    fun `normal multi-level chinese and utf8 entries pass with zero false positives`() {
        val entries = listOf(
            entry("文档资料/", 0, 0, dir = true),
            entry("文档资料/2026年度/报销发票汇总.pdf", 204_800, 180_000),
            entry("文档资料/说明书/使用指南（中文）.txt", 12_000, 4_000),
            entry("photos/旅行 2026/IMG_0001.JPG", 3_500_000, 3_200_000),
            entry("a/./b/../c/normal.txt", 4096, 1024)
        )
        val report = validator.validateArchive(entries, "/storage/emulated/0/Download/解压目录", 100L * 1024 * 1024)
        assertTrue(report.isAllowed, "Normal archive rejected: ${report.rejectedEntries}")
        assertEquals(5, report.safeEntries.size)
        assertTrue(report.safeEntries.any { it.safeRelativePath == "文档资料/2026年度/报销发票汇总.pdf" })
        assertTrue(report.safeEntries.any { it.safeRelativePath == "a/c/normal.txt" })
    }
}
