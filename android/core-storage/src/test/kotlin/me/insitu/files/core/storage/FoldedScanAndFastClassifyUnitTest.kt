package me.insitu.files.core.storage

import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.domain.model.DiscoveredEntry
import me.insitu.files.core.domain.model.FileLocation
import me.insitu.files.core.domain.model.FileStat
import me.insitu.files.core.domain.model.PrimaryCategory
import me.insitu.files.core.domain.model.ScanSourceSpec
import me.insitu.files.core.domain.model.SourceAccessState
import me.insitu.files.core.domain.parser.FileProbe
import me.insitu.files.core.domain.parser.ProbeResult
import me.insitu.files.core.domain.parser.ProbeSource
import me.insitu.files.core.domain.storage.ScanMode
import me.insitu.files.core.domain.storage.StorageChannelAdapter
import me.insitu.files.core.parser.probe.MagicBytesFileProbe
import me.insitu.files.core.storage.channel.DirCheckpointWalkSupport
import me.insitu.files.core.storage.channel.FragmentWalkSupport
import me.insitu.files.core.storage.channel.L1DirectStorageAdapter
import me.insitu.files.core.storage.scan.AppFolderCollapser
import me.insitu.files.core.storage.scan.FileNatureAnalyzer
import me.insitu.files.core.storage.scan.InMemoryDirCheckpointStore
import me.insitu.files.core.storage.scan.InMemoryScannerCatalog
import me.insitu.files.core.storage.scan.IncrementalScannerImpl
import me.insitu.files.core.storage.scan.OnDemandRelocatorImpl
import me.insitu.files.core.storage.scan.StabilityGateImpl
import me.insitu.files.core.storage.scan.isSoftwareFolded
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 软件/游戏目录折叠扫描、免读头快速分类与目录 mtime 检查点增量的纯 JVM 单元测试。
 */
class FoldedScanAndFastClassifyUnitTest {

    @TempDir
    lateinit var tempDir: File

    private fun l1Source(root: File, maxDepth: Int = 4): ScanSourceSpec = ScanSourceSpec(
        sourceId = "src_fold_test",
        name = "测试源",
        channel = ChannelType.L1,
        rootUri = root.absolutePath,
        canonicalRootPath = root.canonicalPath,
        templateId = null,
        sourceTag = "L1",
        enabled = true,
        maxDepth = maxDepth,
        maxFileSizeBytes = 0L,
        includeGlobs = emptyList(),
        excludeGlobs = emptyList(),
        status = SourceAccessState.AVAILABLE
    )

    private fun writeFiles(dir: File, names: List<String>, bytesEach: Int = 10): List<File> {
        dir.mkdirs()
        return names.map { name ->
            File(dir, name).apply { writeBytes(ByteArray(bytesEach) { 1 }) }
        }
    }

