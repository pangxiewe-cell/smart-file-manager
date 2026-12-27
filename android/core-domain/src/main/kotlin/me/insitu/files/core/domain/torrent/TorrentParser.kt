package me.insitu.files.core.domain.torrent

import me.insitu.files.core.domain.parser.ProbeSource
import java.security.MessageDigest

class BencodeException(message: String, cause: Throwable? = null) : Exception(message, cause)

sealed interface BValue {
    data class BInt(val value: Long) : BValue
    class BStr(val bytes: ByteArray) : BValue {
        override fun equals(other: Any?): Boolean = other is BStr && bytes.contentEquals(other.bytes)
        override fun hashCode(): Int = bytes.contentHashCode()
    }
    data class BList(val items: List<BValue>) : BValue
    data class BDict(val entries: Map<String, BValue>) : BValue
}

data class TorrentFileItem(
    val innerPath: String,
    val sizeBytes: Long,
    val fileIndex: Int
)

data class TorrentMetadata(
    val infoHashSha1Hex: String,
    val name: String,
    val totalBytes: Long,
    val files: List<TorrentFileItem>,
    val fileCount: Int,
    val skippedUnsafeEntries: Int,
    val pieceLength: Long?,
    val isPrivate: Boolean,
    val creationDateSec: Long?,
    val comment: String?,
    val hasAnnounce: Boolean
)

data class TorrentParseResult(
    val success: Boolean,
    val metadata: TorrentMetadata?,
    val errorCode: String? = null,
    val errorMessage: String? = null
)

interface TorrentParser {
    fun parse(source: ProbeSource, displayName: String): TorrentParseResult
}

class BencodeTorrentParser : TorrentParser {

    companion object {
        const val MAX_TORRENT_BYTES: Long = 32L * 1024L * 1024L
        const val MAX_DEPTH: Int = 64
        const val MAX_COLLECTION_ITEMS: Int = 200_000
        const val MAX_SINGLE_STRING_BYTES: Int = 8 * 1024 * 1024
        const val MAX_FILES_RETURNED: Int = 100_000
        const val MAX_NAME_CHARS: Int = 512
    }

    fun parse(bytes: ByteArray, displayName: String = "seed.torrent"): TorrentParseResult =
        parse(byteArrayProbeSource(bytes), displayName)

