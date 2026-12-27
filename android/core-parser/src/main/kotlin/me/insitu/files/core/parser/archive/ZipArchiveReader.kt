package me.insitu.files.core.parser.archive

import me.insitu.files.core.domain.model.ArchiveEntryData
import me.insitu.files.core.domain.parser.ArchiveExtractionPlan
import me.insitu.files.core.domain.parser.ArchiveListRequest
import me.insitu.files.core.domain.parser.ArchiveListing
import me.insitu.files.core.domain.parser.ArchiveReader
import me.insitu.files.core.domain.security.ExtractionLimits
import me.insitu.files.core.domain.security.ZipSafetyInput
import me.insitu.files.core.domain.security.ZipSafetyReport
import me.insitu.files.core.domain.security.ZipSafetyValidator
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.io.inputstream.ZipInputStream
import net.lingala.zip4j.model.LocalFileHeader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.Charset
import java.util.Locale

/**
 * ZIP4J 只读归档读取器（ZIP64 / UTF-8 + GBK 文件名回退）：
 * - 输出内部目录树与 FTS5 内部文件名索引；
 * - 自动提取模组特征清单（pack.mcmeta / fabric.mod.json / quilt.mod.json / modinfo /
 *   AndroidManifest.xml / manifest.json）；
 * - 单个内部文本或图片流式只读预览，绝不落盘；
 * - 解压计划交由 :core-domain 的 ZipSafetyValidator，本类绝不写目标目录。
 */
class ZipArchiveReader : ArchiveReader {

    data class EntryPreview(
        val innerPath: String,
        val mimeType: String,
        val bytes: ByteArray,
        val truncated: Boolean
    )

    data class ZipTreeNode(
        val path: String,
        val depth: Int,
        val isDir: Boolean,
        val childCount: Int,
        val sizeBytes: Long
    )

    internal data class RawZipEntry(
        val rawName: String,
        val innerPath: String,
        val uncompressedSize: Long,
        val compressedSize: Long,
        val crc32: Long?,
        val isDirectory: Boolean,
        val isEncrypted: Boolean,
        val featureHit: String?
    )

    companion object {
        const val FORMAT_ZIP: String = "ZIP"
        const val MAX_PREVIEW_BYTES: Int = 4 * 1024 * 1024

        /** 模组 / 安装包 / 分包特征清单白名单。 */
        val FEATURE_MANIFESTS: Set<String> = setOf(
            "pack.mcmeta", "pack.png", "fabric.mod.json", "quilt.mod.json",
            "mods.toml", "mcmod.info", "modinfo", "neoforge.mods.toml",
            "AndroidManifest.xml", "manifest.json", "classes.dex", "resources.arsc"
        )

        private val GBK: Charset = Charset.forName("GBK")
        private val UTF8: Charset = Charsets.UTF_8
        private val PREVIEW_TEXT_EXTS = setOf(
            "txt", "md", "json", "xml", "yaml", "yml", "csv", "log", "ini", "toml",
            "mcmeta", "kt", "java", "py", "js", "ts", "html", "css", "properties"
        )
        private val PREVIEW_IMAGE_EXTS = setOf("png", "jpg", "jpeg", "gif", "webp")
        private val PREVIEW_IMAGE_MIMES = mapOf(
            "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
            "gif" to "image/gif", "webp" to "image/webp"
        )

        fun normalizeInnerPath(raw: String): String {
            val parts = ArrayList<String>()
            for (piece in raw.replace('\\', '/').split('/')) {
                when (piece) {
                    "", "." -> Unit
                    ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                    else -> parts.add(piece)
                }
            }
            return parts.joinToString("/").take(2048)
        }

        fun featureHitOf(innerPath: String): String? {
            val name = innerPath.substringAfterLast('/')
            return FEATURE_MANIFESTS.firstOrNull { it.equals(name, ignoreCase = true) }
        }

        private fun looksGarbled(name: String): Boolean =
            name.contains('\uFFFD') || name.contains('?')

        private fun readZipEntries(
            input: InputStream,
            charset: Charset,
            password: CharArray?,
            maxEntries: Int
        ): List<RawZipEntry> {
            val zis = if (password != null) ZipInputStream(input, password, charset) else ZipInputStream(input, charset)
            val result = ArrayList<RawZipEntry>()
            val scratch = ByteArray(4096)
            try {
                while (true) {
                    val header: LocalFileHeader = zis.nextEntry ?: break
                    if (result.size >= maxEntries) break
                    // 若条目使用 data descriptor（flag bit 3），需读完条目体后 zip4j 才会回填 CRC 与大小。
                    if (!header.isDirectory && (!header.isEncrypted || password != null)) {
                        runCatching {
                            while (zis.read(scratch) >= 0) {
                                // drain entry for data descriptor metadata
                            }
                        }
                    }
                    val rawName = header.fileName.orEmpty()
                    val inner = normalizeInnerPath(rawName)
                    val isDir = header.isDirectory || rawName.endsWith('/')
                    result.add(
                        RawZipEntry(
                            rawName = rawName,
                            innerPath = inner,
                            uncompressedSize = header.uncompressedSize.coerceAtLeast(0L),
                            compressedSize = header.compressedSize.coerceAtLeast(0L),
                            crc32 = header.crc.takeIf { it >= 0 },
                            isDirectory = isDir,
                            isEncrypted = header.isEncrypted,
                            featureHit = if (isDir) null else featureHitOf(inner)
                        )
                    )
                }
            } finally {
                runCatching { zis.close() }
            }
            return result
        }
    }

