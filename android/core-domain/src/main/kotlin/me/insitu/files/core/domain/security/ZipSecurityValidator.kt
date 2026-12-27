package me.insitu.files.core.domain.security

import me.insitu.files.core.domain.parser.ZipEntryPlan
import java.io.File
import java.math.BigInteger

data class ZipSafetyInput(
    val rawName: String,
    val uncompressedSize: Long,
    val compressedSize: Long,
    val isDirectory: Boolean,
    val unixModeBits: Int? = null
)

data class ExtractionLimits(
    val maxEntries: Int = 50_000,
    val maxTotalUncompressedBytes: Long = 4L * 1024L * 1024L * 1024L,
    val maxSingleFileBytes: Long = 2L * 1024L * 1024L * 1024L,
    val maxCompressionRatio: Double = 100.0,
    val minBytesForRatioCheck: Long = 1L * 1024L * 1024L,
    val requiredSpaceFactor: Double = 1.1,
    val maxSegmentUtf8Bytes: Int = 255,
    val maxRelativePathBytes: Int = 1024
)

data class ZipRejection(val rawName: String, val reasonCode: String, val reason: String)

data class ZipSafetyReport(
    val isAllowed: Boolean,
    val safeEntries: List<ZipEntryPlan>,
    val rejectedEntries: List<ZipRejection>,
    val totalUncompressedBytes: Long,
    val requiredFreeBytes: Long,
    val compressionRatio: Double
)

object ZipSafetyValidator {

    private val windowsReservedNames: Set<String> =
        (setOf("con", "prn", "aux", "nul") +
            (1..9).flatMap { listOf("com$it", "lpt$it") }).toSet()
    private val illegalNameChars = setOf('<', '>', ':', '"', '|', '?', '*')

