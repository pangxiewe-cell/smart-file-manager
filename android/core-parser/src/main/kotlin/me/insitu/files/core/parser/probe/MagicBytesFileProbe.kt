package me.insitu.files.core.parser.probe

import me.insitu.files.core.domain.model.PrimaryCategory
import me.insitu.files.core.domain.parser.FileProbe
import me.insitu.files.core.domain.parser.ProbeResult
import me.insitu.files.core.domain.parser.ProbeSource
import java.util.Locale

/**
 * 流式 Magic Bytes 格式探针：只读取文件头 512 字节，不整文件加载、不联网、不写盘。
 * 以真实二进制头为准还原格式并标记伪装扩展名（例如 PNG 改名 .txt、ZIP 改名 .pdf）。
 */
object MagicBytesFileProbe : FileProbe {

    const val HEAD_BYTES: Int = 512

    private val ZIP_MAGICS: List<ByteArray> = listOf(
        byteArrayOf(0x50, 0x4B, 0x03, 0x04),
        byteArrayOf(0x50, 0x4B, 0x05, 0x06),
        byteArrayOf(0x50, 0x4B, 0x07, 0x08)
    )

    private val APK_EXTS = setOf("apk", "apks", "xapk", "apkm")
    private val MOD_ZIP_EXTS = setOf("mcpack", "mcaddon", "mcworld")
    private val ARCHIVE_EXTS = setOf(
        "zip", "rar", "cbr", "cbz", "7z", "tar", "gz", "tgz", "bz2", "xz", "zst", "jar",
        "iso", "cab", "lz4"
    )
    private val ARCHIVE_CONTAINER_FORMATS = setOf(
        "ZIP", "JAR_ZIP", "MOD_ZIP", "RAR4", "RAR5", "7Z", "TAR", "GZIP", "BZIP2", "XZ", "ZSTD", "CAB", "LZ4"
    )
    private val TEXT_EXTS = setOf(
        "txt", "md", "markdown", "csv", "tsv", "json", "jsonl", "xml", "yaml", "yml",
        "html", "htm", "log", "ini", "cfg", "conf", "properties", "srt", "vtt",
        "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx", "c", "cpp", "h", "hpp",
        "go", "rs", "sql", "sh", "bat", "ps1", "css", "toml", "rtf", "mcmeta"
    )
    private val IMAGE_EXTS = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif",
        "dng", "raw", "cr2", "nef", "arw", "svg", "ico", "tif", "tiff"
    )
    private val VIDEO_EXTS = setOf(
        "mp4", "m4v", "mkv", "mov", "avi", "wmv", "flv", "webm", "3gp", "3g2",
        "ts", "m2ts", "rmvb", "rm", "mpg", "mpeg", "vob", "f4v"
    )
    private val AUDIO_EXTS = setOf(
        "mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "amr", "awb",
        "wma", "ape", "mid", "midi", "aiff", "caf", "m4b"
    )
    private val DOCUMENT_EXTS = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "wps", "et", "dps",
        "txt", "md", "markdown", "rtf", "epub", "mobi", "azw3", "csv", "tsv",
        "json", "jsonl", "xml", "yaml", "yml", "html", "htm", "log", "ini",
        "cfg", "conf", "properties", "srt", "vtt", "kt", "kts", "java", "py",
        "js", "ts", "tsx", "jsx", "c", "cpp", "h", "hpp", "go", "rs", "sql",
        "sh", "bat", "ps1"
    )
    private val MOD_RESOURCE_EXTS = setOf(
        "so", "dex", "jar", "mcpack", "mcaddon", "mcworld", "gguf", "onnx",
        "tflite", "safetensors", "ttf", "otf", "ttc", "pak", "obb", "ggml", "vpk"
    )

    override fun probe(source: ProbeSource, displayName: String): ProbeResult {
        val len = minOf(source.sizeBytes, HEAD_BYTES.toLong()).toInt().coerceAtLeast(0)
        val head = if (len == 0) ByteArray(0) else runCatching { source.readSlice(0, len) }.getOrDefault(ByteArray(0))
        return probe(bytes = head, displayName = displayName, sizeBytes = source.sizeBytes)
    }

    /** 纯 JVM 便捷入口，便于对字节数组直接探测。 */
    fun probe(bytes: ByteArray, displayName: String, sizeBytes: Long = bytes.size.toLong()): ProbeResult {
        val head = if (bytes.size <= HEAD_BYTES) bytes else bytes.copyOfRange(0, HEAD_BYTES)
        val ext = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val magicHex = head.take(8).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val detected = detect(head, ext, sizeBytes)
        val extensionMismatch = expectedExtensions(detected.detectedFormat).let { expected ->
            expected.isNotEmpty() && ext !in expected
        } || (detected.detectedFormat == "ZIP" && ext == "apk")
        val notes = buildList {
            addAll(detected.notes)
            if (extensionMismatch) add("disguised_extension: .$ext -> ${detected.detectedFormat}")
        }
        return detected.copy(
            magicHex = magicHex,
            extensionMismatch = extensionMismatch,
            primaryCategory = if (detected.detectedFormat == "UNKNOWN" && detected.primaryCategory == PrimaryCategory.OTHER) {
                extensionFallbackCategory(ext)
            } else {
                detected.primaryCategory
            },
            notes = notes
        )
    }

    /** 魔数未命中或文本无头时，按真实移动端后缀给出兜底一级分类，保证探针结果也可直接用于归类。 */
    private fun extensionFallbackCategory(ext: String): PrimaryCategory = when {
        ext in APK_EXTS -> PrimaryCategory.APK
        ext in MOD_RESOURCE_EXTS -> PrimaryCategory.MOD_RESOURCE
        ext in ARCHIVE_EXTS -> PrimaryCategory.ARCHIVE
        ext in IMAGE_EXTS -> PrimaryCategory.IMAGE
        ext in VIDEO_EXTS -> PrimaryCategory.VIDEO
        ext in AUDIO_EXTS -> PrimaryCategory.AUDIO
        ext in DOCUMENT_EXTS -> PrimaryCategory.DOCUMENT
        else -> PrimaryCategory.OTHER
    }

    private data class Detection(
        val detectedFormat: String,
        val mimeType: String,
        val primaryCategory: PrimaryCategory,
        val isArchiveContainer: Boolean,
        val isApkFamily: Boolean,
        val isEncrypted: Boolean = false,
        val notes: List<String> = emptyList()
    )

    private fun magic(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

    private fun startsWith(head: ByteArray, magic: ByteArray, offset: Int = 0): Boolean =
        head.size >= offset + magic.size && magic.indices.all { i -> head[offset + i] == magic[i] }

    private fun asciiAt(head: ByteArray, offset: Int, length: Int): String {
        if (offset < 0 || length < 0 || head.size < offset + length) return ""
        return String(head, offset, length, Charsets.ISO_8859_1)
    }

    private fun isAdtsAac(head: ByteArray): Boolean =
        head.size >= 2 && head[0] == 0xFF.toByte() && (head[1].toInt() and 0xF6) == 0xF0

    private fun isMp3FrameSync(head: ByteArray): Boolean {
        if (head.size < 2 || head[0] != 0xFF.toByte()) return false
        val b1 = head[1].toInt() and 0xFF
        return b1 == 0xFB || b1 == 0xFA || b1 == 0xF3 || b1 == 0xF2 || b1 == 0xE3 || b1 == 0xE2
    }

    private fun isMpegTs(head: ByteArray): Boolean =
        (head.size >= 189 && head[0] == 0x47.toByte() && head[188] == 0x47.toByte()) ||
            (head.size >= 193 && head[4] == 0x47.toByte() && head[192] == 0x47.toByte())

    private fun detect(head: ByteArray, ext: String, sizeBytes: Long): ProbeResult {
        val headText = asciiAt(head, 0, head.size)
        val textLike = head.isNotEmpty() && head.none { it == 0.toByte() }
        val trimmedText = headText.trimStart()
        val isSvg = textLike && (
            ext == "svg" ||
                trimmedText.startsWith("<svg", ignoreCase = true) ||
                (trimmedText.startsWith("<?xml", ignoreCase = true) && headText.contains("<svg", ignoreCase = true))
            )
        val d = when {
            ZIP_MAGICS.any { startsWith(head, it) } -> detectZipFamily(head, ext, sizeBytes)
            startsWith(head, "Rar!\u001A\u0007\u0001\u0000".toByteArray(Charsets.ISO_8859_1)) ->
                Detection("RAR5", "application/x-rar-compressed", PrimaryCategory.ARCHIVE, true, false)
            startsWith(head, "Rar!\u001A\u0007\u0000".toByteArray(Charsets.ISO_8859_1)) ->
                Detection("RAR4", "application/x-rar-compressed", PrimaryCategory.ARCHIVE, true, false)
            startsWith(head, magic(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C)) ->
                Detection("7Z", "application/x-7z-compressed", PrimaryCategory.ARCHIVE, true, false)
            startsWith(head, magic(0x1F, 0x8B, 0x08)) ->
                Detection("GZIP", "application/gzip", PrimaryCategory.ARCHIVE, true, false)
            startsWith(head, magic(0x42, 0x5A, 0x68)) ->
                Detection("BZIP2", "application/x-bzip2", PrimaryCategory.ARCHIVE, true, false)
            startsWith(head, magic(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00)) ->
                Detection("XZ", "application/x-xz", PrimaryCategory.ARCHIVE, true, false)
            startsWith(head, magic(0x28, 0xB5, 0x2F, 0xFD)) ->
                Detection("ZSTD", "application/zstd", PrimaryCategory.ARCHIVE, true, false)
            startsWith(head, magic(0x04, 0x22, 0x4D, 0x18)) ->
                Detection("LZ4", "application/x-lz4", PrimaryCategory.ARCHIVE, true, false)
            asciiAt(head, 0, 4) == "MSCF" ->
                Detection("CAB", "application/vnd.ms-cab-compressed", PrimaryCategory.ARCHIVE, true, false)
            head.size >= 262 && asciiAt(head, 257, 5) == "ustar" ->
                Detection("TAR", "application/x-tar", PrimaryCategory.ARCHIVE, true, false)
            startsWith(head, "%PDF-".toByteArray(Charsets.US_ASCII)) ->
                Detection("PDF", "application/pdf", PrimaryCategory.DOCUMENT, false, false)
            startsWith(head, magic(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)) ->
                Detection("PNG", "image/png", PrimaryCategory.IMAGE, false, false)
            startsWith(head, magic(0xFF, 0xD8, 0xFF)) ->
                Detection("JPEG", "image/jpeg", PrimaryCategory.IMAGE, false, false)
            asciiAt(head, 0, 4) == "RIFF" && asciiAt(head, 8, 4) == "WEBP" ->
                Detection("WEBP", "image/webp", PrimaryCategory.IMAGE, false, false)
            asciiAt(head, 0, 4) == "RIFF" && asciiAt(head, 8, 4) == "WAVE" ->
                Detection("WAV", "audio/wav", PrimaryCategory.AUDIO, false, false)
            asciiAt(head, 0, 4) == "RIFF" && asciiAt(head, 8, 4) == "AVI " ->
                Detection("AVI", "video/x-msvideo", PrimaryCategory.VIDEO, false, false)
            asciiAt(head, 0, 6) in setOf("GIF87a", "GIF89a") ->
                Detection("GIF", "image/gif", PrimaryCategory.IMAGE, false, false)
            asciiAt(head, 0, 2) == "BM" &&
                (ext == "bmp" || (head.size >= 14 && head[6] == 0.toByte() && head[7] == 0.toByte() &&
                    head[8] == 0.toByte() && head[9] == 0.toByte())) ->
                Detection("BMP", "image/bmp", PrimaryCategory.IMAGE, false, false)
            startsWith(head, magic(0x49, 0x49, 0x2A, 0x00)) || startsWith(head, magic(0x4D, 0x4D, 0x00, 0x2A)) ->
                Detection("TIFF", "image/tiff", PrimaryCategory.IMAGE, false, false)
            startsWith(head, magic(0x00, 0x00, 0x01, 0x00)) ->
                Detection("ICO", "image/x-icon", PrimaryCategory.IMAGE, false, false)
            head.size >= 12 && asciiAt(head, 4, 4) == "ftyp" -> detectIsoBmff(head, ext)
            startsWith(head, byteArrayOf(0x7F, 0x45, 0x4C, 0x46)) ->
                Detection("ELF", "application/x-elf", PrimaryCategory.MOD_RESOURCE, false, false)
            asciiAt(head, 0, 4) == "GGUF" ->
                Detection("GGUF", "application/x-gguf", PrimaryCategory.MOD_RESOURCE, false, false)
            asciiAt(head, 0, 4) == "ONNX" ||
                (ext == "onnx" && head.size >= 3 && head[0] == 0x08.toByte() &&
                    head[1] == 0x96.toByte() && head[2] == 0x01.toByte()) ->
                Detection("ONNX", "application/x-onnx", PrimaryCategory.MOD_RESOURCE, false, false,
                    notes = listOf("onnx_protobuf_header_check"))
            startsWith(head, byteArrayOf(0x00, 0x01, 0x00, 0x00)) || asciiAt(head, 0, 4) == "true" ->
                Detection("TTF", "font/ttf", PrimaryCategory.MOD_RESOURCE, false, false)
            asciiAt(head, 0, 4) == "OTTO" ->
                Detection("OTF", "font/otf", PrimaryCategory.MOD_RESOURCE, false, false)
            asciiAt(head, 0, 4) == "ttcf" ->
                Detection("TTC", "font/collection", PrimaryCategory.MOD_RESOURCE, false, false)
            asciiAt(head, 0, 4) == "dex\n" || startsWith(head, magic(0x64, 0x65, 0x78, 0x00)) ->
                Detection("DEX", "application/x-dex", PrimaryCategory.MOD_RESOURCE, false, false)
            asciiAt(head, 4, 4) == "TFL3" ->
                Detection("TFLITE", "application/x-tflite", PrimaryCategory.MOD_RESOURCE, false, false)
            startsWith(head, magic(0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1)) ->
                Detection(
                    detectedFormat = "OLE2",
                    mimeType = "application/x-ole-storage",
                    primaryCategory = PrimaryCategory.DOCUMENT,
                    isArchiveContainer = false,
                    isApkFamily = false,
                    isEncrypted = ext in setOf("docx", "xlsx", "pptx"),
                    notes = if (ext in setOf("docx", "xlsx", "pptx")) listOf("ooxml_encrypted_ole2_container") else listOf("legacy_office_binary")
                )
            asciiAt(head, 0, 3) == "ID3" ->
                Detection("MP3_ID3", "audio/mpeg", PrimaryCategory.AUDIO, false, false)
            isMp3FrameSync(head) ->
                Detection("MP3_FRAME", "audio/mpeg", PrimaryCategory.AUDIO, false, false)
            isAdtsAac(head) ->
                Detection("AAC", "audio/aac", PrimaryCategory.AUDIO, false, false)
            asciiAt(head, 0, 5) == "#!AMR" ->
                Detection("AMR", "audio/amr", PrimaryCategory.AUDIO, false, false)
            asciiAt(head, 0, 4) == "fLaC" ->
                Detection("FLAC", "audio/flac", PrimaryCategory.AUDIO, false, false)
            asciiAt(head, 0, 4) == "OggS" -> {
                if (headText.contains("OpusHead")) {
                    Detection("OPUS", "audio/opus", PrimaryCategory.AUDIO, false, false)
                } else {
                    Detection("OGG", "audio/ogg", PrimaryCategory.AUDIO, false, false)
                }
            }
            asciiAt(head, 0, 4) == "MAC " ->
                Detection("APE", "audio/x-ape", PrimaryCategory.AUDIO, false, false)
            asciiAt(head, 0, 4) == "MThd" ->
                Detection("MIDI", "audio/midi", PrimaryCategory.AUDIO, false, false)
            asciiAt(head, 0, 4) == "FORM" && asciiAt(head, 8, 4) in setOf("AIFF", "AIFC") ->
                Detection("AIFF", "audio/aiff", PrimaryCategory.AUDIO, false, false)
            asciiAt(head, 0, 4) == "caff" ->
                Detection("CAF", "audio/x-caf", PrimaryCategory.AUDIO, false, false)
            startsWith(head, magic(0x30, 0x26, 0xB2, 0x75, 0x8E, 0x66, 0xCF, 0x11, 0xA6, 0xD9, 0x00, 0xAA, 0x00, 0x62, 0xCE, 0x6C)) ->
                if (ext == "wma") {
                    Detection("WMA", "audio/x-ms-wma", PrimaryCategory.AUDIO, false, false)
                } else {
                    Detection("WMV", "video/x-ms-wmv", PrimaryCategory.VIDEO, false, false)
                }
            asciiAt(head, 0, 3) == "FLV" ->
                Detection("FLV", "video/x-flv", PrimaryCategory.VIDEO, false, false)
            asciiAt(head, 0, 4) == ".RMF" ->
                Detection(if (ext == "rmvb") "RMVB" else "RM", "application/vnd.rn-realmedia", PrimaryCategory.VIDEO, false, false)
            startsWith(head, magic(0x00, 0x00, 0x01, 0xBA)) ->
                Detection("MPEG_PS", "video/mpeg", PrimaryCategory.VIDEO, false, false)
            isMpegTs(head) ->
                Detection("MPEG_TS", "video/mp2t", PrimaryCategory.VIDEO, false, false)
            startsWith(head, magic(0x1A, 0x45, 0xDF, 0xA3)) ->
                Detection("MKV_EBML", "video/x-matroska", PrimaryCategory.VIDEO, false, false)
            asciiAt(head, 0, 5) == "{\\rtf" ->
                Detection("RTF", "application/rtf", PrimaryCategory.DOCUMENT, false, false)
            head.size >= 68 && asciiAt(head, 60, 8) == "BOOKMOBI" ->
                Detection("MOBI", "application/x-mobipocket-ebook", PrimaryCategory.DOCUMENT, false, false)
            head.firstOrNull() == 'd'.code.toByte() &&
                (headText.contains("4:info") || headText.contains("8:announce")) ->
                Detection("TORRENT", "application/x-bittorrent", PrimaryCategory.ARCHIVE, false, false,
                    notes = listOf("bencode_candidate_requires_info_dict_verification"))
            isSvg ->
                Detection("SVG", "image/svg+xml", PrimaryCategory.IMAGE, false, false)
            textLike && ext in TEXT_EXTS ->
                Detection("TEXT", "text/plain", PrimaryCategory.DOCUMENT, false, false)
            else -> Detection("UNKNOWN", "application/octet-stream", PrimaryCategory.OTHER, false, false)
        }
        return ProbeResult(
            detectedFormat = d.detectedFormat,
            mimeType = d.mimeType,
            magicHex = "",
            extensionMismatch = false,
            isEncrypted = d.isEncrypted,
            primaryCategory = d.primaryCategory,
            isArchiveContainer = d.isArchiveContainer,
            isApkFamily = d.isApkFamily,
            notes = d.notes
        )
    }

    private fun detectIsoBmff(head: ByteArray, ext: String): Detection {
        val brand = asciiAt(head, 8, 4)
        return when {
            brand in setOf("avif", "avis") ->
                Detection("AVIF", "image/avif", PrimaryCategory.IMAGE, false, false)
            brand in setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1", "heif") ->
                Detection("HEIC", "image/heic", PrimaryCategory.IMAGE, false, false)
            brand in setOf("M4A ", "dash") ->
                Detection("M4A", "audio/mp4", PrimaryCategory.AUDIO, false, false)
            brand == "M4B " ->
                Detection("M4B", "audio/mp4", PrimaryCategory.AUDIO, false, false)
            brand in setOf("3gp4", "3gp5", "3gp6", "3gp7") ->
                Detection("3GP", "video/3gpp", PrimaryCategory.VIDEO, false, false)
            brand in setOf("3g2a", "3g2b", "3g2c") ->
                Detection("3G2", "video/3gpp2", PrimaryCategory.VIDEO, false, false)
            brand == "qt  " ->
                Detection("MOV", "video/quicktime", PrimaryCategory.VIDEO, false, false)
            brand == "f4v " ->
                Detection("F4V", "video/x-f4v", PrimaryCategory.VIDEO, false, false)
            brand in setOf("isom", "iso2", "mp41", "mp42") && ext in setOf("m4a", "m4b", "aac") ->
                Detection("M4A", "audio/mp4", PrimaryCategory.AUDIO, false, false)
            else -> Detection("MP4", "video/mp4", PrimaryCategory.VIDEO, false, false)
        }
    }

    private fun detectZipFamily(head: ByteArray, ext: String, sizeBytes: Long): Detection {
        val headText = asciiAt(head, 0, head.size)
        val ooxml = when {
            headText.contains("word/document.xml") || headText.contains("word/") -> "DOCX"
            headText.contains("xl/workbook.xml") || headText.contains("xl/") -> "XLSX"
            headText.contains("ppt/presentation.xml") || headText.contains("ppt/") -> "PPTX"
            ext == "docx" -> "DOCX"
            ext == "xlsx" -> "XLSX"
            ext == "pptx" -> "PPTX"
            ext in setOf("wps", "et", "dps") -> ext.uppercase(Locale.ROOT)
            else -> null
        }
        val looksApk = ext in APK_EXTS
        val isModZip = ext in MOD_ZIP_EXTS
        val isJar = ext == "jar"
        val isEpub = ext == "epub"
        return when {
            looksApk -> Detection(
                detectedFormat = when (ext) {
                    "apk" -> "APK_ZIP"
                    "apks", "apkm" -> "APKS_ZIP"
                    else -> "XAPK_ZIP"
                },
                mimeType = "application/vnd.android.package-archive",
                primaryCategory = PrimaryCategory.APK,
                isArchiveContainer = false,
                isApkFamily = true,
                notes = if (sizeBytes > Int.MAX_VALUE) listOf("zip64_large_entry") else emptyList()
            )
            ooxml != null -> Detection(
                detectedFormat = "OOXML",
                mimeType = "application/vnd.openxmlformats-officedocument",
                primaryCategory = PrimaryCategory.DOCUMENT,
                isArchiveContainer = false,
                isApkFamily = false,
                notes = listOf("ooxml_local_header_detected:$ooxml")
            )
            isEpub -> Detection(
                detectedFormat = "EPUB",
                mimeType = "application/epub+zip",
                primaryCategory = PrimaryCategory.DOCUMENT,
                isArchiveContainer = false,
                isApkFamily = false,
                notes = listOf("epub_zip_container")
            )
            isModZip -> Detection(
                detectedFormat = "MOD_ZIP",
                mimeType = "application/zip",
                primaryCategory = PrimaryCategory.MOD_RESOURCE,
                isArchiveContainer = false,
                isApkFamily = false,
                notes = listOf("mod_zip_container_by_ext")
            )
            isJar -> Detection(
                detectedFormat = "JAR_ZIP",
                mimeType = "application/java-archive",
                primaryCategory = PrimaryCategory.MOD_RESOURCE,
                isArchiveContainer = false,
                isApkFamily = false
            )
            else -> Detection(
                detectedFormat = "ZIP",
                mimeType = "application/zip",
                primaryCategory = PrimaryCategory.ARCHIVE,
                isArchiveContainer = true,
                isApkFamily = false,
                notes = if (sizeBytes > Int.MAX_VALUE) listOf("zip64_large_entry") else emptyList()
            )
        }
    }

    private fun expectedExtensions(format: String): Set<String> = when (format) {
        "ZIP" -> ARCHIVE_EXTS + "ooxml" + "apk" + "apks" + "xapk" + "apkm" + "epub"
        "JAR_ZIP" -> setOf("jar", "zip", "mcpack", "mcaddon", "mcworld")
        "MOD_ZIP" -> setOf("mcpack", "mcaddon", "mcworld")
        "EPUB" -> setOf("epub")
        "OOXML" -> setOf("docx", "xlsx", "pptx", "wps", "et", "dps", "zip")
        "APK_ZIP" -> setOf("apk")
        "APKS_ZIP" -> setOf("apks", "apkm")
        "XAPK_ZIP" -> setOf("xapk")
        "RAR4", "RAR5" -> setOf("rar", "cbr")
        "7Z" -> setOf("7z")
        "TAR" -> setOf("tar")
        "GZIP" -> setOf("gz", "tgz", "tar")
        "BZIP2" -> setOf("bz2", "tar")
        "XZ" -> setOf("xz", "tar")
        "ZSTD" -> setOf("zst", "tar")
        "CAB" -> setOf("cab")
        "LZ4" -> setOf("lz4")
        "PDF" -> setOf("pdf")
        "PNG" -> setOf("png")
        "JPEG" -> setOf("jpg", "jpeg", "jpe")
        "WEBP" -> setOf("webp")
        "GIF" -> setOf("gif")
        "BMP" -> setOf("bmp")
        "TIFF" -> setOf("tiff", "tif", "dng", "raw", "cr2", "nef", "arw")
        "ICO" -> setOf("ico")
        "SVG" -> setOf("svg")
        "AVIF" -> setOf("avif")
        "HEIC" -> setOf("heic", "heif", "heix", "hevc", "hevx", "mif1", "msf1")
        "WAV" -> setOf("wav")
        "MP4" -> setOf("mp4", "m4v", "mov", "mkv", "webm", "avi")
        "MOV" -> setOf("mov", "qt")
        "3GP" -> setOf("3gp")
        "3G2" -> setOf("3g2")
        "F4V" -> setOf("f4v")
        "AVI" -> setOf("avi")
        "WMV" -> setOf("wmv", "asf")
        "FLV" -> setOf("flv")
        "RM", "RMVB" -> setOf("rm", "rmvb")
        "MPEG_PS" -> setOf("mpg", "mpeg", "vob")
        "MPEG_TS" -> setOf("ts", "m2ts")
        "MKV_EBML" -> setOf("mkv", "webm")
        "M4A" -> setOf("m4a", "m4b", "aac", "ogg", "opus")
        "M4B" -> setOf("m4b", "m4a")
        "MP3_ID3", "MP3_FRAME" -> setOf("mp3")
        "AAC" -> setOf("aac")
        "AMR" -> setOf("amr", "awb")
        "FLAC" -> setOf("flac")
        "OGG" -> setOf("ogg", "oga", "opus")
        "OPUS" -> setOf("opus", "ogg")
        "APE" -> setOf("ape")
        "MIDI" -> setOf("mid", "midi")
        "AIFF" -> setOf("aiff", "aif", "aifc")
        "CAF" -> setOf("caf")
        "WMA" -> setOf("wma", "asf")
        "ELF" -> setOf("so", "", "elf", "bin")
        "GGUF" -> setOf("gguf", "ggml")
        "ONNX" -> setOf("onnx")
        "TTF" -> setOf("ttf", "ttc")
        "OTF" -> setOf("otf")
        "TTC" -> setOf("ttc")
        "DEX" -> setOf("dex")
        "TFLITE" -> setOf("tflite")
        "OLE2" -> setOf("doc", "xls", "ppt", "docx", "xlsx", "pptx", "wps", "et", "dps", "msg")
        "RTF" -> setOf("rtf")
        "MOBI" -> setOf("mobi", "azw", "azw3")
        "TORRENT" -> setOf("torrent")
        "TEXT" -> TEXT_EXTS
        else -> emptySet()
    }

    /** 供 :core-storage 复用的纯 JVM ProbeSource 包装（只读字节数组）。 */
    class ByteArrayProbeSource(private val bytes: ByteArray) : ProbeSource {
        override val sizeBytes: Long = bytes.size.toLong()
        override fun readSlice(offset: Long, length: Int): ByteArray {
            require(offset >= 0 && length >= 0)
            val from = offset.coerceAtMost(bytes.size.toLong()).toInt()
            val to = (from.toLong() + length.toLong()).coerceAtMost(bytes.size.toLong()).toInt()
            return bytes.copyOfRange(from, to)
        }
        override fun sha256(): String = ""
        override fun xxhash64Hex(): String = ""
        override fun quickXxhash64Hex(): String = ""
    }
}
