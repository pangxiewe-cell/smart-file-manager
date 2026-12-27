package me.insitu.files.core.storage

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import me.insitu.files.core.domain.classify.ModSignatureRule
import me.insitu.files.core.domain.model.PrimaryCategory
import me.insitu.files.core.domain.model.ResourceType
import me.insitu.files.core.storage.scan.FileBundleFactory
import me.insitu.files.core.storage.scan.FileNatureAnalyzer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * 40 条真实 Android 文件分类黄金基准（JUnit 5 @ParameterizedTest）：
 * 覆盖小米拍照/录音、办公文档、视频、音频、压缩包、APK、真模组 ZIP vs 含 manifest.json 普通 ZIP、
 * 伪装扩展名与模型/字体资源，断言 40/40 100% 命中且普通文件绝不被误判为模组保护资源。
 */
class ClassificationGoldenBenchmarkTest {

    @TempDir
    lateinit var tempDir: File

    data class GoldenCase(
        val id: String,
        val displayName: String,
        val extension: String,
        val relativeParentDir: String,
        val expected: PrimaryCategory,
        val bytes: () -> ByteArray
    )

    @ParameterizedTest(name = "{index}: {0}")
    @MethodSource("goldenCases")
    fun `golden android file classification hits 40 of 40`(case: GoldenCase) {
        val file = File(tempDir, case.displayName)
        file.parentFile?.mkdirs()
        file.writeBytes(case.bytes())

        val analysis = FileNatureAnalyzer().analyze(
            path = file.absolutePath,
            displayName = case.displayName,
            sizeBytes = file.length(),
            extension = case.extension,
            relativeParentDir = case.relativeParentDir,
            sourceTag = "DOWNLOAD",
            headBytes = FileBundleFactory.readHead(file, 4096)
        )
        assertNotNull(analysis, "analysis should not be null for ${case.id}")
        val result = analysis!!.classification
        assertEquals(
            case.expected,
            result.primaryCategory,
            "case ${case.id} (${case.displayName}) expected ${case.expected} but was ${result.primaryCategory} " +
                "format=${analysis.probe.detectedFormat} evidence=${result.evidence}"
        )
        if (case.expected == PrimaryCategory.MOD_RESOURCE) {
            assertTrue(result.protectedFlag, "case ${case.id} mod resource must be protected by default")
        } else {
            assertFalse(result.protectedFlag, "case ${case.id} ordinary file must not be protected as mod")
            assertTrue(
                result.auxTags.none { it == "疑似软件运行资源" },
                "case ${case.id} ordinary file must not carry mod aux tag: ${result.auxTags}"
            )
        }
    }

    @Test
    fun `golden case list contains exactly forty cases`() {
        assertEquals(40, goldenCases().size)
    }

    @Test
    fun `all real mod resource suffixes and manifests stay protected`() {
        val modCases = linkedMapOf(
            "libdemo.so" to (hex("7f454c46") + ByteArray(64)),
            "classes.dex" to ("dex\n035\u0000".toByteArray(Charsets.ISO_8859_1) + ByteArray(64)),
            "mod.jar" to zipOf("META-INF/MANIFEST.MF" to "Manifest-Version: 1.0".toByteArray()),
            "pack.mcpack" to zipOf("manifest.json" to "{}".toByteArray()),
            "addon.mcaddon" to zipOf("manifest.json" to "{}".toByteArray()),
            "world.mcworld" to zipOf("level.dat" to ByteArray(16)),
            "model.tflite" to (ByteArray(4) + "TFL3".toByteArray() + ByteArray(16)),
            "model.safetensors" to (ByteArray(4) + "{}".toByteArray()),
            "font.ttf" to (byteArrayOf(0, 1, 0, 0) + ByteArray(32)),
            "font.otf" to ("OTTO".toByteArray() + ByteArray(32)),
            "font.ttc" to ("ttcf".toByteArray() + ByteArray(32)),
            "data.pak" to ByteArray(32) { 1 },
            "main.obb" to ByteArray(32) { 2 },
            "model.onnx" to ("ONNX".toByteArray() + ByteArray(16))
        )
        for ((name, bytes) in modCases) {
            val file = File(tempDir, name).apply { writeBytes(bytes) }
            val result = analyze(file, name, "DOWNLOAD")
            assertEquals(PrimaryCategory.MOD_RESOURCE, result.primaryCategory, "mod suffix $name must be MOD_RESOURCE")
            assertTrue(result.protectedFlag, "mod suffix $name must be protected by default")
        }
    }