    override fun parse(source: ProbeSource, displayName: String): TorrentParseResult {
        return try {
            require(source.sizeBytes > 0) { "empty_file" }
            if (source.sizeBytes > MAX_TORRENT_BYTES) {
                return TorrentParseResult(false, null, "TOO_LARGE", "种子元数据文件超过 32MB 上限")
            }
            val raw = source.readSlice(0, source.sizeBytes.toInt())
            val reader = Reader(raw)
            val root = reader.readValue(0) as? BValue.BDict
                ?: throw BencodeException("根元素不是 Bencode 字典")
            reader.requireEndOfStream()

            val infoValue = root.entries["info"] as? BValue.BDict
                ?: throw BencodeException("缺少 info 字典")
            val infoRange = reader.topLevelValueRanges["info"]
                ?: throw BencodeException("缺少 info 原始字节区间")
            val rawInfoSlice = raw.copyOfRange(infoRange.first, infoRange.second)
            val infoHash = sha1Hex(rawInfoSlice)

            val utf8Name = (infoValue.entries["name.utf-8"] as? BValue.BStr)
                ?.let { decodeUtf8Safe(it.bytes, MAX_NAME_CHARS) }
            val rawName = utf8Name ?: (infoValue.entries["name"] as? BValue.BStr)
                ?.let { decodeUtf8Safe(it.bytes, MAX_NAME_CHARS) }
            val cleanRootName = sanitizeSegment(rawName).ifBlank {
                sanitizeSegment(displayName.removeSuffix(".torrent")).ifBlank { "torrent" }
            }

            val pieceLength = (infoValue.entries["piece length"] as? BValue.BInt)
                ?.value?.takeIf { it > 0 }
            val isPrivate = (infoValue.entries["private"] as? BValue.BInt)?.value == 1L

            val filesList = infoValue.entries["files"] as? BValue.BList
            val parsedFiles = mutableListOf<TorrentFileItem>()
            var totalBytes = 0L
            var skippedUnsafe = 0
            var skippedOverflow = 0

            if (filesList != null) {
                filesList.items.take(MAX_FILES_RETURNED).forEachIndexed { idx, item ->
                    val fd = item as? BValue.BDict ?: run { skippedUnsafe++; return@forEachIndexed }
                    val len = (fd.entries["length"] as? BValue.BInt)?.value
                    if (len == null || len < 0) { skippedUnsafe++; return@forEachIndexed }
                    totalBytes = safeAdd(totalBytes, len) ?: run {
                        skippedOverflow++; return@forEachIndexed
                    }
                    val pathVal = (fd.entries["path.utf-8"] as? BValue.BList)
                        ?: (fd.entries["path"] as? BValue.BList)
                    val rawSegments = pathVal?.items?.mapNotNull {
                        (it as? BValue.BStr)?.let { s -> decodeUtf8Safe(s.bytes, MAX_NAME_CHARS) }
                    } ?: emptyList()
                    val cleanRel = sanitizeRelativePath(rawSegments)
                    if (cleanRel.isBlank()) {
                        skippedUnsafe++
                    } else {
                        parsedFiles.add(TorrentFileItem(cleanRel, len, idx))
                    }
                }
            } else {
                val singleLen = (infoValue.entries["length"] as? BValue.BInt)?.value
                    ?: throw BencodeException("info 缺少 length 或 files")
                if (singleLen < 0) throw BencodeException("文件长度不能为负")
                totalBytes = singleLen
                parsedFiles.add(TorrentFileItem(cleanRootName, singleLen, 0))
            }

            val creationDate = (root.entries["creation date"] as? BValue.BInt)?.value?.takeIf { it > 0 }
            val comment = (root.entries["comment.utf-8"] as? BValue.BStr)
                ?.let { decodeUtf8Safe(it.bytes, 1000) }
                ?: (root.entries["comment"] as? BValue.BStr)?.let { decodeUtf8Safe(it.bytes, 1000) }
            val hasAnnounce = root.entries.containsKey("announce") || root.entries.containsKey("announce-list")

            TorrentParseResult(
                success = true,
                metadata = TorrentMetadata(
                    infoHashSha1Hex = infoHash,
                    name = cleanRootName,
                    totalBytes = totalBytes,
                    files = parsedFiles,
                    fileCount = parsedFiles.size,
                    skippedUnsafeEntries = skippedUnsafe + skippedOverflow,
                    pieceLength = pieceLength,
                    isPrivate = isPrivate,
                    creationDateSec = creationDate,
                    comment = comment,
                    hasAnnounce = hasAnnounce
                )
            )
        } catch (e: BencodeException) {
            TorrentParseResult(false, null, "BENCODE_INVALID", e.message)
        } catch (e: IllegalArgumentException) {
            TorrentParseResult(false, null, "TORRENT_META_INVALID", e.message)
        }
    }

    private fun byteArrayProbeSource(bytes: ByteArray): ProbeSource = object : ProbeSource {
        override val sizeBytes: Long = bytes.size.toLong()
        override fun readSlice(offset: Long, length: Int): ByteArray =
            bytes.copyOfRange(offset.toInt(), (offset.toInt() + length).coerceAtMost(bytes.size))
        override fun sha256(): String = ""
        override fun xxhash64Hex(): String = ""
        override fun quickXxhash64Hex(): String = ""
    }

    private fun decodeUtf8Safe(bytes: ByteArray, maxChars: Int): String =
        String(bytes, Charsets.UTF_8).take(maxChars)

    private fun sanitizeSegment(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val cleaned = raw.replace('\u0000', ' ')
            .replace('/', '_').replace('\\', '_')
            .trim().trim('.')
            .filter { it.code >= 32 }
        return if (cleaned == "." || cleaned == "..") "" else cleaned.take(200)
    }

    private fun sanitizeRelativePath(rawSegments: List<String>): String {
        val safeParts = mutableListOf<String>()
        for (seg in rawSegments) {
            for (piece in seg.split('/', '\\')) {
                val s = sanitizeSegment(piece)
                if (s.isNotBlank() && s != "..") safeParts.add(s)
            }
        }
        return safeParts.joinToString("/")
    }

    private fun safeAdd(a: Long, b: Long): Long? {
        if (b < 0 || a > Long.MAX_VALUE - b) return null
        return a + b
    }

    private fun sha1Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(bytes)
            .joinToString("") { b -> "%02x".format(b.toInt() and 0xFF) }

    private class Reader(private val buf: ByteArray) {
        var pos: Int = 0
        val topLevelValueRanges = LinkedHashMap<String, Pair<Int, Int>>()

        fun requireEndOfStream() {
            if (pos != buf.size) throw BencodeException("Bencode 结束后存在多余尾部字节")
        }