    @Test
    fun `app folder collapser folds runtime and package dirs while never folding user roots`() {
        val root = File(tempDir, "emulated_0").apply { mkdirs() }

        val pkgDir = File(root, "com.example.game").apply { mkdirs() }
        val directFiles = writeFiles(pkgDir, (1..3).map { "part$it.pak" }, bytesEach = 10)
        assertTrue(AppFolderCollapser.shouldFold(pkgDir, root), "com.* package dir should fold")

        assertTrue(AppFolderCollapser.shouldFold(File(root, "org.sample.app").apply { mkdirs() }, root))
        assertTrue(
            AppFolderCollapser.shouldFold(
                File(root, "Android/media/com.whatsapp").apply { mkdirs() }, root
            )
        )
        for (name in listOf("MIUI", "Tencent", "games", "obb")) {
            assertTrue(AppFolderCollapser.shouldFold(File(root, name).apply { mkdirs() }, root), "$name should fold")
        }

        val nomediaDir = File(root, "custom_runtime_cache").apply { mkdirs() }
        writeFiles(nomediaDir, listOf(".nomedia", "a.dat", "b.bin"))
        assertTrue(AppFolderCollapser.shouldFold(nomediaDir, root), ".nomedia dir without user docs should fold")

        val ratioDir = File(root, "game_assets_heavy")
        writeFiles(ratioDir, (1..12).map { "res$it.dat" } + (1..3).map { "icon$it.jpg" })
        assertTrue(AppFolderCollapser.shouldFold(ratioDir, root), "12/15 (80%) runtime files should fold")

        // 用户根目录绝不折叠（即使塞满 .nomedia 与运行时文件）
        for (userRoot in listOf(
            "Download", "Documents", "Pictures", "DCIM", "Movies", "Music",
            "Recordings", "BaiduNetdisk", "Quark", "WeChat", "QQ", "InSitu"
        )) {
            val dir = File(root, userRoot)
            writeFiles(dir, listOf(".nomedia") + (1..20).map { "f$it.pak" })
            assertFalse(AppFolderCollapser.shouldFold(dir, root), "user root $userRoot must never fold")
        }
        assertFalse(AppFolderCollapser.shouldFold(root, root), "scanRoot itself must never fold")

        // 含用户文档/压缩包/APK 的包名或 .nomedia 目录不折叠
        val pkgWithDoc = File(root, "com.example.docs")
        writeFiles(pkgWithDoc, listOf(".nomedia", "readme.pdf"))
        assertFalse(AppFolderCollapser.shouldFold(pkgWithDoc, root))

        val nomediaWithApk = File(root, "downloads_cache")
        writeFiles(nomediaWithApk, listOf(".nomedia", "app.apk"))
        assertFalse(AppFolderCollapser.shouldFold(nomediaWithApk, root))

        val lowRatio = File(root, "mixed_assets")
        writeFiles(lowRatio, (1..9).map { "a$it.dat" } + (1..6).map { "p$it.jpg" })
        assertFalse(AppFolderCollapser.shouldFold(lowRatio, root), "9/15 (60%) runtime ratio should not fold")

        val fewFiles = File(root, "small_data")
        writeFiles(fewFiles, (1..4).map { "a$it.dat" })
        assertFalse(AppFolderCollapser.shouldFold(fewFiles, root))

        // 合成折叠条目字段校验
        val expectedSize = directFiles.sumOf { it.length() }
        val entry = AppFolderCollapser.toFoldedEntry(pkgDir, l1Source(root))
        assertTrue(entry.isSoftwareFolded)
        assertEquals(AppFolderCollapser.SOURCE_TAG, entry.sourceTag)
        assertEquals(pkgDir.name, entry.displayName)
        assertEquals(expectedSize, entry.sizeBytes)
        assertEquals("", entry.extension)
        assertEquals(null, entry.inode)
        assertEquals(pkgDir.canonicalPath, entry.physicalPath)
    }

    @Test
    fun `l1 adapter walk folds software folders and preserves user directories`() = runBlocking {
        val root = File(tempDir, "l1_walk_root").apply { mkdirs() }
        val gameDir = File(root, "com.tencent.game")
        writeFiles(gameDir, (1..20).map { "pack$it.pak" }, bytesEach = 10)
        writeFiles(File(gameDir, "nested"), (1..5).map { "inner$it.dat" }, bytesEach = 10)

        val download = File(root, "Download")
        writeFiles(download, listOf("report.pdf", "setup.zip"))

        val pictures = File(root, "Pictures")
        writeFiles(pictures, listOf("photo.jpg"))

        val mediaApp = File(root, "Android/media/com.example.player")
        writeFiles(mediaApp, (1..10).map { "blob$it.bin" })

        val adapter = L1DirectStorageAdapter()
        val entries = adapter.walk(l1Source(root, maxDepth = 5), maxDepth = 5).toList()
        val names = entries.map { it.displayName }.toSet()

        // 游戏包名目录折叠为单条，内部 .pak/.dat 不单独出现
        val foldedGame = entries.filter { it.isSoftwareFolded && it.displayName == "com.tencent.game" }
        assertEquals(1, foldedGame.size)
        assertEquals(200L, foldedGame.first().sizeBytes)
        assertFalse("pack1.pak" in names)
        assertFalse("inner1.dat" in names)

        // Android/media/<pkg> 折叠，Android 与 media 目录本身不折叠
        assertTrue(entries.any { it.isSoftwareFolded && it.displayName == "com.example.player" })
        assertFalse("blob1.bin" in names)

        // 用户目录文件照常展开且非折叠
        assertTrue("report.pdf" in names)
        assertTrue("setup.zip" in names)
        assertTrue("photo.jpg" in names)
        assertFalse(entries.first { it.displayName == "report.pdf" }.isSoftwareFolded)
        assertFalse(entries.first { it.displayName == "photo.jpg" }.isSoftwareFolded)
    }