    @Test
    fun `weak generic fingerprint rules never turn ordinary files into mod resources`() {
        val weakRules = listOf(
            ModSignatureRule(
                ruleId = "sig.magic.png_header",
                extensions = setOf("png"),
                magicHex = "89504e470d0a1a0a",
                resourceType = ResourceType.UNKNOWN,
                confidence = 0.05,
                protectedByDefault = false
            ),
            ModSignatureRule(
                ruleId = "sig.magic.zip_container",
                extensions = setOf("zip", "jar"),
                magicHex = "504b0304",
                resourceType = ResourceType.UNKNOWN,
                confidence = 0.1,
                protectedByDefault = false
            ),
            ModSignatureRule(
                ruleId = "mod.zip.manifest_json_gated",
                extensions = setOf("zip"),
                zipEntriesAny = setOf("manifest.json"),
                resourceType = ResourceType.RESOURCE_PACK,
                confidence = 0.82,
                requireMinecraftManifestProof = true
            )
        )
        val analyzer = FileNatureAnalyzer().apply { setRules(weakRules) }

        val pngFile = File(tempDir, "photo.png").apply { writeBytes(pngBytes()) }
        val pngResult = analyzeWith(analyzer, pngFile, "photo.png", "DOWNLOAD")
        assertEquals(PrimaryCategory.IMAGE, pngResult.primaryCategory)
        assertFalse(pngResult.protectedFlag)

        val ordinaryZip = File(tempDir, "ordinary.zip").apply { writeBytes(zipOf("readme.txt" to "hello".toByteArray())) }
        val ordinaryZipResult = analyzeWith(analyzer, ordinaryZip, "ordinary.zip", "DOWNLOAD")
        assertEquals(PrimaryCategory.ARCHIVE, ordinaryZipResult.primaryCategory)
        assertFalse(ordinaryZipResult.protectedFlag)

        val manifestZip = File(tempDir, "manifest-only.zip").apply {
            writeBytes(zipOf("manifest.json" to "{\"name\":\"ordinary\",\"version\":\"1.0\"}".toByteArray()))
        }
        val manifestZipResult = analyzeWith(analyzer, manifestZip, "manifest-only.zip", "DOWNLOAD")
        assertEquals(PrimaryCategory.ARCHIVE, manifestZipResult.primaryCategory)
        assertFalse(manifestZipResult.protectedFlag)

        val modZip = File(tempDir, "real-mod.zip").apply {
            writeBytes(zipOf("pack.mcmeta" to "{\"pack\":{\"pack_format\":15}}".toByteArray()))
        }
        val modZipResult = analyzeWith(analyzer, modZip, "real-mod.zip", "DOWNLOAD")
        assertEquals(PrimaryCategory.MOD_RESOURCE, modZipResult.primaryCategory)
        assertTrue(modZipResult.protectedFlag)
    }

    private fun analyze(file: File, displayName: String, sourceTag: String) = analyzeWith(
        FileNatureAnalyzer(), file, displayName, sourceTag
    )

