package me.insitu.files.core.domain.parser

import me.insitu.files.core.domain.torrent.BencodeTorrentParser

typealias TorrentMetadata = me.insitu.files.core.domain.torrent.TorrentMetadata
typealias TorrentFileItem = me.insitu.files.core.domain.torrent.TorrentFileItem
typealias TorrentParseResult = me.insitu.files.core.domain.torrent.TorrentParseResult

/** TASK-05A 指定入口：纯 Kotlin .torrent Bencode 轻量解析器（深度上限 64，不读取 announce 内容）。 */
class BencodeParser : me.insitu.files.core.domain.torrent.TorrentParser {
    private val delegate = BencodeTorrentParser()

    override fun parse(source: ProbeSource, displayName: String): TorrentParseResult =
        delegate.parse(source, displayName)

    fun parse(bytes: ByteArray, displayName: String = "seed.torrent"): TorrentParseResult =
        delegate.parse(bytes, displayName)

    companion object {
        const val MAX_DEPTH: Int = BencodeTorrentParser.MAX_DEPTH
    }
}
