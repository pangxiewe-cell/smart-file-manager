package me.insitu.files.core.storage

import java.io.File
import kotlinx.coroutines.runBlocking
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.storage.executor.ShareStagingStore
import me.insitu.files.core.storage.share.SafeShareUriFactory
import me.insitu.files.core.storage.share.ShareCandidate
import me.insitu.files.core.storage.util.Fingerprints
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 外发分享暂存副本与 SafeShareUriFactory 纯 JVM 静态契约测试。
 * 不涉及 Android Context / FileProvider 运行时，仅校验物理暂存写入口的安全边界。
 */
class ShareStagingAndUriFactoryUnitTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `01 staging creates read only copy under cache share and never mutates source`() = runBlocking {
        val source = File(tempDir, "报告.pdf").apply { writeText("SHARE_ORIGINAL_CONTENT") }
        val originalSha = Fingerprints.sha256Hex(source)
        val cacheDir = File(tempDir, "app_cache")
        val store = ShareStagingStore(cacheDir, minFreeSpaceAfterBytes = 0L)

        val staged = store.stage(source, "报告.pdf", 1024L)
        assertTrue(staged.isFile)
        assertEquals("报告.pdf", staged.name)
        assertEquals(originalSha, Fingerprints.sha256Hex(staged))
        assertEquals("SHARE_ORIGINAL_CONTENT", source.readText())
        assertEquals(originalSha, Fingerprints.sha256Hex(source))
        assertTrue(store.isUnderStaging(staged))
        assertEquals(store.stagingRoot().canonicalPath, staged.parentFile!!.parentFile!!.canonicalPath)
        assertFalse(store.isUnderStaging(source))
        assertFalse(store.isUnderStaging(File(tempDir, "outside.txt")))
        assertTrue(storedFiles(store).none { it.name.startsWith(".insitu_tmp_") })
    }

    @Test
    fun `02 staging enforces size limit and free space guard with zero leftovers`() = runBlocking {
        val source = File(tempDir, "payload.bin").apply { writeBytes(ByteArray(64) { 0x11 }) }
        val cacheDir = File(tempDir, "cache_guarded")
        val store = ShareStagingStore(cacheDir, minFreeSpaceAfterBytes = 0L)

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { store.stage(source, "payload.bin", 16L) }
        }
        assertTrue(source.isFile)
        assertTrue(storedFiles(store).isEmpty())

        val strictStore = ShareStagingStore(cacheDir, minFreeSpaceAfterBytes = Long.MAX_VALUE / 2)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { strictStore.stage(source, "payload.bin", 1024L) }
        }
        assertTrue(storedFiles(store).isEmpty())
    }

    @Test
    fun `03 prune removes expired batches and enforces lru ceiling`() = runBlocking {
        val cacheDir = File(tempDir, "cache_prune")
        val store = ShareStagingStore(
            cacheDir = cacheDir,
            maxCacheCeilingBytes = 1_000L,
            minFreeSpaceAfterBytes = 0L,
            ttlMs = 60_000L
        )
        val f1 = File(tempDir, "a.dat").apply { writeBytes(ByteArray(40) { 1 }) }
        val f2 = File(tempDir, "b.dat").apply { writeBytes(ByteArray(40) { 2 }) }
        val staged1 = store.stage(f1, "a.dat", 1_000L)
        val staged2 = store.stage(f2, "b.dat", 1_000L)
        val batch1 = staged1.parentFile!!
        val batch2 = staged2.parentFile!!
        assertEquals(2, store.stagingRoot().listFiles()!!.size)

        batch1.setLastModified(System.currentTimeMillis() - 120_000L)
        assertTrue(store.pruneStagingIfNeeded() > 0L)
        assertFalse(batch1.exists(), "超过 TTL 的批次应被清理")
        assertTrue(batch2.exists(), "未到期批次应保留")
        assertTrue(staged2.isFile)

        // 极低容量上限触发 LRU 淘汰：保留最近使用批次，删除旧批次。
        val tinyStore = ShareStagingStore(
            cacheDir = cacheDir,
            maxCacheCeilingBytes = 10L,
            minFreeSpaceAfterBytes = 0L,
            ttlMs = Long.MAX_VALUE
        )
        assertTrue(tinyStore.pruneStagingIfNeeded() > 0L)
        assertFalse(batch2.exists())
        assertTrue(storedFiles(store).isEmpty())
    }

    @Test
    fun `04 guess mime type maps common formats and rejects invalid fallback`() {
        assertEquals("application/pdf", SafeShareUriFactory.guessMimeType("report.pdf"))
        assertEquals("application/zip", SafeShareUriFactory.guessMimeType("ARCHIVE.ZIP"))
        assertEquals("application/vnd.android.package-archive", SafeShareUriFactory.guessMimeType("app.apk"))
        assertEquals("application/x-bittorrent", SafeShareUriFactory.guessMimeType("seed.torrent"))
        assertEquals("text/plain", SafeShareUriFactory.guessMimeType("notes.md"))
        assertEquals("image/png", SafeShareUriFactory.guessMimeType("shot.png"))
        assertEquals("video/mp4", SafeShareUriFactory.guessMimeType("clip.mp4"))
        assertEquals("*/*", SafeShareUriFactory.guessMimeType("unknown.xyz"))
        assertEquals("video/mp4", SafeShareUriFactory.guessMimeType("unknown.xyz", "video/mp4"))
        assertEquals("*/*", SafeShareUriFactory.guessMimeType("unknown.xyz", "not-a-mime"))
        assertEquals("text/plain", SafeShareUriFactory.guessMimeType("notes.md", "not-a-mime"))

        // 图片 / 视频 / 音频 / 文档 / 压缩包 / APK 全格式补全覆盖
        val expectations = mapOf(
            "IMG_001.HEIC" to "image/heic",
            "photo.heif" to "image/heif",
            "pic.avif" to "image/avif",
            "raw.dng" to "image/x-adobe-dng",
            "icon.svg" to "image/svg+xml",
            "scan.tiff" to "image/tiff",
            "bmp.bmp" to "image/bmp",
            "clip.3gp" to "video/3gpp",
            "movie.mkv" to "video/x-matroska",
            "clip.mov" to "video/quicktime",
            "clip.avi" to "video/x-msvideo",
            "clip.webm" to "video/webm",
            "stream.ts" to "video/mp2t",
            "voice.amr" to "audio/amr",
            "voice.awb" to "audio/amr-wb",
            "song.m4a" to "audio/mp4",
            "song.m4b" to "audio/mp4",
            "note.opus" to "audio/opus",
            "lossless.flac" to "audio/flac",
            "ring.wav" to "audio/wav",
            "sound.ogg" to "audio/ogg",
            "sound.aac" to "audio/aac",
            "sound.wma" to "audio/x-ms-wma",
            "sound.ape" to "audio/x-ape",
            "tone.mid" to "audio/midi",
            "tone.aiff" to "audio/aiff",
            "tone.caf" to "audio/x-caf",
            "report.docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "sheet.xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "slides.pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "doc.wps" to "application/vnd.ms-works",
            "book.epub" to "application/epub+zip",
            "book.mobi" to "application/x-mobipocket-ebook",
            "text.rtf" to "application/rtf",
            "data.csv" to "text/csv",
            "data.jsonl" to "application/x-ndjson",
            "config.yaml" to "application/x-yaml",
            "page.html" to "text/html",
            "archive.rar" to "application/x-rar-compressed",
            "archive.7z" to "application/x-7z-compressed",
            "archive.tar" to "application/x-tar",
            "archive.gz" to "application/gzip",
            "archive.bz2" to "application/x-bzip2",
            "archive.xz" to "application/x-xz",
            "archive.zst" to "application/zstd",
            "disc.iso" to "application/x-iso9660-image",
            "driver.cab" to "application/vnd.ms-cab-compressed",
            "data.lz4" to "application/x-lz4",
            "comic.cbr" to "application/vnd.comicbook-rar",
            "comic.cbz" to "application/vnd.comicbook+zip",
            "split.apks" to "application/vnd.android.package-archive",
            "game.xapk" to "application/vnd.android.package-archive",
            "bundle.apkm" to "application/vnd.android.package-archive"
        )
        for ((name, expected) in expectations) {
            assertEquals(expected, SafeShareUriFactory.guessMimeType(name), "MIME mismatch for $name")
        }
    }

    @Test
    fun `05 zero copy predicate prefers direct file provider for physical L1 files and content uris`() {
        val physical = ShareCandidate(
            fileId = "f-l1",
            canonicalPath = "/storage/emulated/0/DCIM/Camera/IMG_001.heic",
            contentUri = null,
            displayName = "IMG_001.heic",
            mimeType = "image/heic",
            sizeBytes = 1024L,
            channel = ChannelType.L1
        )
        assertTrue(SafeShareUriFactory.shouldAttemptDirectFileProvider(physical))

        val content = physical.copy(contentUri = "content://media/external/images/media/1")
        assertFalse(SafeShareUriFactory.shouldAttemptDirectFileProvider(content))

        val missingPath = physical.copy(canonicalPath = null, contentUri = null)
        assertFalse(SafeShareUriFactory.shouldAttemptDirectFileProvider(missingPath))

        val blankPath = physical.copy(canonicalPath = "   ")
        assertFalse(SafeShareUriFactory.shouldAttemptDirectFileProvider(blankPath))
    }

    private fun storedFiles(store: ShareStagingStore): List<File> {
        val root = store.stagingRoot()
        if (!root.exists()) return emptyList()
        return root.walkTopDown().filter { it.isFile }.toList()
    }
}