    fun validateSingleEntry(entry: ZipSafetyInput, limits: ExtractionLimits = ExtractionLimits()): Pair<ZipEntryPlan?, ZipRejection?> {
        val raw = entry.rawName
        if (raw.isEmpty() || raw.length > 2048) {
            return null to ZipRejection(raw.take(80), "PATH_EMPTY_OR_TOO_LONG", "路径为空或超过长度上限")
        }
        if (raw.indexOf('\u0000') >= 0) {
            return null to ZipRejection(raw.take(80), "NUL_BYTE", "包含 NUL 控制字符")
        }
        if (raw.any { it.code < 32 && it != '\r' && it != '\n' && it != '\t' }) {
            return null to ZipRejection(raw.take(80), "CONTROL_CHAR", "包含非法控制字符")
        }
        val normalizedSlash = raw.replace('\\', '/')
        if (normalizedSlash.startsWith('/') || normalizedSlash.startsWith("//")) {
            return null to ZipRejection(raw.take(80), "ABSOLUTE_PATH", "拒绝绝对路径或 UNC 路径条目")
        }
        if (Regex("^[A-Za-z]:").containsMatchIn(normalizedSlash)) {
            return null to ZipRejection(raw.take(80), "DRIVE_LETTER", "拒绝含 Windows 盘符的条目")
        }

        val mode = entry.unixModeBits
        if (mode != null) {
            val fileType = mode and 0xF000
            if (fileType in setOf(0xA000, 0x6000, 0x2000, 0x0100, 0x1000)) {
                return null to ZipRejection(raw.take(80), "LINK_ENTRY_REJECTED", "拒绝符号链接/硬链接等特殊文件条目")
            }
        }

        val segments = normalizedSlash.split('/')
        val stack = ArrayDeque<String>()
        for (seg in segments) {
            when (seg) {
                "", "." -> Unit
                ".." -> {
                    if (stack.isEmpty()) {
                        return null to ZipRejection(raw.take(80), "ZIP_SLIP_ESCAPE", "路径穿越 .. 越过目标目录边界")
                    }
                    stack.removeLast()
                }
                else -> {
                    if (illegalNameChars.any { seg.contains(it) } || seg.endsWith(' ') || seg.endsWith('.')) {
                        return null to ZipRejection(raw.take(80), "ILLEGAL_FILENAME", "文件名含跨文件系统非法字符或尾部空格/点")
                    }
                    val baseName = seg.substringBefore('.').lowercase()
                    if (baseName in windowsReservedNames) {
                        return null to ZipRejection(raw.take(80), "RESERVED_NAME", "命中系统保留文件名")
                    }
                    if (seg.toByteArray(Charsets.UTF_8).size > limits.maxSegmentUtf8Bytes) {
                        return null to ZipRejection(raw.take(80), "SEGMENT_TOO_LONG", "单段文件名超过 255 UTF-8 字节")
                    }
                    stack.addLast(seg)
                }
            }
        }
        if (stack.isEmpty() && !entry.isDirectory) {
            return null to ZipRejection(raw.take(80), "PATH_NORMALIZED_EMPTY", "规范化后路径为空")
        }
        val safeRel = stack.joinToString("/")
        if (safeRel.toByteArray(Charsets.UTF_8).size > limits.maxRelativePathBytes) {
            return null to ZipRejection(raw.take(80), "RELATIVE_PATH_TOO_LONG", "相对路径超过 1024 字节")
        }

        val safeCheckBase = File("/insitu_zip_root_check")
        val resolved = File(safeCheckBase, safeRel).canonicalPath
        val baseCanonical = safeCheckBase.canonicalPath
        if (resolved != baseCanonical && !resolved.startsWith(baseCanonical + File.separator)) {
            return null to ZipRejection(raw.take(80), "CANONICAL_PATH_ESCAPE", "规范化真实路径越出目标根")
        }

        if (entry.uncompressedSize < 0 || entry.compressedSize < 0) {
            return null to ZipRejection(raw.take(80), "NEGATIVE_SIZE", "条目大小不能为负")
        }
        if (!entry.isDirectory && entry.uncompressedSize > limits.maxSingleFileBytes) {
            return null to ZipRejection(raw.take(80), "SINGLE_FILE_TOO_LARGE", "单文件解压后超过上限")
        }
        if (!entry.isDirectory && entry.uncompressedSize >= limits.minBytesForRatioCheck) {
            val ratio = entry.uncompressedSize.toDouble() / entry.compressedSize.coerceAtLeast(1L).toDouble()
            if (ratio > limits.maxCompressionRatio) {
                return null to ZipRejection(raw.take(80), "ZIP_BOMB_RATIO", "单条目压缩比超过安全阈值")
            }
        }

        val plan = ZipEntryPlan(
            rawName = raw,
            safeRelativePath = safeRel,
            uncompressedSize = entry.uncompressedSize,
            compressedSize = entry.compressedSize,
            isDirectory = entry.isDirectory
        )
        return plan to null
    }

