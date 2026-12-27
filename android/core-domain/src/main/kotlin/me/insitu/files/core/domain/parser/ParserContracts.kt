package me.insitu.files.core.domain.parser

import me.insitu.files.core.domain.model.ArchiveEntryData
import me.insitu.files.core.domain.model.ContentSegmentData
import me.insitu.files.core.domain.model.ParseStatus
import me.insitu.files.core.domain.model.PrimaryCategory
import me.insitu.files.core.domain.security.ExtractionLimits
import me.insitu.files.core.domain.security.ZipSafetyReport
import java.io.InputStream

interface ProbeSource {
    val sizeBytes: Long
    fun readSlice(offset: Long, length: Int): ByteArray
    fun sha256(): String
    fun xxhash64Hex(): String
    fun quickXxhash64Hex(): String
}

data class ProbeResult(
    val detectedFormat: String,
    val mimeType: String,
    val magicHex: String,
    val extensionMismatch: Boolean,
    val isEncrypted: Boolean,
    val primaryCategory: PrimaryCategory,
    val isArchiveContainer: Boolean,
    val isApkFamily: Boolean,
    val notes: List<String> = emptyList()
)

interface FileProbe {
    fun probe(source: ProbeSource, displayName: String): ProbeResult
}

object FileFormats {
    const val MAX_PROBE_HEAD_BYTES: Int = 65_536
    const val MAX_PROBE_TAIL_BYTES: Int = 65_536

    val FIXED_SIGNATURES: List<Triple<String, ByteArray, String>> = listOf(
        Triple("PDF", "255044462d".hexToBytes(), "application/pdf"),
        Triple("RAR", "526172211a07".hexToBytes(), "application/x-rar-compressed"),
        Triple("7Z", "377abcaf271c".hexToBytes(), "application/x-7z-compressed"),
        Triple("PNG", "89504e470d0a1a0a".hexToBytes(), "image/png"),
        Triple("JPEG", "ffd8ff".hexToBytes(), "image/jpeg"),
        Triple("GIF", "47494638".hexToBytes(), "image/gif"),
        Triple("ELF", "7f454c46".hexToBytes(), "application/x-elf"),
        Triple("GGUF", "47475546".hexToBytes(), "application/x-gguf"),
        Triple("TTF", "00010000".hexToBytes(), "font/ttf"),
        Triple("OTF", "4f54544f".hexToBytes(), "font/otf"),
        Triple("OLE2", "d0cf11e0a1b11ae1".hexToBytes(), "application/x-ole-storage"),
        Triple("MP3_ID3", "494433".hexToBytes(), "audio/mpeg")
    )
}

fun String.hexToBytes(): ByteArray {
    val clean = trim().replace(" ", "")
    require(clean.length % 2 == 0)
    return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}

object MagicFileProbe : FileProbe {

