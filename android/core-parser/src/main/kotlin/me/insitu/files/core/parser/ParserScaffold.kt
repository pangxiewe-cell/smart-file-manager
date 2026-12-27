package me.insitu.files.core.parser

import me.insitu.files.core.domain.parser.ContentExtractor
import me.insitu.files.core.domain.parser.FileProbe
import me.insitu.files.core.parser.office.AndroidOoxmlExtractor
import me.insitu.files.core.parser.pdf.PdfTextExtractor
import me.insitu.files.core.parser.probe.MagicBytesFileProbe
import me.insitu.files.core.parser.text.TextAndCodeExtractor

/**
 * Entry scaffold for Android-side content extraction adapters.
 * Pure JVM OOXML / Bencode / Magic probe / Zip safety live in :core-domain;
 * PDF text-layer (PDFBox-Android), ZIP4J archive adapter and OCR adapter
 * plug into these contracts in M1. No network and no physical file writes occur here.
 */
class ParserScaffold {
    val probe: FileProbe = MagicBytesFileProbe
    val zipArchiveSafety = ZipArchivePolicySummary

    fun defaultExtractors(): List<ContentExtractor> = listOf(
        AndroidOoxmlExtractor(),
        PdfTextExtractor(),
        TextAndCodeExtractor()
    )
}

object ZipArchivePolicySummary {
    const val UTF8_FALLBACK_CHARSET: String = "GBK"
    const val STREAM_BUFFER_BYTES: Int = 64 * 1024
}
