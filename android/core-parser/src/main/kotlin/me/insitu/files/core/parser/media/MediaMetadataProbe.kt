package me.insitu.files.core.parser.media

import android.content.Context
import android.media.MediaMetadataRetriever
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.insitu.files.core.domain.model.MetadataExtData
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.Locale
import kotlin.math.floor

/**
 * 图片尺寸 / EXIF 与音视频头元数据探针（只读文件头，不整文件读内存）。
 *
 * 隐私铁律：EXIF GPS 坐标强制本地隔离并默认剥离，exifJson 仅含白名单非定位字段；
 * GPS 只以布尔 hasGps 提示存在，绝不进入 FTS 索引或任何外发文本。
 */
object MediaMetadataProbe {

    const val MAX_HEAD_BYTES: Int = 512 * 1024

    data class ExifSummary(
        val exifJson: String? = null,
        val hasGps: Boolean = false,
        val gpsStripped: Boolean = true
    )

    data class MediaProbeResult(
        val width: Int? = null,
        val height: Int? = null,
        val durationMs: Long? = null,
        val mimeType: String? = null,
        val codec: String? = null,
        val exifJson: String? = null,
        val hasGps: Boolean = false,
        val gpsStripped: Boolean = true,
        val notes: List<String> = emptyList()
    ) {
        fun applyTo(base: MetadataExtData): MetadataExtData = base.copy(
            exifJson = exifJson ?: base.exifJson,
            mediaDurationMs = durationMs ?: base.mediaDurationMs,
            mediaWidth = width ?: base.mediaWidth,
            mediaHeight = height ?: base.mediaHeight
        )
    }

    fun probeFile(file: File, displayName: String = file.name): MediaProbeResult = try {
        val head = readHead(file.inputStream(), MAX_HEAD_BYTES)
        probeHead(head, displayName)
    } catch (_: Exception) {
        MediaProbeResult(notes = listOf("media_head_read_failed"))
    }