    override fun supportsArchiveExtraction(format: String): Boolean =
        format.uppercase(Locale.ROOT) == FORMAT_ZIP

    override suspend fun listEntries(request: ArchiveListRequest): ArchiveListing {
        val entries = readWithCharsetFallback(request)
        val archiveListing = toListing(entries, request)
        return archiveListing
    }

    /** 纯 JVM 同步入口，供单元测试与索引管线复用。 */
    fun listEntriesSync(request: ArchiveListRequest): ArchiveListing =
        toListing(readWithCharsetFallback(request), request)

    private fun readWithCharsetFallback(request: ArchiveListRequest): List<RawZipEntry> {
        val utf8 = request.openStream().use { readZipEntries(it, UTF8, request.password, request.maxEntries) }
        val garbled = utf8.any { looksGarbled(it.rawName) }
        return if (garbled) {
            runCatching {
                request.openStream().use { readZipEntries(it, GBK, request.password, request.maxEntries) }
            }.getOrDefault(utf8)
        } else utf8
    }

    private fun toListing(entries: List<RawZipEntry>, request: ArchiveListRequest): ArchiveListing {
        val encrypted = entries.any { it.isEncrypted }
        val truncated = entries.size >= request.maxEntries
        val items = entries.map { e ->
            val kind = when {
                e.isDirectory -> "DIR"
                e.featureHit != null -> "FEATURE_MANIFEST"
                else -> "FILE"
            }
            ArchiveEntryData(
                entryKind = kind,
                innerPath = e.innerPath,
                innerName = e.innerPath.substringAfterLast('/'),
                uncompressedSize = e.uncompressedSize,
                compressedSize = e.compressedSize,
                crc32 = e.crc32,
                isDir = e.isDirectory,
                featureHit = e.featureHit
            )
        }
        var total = 0L
        for (e in entries) {
            total = if (e.uncompressedSize > Long.MAX_VALUE - total) Long.MAX_VALUE else total + e.uncompressedSize
        }
        return ArchiveListing(
            format = FORMAT_ZIP,
            entries = items,
            totalCount = entries.size,
            totalUncompressedBytes = total,
            isEncrypted = encrypted,
            unsupportedInP0 = false,
            featureHits = entries.mapNotNull { it.featureHit }.distinct().sorted(),
            truncated = truncated,
            errorCode = if (encrypted && request.password == null) "ZIP_ENCRYPTED_NO_PASSWORD" else null
        )
    }

    /** 构建内部目录树（按路径排序，补齐隐式父目录并输出相对路径、层级与直接子节点数）。 */
    fun directoryTree(request: ArchiveListRequest): List<ZipTreeNode> {
        val entries = readWithCharsetFallback(request)
        val allPaths = LinkedHashSet<String>()
        for (entry in entries) {
            val p = entry.innerPath
            if (p.isEmpty()) continue
            allPaths.add(p)
            var parent = p.substringBeforeLast('/', "")
            while (parent.isNotEmpty()) {
                allPaths.add(parent)
                parent = parent.substringBeforeLast('/', "")
            }
        }
        val paths = allPaths.sorted()
        val directChildren = HashMap<String, Int>()
        for (path in paths) {
            val parent = path.substringBeforeLast('/', "")
            if (parent.isNotEmpty()) directChildren[parent] = (directChildren[parent] ?: 0) + 1
        }
        val sizeByPath = entries.associate { it.innerPath to it.uncompressedSize }
        return paths.map { path ->
            ZipTreeNode(
                path = path,
                depth = if (path.isEmpty()) 0 else path.count { it == '/' },
                isDir = entries.any { it.innerPath == path && it.isDirectory } || directChildren.containsKey(path),
                childCount = directChildren[path] ?: 0,
                sizeBytes = sizeByPath[path] ?: 0L
            )
        }
    }

