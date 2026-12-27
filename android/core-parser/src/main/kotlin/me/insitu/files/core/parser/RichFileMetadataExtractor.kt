package me.insitu.files.core.parser

import android.media.MediaMetadataRetriever
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipFile
import me.insitu.files.core.domain.parser.ArchiveReader
import me.insitu.files.core.parser.apk.ApkManifestParser

data class RichFileMetadata(
    val summaryText: String,
    val dimensions: Map<String, String> = emptyMap()
)

/**
 * 6 维轻量文件元数据提取器：全部为同步、有界 I/O 读取，单分支独立容错，
 * 单文件目标耗时 <25ms（不解压 ZIP 条目、不全文读取文档、不触发任何网络调用）。
 */
class RichFileMetadataExtractor(
    private val archiveReader: ArchiveReader? = null,
    private val apkManifestParser: ApkManifestParser? = null
) {

    fun extract(
        file: File,
        displayName: String,
        extension: String,
        existingSnippet: String = "",
        maxSummaryChars: Int = 360
    ): RichFileMetadata {
        val ext = extension.trim().lowercase(Locale.ROOT).removePrefix(".")
            .ifBlank { displayName.substringAfterLast('.', "").lowercase(Locale.ROOT) }

        val dims = LinkedHashMap<String, String>()
        fun put(key: String, value: String?) {
            val clean = sanitizeOneLine(value.orEmpty())
            if (clean.isNotBlank()) dims[key] = clean.take(DIMENSION_MAX_CHARS[key] ?: 200)
        }

        // 1) 路径上下文链
        runCatching { put(DIM_PATH, pathContextOf(file)) }

        // 2) 文档正文摘要（优先 existingSnippet）
        runCatching { put(DIM_SNIPPET, snippetOf(file, ext, existingSnippet)) }

        // 3) ZIP 中央目录条目预览（不解压）
        runCatching {
            if (ext == "zip" && isReadableFile(file) && file.length() <= MAX_ZIP_BYTES) {
                put(DIM_ZIP, zipEntryPreview(file))
            }
        }

        // 4) APK Manifest 信息（有界流）
        runCatching {
            val parser = apkManifestParser
            if (ext == "apk" && parser != null && isReadableFile(file)) {
                put(DIM_APK, apkSummary(parser, file, displayName))
            }
        }

        // 5) 图片 EXIF 元数据
        runCatching {
            if (ext in EXIF_EXTENSIONS && isReadableFile(file)) {
                put(DIM_EXIF, exifSummary(file, displayName))
            }
        }

        // 6) 音视频元数据（finally 必 release）
        runCatching {
            if (ext in MEDIA_EXTENSIONS && isReadableFile(file)) {
                put(DIM_MEDIA, mediaSummary(file))
            }
        }

        val limit = maxSummaryChars.coerceAtLeast(0)
        val summary = dims.entries.joinToString(" | ") { "${LABELS[it.key]}:${it.value}" }.take(limit)
        return RichFileMetadata(summaryText = summary, dimensions = dims)
    }

    private fun pathContextOf(file: File): String {
        val all = file.absolutePath.replace('\\', '/').split('/').filter { it.isNotBlank() }
        var dirs = all.dropLast(1).toMutableList()
        // 跳过存储根（/storage/emulated/0、/sdcard、/storage/<volId>）
        val emulatedIdx = dirs.lastIndexOf("emulated")
        if (emulatedIdx >= 0 && emulatedIdx + 1 < dirs.size && dirs[emulatedIdx + 1].all { it.isDigit() }) {
            dirs = dirs.subList(emulatedIdx + 2, dirs.size).toMutableList()
        }
        dirs.removeAll { it == "storage" || it == "sdcard" || it == "emulated" || it == "." || it == ".." }
        return dirs.filter { it.length in 1..40 }.takeLast(3).joinToString("/")
    }

    private fun snippetOf(file: File, ext: String, existingSnippet: String): String {
        if (existingSnippet.isNotBlank()) return existingSnippet
        if (ext !in TEXT_EXTENSIONS || !isReadableFile(file)) return ""
        val head = readHeadBytes(file, MAX_TEXT_HEAD_BYTES)
        if (head.isEmpty() || head.any { it.toInt() == 0 }) return ""
        return String(head, Charsets.UTF_8).trimEnd('\uFFFD')
    }

    private fun zipEntryPreview(file: File): String {
        val names = ArrayList<String>(15)
        ZipFile(file).use { zip ->
            val entries = zip.entries()
            var scanned = 0
            while (entries.hasMoreElements() && names.size < MAX_ZIP_ENTRY_NAMES && scanned < MAX_ZIP_ENTRIES_SCANNED) {
                scanned++
                val entry = entries.nextElement() ?: continue
                if (entry.isDirectory) continue
                val normalized = entry.name.replace('\\', '/').trimStart('/')
                if (normalized.startsWith("__MACOSX/") || normalized.contains("/__MACOSX/")) continue
                val leaf = normalized.trimEnd('/').substringAfterLast('/').ifBlank { normalized }
                if (leaf.isNotBlank()) names.add(leaf.take(60))
            }
        }
        return names.joinToString(", ")
    }

    private fun apkSummary(parser: ApkManifestParser, file: File, displayName: String): String {
        val result = parser.parseStream(
            openStream = { BoundedInputStream(file.inputStream(), MAX_APK_STREAM_BYTES) },
            displayName = displayName.ifBlank { file.name }
        )
        val info = (if (result.success) result.info else null) ?: return ""
        val parts = ArrayList<String>()
        info.label?.takeIf { it.isNotBlank() }?.let { parts.add("名称:$it") }
        info.packageName?.takeIf { it.isNotBlank() }?.let { parts.add("包名:$it") }
        info.versionName?.takeIf { it.isNotBlank() }?.let { parts.add("版本:$it") }
        return parts.joinToString(", ")
    }

    private fun exifSummary(file: File, displayName: String): String {
        val exif = ExifInterface(file)
        val make = exif.getAttribute(ExifInterface.TAG_MAKE)?.trim().orEmpty()
        val model = exif.getAttribute(ExifInterface.TAG_MODEL)?.trim().orEmpty()
        val camera = when {
            make.isNotBlank() && model.startsWith(make, ignoreCase = true) -> model
            make.isNotBlank() && model.isNotBlank() -> "$make $model"
            model.isNotBlank() -> model
            else -> make
        }
        var w = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
        var h = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
        if (w <= 0 || h <= 0) {
            w = exif.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, 0)
            h = exif.getAttributeInt(ExifInterface.TAG_PIXEL_Y_DIMENSION, 0)
        }
        val date = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)?.trim()
            ?: exif.getAttribute(ExifInterface.TAG_DATETIME)?.trim()
        val pathLower = file.absolutePath.replace('\\', '/').lowercase(Locale.ROOT)
        val hint = if (pathLower.contains("/screenshots/") || displayName.startsWith("Screenshot", ignoreCase = true)) "截图" else "相机"
        val parts = ArrayList<String>()
        parts.add(hint)
        if (camera.isNotBlank()) parts.add(camera)
        if (w > 0 && h > 0) parts.add("${w}x${h}")
        if (!date.isNullOrBlank()) parts.add(date)
        return parts.joinToString(" ")
    }

    private fun mediaSummary(file: File): String {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim().orEmpty()
            val artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim().orEmpty()
            val album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.trim().orEmpty()
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0

            val parts = ArrayList<String>()
            if (title.isNotBlank()) parts.add(title)
            if (artist.isNotBlank()) parts.add(artist)
            if (album.isNotBlank()) parts.add("专辑:$album")
            if (durationMs != null && durationMs > 0) {
                val totalSec = durationMs / 1000L
                parts.add(String.format(Locale.ROOT, "%02d:%02d", totalSec / 60L, totalSec % 60L))
            }
            if (width > 0 && height > 0) parts.add("${width}x${height}")
            return parts.joinToString(" ")
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun isReadableFile(file: File): Boolean = runCatching { file.isFile && file.canRead() }.getOrDefault(false)

    private fun readHeadBytes(file: File, maxBytes: Int): ByteArray {
        file.inputStream().use { input ->
            val out = ByteArray(maxBytes)
            var offset = 0
            while (offset < maxBytes) {
                val n = input.read(out, offset, maxBytes - offset)
                if (n <= 0) break
                offset += n
            }
            return out.copyOf(offset)
        }
    }

    private fun sanitizeOneLine(raw: String): String =
        raw.replace(Regex("[\\u0000-\\u001F\\u007F\\s]+"), " ").trim()

    /** 限制底层流最大读取字节数，防止 ZipInputStream 在超大包上解压扫描失控。 */
    private class BoundedInputStream(input: InputStream, private val maxBytes: Long) : FilterInputStream(input) {
        private var readSoFar: Long = 0L

        override fun read(): Int {
            if (readSoFar >= maxBytes) return -1
            val b = super.read()
            if (b != -1) readSoFar++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (readSoFar >= maxBytes) return -1
            val allowed = minOf(len.toLong(), maxBytes - readSoFar).toInt()
            if (allowed <= 0) return -1
            val n = super.read(b, off, allowed)
            if (n > 0) readSoFar += n.toLong()
            return n
        }
    }

    companion object {
        const val DIM_PATH: String = "path_context"
        const val DIM_SNIPPET: String = "snippet"
        const val DIM_ZIP: String = "zip_entries"
        const val DIM_APK: String = "apk_info"
        const val DIM_EXIF: String = "exif"
        const val DIM_MEDIA: String = "media"

        private const val MAX_TEXT_HEAD_BYTES: Int = 2048
        private const val MAX_ZIP_BYTES: Long = 150L * 1024L * 1024L
        private const val MAX_APK_STREAM_BYTES: Long = 8L * 1024L * 1024L
        private const val MAX_ZIP_ENTRY_NAMES: Int = 15
        private const val MAX_ZIP_ENTRIES_SCANNED: Int = 2000

        private val DIMENSION_MAX_CHARS: Map<String, Int> = mapOf(
            DIM_PATH to 90,
            DIM_SNIPPET to 160,
            DIM_ZIP to 220,
            DIM_APK to 120,
            DIM_EXIF to 110,
            DIM_MEDIA to 120
        )

        private val LABELS: Map<String, String> = mapOf(
            DIM_PATH to "路径",
            DIM_SNIPPET to "摘要",
            DIM_ZIP to "压缩包内含",
            DIM_APK to "APK",
            DIM_EXIF to "拍摄",
            DIM_MEDIA to "媒体"
        )

        private val TEXT_EXTENSIONS: Set<String> = setOf(
            "txt", "md", "csv", "json", "xml", "log", "kt", "java", "py", "html"
        )
        private val EXIF_EXTENSIONS: Set<String> = setOf(
            "jpg", "jpeg", "png", "webp", "heic", "heif", "dng"
        )
        private val MEDIA_EXTENSIONS: Set<String> = setOf(
            "mp3", "m4a", "flac", "wav", "ogg", "aac", "mp4", "mkv", "mov", "webm"
        )
    }
}