    fun readHead(input: InputStream, limitBytes: Int = MAX_HEAD_BYTES): ByteArray {
        val out = ByteArrayOutputStream(minOf(limitBytes, 64 * 1024))
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (total < limitBytes) {
            val n = input.read(buf, 0, minOf(buf.size, limitBytes - total))
            if (n < 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    fun probeHead(bytes: ByteArray, displayName: String = ""): MediaProbeResult {
        val ext = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when {
            bytes.size >= 8 && bytes[0] == 0x89.toByte() && ascii(bytes, 1, 7) == "PNG\r\n\u001A\n" -> probePng(bytes)
            bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> probeJpeg(bytes)
            ascii(bytes, 0, 4) == "RIFF" && ascii(bytes, 8, 4) == "WEBP" -> probeWebp(bytes)
            ascii(bytes, 0, 6) in setOf("GIF87a", "GIF89a") -> probeGif(bytes)
            ascii(bytes, 0, 4) == "RIFF" && ascii(bytes, 8, 4) == "WAVE" -> probeWav(bytes)
            ascii(bytes, 0, 4) == "fLaC" -> probeFlac(bytes)
            ascii(bytes, 0, 3) == "ID3" || (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && (bytes[1].toInt() and 0xE0) == 0xE0) ->
                MediaProbeResult(mimeType = "audio/mpeg", codec = "MP3", notes = listOf("duration_requires_full_decode"))
            bytes.size >= 12 && ascii(bytes, 4, 4) == "ftyp" -> probeMp4(bytes)
            bytes.size >= 4 && bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() &&
                bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte() ->
                MediaProbeResult(mimeType = "video/x-matroska", notes = listOf("ebml_duration_not_in_header"))
            ext == "png" -> probePng(bytes)
            ext in setOf("jpg", "jpeg") -> probeJpeg(bytes)
            else -> MediaProbeResult(notes = listOf("unknown_media_header"))
        }
    }

    fun probePng(bytes: ByteArray): MediaProbeResult {
        if (bytes.size < 24 || ascii(bytes, 12, 4) != "IHDR") return MediaProbeResult(mimeType = "image/png")
        return MediaProbeResult(
            width = u32be(bytes, 16).toInt(),
            height = u32be(bytes, 20).toInt(),
            mimeType = "image/png"
        )
    }

    fun probeGif(bytes: ByteArray): MediaProbeResult {
        if (bytes.size < 10) return MediaProbeResult(mimeType = "image/gif")
        return MediaProbeResult(width = u16le(bytes, 6), height = u16le(bytes, 8), mimeType = "image/gif")
    }

    fun probeWebp(bytes: ByteArray): MediaProbeResult {
        if (bytes.size < 30) return MediaProbeResult(mimeType = "image/webp")
        return when (ascii(bytes, 12, 4)) {
            "VP8X" -> MediaProbeResult(
                width = ((bytes[24].toInt() and 0xFF) or ((bytes[25].toInt() and 0xFF) shl 8) or
                    ((bytes[26].toInt() and 0xFF) shl 16)) + 1,
                height = ((bytes[27].toInt() and 0xFF) or ((bytes[28].toInt() and 0xFF) shl 8) or
                    ((bytes[29].toInt() and 0xFF) shl 16)) + 1,
                mimeType = "image/webp", codec = "VP8X"
            )
            "VP8 " -> if (bytes.size >= 30 && bytes[23] == 0x9D.toByte() &&
                bytes[24] == 0x01.toByte() && bytes[25] == 0x2A.toByte()
            ) {
                MediaProbeResult(
                    width = u16le(bytes, 26) and 0x3FFF,
                    height = u16le(bytes, 28) and 0x3FFF,
                    mimeType = "image/webp", codec = "VP8"
                )
            } else MediaProbeResult(mimeType = "image/webp", codec = "VP8")
            "VP8L" -> if (bytes.size >= 25 && bytes[20] == 0x2F.toByte()) {
                val bits = u32le(bytes, 21)
                MediaProbeResult(
                    width = (bits.toInt() and 0x3FFF) + 1,
                    height = ((bits.toInt() shr 14) and 0x3FFF) + 1,
                    mimeType = "image/webp", codec = "VP8L"
                )
            } else MediaProbeResult(mimeType = "image/webp", codec = "VP8L")
            else -> MediaProbeResult(mimeType = "image/webp")
        }
    }

    fun probeJpeg(bytes: ByteArray): MediaProbeResult {
        val exif = parseExif(bytes, stripGps = true)
        var pos = 2
        while (pos + 9 < bytes.size) {
            if (bytes[pos] != 0xFF.toByte()) { pos++; continue }
            while (pos < bytes.size && bytes[pos] == 0xFF.toByte()) pos++
            if (pos >= bytes.size) break
            val marker = bytes[pos].toInt() and 0xFF
            pos++
            if (marker == 0xD8 || marker == 0xD9 || marker == 0x01 || marker in 0xD0..0xD7) continue
            if (pos + 2 > bytes.size) break
            val segLen = u16be(bytes, pos)
            if (segLen < 2 || pos + segLen > bytes.size) break
            val isSof = marker in 0xC0..0xCF && marker !in setOf(0xC4, 0xC8, 0xCC)
            if (isSof && pos + 7 <= bytes.size) {
                return MediaProbeResult(
                    width = u16be(bytes, pos + 5),
                    height = u16be(bytes, pos + 3),
                    mimeType = "image/jpeg",
                    exifJson = exif.exifJson,
                    hasGps = exif.hasGps,
                    gpsStripped = exif.gpsStripped
                )
            }
            pos += segLen
        }
        return MediaProbeResult(
            mimeType = "image/jpeg",
            exifJson = exif.exifJson,
            hasGps = exif.hasGps,
            gpsStripped = exif.gpsStripped
        )
    }

    fun probeWav(bytes: ByteArray): MediaProbeResult {
        var pos = 12
        var sampleRate = 0L
        var byteRate = 0L
        var dataBytes = 0L
        while (pos + 8 <= bytes.size) {
            val id = ascii(bytes, pos, 4)
            val size = u32le(bytes, pos + 4)
            val body = pos + 8
            if (id == "fmt " && body + 16 <= bytes.size) {
                sampleRate = u32le(bytes, body + 4)
                byteRate = u32le(bytes, body + 8)
            } else if (id == "data") {
                dataBytes = size
                break
            }
            pos = body + size.toInt() + (size and 1L).toInt()
        }
        val durationMs = if (byteRate > 0) (dataBytes * 1000L / byteRate) else null
        return MediaProbeResult(
            durationMs = durationMs,
            mimeType = "audio/wav",
            codec = "PCM",
            notes = listOfNotNull("sample_rate_$sampleRate".takeIf { sampleRate > 0 })
        )
    }

    fun probeFlac(bytes: ByteArray): MediaProbeResult {
        // fLaC(4) + STREAMINFO header(4) + STREAMINFO body(34)
        if (bytes.size < 42) return MediaProbeResult(mimeType = "audio/flac", codec = "FLAC")
        val b = bytes
        val sampleRate = ((b[18].toInt() and 0xFF) shl 12) or ((b[19].toInt() and 0xFF) shl 4) or
            ((b[20].toInt() and 0xFF) shr 4)
        val totalSamples = ((b[20].toLong() and 0x0F) shl 32) or
            ((b[21].toLong() and 0xFF) shl 24) or ((b[22].toLong() and 0xFF) shl 16) or
            ((b[23].toLong() and 0xFF) shl 8) or (b[24].toLong() and 0xFF)
        val durationMs = if (sampleRate > 0 && totalSamples > 0) (totalSamples * 1000L / sampleRate) else null
        return MediaProbeResult(durationMs = durationMs, mimeType = "audio/flac", codec = "FLAC")
    }

    fun probeMp4(bytes: ByteArray): MediaProbeResult {
        val brand = ascii(bytes, 8, 4)
        var pos = 0
        var durationMs: Long? = null
        var width: Int? = null
        var height: Int? = null
        while (pos + 8 <= bytes.size) {
            var size = u32be(bytes, pos)
            var header = 8
            val type = ascii(bytes, pos + 4, 4)
            if (size == 1L && pos + 16 <= bytes.size) {
                size = u64be(bytes, pos + 8)
                header = 16
            } else if (size == 0L) {
                size = (bytes.size - pos).toLong()
            }
            if (size < header || pos + size > bytes.size) break
            when (type) {
                "mvhd" -> {
                    val version = bytes[pos + header].toInt() and 0xFF
                    if (version == 0 && pos + header + 20 <= bytes.size) {
                        val timescale = u32be(bytes, pos + header + 12)
                        val dur = u32be(bytes, pos + header + 16)
                        if (timescale > 0) durationMs = dur * 1000L / timescale
                    } else if (version == 1 && pos + header + 32 <= bytes.size) {
                        val timescale = u32be(bytes, pos + header + 20)
                        val dur = u64be(bytes, pos + header + 24)
                        if (timescale > 0) durationMs = dur * 1000L / timescale
                    }
                }
                "tkhd" -> {
                    val version = bytes[pos + header].toInt() and 0xFF
                    val wOff = pos + header + if (version == 0) 76 else 88
                    val hOff = wOff + 4
                    if (wOff + 8 <= bytes.size) {
                        val w = (u32be(bytes, wOff) shr 16).toInt()
                        val h = (u32be(bytes, hOff) shr 16).toInt()
                        if (w > 0 && h > 0 && width == null) { width = w; height = h }
                    }
                }
            }
            pos += size.toInt()
        }
        val mime = if (brand in setOf("M4A ", "dash", "mp41", "mp42")) "audio/mp4" else "video/mp4"
        return MediaProbeResult(width = width, height = height, durationMs = durationMs, mimeType = mime, codec = brand.trim())
    }

    /** 纯 Kotlin EXIF（TIFF IFD）解析；GPS 字段只读存在性，不写入 exifJson。 */
    fun parseExif(jpegBytes: ByteArray, stripGps: Boolean = true): ExifSummary {
        val app1 = findExifApp1(jpegBytes) ?: return ExifSummary()
        val tiff = app1 + 6 // skip "Exif\0\0"
        if (tiff + 8 > jpegBytes.size) return ExifSummary()
        val little = ascii(jpegBytes, tiff, 2) == "II"
        if (ascii(jpegBytes, tiff, 2) != "II" && ascii(jpegBytes, tiff, 2) != "MM") return ExifSummary()
        val magic = if (little) u16le(jpegBytes, tiff + 2) else u16be(jpegBytes, tiff + 2)
        if (magic != 42) return ExifSummary()
        val ifd0Offset = u32(jpegBytes, tiff + 4, little).toInt()
        val ifd0 = readIfd(jpegBytes, tiff, tiff + ifd0Offset, little) ?: return ExifSummary()
        val fields = LinkedHashMap<String, String>()

        fun tagValue(tags: List<IfdTag>, id: Int): String? = tags.firstOrNull { it.id == id }?.let { tag ->
            when (tag.type) {
                2 -> ascii(jpegBytes, tag.valueOffset(jpegBytes, tiff, little), tag.count.toInt().coerceAtMost(96))
                    .substringBefore('\u0000').trim().sanitize()
                3 -> if (tag.count == 1L) tag.inlineShort(jpegBytes, little).toString() else null
                4 -> if (tag.count == 1L) tag.inlineLong(jpegBytes, little).toString() else null
                5 -> {
                    val p = tag.valueOffset(jpegBytes, tiff, little)
                    if (p + 8 <= jpegBytes.size) {
                        val num = u32(jpegBytes, p, little)
                        val den = u32(jpegBytes, p + 4, little)
                        if (den > 0) {
                            val v = num.toDouble() / den.toDouble()
                            if (v == floor(v) && v < Long.MAX_VALUE.toDouble()) v.toLong().toString()
                            else "%.4f".format(v)
                        } else null
                    } else null
                }
                else -> null
            }
        }

        mapOf(
            "Make" to 0x010F, "Model" to 0x0110, "Orientation" to 0x0112, "DateTime" to 0x0132
        ).forEach { (key, id) -> tagValue(ifd0, id)?.let { fields[key] = it } }

        val exifIfdPointer = ifd0.firstOrNull { it.id == 0x8769 }?.inlineLong(jpegBytes, little)?.toInt()
        if (exifIfdPointer != null && exifIfdPointer > 0) {
            readIfd(jpegBytes, tiff, tiff + exifIfdPointer, little)?.let { exifIfd ->
                mapOf(
                    "DateTimeOriginal" to 0x9003, "ExposureTime" to 0x829A,
                    "FNumber" to 0x829D, "ISOSpeedRatings" to 0x8827, "FocalLength" to 0x920A
                ).forEach { (key, id) -> tagValue(exifIfd, id)?.let { fields[key] = it } }
            }
        }
        val hasGps = ifd0.any { it.id == 0x8825 && it.inlineLong(jpegBytes, little) > 0 }
        val json = if (fields.isEmpty()) null else
            JsonObject(fields.mapValues { JsonPrimitive(it.value) as JsonElement }).toString()
        return ExifSummary(exifJson = json, hasGps = hasGps, gpsStripped = stripGps)
    }

    private fun String.sanitize(): String = take(96).filter { it.code >= 32 && it != '\u0000' }.trim()

    private fun findExifApp1(bytes: ByteArray): Int? {
        var pos = 2
        while (pos + 4 <= bytes.size) {
            if (bytes[pos] != 0xFF.toByte()) { pos++; continue }
            while (pos < bytes.size && bytes[pos] == 0xFF.toByte()) pos++
            if (pos >= bytes.size) break
            val marker = bytes[pos].toInt() and 0xFF
            pos++
            if (marker == 0xD8 || marker == 0xD9 || marker == 0x01 || marker in 0xD0..0xD7) continue
            if (pos + 2 > bytes.size) break
            val len = u16be(bytes, pos)
            if (len < 2 || pos + len > bytes.size) break
            if (marker == 0xE1 && len >= 8 && ascii(bytes, pos + 2, 6) == "Exif\u0000\u0000") {
                return pos + 2
            }
            pos += len
        }
        return null
    }

    private data class IfdTag(val id: Int, val type: Int, val count: Long, val entryOffset: Int) {
        fun inlineShort(bytes: ByteArray, little: Boolean): Int =
            if (little) u16le(bytes, entryOffset + 8) else u16be(bytes, entryOffset + 8)

        fun inlineLong(bytes: ByteArray, little: Boolean): Long =
            u32(bytes, entryOffset + 8, little)

        fun valueOffset(bytes: ByteArray, tiff: Int, little: Boolean): Int {
            val inline = when (type) {
                2 -> count <= 4
                3 -> count <= 2
                4 -> count == 1L
                else -> false
            }
            return if (inline) entryOffset + 8 else tiff + u32(bytes, entryOffset + 8, little).toInt()
        }
    }

    private fun readIfd(bytes: ByteArray, tiff: Int, offset: Int, little: Boolean): List<IfdTag>? {
        if (offset < 0 || offset + 2 > bytes.size) return null
        val count = u16(bytes, offset, little)
        val entriesStart = offset + 2
        if (entriesStart + count * 12 > bytes.size) return null
        return (0 until count).map { i ->
            val p = entriesStart + i * 12
            IfdTag(
                id = u16(bytes, p, little),
                type = u16(bytes, p + 2, little),
                count = u32(bytes, p + 4, little),
                entryOffset = p
            )
        }
    }

    /** Android 侧补充：MediaMetadataRetriever 读取时长 / 分辨率，EXIF 仍走纯本地隔离解析。 */
    fun probeWithAndroid(context: Context, path: String, displayName: String = path.substringAfterLast('/')): MediaProbeResult {
        val head = runCatching { probeFile(File(path), displayName) }.getOrDefault(MediaProbeResult())
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            val mime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
            head.copy(
                width = w ?: head.width,
                height = h ?: head.height,
                durationMs = duration ?: head.durationMs,
                mimeType = mime ?: head.mimeType
            )
        } catch (_: Exception) {
            head
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun ascii(bytes: ByteArray, off: Int, len: Int): String {
        if (off < 0 || len < 0 || off + len > bytes.size) return ""
        return String(bytes, off, len, Charsets.ISO_8859_1)
    }

    private fun u16(bytes: ByteArray, off: Int, little: Boolean): Int =
        if (little) u16le(bytes, off) else u16be(bytes, off)

    private fun u16le(bytes: ByteArray, off: Int): Int =
        ((bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt() and 0xFF) shl 8))

    private fun u16be(bytes: ByteArray, off: Int): Int =
        ((bytes[off].toInt() and 0xFF) shl 8) or (bytes[off + 1].toInt() and 0xFF)

    private fun u32(bytes: ByteArray, off: Int, little: Boolean): Long =
        if (little) u32le(bytes, off) else u32be(bytes, off)

    private fun u32le(bytes: ByteArray, off: Int): Long =
        (bytes[off].toLong() and 0xFF) or ((bytes[off + 1].toLong() and 0xFF) shl 8) or
            ((bytes[off + 2].toLong() and 0xFF) shl 16) or ((bytes[off + 3].toLong() and 0xFF) shl 24)

    private fun u32be(bytes: ByteArray, off: Int): Long =
        ((bytes[off].toLong() and 0xFF) shl 24) or ((bytes[off + 1].toLong() and 0xFF) shl 16) or
            ((bytes[off + 2].toLong() and 0xFF) shl 8) or (bytes[off + 3].toLong() and 0xFF)

    private fun u64be(bytes: ByteArray, off: Int): Long =
        (u32be(bytes, off) shl 32) or (u32be(bytes, off + 4) and 0xFFFFFFFFL)
}