        fun readValue(depth: Int, keyForRange: String? = null): BValue {
            if (depth > MAX_DEPTH) throw BencodeException("Bencode 嵌套深度超过 $MAX_DEPTH")
            if (pos >= buf.size) throw BencodeException("意外的字节流结束")
            val start = pos
            return when (val tag = buf[pos].toInt() and 0xFF) {
                'i'.code -> parseInt()
                'l'.code -> {
                    pos++
                    val items = ArrayList<BValue>()
                    while (true) {
                        if (pos >= buf.size) throw BencodeException("列表未闭合")
                        if ((buf[pos].toInt() and 0xFF) == 'e'.code) { pos++; break }
                        items.add(readValue(depth + 1))
                        if (items.size > MAX_COLLECTION_ITEMS) throw BencodeException("列表元素过多")
                    }
                    BValue.BList(items)
                }
                'd'.code -> {
                    pos++
                    val map = LinkedHashMap<String, BValue>()
                    while (true) {
                        if (pos >= buf.size) throw BencodeException("字典未闭合")
                        if ((buf[pos].toInt() and 0xFF) == 'e'.code) { pos++; break }
                        val keyBytes = readStringBytes()
                        val key = String(keyBytes, Charsets.ISO_8859_1)
                        if (map.containsKey(key)) throw BencodeException("字典存在重复键: $key")
                        val valStart = pos
                        val value = readValue(depth + 1)
                        val valEnd = pos
                        if (depth == 0) topLevelValueRanges[key] = valStart to valEnd
                        map[key] = value
                    }
                    BValue.BDict(map)
                }
                in '0'.code..'9'.code -> BValue.BStr(readStringBytes())
                else -> throw BencodeException("未知 Bencode 类型标记: $tag 于偏移 $start")
            }
        }

        private fun parseInt(): BValue.BInt {
            pos++
            val numStart = pos
            var negative = false
            if (pos < buf.size && buf[pos] == '-'.code.toByte()) { negative = true; pos++ }
            if (pos >= buf.size || buf[pos] !in '0'.code.toByte()..'9'.code.toByte()) {
                throw BencodeException("非法整数格式（缺少数字）")
            }
            if (buf[pos] == '0'.code.toByte() && pos + 1 < buf.size && buf[pos + 1] != 'e'.code.toByte()) {
                throw BencodeException("整数存在前导零")
            }
            if (negative && buf[pos] == '0'.code.toByte()) throw BencodeException("不允许 i-0e 负零")
            while (pos < buf.size && buf[pos] != 'e'.code.toByte()) {
                val b = buf[pos]
                if (b < '0'.code.toByte() || b > '9'.code.toByte()) throw BencodeException("整数包含非数字字符")
                pos++
                if (pos - numStart > 19) throw BencodeException("整数超出 Long 范围")
            }
            if (pos >= buf.size || buf[pos] != 'e'.code.toByte()) throw BencodeException("整数缺少 e 终止符")
            val numText = String(buf, numStart, pos - numStart, Charsets.US_ASCII)
            pos++
            val value = try {
                numText.toLong()
            } catch (e: NumberFormatException) {
                throw BencodeException("整数溢出 Long", e)
            }
            return BValue.BInt(value)
        }

        private fun readStringBytes(): ByteArray {
            val lenStart = pos
            while (pos < buf.size && buf[pos] != ':'.code.toByte()) {
                val b = buf[pos]
                if (b < '0'.code.toByte() || b > '9'.code.toByte()) throw BencodeException("字符串长度含非数字字符")
                pos++
                if (pos - lenStart > 8) throw BencodeException("字符串长度数值过大")
            }
            if (pos >= buf.size || buf[pos] != ':'.code.toByte()) throw BencodeException("字符串缺少冒号")
            val lenText = String(buf, lenStart, pos - lenStart, Charsets.US_ASCII)
            if (lenText.isEmpty()) throw BencodeException("字符串长度为空")
            if (lenText.length > 1 && lenText[0] == '0') throw BencodeException("字符串长度前导零")
            val len = lenText.toLongOrNull() ?: throw BencodeException("字符串长度非法")
            if (len > MAX_SINGLE_STRING_BYTES) throw BencodeException("单字符串超过 8MB 上限")
            pos++
            if (len > buf.size - pos) throw BencodeException("字符串声明长度超出剩余字节")
            val bytes = buf.copyOfRange(pos, pos + len.toInt())
            pos += len.toInt()
            return bytes
        }
    }
}