    private class CountingProbe(
        private val delegate: FileProbe = MagicBytesFileProbe
    ) : FileProbe {
        var calls: Int = 0
        override fun probe(source: ProbeSource, displayName: String): ProbeResult {
            calls++
            return delegate.probe(source, displayName)
        }
    }

    @Test
    fun `file nature analyzer fast path classifies expanded extensions without probing and folded dirs protected`() {
        val root = File(tempDir, "fast_ext").apply { mkdirs() }
        val probe = CountingProbe()
        val analyzer = FileNatureAnalyzer(probe = probe)

        val expectedGroups: Map<PrimaryCategory, List<String>> = mapOf(
            PrimaryCategory.IMAGE to listOf(
                "jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "dng", "raw", "avif"
            ),
            PrimaryCategory.VIDEO to listOf(
                "mp4", "mkv", "mov", "avi", "flv", "webm", "m4v", "3gp", "wmv", "rmvb"
            ),
            PrimaryCategory.AUDIO to listOf(
                "mp3", "m4a", "flac", "wav", "ogg", "opus", "aac", "amr", "wma"
            ),
            PrimaryCategory.DOCUMENT to listOf(
                "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "wps", "et", "dps", "ofd",
                "caj", "epub", "mobi", "azw3", "xmind", "pages", "numbers", "key", "md", "txt",
                "csv", "rtf", "srt", "ass"
            ),
            PrimaryCategory.ARCHIVE to listOf(
                "7z", "rar", "tar", "gz", "tgz", "xz", "bz2", "iso"
            )
        )

        for ((category, exts) in expectedGroups) {
            for (ext in exts) {
                assertTrue(FileNatureAnalyzer.isFastPathExtension(ext), "$ext must be fast path")
                val file = File(root, "sample_$ext.$ext").apply { writeText("plain non-magic payload") }
                val result = analyzer.analyze(
                    path = file.absolutePath,
                    displayName = file.name,
                    sizeBytes = file.length(),
                    extension = ext,
                    relativeParentDir = root.absolutePath,
                    sourceTag = "DOWNLOAD"
                )
                assertNotNull(result, "fast analysis for .$ext must not be null")
                assertEquals(category, result!!.classification.primaryCategory, "wrong category for .$ext")
                assertFalse(result.classification.protectedFlag, ".$ext should not be protected")
            }
        }
        assertEquals(0, probe.calls, "fast path extensions must classify without calling magic probe")
        assertTrue(FileNatureAnalyzer.isFastPathExtension(".PDF"))

        for (slowExt in listOf("zip", "apk", "apks", "xapk", "ts", "jar", "dex", "so", "mcpack", "gguf", "ttf", "torrent", "")) {
            assertFalse(FileNatureAnalyzer.isFastPathExtension(slowExt), "$slowExt must stay on slow path")
        }

        // 折叠目录归 MOD_RESOURCE 且默认保护
        val foldedDir = File(root, "com.game.fantasy").apply { mkdirs() }
        val byTag = analyzer.analyze(
            path = foldedDir.absolutePath,
            displayName = foldedDir.name,
            sizeBytes = 4096L,
            extension = "",
            relativeParentDir = root.absolutePath,
            sourceTag = AppFolderCollapser.SOURCE_TAG
        )
        assertNotNull(byTag)
        assertEquals(PrimaryCategory.MOD_RESOURCE, byTag!!.classification.primaryCategory)
        assertTrue(byTag.classification.protectedFlag)
        assertEquals("SOFTWARE_FOLDER", byTag.probe.detectedFormat)
        assertEquals(0, probe.calls)

        val byDir = analyzer.analyze(
            path = foldedDir.absolutePath,
            displayName = foldedDir.name,
            sizeBytes = 4096L,
            extension = "",
            relativeParentDir = root.absolutePath,
            sourceTag = "L1"
        )
        assertNotNull(byDir)
        assertEquals(PrimaryCategory.MOD_RESOURCE, byDir!!.classification.primaryCategory)
        assertTrue(byDir.classification.protectedFlag)

        // 慢路径（.zip 与显式传入 headBytes）仍走真实 Magic/ZIP 探测
        val zipFile = File(root, "bundle.zip")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("hello.txt"))
            zos.write("hello".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val zipResult = analyzer.analyze(
            path = zipFile.absolutePath,
            displayName = zipFile.name,
            sizeBytes = zipFile.length(),
            extension = "zip",
            relativeParentDir = root.absolutePath,
            sourceTag = "DOWNLOAD"
        )
        assertNotNull(zipResult)
        assertEquals(PrimaryCategory.ARCHIVE, zipResult!!.classification.primaryCategory)
        assertEquals(1, probe.calls, "zip must invoke probe")
        assertTrue(zipResult.archiveEntries.isNotEmpty())

        val pngBytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        ) + ByteArray(64)
        val disguised = File(root, "renamed.txt").apply { writeBytes(pngBytes) }
        val disguisedResult = analyzer.analyze(
            path = disguised.absolutePath,
            displayName = disguised.name,
            sizeBytes = disguised.length(),
            extension = "txt",
            relativeParentDir = root.absolutePath,
            sourceTag = "DOWNLOAD",
            headBytes = pngBytes
        )
        assertNotNull(disguisedResult)
        assertEquals(2, probe.calls, "explicit headBytes must bypass fast path and run probe")
        assertEquals(PrimaryCategory.IMAGE, disguisedResult!!.classification.primaryCategory)
    }

    private class RecordingL1Adapter(
        private val delegate: L1DirectStorageAdapter = L1DirectStorageAdapter()
    ) : StorageChannelAdapter, FragmentWalkSupport, DirCheckpointWalkSupport {
        override val channel: ChannelType get() = delegate.channel

        var checkpointWalkCalls: Int = 0
        val skippedDirPaths = ArrayList<String>()
        val emittedPaths = ArrayList<String>()

        override suspend fun probeAccess(source: ScanSourceSpec): SourceAccessState = delegate.probeAccess(source)

        override fun walk(source: ScanSourceSpec, maxDepth: Int): Flow<DiscoveredEntry> = delegate.walk(source, maxDepth)

        override fun walkWithDirCheckpoints(
            source: ScanSourceSpec,
            maxDepth: Int,
            isDirUnchanged: (path: String, mtimeMs: Long) -> Boolean
        ): Flow<DiscoveredEntry> {
            checkpointWalkCalls++
            return delegate.walkWithDirCheckpoints(source, maxDepth) { path, mtimeMs ->
                isDirUnchanged(path, mtimeMs).also { unchanged ->
                    if (unchanged) skippedDirPaths.add(path)
                }
            }.onEach { entry -> emittedPaths.add(entry.physicalPath) }
        }

        override fun walkFragments(source: ScanSourceSpec, maxDepth: Int): Flow<DiscoveredEntry> =
            delegate.walkFragments(source, maxDepth)

        override suspend fun stat(location: FileLocation): FileStat? = delegate.stat(location)
        override fun openRead(location: FileLocation): InputStream = delegate.openRead(location)
        override suspend fun findChildren(dir: FileLocation, nameFilter: String?, limit: Int): List<DiscoveredEntry> =
            delegate.findChildren(dir, nameFilter, limit)
        override suspend fun listSiblingDirs(parentOfDir: String, limit: Int): List<String> =
            delegate.listSiblingDirs(parentOfDir, limit)
        override suspend fun resolveOpenUri(location: FileLocation): String? = delegate.resolveOpenUri(location)
    }

    @Test
    fun `incremental scanner dir checkpoints skip unchanged dirs without missing marks and index folded software`() = runBlocking {
        val nowMs = System.currentTimeMillis()
        val oldMs = nowMs - 120_000L

        val root = File(tempDir, "incr_root").apply { mkdirs() }
        val stableSub = File(root, "stableSub")
        val keepFile = writeFiles(stableSub, listOf("keep.pdf"), bytesEach = 32).single().apply { setLastModified(oldMs) }
        stableSub.setLastModified(oldMs)

        val download = File(root, "Download")
        writeFiles(download, listOf("dl.txt"), bytesEach = 16).forEach { it.setLastModified(oldMs) }
        download.setLastModified(oldMs)

        val gameDir = File(root, "com.game.bundle")
        writeFiles(gameDir, (1..20).map { "asset$it.pak" }, bytesEach = 100).forEach { it.setLastModified(oldMs) }
        gameDir.setLastModified(oldMs)

        val source = l1Source(root, maxDepth = 4)
        val repo = FakeIndexRepository()
        val catalog = InMemoryScannerCatalog(initialSources = listOf(source))
        val adapter = RecordingL1Adapter()
        val adapters = listOf<StorageChannelAdapter>(adapter)
        val store = InMemoryDirCheckpointStore()
        val scanner = IncrementalScannerImpl(
            indexRepository = repo,
            adapters = adapters,
            catalog = catalog,
            stabilityGate = StabilityGateImpl(),
            onDemandRelocator = OnDemandRelocatorImpl(repo, adapters, catalog),
            natureAnalyzer = FileNatureAnalyzer(),
            dirCheckpointStore = store
        )

        // 1) FULL 全量：不走目录检查点；折叠目录入库为单条 MOD_RESOURCE 且保护
        val full = scanner.scan(listOf(source.sourceId), ScanMode.FULL).toList().last()
        assertTrue(full.finished)
        assertEquals(0, adapter.checkpointWalkCalls)
        assertEquals(0, full.markedMissing)
        assertNotNull(repo.findActiveByPath(keepFile.canonicalPath))

        val foldedRecords = repo.snapshotAll().filter { it.displayName == gameDir.name }
        assertEquals(1, foldedRecords.size, "folded game dir must produce exactly one FileRecord")
        val foldedRecord = foldedRecords.first()
        assertTrue(foldedRecord.protectedFlag, "folded software record must be protected")
        assertEquals(AppFolderCollapser.SOURCE_TAG, foldedRecord.sourceTag)
        assertEquals(
            PrimaryCategory.MOD_RESOURCE,
            repo.bundlesById[foldedRecord.fileId]?.classification?.primaryCategory
        )
        assertEquals(0, repo.snapshotAll().count { it.extension.equals("pak", ignoreCase = true) })

        // 2) 第一次 INCREMENTAL：填充目录 mtime 检查点
        scanner.scan(listOf(source.sourceId), ScanMode.INCREMENTAL).toList()
        val expectedCpKey = "dir:${source.sourceId}:" + stableSub.canonicalPath.replace('\\', '/')
        assertEquals(stableSub.lastModified(), store.get(expectedCpKey), "dir checkpoint should be saved")
        assertEquals(1, adapter.checkpointWalkCalls, "one checkpoint-enabled walk for the first incremental scan")
        assertTrue(adapter.skippedDirPaths.isEmpty(), "first incremental has no prior checkpoints so nothing skipped")

        // 3) 第二次 INCREMENTAL：目录 mtime 命中检查点被跳过，且内部已知文件绝不误标 missing
        adapter.skippedDirPaths.clear()
        adapter.emittedPaths.clear()
        val inc2 = scanner.scan(listOf(source.sourceId), ScanMode.INCREMENTAL).toList().last()
        assertEquals(2, adapter.checkpointWalkCalls, "one more checkpoint-enabled walk for the second incremental scan")
        assertTrue(
            adapter.skippedDirPaths.any { File(it).canonicalPath == stableSub.canonicalPath },
            "unchanged stableSub must be skipped by dir checkpoint"
        )
        assertFalse(
            adapter.emittedPaths.contains(keepFile.canonicalPath),
            "files inside skipped directory must not be re-emitted by walk"
        )
        assertEquals(0, inc2.markedMissing, "files inside skipped unchanged dir must never be marked missing")
        val keepAfter = repo.findActiveByPath(keepFile.canonicalPath)
        assertNotNull(keepAfter)
        assertEquals("active", keepAfter!!.state)
        assertEquals(1, repo.snapshotAll().count { it.displayName == gameDir.name }, "no duplicate folded entry")

        // 4) 目录 mtime 变化（新增文件）后不跳过，新文件入库且旧文件不受影响
        writeFiles(stableSub, listOf("added.txt"), bytesEach = 12).forEach { it.setLastModified(oldMs) }
        stableSub.setLastModified(oldMs + 30_000L)
        adapter.emittedPaths.clear()
        val inc3 = scanner.scan(listOf(source.sourceId), ScanMode.FOREGROUND_CATCH_UP).toList().last()
        assertTrue(adapter.emittedPaths.contains(File(stableSub, "added.txt").canonicalPath))
        assertEquals(0, inc3.markedMissing)
        assertNotNull(repo.findActiveByPath(File(stableSub, "added.txt").canonicalPath))
        assertNotNull(repo.findActiveByPath(keepFile.canonicalPath))
    }
}