    private fun analyzeWith(
        analyzer: FileNatureAnalyzer,
        file: File,
        displayName: String,
        sourceTag: String
    ) = analyzer.analyze(
        path = file.absolutePath,
        displayName = displayName,
        sizeBytes = file.length(),
        extension = displayName.substringAfterLast('.', ""),
        relativeParentDir = "/storage/emulated/0/Download",
        sourceTag = sourceTag,
        headBytes = FileBundleFactory.readHead(file, 4096)
    )!!.classification

    companion object {
        private const val CAMERA_DIR = "/storage/emulated/0/DCIM/Camera"
        private const val DOWNLOAD_DIR = "/storage/emulated/0/Download"
        private const val SCREENSHOT_DIR = "/storage/emulated/0/Pictures/Screenshots"
        private const val RECORDER_DIR = "/storage/emulated/0/Recordings"

        @JvmStatic
        fun goldenCases(): List<Arguments> = listOf(
            golden("heic_xiaomi_camera", "IMG_20261226_101010.heic", "heic", CAMERA_DIR, PrimaryCategory.IMAGE) {
                isoBmff("heic")
            },
            golden("dng_xiaomi_raw", "IMG_20261226_101010.dng", "dng", CAMERA_DIR, PrimaryCategory.IMAGE) {
                tiffBytes()
            },
            golden("jpg_camera", "IMG_20261226_101010.jpg", "jpg", CAMERA_DIR, PrimaryCategory.IMAGE) {
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10) +
                    "JFIF".toByteArray() + ByteArray(32)
            },
            golden("png_screenshot", "Screenshot_20261226-101010.png", "png", SCREENSHOT_DIR, PrimaryCategory.IMAGE) {
                pngBytes()
            },
            golden("webp_image", "sticker.webp", "webp", DOWNLOAD_DIR, PrimaryCategory.IMAGE) {
                "RIFF".toByteArray() + byteArrayOf(0, 0, 0, 0) + "WEBP".toByteArray() + ByteArray(16)
            },
            golden("gif_image", "anim.gif", "gif", DOWNLOAD_DIR, PrimaryCategory.IMAGE) {
                "GIF89a".toByteArray() + ByteArray(16)
            },
            golden("bmp_image", "scan.bmp", "bmp", DOWNLOAD_DIR, PrimaryCategory.IMAGE) {
                "BM".toByteArray() + byteArrayOf(0x36, 0, 0, 0, 0, 0, 0, 0, 0x36, 0, 0, 0) + ByteArray(16)
            },
            golden("svg_image", "icon.svg", "svg", DOWNLOAD_DIR, PrimaryCategory.IMAGE) {
                "<svg xmlns=\"http://www.w3.org/2000/svg\"><rect width=\"10\" height=\"10\"/></svg>".toByteArray()
            },
            golden("mp4_video", "VID_20261226.mp4", "mp4", CAMERA_DIR, PrimaryCategory.VIDEO) {
                isoBmff("isom")
            },
            golden("3gp_video", "recording.3gp", "3gp", RECORDER_DIR, PrimaryCategory.VIDEO) {
                isoBmff("3gp4")
            },
            golden("mkv_video", "movie.mkv", "mkv", DOWNLOAD_DIR, PrimaryCategory.VIDEO) {
                hex("1a45dfa3") + "mkv".toByteArray() + ByteArray(32)
            },
            golden("mov_video", "clip.mov", "mov", CAMERA_DIR, PrimaryCategory.VIDEO) {
                isoBmff("qt  ")
            },
            golden("webm_video", "clip.webm", "webm", DOWNLOAD_DIR, PrimaryCategory.VIDEO) {
                hex("1a45dfa3") + "webm".toByteArray() + ByteArray(32)
            },
            golden("ts_video", "stream.ts", "ts", DOWNLOAD_DIR, PrimaryCategory.VIDEO) {
                ByteArray(376) { index -> if (index == 0 || index == 188) 0x47 else 0 }
            },
            golden("amr_recording", "voice_001.amr", "amr", RECORDER_DIR, PrimaryCategory.AUDIO) {
                "#!AMR\n".toByteArray(Charsets.ISO_8859_1) + ByteArray(32)
            },
            golden("m4a_audio", "song.m4a", "m4a", DOWNLOAD_DIR, PrimaryCategory.AUDIO) {
                isoBmff("M4A ")
            },
            golden("opus_audio", "note.opus", "opus", DOWNLOAD_DIR, PrimaryCategory.AUDIO) {
                "OggS".toByteArray() + ByteArray(10) + "OpusHead".toByteArray() + ByteArray(16)
            },
            golden("flac_audio", "lossless.flac", "flac", DOWNLOAD_DIR, PrimaryCategory.AUDIO) {
                "fLaC".toByteArray() + ByteArray(32)
            },
            golden("mp3_audio", "music.mp3", "mp3", DOWNLOAD_DIR, PrimaryCategory.AUDIO) {
                "ID3".toByteArray() + byteArrayOf(3, 0, 0, 0, 0, 0, 0) + ByteArray(32)
            },
            golden("wav_audio", "ring.wav", "wav", DOWNLOAD_DIR, PrimaryCategory.AUDIO) {
                "RIFF".toByteArray() + byteArrayOf(0, 0, 0, 0) + "WAVE".toByteArray() + ByteArray(16)
            },
            golden("pdf_document", "年度报告2026.pdf", "pdf", DOWNLOAD_DIR, PrimaryCategory.DOCUMENT) {
                "%PDF-1.7\n1 0 obj\n<< /Type /Catalog >>\nendobj\n%%EOF\n".toByteArray(Charsets.ISO_8859_1)
            },
            golden("docx_document", "合同.docx", "docx", DOWNLOAD_DIR, PrimaryCategory.DOCUMENT) {
                zipOf(
                    "word/document.xml" to "<w:document><w:body><w:p>合同</w:p></w:body></w:document>".toByteArray()
                )
            },
            golden("xlsx_document", "预算.xlsx", "xlsx", DOWNLOAD_DIR, PrimaryCategory.DOCUMENT) {
                zipOf("xl/workbook.xml" to "<workbook><sheets/></workbook>".toByteArray())
            },
            golden("wps_document", "文档.wps", "wps", DOWNLOAD_DIR, PrimaryCategory.DOCUMENT) {
                hex("d0cf11e0a1b11ae1") + ByteArray(64)
            },
            golden("epub_document", "book.epub", "epub", DOWNLOAD_DIR, PrimaryCategory.DOCUMENT) {
                zipOf(
                    "mimetype" to "application/epub+zip".toByteArray(),
                    "META-INF/container.xml" to "<container/>".toByteArray()
                )
            },
            golden("md_document", "README.md", "md", DOWNLOAD_DIR, PrimaryCategory.DOCUMENT) {
                "# 原位 InSitu\n\n本地文件秩序\n".toByteArray()
            },
            golden("rtf_document", "notice.rtf", "rtf", DOWNLOAD_DIR, PrimaryCategory.DOCUMENT) {
                "{\\rtf1\\ansi 原位通知}".toByteArray(Charsets.ISO_8859_1)
            },
            golden("zip_archive", "photos.zip", "zip", DOWNLOAD_DIR, PrimaryCategory.ARCHIVE) {
                zipOf("readme.txt" to "hello".toByteArray())
            },
            golden("rar_archive", "archive.rar", "rar", DOWNLOAD_DIR, PrimaryCategory.ARCHIVE) {
                "Rar!\u001A\u0007\u0000".toByteArray(Charsets.ISO_8859_1) + ByteArray(32)
            },
            golden("7z_archive", "backup.7z", "7z", DOWNLOAD_DIR, PrimaryCategory.ARCHIVE) {
                hex("377abcaf271c") + ByteArray(32)
            },
            golden("tar_archive", "backup.tar", "tar", DOWNLOAD_DIR, PrimaryCategory.ARCHIVE) {
                ByteArray(512).also { "ustar".toByteArray(Charsets.US_ASCII).copyInto(it, 257) }
            },
            golden("torrent_archive", "seed.torrent", "torrent", DOWNLOAD_DIR, PrimaryCategory.ARCHIVE) {
                "d8:announce18:http://tracker/abc4:info5:filesee".toByteArray(Charsets.US_ASCII)
            },
            golden("apk_package", "demo.apk", "apk", DOWNLOAD_DIR, PrimaryCategory.APK) {
                zipOf("AndroidManifest.xml" to ByteArray(32), "classes.dex" to ByteArray(32))
            },
            golden("xapk_package", "game.xapk", "xapk", DOWNLOAD_DIR, PrimaryCategory.APK) {
                zipOf(
                    "manifest.json" to "{\"package_name\":\"com.demo.game\"}".toByteArray(),
                    "base.apk" to ByteArray(16),
                    "split_config.arm64_v8a.apk" to ByteArray(16)
                )
            },
            golden("mod_zip_pack_mcmeta", "MinecraftMod.zip", "zip", DOWNLOAD_DIR, PrimaryCategory.MOD_RESOURCE) {
                zipOf(
                    "pack.mcmeta" to "{\"pack\":{\"pack_format\":15}}".toByteArray(),
                    "assets/mod/lang/zh_cn.json" to "{}".toByteArray()
                )
            },
            golden("mod_zip_fabric", "fabric-mod.zip", "zip", DOWNLOAD_DIR, PrimaryCategory.MOD_RESOURCE) {
                zipOf(
                    "fabric.mod.json" to "{\"schemaVersion\":1,\"id\":\"demo\"}".toByteArray(),
                    "demo.class" to ByteArray(16)
                )
            },
            golden("ordinary_manifest_zip", "ordinary-manifest.zip", "zip", DOWNLOAD_DIR, PrimaryCategory.ARCHIVE) {
                zipOf("manifest.json" to "{\"name\":\"ordinary\",\"version\":\"1.0\"}".toByteArray())
            },
            golden("disguised_png_as_txt", "photo.txt", "txt", DOWNLOAD_DIR, PrimaryCategory.IMAGE) {
                pngBytes()
            },
            golden("disguised_apk_as_zip", "app_backup.zip", "zip", DOWNLOAD_DIR, PrimaryCategory.APK) {
                zipOf("AndroidManifest.xml" to ByteArray(32), "classes.dex" to ByteArray(32))
            },
            golden("gguf_model", "qwen-1.5b.gguf", "gguf", DOWNLOAD_DIR, PrimaryCategory.MOD_RESOURCE) {
                "GGUF".toByteArray() + ByteArray(32)
            }
        ).map { Arguments.of(it) }

        private fun golden(
            id: String,
            displayName: String,
            extension: String,
            relativeParentDir: String,
            expected: PrimaryCategory,
            bytes: () -> ByteArray
        ): GoldenCase = GoldenCase(id, displayName, extension, relativeParentDir, expected, bytes)

        private fun pngBytes(): ByteArray =
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(24)

        private fun tiffBytes(): ByteArray =
            byteArrayOf(0x49, 0x49, 0x2A, 0x00, 0x08, 0, 0, 0) + ByteArray(32)

        private fun isoBmff(brand: String): ByteArray =
            byteArrayOf(0, 0, 0, 0x18) + "ftyp".toByteArray(Charsets.ISO_8859_1) +
                brand.toByteArray(Charsets.ISO_8859_1) + ByteArray(32)

        private fun hex(value: String): ByteArray =
            ByteArray(value.length / 2) { index ->
                value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }

        private fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray {
            val bos = ByteArrayOutputStream()
            ZipOutputStream(bos).use { zos ->
                for ((name, content) in entries) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content)
                    zos.closeEntry()
                }
            }
            return bos.toByteArray()
        }
    }
}
