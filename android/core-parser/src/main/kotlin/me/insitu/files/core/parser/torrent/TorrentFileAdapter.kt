package me.insitu.files.core.parser.torrent

import me.insitu.files.core.domain.model.TorrentMeta
import me.insitu.files.core.domain.model.TorrentMetaFile
import me.insitu.files.core.domain.parser.BencodeParser
import me.insitu.files.core.domain.parser.ProbeSource
import me.insitu.files.core.domain.parser.TorrentParseResult
import me.insitu.files.core.domain.torrent.BencodeTorrentParser
import me.insitu.files.core.domain.torrent.TorrentParser
import me.insitu.files.core.parser.probe.MagicBytesFileProbe
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

/**
 * 本地 .torrent 文件适配层：复用 :core-domain 的 BencodeParser / TorrentParser。
 *
 * 安全铁律：只提取种子名、内部文件列表、总大小与 info_hash；
 * 绝不解析/暴露 tracker announce URL，绝不发起任何联网请求，绝不挪动 BT 做种目录。
 */
class TorrentFileAdapter(
    private val parser: TorrentParser = BencodeParser()
) {

    companion object {
        const val MAX_TORRENT_BYTES: Long = BencodeTorrentParser.MAX_TORRENT_BYTES
    }

    fun parse(bytes: ByteArray, displayName: String = "seed.torrent"): TorrentParseResult =
        if (parser is BencodeParser) {
            parser.parse(bytes, displayName)
        } else {
            parser.parse(MagicBytesFileProbe.ByteArrayProbeSource(bytes), displayName)
        }

    fun parse(source: ProbeSource, displayName: String = "seed.torrent"): TorrentParseResult =
        parser.parse(source, displayName)

    fun parseFile(file: File): TorrentParseResult = try {
        if (file.length() > MAX_TORRENT_BYTES) {
            TorrentParseResult(false, null, "TOO_LARGE", "种子元数据文件超过 32MB 上限")
        } else {
            file.inputStream().use { input ->
                val (bytes, truncated) = readBounded(input, MAX_TORRENT_BYTES)
                if (truncated) TorrentParseResult(false, null, "TOO_LARGE", "种子元数据文件超过 32MB 上限")
                else parse(bytes, file.name)
            }
        }
    } catch (e: Exception) {
        TorrentParseResult(false, null, "TORRENT_READ_FAILED", e.message)
    }

    /** 映射为领域层 TorrentMeta（仅包含元数据字段，无 announce 内容）。 */
    fun toDomainMeta(result: TorrentParseResult): TorrentMeta? {
        val m = result.metadata ?: return null
        return TorrentMeta(
            name = m.name,
            totalBytes = m.totalBytes,
            files = m.files.map { TorrentMetaFile(it.innerPath, it.sizeBytes) },
            infoHashSha1Hex = m.infoHashSha1Hex,
            fileCount = m.fileCount
        )
    }

    /** 内部文件名列表，供 FTS5 实现「未下载先搜索」；绝不返回 tracker 地址。 */
    fun ftsInnerFileNames(result: TorrentParseResult): List<String> =
        result.metadata?.files?.map { it.innerPath }?.filter { it.isNotBlank() }.orEmpty()

    private fun readBounded(input: InputStream, limit: Long): Pair<ByteArray, Boolean> {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (total + n > limit) {
                out.write(buf, 0, (limit - total).toInt().coerceAtLeast(0))
                return out.toByteArray() to true
            }
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray() to false
    }
}
