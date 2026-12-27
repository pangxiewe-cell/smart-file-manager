package me.insitu.files.core.parser.pdf

import me.insitu.files.core.domain.model.ContentSegmentData
import me.insitu.files.core.domain.model.ParseStatus
import me.insitu.files.core.domain.parser.ContentExtractor
import me.insitu.files.core.domain.parser.ExtractRequest
import me.insitu.files.core.domain.parser.ExtractResult
import me.insitu.files.core.domain.parser.ProbeResult
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale

/**
 * PDF 文本层提取（PDFBox-Android）：按页分段写入 content_segments、检测加密容器、
 * 以「平均每页有效字符 < 50」判定扫描版 needs_ocr；100 页 / 200MB 防 OOM 上限。
 * 纯本地解析，不联网、不落盘。
 */
class PdfTextExtractor : ContentExtractor {

    override val extractorId: String = "pdfbox_android_text_layer"
    override val parserVersion: Int = 1

    companion object {
        const val MAX_PAGES: Int = 100
        const val MAX_PDF_BYTES: Long = 200L * 1024L * 1024L
        const val MIN_AVG_CHARS_PER_PAGE_FOR_OCR: Int = 50
        const val TRUNCATION_MARKER: String = "\n[TRUNCATED: 超过 100 页上限，仅索引前 100 页]"

        /** 纯 JVM 扫描版判定，便于单测覆盖。 */
        fun evaluateNeedsOcr(totalEffectiveChars: Int, indexedPages: Int): Boolean =
            indexedPages <= 0 || totalEffectiveChars.toDouble() / indexedPages.toDouble() < MIN_AVG_CHARS_PER_PAGE_FOR_OCR

        private fun readBounded(input: java.io.InputStream, limit: Long): Pair<ByteArray, Boolean> {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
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

    override fun supports(probe: ProbeResult, extension: String): Boolean =
        extension.trimStart('.').lowercase(Locale.ROOT) == "pdf" ||
            probe.detectedFormat.uppercase(Locale.ROOT) == "PDF"

    override suspend fun extract(request: ExtractRequest): ExtractResult {
        val effectiveLimit = minOf(request.maxBytesToRead, MAX_PDF_BYTES)
        val (bytes, tooLarge) = try {
            request.openStream().use { readBounded(it, effectiveLimit) }
        } catch (e: Exception) {
            return failed(ParseStatus.FAILED, "PDF_READ_FAILED", e.message)
        }
        if (tooLarge || request.sizeBytes > MAX_PDF_BYTES) {
            return failed(ParseStatus.TOO_LARGE, "PDF_TOO_LARGE", "PDF 超过 200MB 上限，拒绝全文解析")
        }

        var document: PDDocument? = null
        return try {
            // 空口令加载：无加密与仅设 owner 口令的 PDF 均可正常打开；需要用户口令时抛 InvalidPasswordException。
            document = PDDocument.load(ByteArrayInputStream(bytes), "")
            val totalPages = document.numberOfPages
            val pageLimit = minOf(MAX_PAGES, request.maxPages.coerceAtLeast(1))
            val indexedPages = minOf(totalPages, pageLimit)
            val truncatedByPages = totalPages > indexedPages
            if (indexedPages == 0) {
                return failed(ParseStatus.EMPTY, "PDF_NO_PAGES", "PDF 无可读页面")
            }

            val stripper = PDFTextStripper()
            val segments = mutableListOf<ContentSegmentData>()
            var effectiveChars = 0
            for (page in 1..indexedPages) {
                stripper.startPage = page
                stripper.endPage = page
                val raw = stripper.getText(document).orEmpty()
                val clean = raw.lineSequence()
                    .map { it.trimEnd() }
                    .filter { it.isNotBlank() }
                    .joinToString("\n")
                    .trim()
                effectiveChars += clean.length
                if (clean.isNotEmpty()) {
                    segments.add(ContentSegmentData(segments.size, page, null, "PDF_PAGE", clean))
                }
            }

            val needsOcr = evaluateNeedsOcr(effectiveChars, indexedPages)
            val limit = request.maxChars.coerceAtLeast(1)
            var full = segments.joinToString("\n") { it.normalizedText }
            val truncatedByChars = full.length > limit
            if (truncatedByChars) full = full.take(limit)
            val truncated = truncatedByPages || truncatedByChars
            if (truncatedByPages) full += TRUNCATION_MARKER

            ExtractResult(
                status = if (truncated) ParseStatus.PARTIAL else ParseStatus.OK,
                segments = segments,
                fullTextForIndex = full,
                truncated = truncated,
                needsOcr = needsOcr,
                isEncryptedContainer = false,
                parserVersion = parserVersion
            )
        } catch (e: InvalidPasswordException) {
            failed(ParseStatus.ENCRYPTED, "PDF_ENCRYPTED", "PDF 已加密，端侧无法提取文本层", true)
        } catch (e: NoClassDefFoundError) {
            // 排除 BouncyCastle 后，加密 PDF 触碰可选安全提供方时可能抛 NoClassDefFoundError；降级为加密容器而非崩溃。
            failed(ParseStatus.ENCRYPTED, "PDF_ENCRYPTED", "PDF 加密或安全解析依赖不可用，端侧无法提取文本层", true)
        } catch (e: LinkageError) {
            failed(ParseStatus.ENCRYPTED, "PDF_ENCRYPTED", "PDF 解析依赖链接失败，已降级为加密/不可解析容器", true)
        } catch (e: IOException) {
            failed(ParseStatus.CORRUPTED, "PDF_CORRUPTED", e.message)
        } catch (e: Exception) {
            failed(ParseStatus.CORRUPTED, "PDF_PARSE_FAILED", e.message)
        } finally {
            runCatching { document?.close() }
        }
    }

    private fun failed(
        status: ParseStatus,
        code: String,
        message: String?,
        encrypted: Boolean = false
    ): ExtractResult = ExtractResult(
        status = status,
        segments = emptyList(),
        fullTextForIndex = "",
        truncated = false,
        needsOcr = false,
        isEncryptedContainer = encrypted,
        errorCode = code,
        errorMessage = message,
        parserVersion = parserVersion
    )
}