    override fun probe(source: ProbeSource, displayName: String): ProbeResult {
        val headLen = minOf(source.sizeBytes, FileFormats.MAX_PROBE_HEAD_BYTES.toLong()).toInt()
        val head = if (headLen > 0) source.readSlice(0, headLen) else ByteArray(0)
        val ext = displayName.substringAfterLast('.', "").lowercase()
        val isZipMagic = head.size >= 4 && head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
            (head[2] == 3.toByte() && head[3] == 4.toByte() ||
                head[2] == 5.toByte() && head[3] == 6.toByte() ||
                head[2] == 7.toByte() && head[3] == 8.toByte())

        if (isZipMagic) {
            return probeZipFamily(source, ext, head)
        }

        val matched = FileFormats.FIXED_SIGNATURES.firstOrNull { (_, magic, _) ->
            head.size >= magic.size && magic.indices.all { i -> head[i] == magic[i] }
        }
        if (matched != null) {
            val (fmt, _, mime) = matched
            val cat = when (fmt) {
                "PNG", "JPEG", "GIF" -> PrimaryCategory.IMAGE
                "MP3_ID3" -> PrimaryCategory.AUDIO
                "TTF", "OTF", "GGUF", "ELF" -> PrimaryCategory.MOD_RESOURCE
                "PDF" -> PrimaryCategory.DOCUMENT
                "RAR", "7Z" -> PrimaryCategory.ARCHIVE
                "OLE2" -> PrimaryCategory.DOCUMENT
                else -> PrimaryCategory.OTHER
            }
            val expectedExt = when (fmt) {
                "PDF" -> setOf("pdf")
                "PNG" -> setOf("png")
                "JPEG" -> setOf("jpg", "jpeg")
                "GIF" -> setOf("gif")
                "RAR" -> setOf("rar", "cbr")
                "7Z" -> setOf("7z")
                "TTF" -> setOf("ttf")
                "OTF" -> setOf("otf")
                "GGUF" -> setOf("gguf")
                "ELF" -> setOf("so", "")
                "MP3_ID3" -> setOf("mp3")
                else -> emptySet()
            }
            val mismatch = expectedExt.isNotEmpty() && ext !in expectedExt
            val oleOfficeExt = fmt == "OLE2" && ext in setOf("doc", "xls", "ppt")
            val encrypted = fmt == "OLE2" && ext in setOf("docx", "xlsx", "pptx")
            return ProbeResult(
                detectedFormat = fmt,
                mimeType = mime,
                magicHex = head.take(8).joinToString("") { "%02x".format(it) },
                extensionMismatch = mismatch,
                isEncrypted = encrypted,
                primaryCategory = cat,
                isArchiveContainer = fmt in setOf("RAR", "7Z"),
                isApkFamily = false,
                notes = when {
                    fmt == "OLE2" && oleOfficeExt -> listOf("legacy_office_metadata_only")
                    encrypted -> listOf("ooxml_encrypted_ole2_container")
                    fmt in setOf("TTF", "OTF") && ext !in setOf("ttf", "otf") -> listOf("font_binary_in_non_font_ext")
                    else -> emptyList()
                }
            )
        }

        if (head.size > 8 && String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp") {
            val brand = String(head, 8, minOf(4, head.size - 8), Charsets.ISO_8859_1)
            val isVideo = brand in setOf("mp42", "mp41", "isom", "iso2", "avc1", "qt  ")
            return ProbeResult(
                detectedFormat = if (isVideo) "MP4" else "M4A",
                mimeType = if (isVideo) "video/mp4" else "audio/mp4",
                magicHex = "66747970",
                extensionMismatch = if (isVideo) ext !in setOf("mp4", "m4v", "mov") else ext !in setOf("m4a", "aac", "mp4"),
                isEncrypted = false,
                primaryCategory = if (isVideo) PrimaryCategory.VIDEO else PrimaryCategory.AUDIO,
                isArchiveContainer = false,
                isApkFamily = false
            )
        }

        return when {
            ext == "torrent" -> ProbeResult("TORRENT_CANDIDATE", "application/x-bittorrent", "", true, false, PrimaryCategory.ARCHIVE, false, false)
            ext in setOf("txt", "md", "csv", "json", "xml", "log", "kt", "py", "java", "js", "ts", "yaml", "yml", "html", "css", "sh", "ini", "toml") ->
                ProbeResult("TEXT", "text/plain", "", false, false, PrimaryCategory.DOCUMENT, false, false)
            ext in setOf("mp3", "flac", "wav", "ogg", "m4a", "amr", "opus") ->
                ProbeResult("AUDIO_EXT", "audio/*", "", false, false, PrimaryCategory.AUDIO, false, false)
            ext in setOf("mp4", "mkv", "mov", "webm", "avi") ->
                ProbeResult("VIDEO_EXT", "video/*", "", false, false, PrimaryCategory.VIDEO, false, false)
            ext in setOf("doc", "xls", "ppt") ->
                ProbeResult("OFFICE_EXT", "application/octet-stream", "", false, false, PrimaryCategory.DOCUMENT, false, false)
            ext == "onnx" ->
                ProbeResult("ONNX", "application/x-onnx", "", false, false, PrimaryCategory.MOD_RESOURCE, false, false, listOf("onnx_protobuf_header_check_by_parser"))
            else -> ProbeResult("UNKNOWN", "application/octet-stream", "", false, false, PrimaryCategory.OTHER, false, false)
        }
    }

