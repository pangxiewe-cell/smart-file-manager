package me.insitu.files.core.parser.office

import me.insitu.files.core.domain.model.ParseStatus
import me.insitu.files.core.domain.parser.ContentExtractor
import me.insitu.files.core.domain.parser.ExtractRequest
import me.insitu.files.core.domain.parser.ExtractResult
import me.insitu.files.core.domain.parser.OoxmlExtractor
import me.insitu.files.core.domain.parser.ProbeResult
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale

/**
 * Android 侧 OOXML 提取适配器：复用 :core-domain 的纯 Kotlin StAX 实现
 * （ZipInputStream + XMLInputFactory，零 java.awt / 零 Apache POI）。
 * 对加密 OOXML（OLE2 容器）与损坏包做优雅降级，不抛异常给索引管线。
 */
class AndroidOoxmlExtractor(
    private val delegate: OoxmlExtractor = OoxmlExtractor()
) : ContentExtractor {

    override val extractorId: String = "android_ooxml_stax"
    override val parserVersion: Int = delegate.parserVersion

    override fun supports(probe: ProbeResult, extension: String): Boolean =
        delegate.supports(probe, extension) ||
            extension.trimStart('.').lowercase(Locale.ROOT) in setOf("docx", "xlsx", "pptx") ||
            probe.detectedFormat.uppercase(Locale.ROOT) == "OOXML"

    override suspend fun extract(request: ExtractRequest): ExtractResult {
        if (request.probe.isEncrypted) {
            return ExtractResult(
                status = ParseStatus.ENCRYPTED,
                segments = emptyList(),
                fullTextForIndex = "",
                truncated = false,
                needsOcr = false,
                isEncryptedContainer = true,
                errorCode = "OOXML_ENCRYPTED_OLE2",
                errorMessage = "加密的 Office 文档无法在端侧提取文本层",
                parserVersion = parserVersion
            )
        }
        return try {
            val bytes = request.openStream().use { readBounded(it, request.maxBytesToRead) }
            runExtract(bytes, request.displayName, request.maxChars)
        } catch (e: Exception) {
            corrupted("OOXML_PARSE_FAILED", e.message)
        }
    }

    fun extract(bytes: ByteArray, displayName: String = "doc.docx", maxChars: Int = 500_000): ExtractResult =
        runExtract(bytes, displayName, maxChars)

    private fun runExtract(bytes: ByteArray, displayName: String, maxChars: Int): ExtractResult {
        // ZipInputStream 对非 ZIP 字节会直接返回空条目列表，需先校验容器魔数，
        // 避免损坏的 OOXML 被下游误判为 UNSUPPORTED 而非 CORRUPTED。
        if (!isZipMagic(bytes)) return corrupted("OOXML_CORRUPTED", "OOXML 容器不是合法 ZIP 格式")
        return delegate.extract(bytes, displayName, maxChars).copy(parserVersion = parserVersion)
    }

    private fun corrupted(errorCode: String, message: String?): ExtractResult = ExtractResult(
        status = ParseStatus.CORRUPTED,
        segments = emptyList(),
        fullTextForIndex = "",
        truncated = false,
        needsOcr = false,
        errorCode = errorCode,
        errorMessage = message,
        parserVersion = parserVersion
    )

    private fun isZipMagic(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            ((bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()) ||
                (bytes[2] == 0x05.toByte() && bytes[3] == 0x06.toByte()) ||
                (bytes[2] == 0x07.toByte() && bytes[3] == 0x08.toByte()))

    private fun readBounded(input: InputStream, limit: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > limit) throw IllegalArgumentException("OOXML 文件超过读取上限")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