    /** 通过 ZIP4J ZipFile 读取 ZIP Central Directory（原生支持 ZIP64）。 */
    fun listFromCentralDirectory(
        file: File,
        password: CharArray? = null,
        maxEntries: Int = 100_000
    ): ArchiveListing {
        return try {
        val zipFile = if (password != null) ZipFile(file, password) else ZipFile(file)
        val rawEntries = zipFile.use { zf ->
            zf.fileHeaders.take(maxEntries).map { h ->
                val rawName = h.fileName.orEmpty()
                val inner = normalizeInnerPath(rawName)
                val isDir = h.isDirectory || rawName.endsWith('/')
                RawZipEntry(
                    rawName = rawName,
                    innerPath = inner,
                    uncompressedSize = h.uncompressedSize.coerceAtLeast(0L),
                    compressedSize = h.compressedSize.coerceAtLeast(0L),
                    crc32 = h.crc.takeIf { it >= 0 },
                    isDirectory = isDir,
                    isEncrypted = h.isEncrypted,
                    featureHit = if (isDir) null else featureHitOf(inner)
                )
            }
        }
        val request = ArchiveListRequest(
            fileId = file.name,
            fileSizeBytes = file.length(),
            displayName = file.name,
            maxEntries = maxEntries,
            password = password,
            openStream = { ByteArrayInputStream(ByteArray(0)) }
        )
        if (rawEntries.any { looksGarbled(it.rawName) }) {
            val gbkEntries = decodeCentralDirectoryWithGbk(file, maxEntries)
            if (gbkEntries.isNotEmpty()) return toListing(gbkEntries, request)
        }
        toListing(rawEntries, request)
    } catch (e: Exception) {
        ArchiveListing(
            format = FORMAT_ZIP,
            entries = emptyList(),
            totalCount = 0,
            totalUncompressedBytes = 0L,
            isEncrypted = false,
            unsupportedInP0 = false,
            featureHits = emptyList(),
            truncated = false,
            errorCode = "ZIP_CENTRAL_DIRECTORY_FAILED"
        )
        }
    }

    /**
     * GBK 文件名回退：zip4j 默认按 UTF-8 / GPBF 标志解码 CD 条目名，
     * 对未设置 UTF-8 标志的国产压缩软件 GBK 文件名，直接按 CD 原始字节以 GBK 还原。
     */
    private fun decodeCentralDirectoryWithGbk(file: File, maxEntries: Int): List<RawZipEntry> {
        val bytes = file.readBytes()
        val eocdPos = findEocdSignature(bytes) ?: return emptyList()
        var cdOffset = u32(bytes, eocdPos + 16).toLong()
        var cdSize = u32(bytes, eocdPos + 12).toLong()
        if (cdOffset == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL) {
            val zip64EocdPos = findZip64EocdSignature(bytes, eocdPos) ?: return emptyList()
            cdOffset = u64(bytes, zip64EocdPos + 48)
            cdSize = u64(bytes, zip64EocdPos + 40)
        }
        var pos = cdOffset.toInt()
        val end = (cdOffset + cdSize).toInt().coerceAtMost(bytes.size)
        val result = ArrayList<RawZipEntry>()
        while (pos + 46 <= end && result.size < maxEntries) {
            if (u32(bytes, pos) != 0x02014B50L) break
            val flags = u16(bytes, pos + 8)
            val method = u16(bytes, pos + 10)
            val crc = u32(bytes, pos + 16)
            val compSize = u32(bytes, pos + 20)
            val uncompSize = u32(bytes, pos + 24)
            val nameLen = u16(bytes, pos + 28)
            val extraLen = u16(bytes, pos + 30)
            val commentLen = u16(bytes, pos + 32)
            val nameStart = pos + 46
            if (nameStart + nameLen > bytes.size) break
            val charset = if ((flags and 0x800) != 0) UTF8 else GBK
            val rawName = String(bytes, nameStart, nameLen, charset)
            val inner = normalizeInnerPath(rawName)
            val isDir = rawName.endsWith('/')
            result.add(
                RawZipEntry(
                    rawName = rawName,
                    innerPath = inner,
                    uncompressedSize = uncompSize,
                    compressedSize = compSize,
                    crc32 = crc.takeIf { it >= 0 },
                    isDirectory = isDir,
                    isEncrypted = (flags and 0x1) != 0 || method == 99,
                    featureHit = if (isDir) null else featureHitOf(inner)
                )
            )
            pos = nameStart + nameLen + extraLen + commentLen
        }
        return result
    }

    private fun findEocdSignature(bytes: ByteArray): Int? {
        val minPos = maxOf(0, bytes.size - 66_057)
        for (i in bytes.size - 22 downTo minPos) {
            if (u32(bytes, i) == 0x06054B50L) return i
        }
        return null
    }