    private fun probeZipFamily(source: ProbeSource, ext: String, head: ByteArray): ProbeResult {
        val looksApkByExt = ext in setOf("apk", "apks", "xapk", "apkm")
        val isModLikeZip = ext in setOf("mcpack", "mcworld", "mcaddon", "jar")
        val cat = when {
            looksApkByExt -> PrimaryCategory.APK
            isModLikeZip -> PrimaryCategory.MOD_RESOURCE
            else -> PrimaryCategory.ARCHIVE
        }
        val fmt = when (ext) {
            "apk" -> "APK_ZIP"
            "apks", "apkm" -> "APKS_ZIP"
            "xapk" -> "XAPK_ZIP"
            else -> "ZIP"
        }
        return ProbeResult(
            detectedFormat = fmt,
            mimeType = if (looksApkByExt) "application/vnd.android.package-archive" else "application/zip",
            magicHex = head.take(4).joinToString("") { "%02x".format(it) },
            extensionMismatch = false,
            isEncrypted = false,
            primaryCategory = cat,
            isArchiveContainer = !looksApkByExt,
            isApkFamily = looksApkByExt,
            notes = if (source.sizeBytes > Int.MAX_VALUE) listOf("zip64_large_entry") else emptyList()
        )
    }
}

data class ExtractRequest(
    val fileId: String,
    val displayName: String,
    val sizeBytes: Long,
    val contentHash: String?,
    val probe: ProbeResult,
    val maxChars: Int = 500_000,
    val maxBytesToRead: Long = 64L * 1024L * 1024L,
    val timeoutMs: Long = 30_000L,
    val maxPages: Int = 200,
    val maxSheets: Int = 50,
    val maxRowsPerSheet: Int = 10_000,
    val openStream: () -> InputStream
)

data class ExtractResult(
    val status: ParseStatus,
    val segments: List<ContentSegmentData>,
    val fullTextForIndex: String,
    val truncated: Boolean,
    val needsOcr: Boolean,
    val isEncryptedContainer: Boolean = false,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val parserVersion: Int = 1
)

interface ContentExtractor {
    val extractorId: String
    val parserVersion: Int
    fun supports(probe: ProbeResult, extension: String): Boolean
    suspend fun extract(request: ExtractRequest): ExtractResult
}

enum class OcrPixelFormat { RGBA_8888, RGB_888, GRAY_8, NV21 }

data class OcrImageFrame(
    val width: Int,
    val height: Int,
    val pixelFormat: OcrPixelFormat,
    val rowStrideBytes: Int,
    val data: ByteArray
) {
    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = System.identityHashCode(this)
}

data class OcrBlock(
    val text: String,
    val confidence: Float,
    val quadPoints: List<Int>
)

data class OcrResult(
    val blocks: List<OcrBlock>,
    val fullText: String,
    val durationMs: Long,
    val engineVersion: String,
    val success: Boolean,
    val errorCode: String? = null
)

interface OcrEngine {
    val engineId: String
    suspend fun isAvailable(): Boolean
    suspend fun recognize(frame: OcrImageFrame): OcrResult
}

data class ArchiveListRequest(
    val fileId: String,
    val fileSizeBytes: Long,
    val displayName: String,
    val maxEntries: Int = 100_000,
    val pageSize: Int = 500,
    val password: CharArray? = null,
    val openStream: () -> InputStream
)

data class ArchiveListing(
    val format: String,
    val entries: List<ArchiveEntryData>,
    val totalCount: Int,
    val totalUncompressedBytes: Long,
    val isEncrypted: Boolean,
    val unsupportedInP0: Boolean,
    val featureHits: List<String>,
    val truncated: Boolean,
    val errorCode: String? = null
)

data class ArchiveExtractionPlan(
    val validEntryCount: Int,
    val safeEntries: List<ZipEntryPlan>,
    val skippedEntries: List<Pair<String, String>>,
    val totalUncompressedBytes: Long,
    val requiredFreeBytes: Long,
    val compressionRatio: Double
)

data class ZipEntryPlan(
    val rawName: String,
    val safeRelativePath: String,
    val uncompressedSize: Long,
    val compressedSize: Long,
    val isDirectory: Boolean
)

interface ArchiveReader {
    fun supportsArchiveExtraction(format: String): Boolean
    suspend fun listEntries(request: ArchiveListRequest): ArchiveListing
    fun openEntryStream(request: ArchiveListRequest, innerPath: String): InputStream
    suspend fun buildExtractionPlan(
        request: ArchiveListRequest,
        targetDirCanonicalPath: String,
        limits: ExtractionLimits
    ): Pair<ArchiveExtractionPlan, ZipSafetyReport>
}
