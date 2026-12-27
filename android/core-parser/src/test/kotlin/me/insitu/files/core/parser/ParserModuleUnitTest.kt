package me.insitu.files.core.parser

import kotlinx.coroutines.runBlocking
import me.insitu.files.core.domain.model.ParseStatus
import me.insitu.files.core.domain.model.PrimaryCategory
import me.insitu.files.core.domain.parser.ArchiveListRequest
import me.insitu.files.core.domain.parser.ExtractRequest
import me.insitu.files.core.domain.parser.OcrBlock
import me.insitu.files.core.domain.parser.OcrImageFrame
import me.insitu.files.core.domain.parser.OcrPixelFormat
import me.insitu.files.core.domain.parser.ProbeResult
import me.insitu.files.core.parser.apk.ApkManifestParser
import me.insitu.files.core.parser.archive.ZipArchiveReader
import me.insitu.files.core.parser.media.MediaMetadataProbe
import me.insitu.files.core.parser.ocr.PaddleOcrEngineAdapter
import me.insitu.files.core.parser.office.AndroidOoxmlExtractor
import me.insitu.files.core.parser.pdf.PdfTextExtractor
import me.insitu.files.core.parser.probe.MagicBytesFileProbe
import me.insitu.files.core.parser.text.TextAndCodeExtractor
import me.insitu.files.core.parser.torrent.TorrentFileAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** :core-parser 纯 JVM JUnit 5 单元测试（零 Android Framework / 零联网 / 零落盘依赖）。 */
class ParserModuleUnitTest {

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "")
        return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    private fun zipOf(entries: Map<String, ByteArray>): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            entries.forEach { (name, content) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(content)
                zos.closeEntry()
            }
        }
        return bos.toByteArray()
    }

    private fun zipOfText(entries: Map<String, String>): ByteArray =
        zipOf(entries.mapValues { (_, v) -> v.toByteArray(Charsets.UTF_8) })

    private fun probeOf(format: String, ext: String, encrypted: Boolean = false): ProbeResult = ProbeResult(
        detectedFormat = format,
        mimeType = "application/octet-stream",
        magicHex = "",
        extensionMismatch = false,
        isEncrypted = encrypted,
        primaryCategory = PrimaryCategory.DOCUMENT,
        isArchiveContainer = false,
        isApkFamily = false
    )

    private fun extractRequest(bytes: ByteArray, name: String, probe: ProbeResult): ExtractRequest = ExtractRequest(
        fileId = "f1",
        displayName = name,
        sizeBytes = bytes.size.toLong(),
        contentHash = null,
        probe = probe,
        openStream = { ByteArrayInputStream(bytes) }
    )

    private fun listRequest(bytes: ByteArray, name: String = "test.zip"): ArchiveListRequest = ArchiveListRequest(
        fileId = "f-zip",
        fileSizeBytes = bytes.size.toLong(),
        displayName = name,
        openStream = { ByteArrayInputStream(bytes) }
    )

    @Test
    fun `magic bytes detect disguised extensions and restore real formats`() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0)
        val pngAsTxt = MagicBytesFileProbe.probe(png, "notes.txt")
        assertEquals("PNG", pngAsTxt.detectedFormat)
        assertTrue(pngAsTxt.extensionMismatch)
        assertEquals(PrimaryCategory.IMAGE, pngAsTxt.primaryCategory)

        val zip = zipOfText(mapOf("a.txt" to "hello"))
        val zipAsPdf = MagicBytesFileProbe.probe(zip, "report.pdf")
        assertEquals("ZIP", zipAsPdf.detectedFormat)
        assertTrue(zipAsPdf.extensionMismatch)
        assertTrue(zipAsPdf.isArchiveContainer)

        val pdfAsZip = MagicBytesFileProbe.probe("%PDF-1.7\n1 0 obj".toByteArray(Charsets.US_ASCII), "doc.zip")
        assertEquals("PDF", pdfAsZip.detectedFormat)
        assertTrue(pdfAsZip.extensionMismatch)

        val apk = MagicBytesFileProbe.probe(zip, "app.apk")
        assertEquals("APK_ZIP", apk.detectedFormat)
        assertTrue(apk.isApkFamily)
        assertFalse(apk.extensionMismatch)

        val jar = MagicBytesFileProbe.probe(zip, "mod.jar")
        assertEquals("JAR_ZIP", jar.detectedFormat)
        assertTrue(jar.primaryCategory == PrimaryCategory.MOD_RESOURCE)

        val cases = mapOf(
            "RAR4" to ("Rar!\u001A\u0007\u0000".toByteArray(Charsets.ISO_8859_1) to "x.rar"),
            "RAR5" to ("Rar!\u001A\u0007\u0001\u0000".toByteArray(Charsets.ISO_8859_1) to "x.rar"),
            "7Z" to (hexToBytes("377abcaf271c") to "x.7z"),
            "GZIP" to (hexToBytes("1f8b08") to "x.gz"),
            "WEBP" to ("RIFF".toByteArray() + byteArrayOf(0, 0, 0, 0) + "WEBP".toByteArray() to "x.webp"),
            "MP4" to (byteArrayOf(0, 0, 0, 0x18) + "ftypisom".toByteArray() to "x.mp4"),
            "ELF" to (hexToBytes("7f454c46") to "lib.so"),
            "GGUF" to ("GGUF".toByteArray() to "model.gguf"),
            "ONNX" to (hexToBytes("089601") to "model.onnx"),
            "TTF" to (hexToBytes("00010000") to "font.ttf"),
            "OTF" to ("OTTO".toByteArray() to "font.otf"),
            "OLE2" to (hexToBytes("d0cf11e0a1b11ae1") to "encrypted.docx")
        )
        cases.forEach { (expected, pair) ->
            val result = MagicBytesFileProbe.probe(pair.first, pair.second)
            assertEquals(expected, result.detectedFormat, "format mismatch for $expected")
        }
        assertTrue(MagicBytesFileProbe.probe(cases.getValue("OLE2").first, "encrypted.docx").isEncrypted)

        val tar = ByteArray(512)
        "ustar".toByteArray(Charsets.US_ASCII).copyInto(tar, 257)
        assertEquals("TAR", MagicBytesFileProbe.probe(tar, "archive.tar").detectedFormat)
    }

    @Test
    fun `text extractor detects Chinese encodings and blocks binary disguise`() {
        val sample = "原位文件管理 InSitu 中文编码测试"
        val encodings = listOf(
            "UTF-8" to sample.toByteArray(Charsets.UTF_8),
            "UTF-8 BOM" to byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + sample.toByteArray(Charsets.UTF_8),
            "UTF-16LE" to byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + sample.toByteArray(Charsets.UTF_16LE),
            "UTF-16BE" to byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + sample.toByteArray(Charsets.UTF_16BE),
            "UTF-16LE_NO_BOM" to sample.toByteArray(Charsets.UTF_16LE),
            "UTF-16BE_NO_BOM" to sample.toByteArray(Charsets.UTF_16BE),
            "GBK" to sample.toByteArray(Charset.forName("GBK")),
            "GB18030" to (sample + "𠮷").toByteArray(Charset.forName("GB18030"))
        )
        encodings.forEach { (label, bytes) ->
            val detected = TextAndCodeExtractor.detectEncoding(bytes)
            val result = TextAndCodeExtractor.extractText(bytes, "note.txt")
            assertTrue(result.fullTextForIndex.contains("原位"), "encoding $label detected as $detected")
            assertEquals(ParseStatus.OK, result.status, "encoding $label")
        }
        assertEquals("UTF-8 BOM", TextAndCodeExtractor.detectEncoding(encodings[1].second))
        assertEquals("GBK", TextAndCodeExtractor.detectEncoding(encodings[6].second))
        assertEquals("GB18030", TextAndCodeExtractor.detectEncoding(encodings[7].second))

        val binaryAsText = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00, 0x01, 0x02, 0x03)
        val blocked = TextAndCodeExtractor.extractText(binaryAsText, "fake.txt")
        assertEquals("BINARY_DISGUISED_AS_TEXT", blocked.errorCode)
        assertEquals(ParseStatus.IGNORED, blocked.status)

        val big = "a".repeat(1_048_576 + 128).toByteArray(Charsets.US_ASCII)
        val truncated = TextAndCodeExtractor.extractText(big, "big.log")
        assertTrue(truncated.truncated)
        assertTrue(truncated.fullTextForIndex.contains(TextAndCodeExtractor.TRUNCATION_MARKER))
        assertEquals(ParseStatus.PARTIAL, truncated.status)
    }

    @Test
    fun `zip reader lists central directory mod features and builds safety plan`() = runBlocking {
        val zipBytes = zipOfText(
            mapOf(
                "pack.mcmeta" to "{\"pack\":{\"pack_format\":15}}",
                "fabric.mod.json" to "{\"id\":\"demo\"}",
                "mods/example.jar" to "jar-binary",
                "assets/lang/zh_cn.json" to "{\"hello\":\"你好\"}",
                "readme.txt" to "模组说明",
                "AndroidManifest.xml" to "<manifest/>"
            )
        )
        val reader = ZipArchiveReader()
        val listing = reader.listEntries(listRequest(zipBytes))
        assertEquals(6, listing.totalCount)
        assertTrue(listing.featureHits.containsAll(listOf("pack.mcmeta", "fabric.mod.json", "AndroidManifest.xml")))
        assertTrue(listing.entries.any { it.innerPath == "mods/example.jar" && it.entryKind == "FILE" })
        assertTrue(listing.entries.any { it.innerPath == "pack.mcmeta" && it.entryKind == "FEATURE_MANIFEST" })

        val tree = reader.directoryTree(listRequest(zipBytes))
        assertTrue(tree.any { it.path == "mods" && it.isDir && it.childCount == 1 })
        assertTrue(tree.any { it.path == "assets/lang" && it.childCount == 1 })

        val preview = reader.previewEntry(listRequest(zipBytes), "readme.txt")
        assertNotNull(preview)
        assertEquals("模组说明", String(preview!!.bytes, Charsets.UTF_8))
        assertEquals(null, reader.previewEntry(listRequest(zipBytes), "mods/example.jar"))

        val temp = Files.createTempFile("insitu-cd-test-", ".zip").toFile()
        try {
            Files.write(temp.toPath(), zipBytes)
            val cd = reader.listFromCentralDirectory(temp)
            assertEquals(6, cd.totalCount)
            assertTrue(cd.featureHits.contains("pack.mcmeta"))
        } finally {
            Files.deleteIfExists(temp.toPath())
        }

        val malicious = zipOfText(mapOf("../evil.txt" to "escape"))
        val (plan, report) = reader.buildExtractionPlan(
            listRequest(malicious),
            "/target/extract",
            me.insitu.files.core.domain.security.ExtractionLimits()
        )
        assertFalse(report.isAllowed)
        assertTrue(plan.skippedEntries.any { it.second == "ZIP_SLIP_ESCAPE" })
    }

    @Test
    fun `torrent adapter parses bencode info hash and sanitizes inner paths without announce leak`() {
        val hex = "64383a616e6e6f756e636531363a687474703a2f2f747261636b65722f61343a696e666f64363a6c656e677468693565343a6e616d65383a746573742e7478746565"
        val result = TorrentFileAdapter().parse(hexToBytes(hex), "vector.torrent")
        assertTrue(result.success)
        val meta = result.metadata!!
        assertEquals("e7b43e531e2312e940b271bb90f10d0f35e2df92", meta.infoHashSha1Hex)
        assertEquals("test.txt", meta.name)
        assertEquals(5L, meta.totalBytes)
        assertTrue(meta.hasAnnounce)
        assertEquals(listOf("test.txt"), TorrentFileAdapter().ftsInnerFileNames(result))
        assertFalse(TorrentFileAdapter().toDomainMeta(result).toString().contains("tracker"))

        val cnBytes = "中文".toByteArray(Charsets.UTF_8)
        val multiBytes = "d8:announce18:http://tracker/abc4:info".toByteArray(Charsets.US_ASCII) +
            "d5:filesld6:lengthi100e4:pathl2:..1:a${cnBytes.size}:".toByteArray(Charsets.US_ASCII) +
            cnBytes +
            "5:a.bineee4:name4:roote".toByteArray(Charsets.US_ASCII) +
            "e".toByteArray(Charsets.US_ASCII)
        val multi = TorrentFileAdapter().parse(multiBytes, "multi.torrent")
        assertTrue(multi.success)
        assertEquals(1, multi.metadata!!.fileCount)
        assertEquals(100L, multi.metadata!!.totalBytes)
        assertFalse(multi.metadata!!.files.first().innerPath.contains(".."))
        assertTrue(multi.metadata!!.files.first().innerPath.contains("中文"))
    }

    @Test
    fun `ooxml extractor handles docx xlsx pptx and degrades gracefully`() = runBlocking {
        val extractor = AndroidOoxmlExtractor()
        val docx = zipOfText(
            mapOf(
                "word/document.xml" to """<?xml version="1.0"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>原位文档</w:t></w:r></w:p><w:p><w:r><w:t>InSitu</w:t></w:r></w:p></w:body></w:document>"""
            )
        )
        val docxResult = extractor.extract(extractRequest(docx, "a.docx", probeOf("OOXML", "docx")))
        assertEquals(ParseStatus.OK, docxResult.status)
        assertTrue(docxResult.fullTextForIndex.contains("原位文档"))
        assertTrue(docxResult.fullTextForIndex.contains("InSitu"))
        assertEquals("DOCX", docxResult.segments.first().kind)

        val xlsx = zipOfText(
            mapOf(
                "xl/sharedStrings.xml" to """<?xml version="1.0"?><sst><si><t>表格值</t></si></sst>""",
                "xl/worksheets/sheet1.xml" to """<?xml version="1.0"?><worksheet><sheetData><row><c t="s"><v>0</v></c></row></sheetData></worksheet>"""
            )
        )
        val xlsxResult = extractor.extract(extractRequest(xlsx, "a.xlsx", probeOf("OOXML", "xlsx")))
        assertTrue(xlsxResult.fullTextForIndex.contains("表格值"))
        assertEquals("XLSX_SHEET", xlsxResult.segments.first().kind)

        val pptx = zipOfText(
            mapOf("ppt/slides/slide1.xml" to """<?xml version="1.0"?><p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><a:t>幻灯片标题</a:t></p:sld>""")
        )
        val pptxResult = extractor.extract(extractRequest(pptx, "a.pptx", probeOf("OOXML", "pptx")))
        assertTrue(pptxResult.fullTextForIndex.contains("幻灯片标题"))

        val encrypted = extractor.extract(extractRequest(ByteArray(0), "a.docx", probeOf("OLE2", "docx", encrypted = true)))
        assertEquals(ParseStatus.ENCRYPTED, encrypted.status)
        assertTrue(encrypted.isEncryptedContainer)

        val corrupted = extractor.extract(extractRequest("not a zip".toByteArray(), "a.docx", probeOf("OOXML", "docx")))
        assertEquals(ParseStatus.CORRUPTED, corrupted.status)
    }

    @Test
    fun `apk parser reads binary axml and compares installed state locally`() {
        val axml = buildMinimalAxml()
        val attrs = ApkManifestParser().parseBinaryAxml(axml)
        assertEquals("com.demo.app", attrs["package"])
        assertEquals("42", attrs["versionCode"])
        assertEquals("1.2.3", attrs["versionName"])
        assertEquals("30", attrs["minSdkVersion"])

        val apkZip = zipOf(mapOf("AndroidManifest.xml" to axml))
        val parsed = ApkManifestParser().parse(apkZip, "app.apk")
        assertTrue(parsed.success)
        assertEquals("com.demo.app", parsed.info!!.packageName)
        assertEquals("APK", parsed.info!!.formatKind)
        assertFalse(parsed.info!!.isSplit)

        val xapk = zipOfText(
            mapOf(
                "manifest.json" to """{"package_name":"com.demo.app","version_code":10,"version_name":"1.0.0"}""",
                "base.apk" to "x",
                "split_config.arm64_v8a.apk" to "y"
            )
        )
        val split = ApkManifestParser().parse(xapk, "app.xapk")
        assertTrue(split.success)
        assertEquals("XAPK", split.info!!.formatKind)
        assertTrue(split.info!!.isSplit)
        assertEquals(10L, split.info!!.versionCode)

        val installed = ApkManifestParser.InstalledAppSnapshot("1.0.0", 42L)
        assertEquals(ApkManifestParser.ApkInstallState.SAME_VERSION, ApkManifestParser.compareInstallState(42L, installed))
        assertEquals(ApkManifestParser.ApkInstallState.OLD_VERSION, ApkManifestParser.compareInstallState(10L, installed))
        assertEquals(ApkManifestParser.ApkInstallState.NEWER_THAN_INSTALLED, ApkManifestParser.compareInstallState(99L, installed))
        assertEquals(ApkManifestParser.ApkInstallState.NOT_INSTALLED, ApkManifestParser.compareInstallState(42L, null))
        assertEquals(ApkManifestParser.ApkInstallState.CANNOT_COMPARE, ApkManifestParser.compareInstallState(null, installed))
    }

    @Test
    fun `media header probes strip exif gps and pdf needs ocr heuristic works`() {
        val png = ByteArray(24)
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(png)
        "IHDR".toByteArray().copyInto(png, 12)
        writeU32be(png, 16, 1920)
        writeU32be(png, 20, 1080)
        val pngResult = MediaMetadataProbe.probeHead(png, "photo.png")
        assertEquals(1920, pngResult.width)
        assertEquals(1080, pngResult.height)

        val jpeg = buildMinimalJpegWithGpsExif()
        val jpegResult = MediaMetadataProbe.probeJpeg(jpeg)
        assertTrue(jpegResult.hasGps)
        assertTrue(jpegResult.gpsStripped)
        assertTrue(jpegResult.exifJson!!.contains("Make"))
        assertFalse(jpegResult.exifJson!!.contains("GPS"))

        assertEquals(80, jpegResult.width)
        assertEquals(60, jpegResult.height)
        assertTrue(PdfTextExtractor.evaluateNeedsOcr(0, 10))
        assertFalse(PdfTextExtractor.evaluateNeedsOcr(800, 10))
    }

    @Test
    fun `ocr adapter degrades gracefully and dedups long screenshot slices`() = runBlocking {
        val unavailable = PaddleOcrEngineAdapter()
        assertFalse(unavailable.isAvailable())
        val frame = OcrImageFrame(2, 2, OcrPixelFormat.GRAY_8, 2, byteArrayOf(1, 2, 3, 4))
        val degraded = unavailable.recognize(frame)
        assertFalse(degraded.success)
        assertEquals(PaddleOcrEngineAdapter.ERROR_OCR_UNAVAILABLE, degraded.errorCode)

        val slices = PaddleOcrEngineAdapter.sliceRegions(1000, 5000)
        assertTrue(slices.size > 1)
        val merged = PaddleOcrEngineAdapter.mergeBlocks(
            listOf(
                slices[0] to listOf(
                    OcrBlock("重复文本", 0.80f, listOf(0, 100, 100, 100, 100, 140, 0, 140)),
                    OcrBlock("重复文本", 0.95f, listOf(0, 102, 100, 102, 100, 142, 0, 142))
                )
            )
        )
        assertEquals(1, merged.size)
        assertEquals(0.95f, merged.first().confidence)
        val shifted = PaddleOcrEngineAdapter.mergeBlocks(
            listOf(slices[1] to listOf(OcrBlock("下一屏", 0.9f, listOf(0, 0, 10, 0, 10, 10, 0, 10))))
        )
        assertEquals(slices[1].y, shifted.first().quadPoints[1])

        var calls = 0
        val backend = object : PaddleOcrEngineAdapter.OcrInferenceBackend {
            override val version: String = "paddleocr-test"
            override fun recognize(input: OcrImageFrame): PaddleOcrEngineAdapter.OcrBackendResult {
                calls++
                return PaddleOcrEngineAdapter.OcrBackendResult(
                    listOf(OcrBlock("ok", 0.9f, listOf(0, 0, 10, 0, 10, 10, 0, 10)))
                )
            }
        }
        val ready = PaddleOcrEngineAdapter(
            nativeLoader = { true },
            backend = backend,
            initialState = PaddleOcrEngineAdapter.OcrModelState.READY
        )
        assertTrue(ready.isAvailable())
        val scaled = ready.prepareFrame(OcrImageFrame(5000, 10, OcrPixelFormat.GRAY_8, 5000, ByteArray(50_000)))
        assertEquals(PaddleOcrEngineAdapter.MAX_LONG_EDGE, maxOf(scaled.width, scaled.height))
        val result = ready.recognize(OcrImageFrame(10, 10, OcrPixelFormat.GRAY_8, 10, ByteArray(100)))
        assertTrue(result.success)
        assertEquals(1, calls)
    }

    /** 构造最小合法二进制 AndroidManifest.xml（AXML）：UTF-16LE 字符串池 + manifest 元素属性表。 */
    private fun buildMinimalAxml(): ByteArray {
        val strings = listOf(
            "manifest", "package", "versionCode", "versionName", "minSdkVersion",
            "com.demo.app", "1.2.3"
        )
        val idx = { name: String -> strings.indexOf(name) }
        val encodedStrings = strings.map { s ->
            val chars = s.toCharArray()
            val bytes = ByteArray(2 + chars.size * 2 + 2)
            writeU16le(bytes, 0, chars.size)
            for (i in chars.indices) writeU16le(bytes, 2 + i * 2, chars[i].code)
            bytes
        }
        val headerSize = 28
        val stringsStart = headerSize + strings.size * 4
        val poolSize = stringsStart + encodedStrings.sumOf { it.size }
        val out = ByteArray(poolSize)
        writeU16le(out, 0, 0x0001)
        writeU16le(out, 2, headerSize)
        writeU32le(out, 4, poolSize.toLong())
        writeU32le(out, 8, strings.size.toLong())
        writeU32le(out, 12, 0L)
        writeU32le(out, 16, 0L) // UTF-16LE flags
        writeU32le(out, 20, stringsStart.toLong())
        var rel = 0
        encodedStrings.forEachIndexed { i, s ->
            writeU32le(out, headerSize + i * 4, rel.toLong())
            s.copyInto(out, stringsStart + rel)
            rel += s.size
        }

        val attrStart = 20
        val attrCount = 4
        val startElemSize = 8 + 20 + attrCount * 20
        val chunk = ByteArray(startElemSize)
        writeU16le(chunk, 0, 0x0102)
        writeU16le(chunk, 2, 16)
        writeU32le(chunk, 4, startElemSize.toLong())
        writeU32le(chunk, 8, 0L) // ns
        writeU32le(chunk, 12, idx("manifest").toLong()) // name
        writeU16le(chunk, 16, attrStart)
        writeU16le(chunk, 18, 20)
        writeU16le(chunk, 20, attrCount)
        fun putAttr(slot: Int, name: String, rawIdx: Int, type: Int, data: Long) {
            val p = 8 + attrStart + slot * 20
            writeU32le(chunk, p, 0L)
            writeU32le(chunk, p + 4, idx(name).toLong())
            writeU32le(chunk, p + 8, rawIdx.toLong())
            writeU16le(chunk, p + 12, 8)
            chunk[p + 14] = 0
            chunk[p + 15] = type.toByte()
            writeU32le(chunk, p + 16, data)
        }
        putAttr(0, "package", idx("com.demo.app"), 0x03, idx("com.demo.app").toLong())
        putAttr(1, "versionCode", -1, 0x10, 42L)
        putAttr(2, "versionName", idx("1.2.3"), 0x03, idx("1.2.3").toLong())
        putAttr(3, "minSdkVersion", -1, 0x10, 30L)
        return out + chunk
    }

    /** 构造最小 JPEG + APP1 EXIF（含 Make 与 GPS IFD 指针，用于验证 GPS 剥离）。 */
    private fun buildMinimalJpegWithGpsExif(): ByteArray {
        val tiff = ByteArray(8 + 2 + 2 * 12 + 4)
        tiff[0] = 'I'.code.toByte(); tiff[1] = 'I'.code.toByte()
        writeU16le(tiff, 2, 42)
        writeU32le(tiff, 4, 8L)
        writeU16le(tiff, 8, 2)
        // Tag 0x010F Make: ASCII "Test" inline (4 bytes)
        writeU16le(tiff, 10, 0x010F)
        writeU16le(tiff, 12, 2)
        writeU32le(tiff, 14, 4L)
        "Test".toByteArray(Charsets.US_ASCII).copyInto(tiff, 18)
        // Tag 0x8825 GPSIFDPointer: LONG 100 (GPS data NOT serialized)
        writeU16le(tiff, 22, 0x8825)
        writeU16le(tiff, 24, 4)
        writeU32le(tiff, 26, 1L)
        writeU32le(tiff, 30, 100L)

        val exifPayload = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + tiff
        val app1Len = exifPayload.size + 2
        val app1 = byteArrayOf(0xFF.toByte(), 0xE1.toByte()) +
            byteArrayOf((app1Len shr 8).toByte(), app1Len.toByte()) + exifPayload
        // SOI + APP1 + SOF0(height=60,width=80) + EOI
        val sof0 = byteArrayOf(
            0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08,
            0x00, 60, 0x00, 80, 0x01, 0x01, 0x11, 0x00
        )
        return byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + app1 + sof0 + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
    }

    private fun writeU16le(bytes: ByteArray, off: Int, value: Int) {
        bytes[off] = (value and 0xFF).toByte()
        bytes[off + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private fun writeU32le(bytes: ByteArray, off: Int, value: Long) {
        bytes[off] = (value and 0xFF).toByte()
        bytes[off + 1] = ((value shr 8) and 0xFF).toByte()
        bytes[off + 2] = ((value shr 16) and 0xFF).toByte()
        bytes[off + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun writeU32be(bytes: ByteArray, off: Int, value: Int) {
        bytes[off] = ((value shr 24) and 0xFF).toByte()
        bytes[off + 1] = ((value shr 16) and 0xFF).toByte()
        bytes[off + 2] = ((value shr 8) and 0xFF).toByte()
        bytes[off + 3] = (value and 0xFF).toByte()
    }
}