    private fun findZip64EocdSignature(bytes: ByteArray, eocdPos: Int): Int? {
        val locator = eocdPos - 20
        if (locator < 0 || u32(bytes, locator) != 0x07064B50L) return null
        val zip64Pos = u64(bytes, locator + 8).toInt()
        return zip64Pos.takeIf { it >= 0 && it + 56 <= bytes.size && u32(bytes, it) == 0x06064B50L }
    }

    private fun u16(bytes: ByteArray, off: Int): Int =
        ((bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt() and 0xFF) shl 8))

    private fun u32(bytes: ByteArray, off: Int): Long =
        (bytes[off].toLong() and 0xFF) or
            ((bytes[off + 1].toLong() and 0xFF) shl 8) or
            ((bytes[off + 2].toLong() and 0xFF) shl 16) or
            ((bytes[off + 3].toLong() and 0xFF) shl 24)

    private fun u64(bytes: ByteArray, off: Int): Long =
        (u32(bytes, off) and 0xFFFFFFFFL) or ((u32(bytes, off + 4) and 0xFFFFFFFFL) shl 32)

    override fun openEntryStream(request: ArchiveListRequest, innerPath: String): InputStream {
        val target = normalizeInnerPath(innerPath)
        val charset = UTF8
        val input = request.openStream()
        val zis = ZipInputStream(
            input,
            if (request.password != null) request.password else null,
            charset
        )
        try {
            while (true) {
                val header: LocalFileHeader = zis.nextEntry ?: break
                if (normalizeInnerPath(header.fileName.orEmpty()) == target) {
                    if (header.isEncrypted && request.password == null) {
                        runCatching { zis.close() }
                        throw IllegalStateException("ZIP_ENTRY_ENCRYPTED: $target")
                    }
                    return BoundedEntryInputStream(zis, MAX_PREVIEW_BYTES.toLong())
                }
            }
        } catch (e: Exception) {
            runCatching { zis.close() }
            throw e
        }
        throw NoSuchElementException("ZIP_ENTRY_NOT_FOUND: $target")
    }

    /** 单个内部文本/图片流式只读预览（不落盘、禁止二进制伪装文本）。 */
    fun previewEntry(request: ArchiveListRequest, innerPath: String, maxBytes: Int = MAX_PREVIEW_BYTES): EntryPreview? {
        val target = normalizeInnerPath(innerPath)
        val ext = target.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val isText = ext in PREVIEW_TEXT_EXTS
        val isImage = ext in PREVIEW_IMAGE_EXTS
        if (!isText && !isImage) return null

        openEntryStream(request, target).use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var truncated = false
            while (true) {
                val room = maxBytes - out.size()
                if (room <= 0) { truncated = true; break }
                val n = stream.read(buf, 0, minOf(buf.size, room))
                if (n < 0) break
                out.write(buf, 0, n)
            }
            val bytes = out.toByteArray()
            if (isText && bytes.take(minOf(bytes.size, 4_096)).any { it == 0.toByte() }) return null
            val mime = if (isImage) PREVIEW_IMAGE_MIMES.getValue(ext) else "text/plain; charset=utf-8"
            return EntryPreview(target, mime, bytes, truncated)
        }
    }

    override suspend fun buildExtractionPlan(
        request: ArchiveListRequest,
        targetDirCanonicalPath: String,
        limits: ExtractionLimits
    ): Pair<ArchiveExtractionPlan, ZipSafetyReport> {
        val entries = readWithCharsetFallback(request)
        val safetyInputs = entries.map { e ->
            ZipSafetyInput(
                rawName = e.rawName,
                uncompressedSize = e.uncompressedSize,
                compressedSize = e.compressedSize,
                isDirectory = e.isDirectory,
                unixModeBits = null
            )
        }
        val report = ZipSafetyValidator.validateArchive(
            entries = safetyInputs,
            targetDirPath = targetDirCanonicalPath,
            availableFreeBytes = Long.MAX_VALUE,
            limits = limits
        )
        val plan = ArchiveExtractionPlan(
            validEntryCount = if (report.isAllowed) report.safeEntries.size else 0,
            safeEntries = if (report.isAllowed) report.safeEntries else emptyList(),
            skippedEntries = report.rejectedEntries.map { it.rawName to it.reasonCode },
            totalUncompressedBytes = report.totalUncompressedBytes,
            requiredFreeBytes = report.requiredFreeBytes,
            compressionRatio = report.compressionRatio
        )
        return plan to report
    }

    private class BoundedEntryInputStream(
        private val delegate: ZipInputStream,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n < 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining <= 0L) return -1
            val n = delegate.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }

        override fun close() {
            runCatching { delegate.close() }
        }
    }
}