    fun validateArchive(
        entries: List<ZipSafetyInput>,
        targetDirPath: String,
        availableFreeBytes: Long,
        limits: ExtractionLimits = ExtractionLimits()
    ): ZipSafetyReport {
        val safe = mutableListOf<ZipEntryPlan>()
        val rejected = mutableListOf<ZipRejection>()
        val seenNormalizedPaths = HashSet<String>()

        if (entries.size > limits.maxEntries) {
            return ZipSafetyReport(
                isAllowed = false,
                safeEntries = emptyList(),
                rejectedEntries = listOf(ZipRejection("*", "TOO_MANY_ENTRIES", "压缩包条目数 ${entries.size} 超过上限 ${limits.maxEntries}，拒绝整包解压")),
                totalUncompressedBytes = 0L,
                requiredFreeBytes = 0L,
                compressionRatio = 0.0
            )
        }

        for (entry in entries) {
            val (plan, rejection) = validateSingleEntry(entry, limits)
            if (plan == null || rejection != null) {
                rejected.add(rejection ?: ZipRejection(entry.rawName, "UNKNOWN", "未知校验失败"))
            } else {
                val collisionKey = plan.safeRelativePath.lowercase()
                if (!seenNormalizedPaths.add(collisionKey)) {
                    rejected.add(ZipRejection(entry.rawName, "DUPLICATE_NORMALIZED_PATH", "规范化路径与其他条目冲突"))
                } else {
                    safe.add(plan)
                }
            }
        }

        val totalBig = safe.fold(BigInteger.ZERO) { acc, p -> acc.add(BigInteger.valueOf(p.uncompressedSize)) }
        val maxTotalBig = BigInteger.valueOf(limits.maxTotalUncompressedBytes)
        val totalLong = if (totalBig > maxTotalBig) Long.MAX_VALUE else totalBig.toLong()
        val factorScaled = ((limits.requiredSpaceFactor * 100.0) + 1e-6).toInt()
        val requiredFreeBig = totalBig.multiply(BigInteger.valueOf(factorScaled.toLong())).add(BigInteger.valueOf(99))
            .divide(BigInteger.valueOf(100))
        val requiredFree = if (requiredFreeBig > BigInteger.valueOf(Long.MAX_VALUE)) Long.MAX_VALUE else requiredFreeBig.toLong()

        val totalCompressed = safe.fold(BigInteger.ZERO) { acc, p -> acc.add(BigInteger.valueOf(p.compressedSize)) }
        val ratio = if (totalCompressed.signum() == 0) 1.0 else totalBig.toDouble() / totalCompressed.toDouble()

        val totalOk = totalBig <= maxTotalBig
        val spaceOk = availableFreeBytes >= requiredFree
        val allowed = rejected.isEmpty() && totalOk && spaceOk && safe.isNotEmpty()

        val finalRejections = if (!totalOk && rejected.isEmpty()) {
            rejected.add(ZipRejection("*", "TOTAL_SIZE_LIMIT", "整包解压总大小超过上限 ${limits.maxTotalUncompressedBytes} 字节"))
            rejected.toList()
        } else if (!spaceOk && rejected.isEmpty()) {
            rejected.add(ZipRejection("*", "INSUFFICIENT_SPACE", "可用空间 $availableFreeBytes 小于预检所需 $requiredFree（预估大小 x 1.1）"))
            rejected.toList()
        } else {
            rejected
        }

        return ZipSafetyReport(
            isAllowed = allowed,
            safeEntries = if (allowed) safe else emptyList(),
            rejectedEntries = finalRejections,
            totalUncompressedBytes = totalLong,
            requiredFreeBytes = requiredFree,
            compressionRatio = ratio
        )
    }
}

/** TASK-05A 指定类名入口，委托给同一实现。 */
class ZipSecurityValidator {
    fun validateSingleEntry(entry: ZipSafetyInput, limits: ExtractionLimits = ExtractionLimits()) =
        ZipSafetyValidator.validateSingleEntry(entry, limits)

    fun validateArchive(
        entries: List<ZipSafetyInput>,
        targetDirPath: String = "/target",
        availableFreeBytes: Long = Long.MAX_VALUE,
        limits: ExtractionLimits = ExtractionLimits()
    ): ZipSafetyReport = ZipSafetyValidator.validateArchive(entries, targetDirPath, availableFreeBytes, limits)

    fun validate(
        entries: List<ZipSafetyInput>,
        targetDirPath: String = "/target",
        availableFreeBytes: Long = Long.MAX_VALUE,
        limits: ExtractionLimits = ExtractionLimits()
    ): ZipSafetyReport = validateArchive(entries, targetDirPath, availableFreeBytes, limits)

    companion object {
        @JvmStatic
        fun check(entries: List<ZipSafetyInput>, limits: ExtractionLimits = ExtractionLimits()): ZipSafetyReport =
            ZipSafetyValidator.validateArchive(entries, "/target", Long.MAX_VALUE, limits)
    }
}
