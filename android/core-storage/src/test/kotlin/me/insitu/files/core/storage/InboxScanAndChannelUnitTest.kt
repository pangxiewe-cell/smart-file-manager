package me.insitu.files.core.storage

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.insitu.files.core.domain.InSituPaths
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.domain.model.DiscoveredEntry
import me.insitu.files.core.domain.model.FileLocation
import me.insitu.files.core.domain.model.ScanSourceSpec
import me.insitu.files.core.domain.model.SourceAccessState
import me.insitu.files.core.domain.storage.InboxIngestRequest
import me.insitu.files.core.domain.storage.InboxIngestResult
import me.insitu.files.core.domain.storage.StabilityDecision
import me.insitu.files.core.domain.storage.StorageChannelAdapter
import me.insitu.files.core.storage.channel.L1DirectStorageAdapter
import me.insitu.files.core.storage.channel.L3ShizukuReadOnlyAdapter
import me.insitu.files.core.storage.channel.ShizukuReadOnlyBridge
import me.insitu.files.core.storage.channel.ShizukuReadOnlyEntry
import me.insitu.files.core.storage.inbox.L0InboxWriterImpl
import me.insitu.files.core.storage.scan.InMemoryScannerCatalog
import me.insitu.files.core.storage.scan.IncrementalScannerImpl
import me.insitu.files.core.storage.scan.OnDemandRelocatorImpl
import me.insitu.files.core.storage.scan.StabilityGateImpl
import me.insitu.files.core.storage.util.Fingerprints
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * L0 入箱、稳定防抖、L1 遍历过滤与 L3 Shizuku 只读降级的纯 JVM 单元测试。
 */
class InboxScanAndChannelUnitTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `l0 inbox auto renames conflicts and never alters source`() = runBlocking {
        val inboxDir = File(tempDir, "收件箱")
        val repo = FakeIndexRepository()
        val writer = L0InboxWriterImpl(inboxDir = inboxDir, indexRepository = repo)

        val source1 = File(tempDir, "src_a.pdf").apply { writeBytes("alpha-content".toByteArray()) }
        val source2 = File(tempDir, "src_b.pdf").apply { writeBytes("beta-content-2".toByteArray()) }
        val sha1 = Fingerprints.sha256Hex(source1)
        val sha2 = Fingerprints.sha256Hex(source2)

        val r1 = writer.ingestIntoInbox(
            InboxIngestRequest("报告.pdf", "application/pdf", source1.length(), "WECHAT") { source1.inputStream() }
        )
        val r2 = writer.ingestIntoInbox(
            InboxIngestRequest("报告.pdf", "application/pdf", source2.length(), "BROWSER") { source2.inputStream() }
        )

        assertTrue(r1 is InboxIngestResult.Success)
        assertTrue(r2 is InboxIngestResult.Success)
        val f1 = File((r1 as InboxIngestResult.Success).finalPath)
        val f2 = File((r2 as InboxIngestResult.Success).finalPath)
        assertEquals("报告.pdf", f1.name)
        assertEquals("报告 (1).pdf", f2.name)
        assertEquals(sha1, (r1).sha256)
        assertEquals(sha2, (r2).sha256)
        assertEquals("alpha-content", f1.readText())
        assertEquals("beta-content-2", f2.readText())
        assertEquals("alpha-content", source1.readText())
        assertEquals("beta-content-2", source2.readText())
        assertTrue(inboxDir.listFiles().orEmpty().none { it.name.startsWith(InSituPaths.TMP_DIR_PREFIX) })
    }

    @Test
    fun `l0 inbox insufficient space precheck writes nothing and leaves source intact`() = runBlocking {
        val inboxDir = File(tempDir, "收件箱_空间不足")
        val source = File(tempDir, "big.bin").apply { writeBytes(ByteArray(1024) { 7 }) }
        val writer = L0InboxWriterImpl(
            inboxDir = inboxDir,
            indexRepository = null,
            freeSpaceProvider = { 1_100_000L }
        )
        val result = writer.ingestIntoInbox(
            InboxIngestRequest("big.bin", null, 1_000_000L, "QUARK") { source.inputStream() }
        )
        assertTrue(result is InboxIngestResult.Failure)
        assertTrue((result as InboxIngestResult.Failure).insufficientSpace)
        assertFalse(inboxDir.exists())

        val unknownWriter = L0InboxWriterImpl(
            inboxDir = inboxDir,
            freeSpaceProvider = { 1024L }
        )
        val unknownResult = unknownWriter.ingestIntoInbox(
            InboxIngestRequest("stream.dat", null, null, "SAF") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
        )
        assertTrue(unknownResult is InboxIngestResult.Failure)
        assertTrue((unknownResult as InboxIngestResult.Failure).insufficientSpace)
        assertFalse(inboxDir.exists())
        assertEquals(1024L, source.length())
    }

    @Test
    fun `stability gate debounces by monotonic clock and filters fragments and ai partials`() {
        val gate = StabilityGateImpl(
            extraFragmentSuffixes = setOf(".partial"),
            monotonicMs = { 0L },
            wallClockMs = { 100_000L }
        )
        val fragments = listOf(".crdownload", ".part", ".tmp", ".!bt", ".!qb", ".aria2", ".xltd", ".partial")
        for (suffix in fragments) {
            val name = "download$suffix"
            val file = File(tempDir, name)
            assertTrue(gate.shouldSkipIndexing(name), "Expected fragment suffix $suffix to be skipped")
            val decision = gate.evaluate(entryFor(file, size = 500L), monotonicElapsedMs = 1_000L)
            assertTrue(decision is StabilityDecision.IgnoreFragment, "Expected IgnoreFragment for $name")
            assertNull(gate.observationOf(file.absolutePath))
        }

        // 普通文件：5s 稳定窗口，墙上时钟回拨不影响单调时钟判断。
        val normal = entryFor(File(tempDir, "doc.pdf"), size = 2048L)
        val w = gate.resolveWindowMs(normal)
        assertEquals(5_000L, w)
        assertTrue(gate.evaluate(normal, monotonicElapsedMs = 1_000L, wallNowMs = 100_000L) is StabilityDecision.Defer)
        assertTrue(gate.evaluate(normal, monotonicElapsedMs = 3_000L, wallNowMs = 1_000L) is StabilityDecision.Defer)
        // 中途尺寸变化把稳定起点重置到本次观测时刻 7_000ms，因此 8_100ms 仍 Defer，满 5s 后才 Ready。
        val changed = entryFor(File(tempDir, "doc.pdf"), size = 4096L)
        assertTrue(gate.evaluate(changed, monotonicElapsedMs = 7_000L, wallNowMs = 50_000L) is StabilityDecision.Defer)
        assertTrue(gate.evaluate(changed, monotonicElapsedMs = 8_100L, wallNowMs = 20_000L) is StabilityDecision.Defer)
        val ready = gate.evaluate(changed, monotonicElapsedMs = 12_100L, wallNowMs = 10_000L)
        assertTrue(ready is StabilityDecision.Ready)
        assertNull(gate.observationOf((ready as StabilityDecision.Ready).entry.physicalPath))

        // 本地 AI 流式输出目录：10s 窗口拦截流式写入半成品。
        val aiDir = File(tempDir, "ai_output").apply { mkdirs() }
        val aiEntry = entryFor(File(aiDir, "gen.png"), size = 8192L)
        assertEquals(10_000L, gate.resolveWindowMs(aiEntry))
        gate.evaluate(aiEntry, monotonicElapsedMs = 10_000L)
        assertTrue(gate.evaluate(aiEntry, monotonicElapsedMs = 18_000L) is StabilityDecision.Defer)
        assertTrue(gate.evaluate(aiEntry, monotonicElapsedMs = 20_500L) is StabilityDecision.Ready)
    }

    @Test
    fun `l1 walk skips blacklist recycle and fragments while walkFragments isolates them`() = runBlocking {
        val root = File(tempDir, "Download").apply { mkdirs() }
        File(root, "normal.pdf").writeText("ok")
        File(root, "movie.mp4.crdownload").writeText("partial")
        File(root, InSituPaths.TMP_DIR_PREFIX + "stale").writeText("tmp")
        File(root, InSituPaths.RECYCLE_DIR_NAME).apply { mkdirs() }
        File(File(root, InSituPaths.RECYCLE_DIR_NAME), "trashed.txt").writeText("bin")
        File(root, ".git").apply { mkdirs() }
        File(File(root, ".git"), "config").writeText("git")
        File(root, ".thumbnails").apply { mkdirs() }
        File(File(root, ".thumbnails"), "t.jpg").writeText("thumb")
        val sub = File(root, "sub").apply { mkdirs() }
        File(sub, "archive.zip").writeText("zip")

        val adapter = L1DirectStorageAdapter()
        val source = ScanSourceSpec(
            sourceId = "src_download",
            name = "下载",
            channel = ChannelType.L1,
            rootUri = root.absolutePath,
            canonicalRootPath = root.canonicalPath,
            templateId = "download",
            sourceTag = "DOWNLOAD",
            enabled = true,
            maxDepth = 2,
            maxFileSizeBytes = 0L,
            includeGlobs = emptyList(),
            excludeGlobs = emptyList(),
            status = SourceAccessState.AVAILABLE
        )

        assertEquals(SourceAccessState.AVAILABLE, adapter.probeAccess(source))
        val walkedNames = adapter.walk(source, maxDepth = 2).toList().map { it.displayName }.toSet()
        assertEquals(setOf("normal.pdf", "archive.zip"), walkedNames)

        val fragments = adapter.walkFragments(source, maxDepth = 2).toList().map { it.displayName }
        assertEquals(listOf("movie.mp4.crdownload"), fragments)

        val missingSource = source.copy(canonicalRootPath = File(root, "not_exist").absolutePath)
        assertEquals(SourceAccessState.UNAVAILABLE, adapter.probeAccess(missingSource))
    }

    @Test
    fun `l3 shizuku adapter degrades gracefully and exposes zero write methods`() = runBlocking {
        val source = ScanSourceSpec(
            sourceId = "src_android_data",
            name = "Android/data",
            channel = ChannelType.L3,
            rootUri = "/storage/emulated/0/Android/data",
            canonicalRootPath = "/storage/emulated/0/Android/data",
            templateId = null,
            sourceTag = "L3",
            enabled = true,
            maxDepth = 2,
            maxFileSizeBytes = 0L,
            includeGlobs = emptyList(),
            excludeGlobs = emptyList(),
            status = SourceAccessState.UNAVAILABLE
        )

        // 1. 未注入桥：DISABLED 优雅降级，0 异常。
        val noBridge = L3ShizukuReadOnlyAdapter(bridge = null)
        assertEquals(SourceAccessState.DISABLED, noBridge.probeAccess(source))
        assertTrue(noBridge.walk(source, 2).toList().isEmpty())
        val fakeLoc = FileLocation("/storage/emulated/0/Android/data/a.txt", "vol", ChannelType.L3)
        assertNull(noBridge.stat(fakeLoc))
        assertTrue(noBridge.findChildren(fakeLoc, null, 10).isEmpty())
        assertNull(noBridge.resolveOpenUri(fakeLoc))
        assertThrows(FileNotFoundException::class.java) { noBridge.openRead(fakeLoc) }

        // 2. Binder 未连接 / 未授权。
        val deadBridge = fakeBridge(alive = false, permitted = true)
        assertEquals(SourceAccessState.UNAVAILABLE, L3ShizukuReadOnlyAdapter(deadBridge).probeAccess(source))

        val unauthBridge = fakeBridge(alive = true, permitted = false)
        val unauthAdapter = L3ShizukuReadOnlyAdapter(unauthBridge)
        assertEquals(SourceAccessState.UNAUTHORIZED, unauthAdapter.probeAccess(source))
        assertTrue(unauthAdapter.walk(source, 2).toList().isEmpty())
        assertThrows(SecurityException::class.java) { unauthAdapter.openRead(fakeLoc) }

        // 3. 正常只读遍历：跳过残片目录与临时文件。
        val okAdapter = L3ShizukuReadOnlyAdapter(fakeBridge(alive = true, permitted = true))
        assertEquals(SourceAccessState.AVAILABLE, okAdapter.probeAccess(source))
        val names = okAdapter.walk(source, 2).toList().map { it.displayName }.toSet()
        assertEquals(setOf("mod.json", "icon.png"), names)

        // 4. 反射级红线校验：桥接接口与通道接口均不含任何写/删/改/执行能力。
        val forbiddenVerbs = listOf("write", "delete", "remove", "rename", "move", "mkdir", "copy", "exec", "shell", "chmod", "create")
        for (cls in listOf(ShizukuReadOnlyBridge::class.java, StorageChannelAdapter::class.java, L3ShizukuReadOnlyAdapter::class.java)) {
            for (m in cls.methods) {
                val lname = m.name.lowercase()
                assertFalse(forbiddenVerbs.any { lname.startsWith(it) }, "Forbidden write-like method ${cls.simpleName}.${m.name}")
            }
        }
    }

    @Test
    fun `foreground catch up indexes stable files and reconciles stalled fragments`() = runBlocking {
        val root = File(tempDir, "Download_catchup").apply { mkdirs() }
        val oldMs = System.currentTimeMillis() - 10L * 86_400_000L
        val normal = File(root, "guide.pdf").apply { writeText("stable guide") }
        normal.setLastModified(oldMs)
        val fragment = File(root, "movie.mp4.part").apply { writeText("stalled-bytes") }
        fragment.setLastModified(oldMs)

        val repo = FakeIndexRepository()
        val catalog = InMemoryScannerCatalog(
            initialSources = listOf(
                ScanSourceSpec(
                    sourceId = "src_catchup", name = "下载", channel = ChannelType.L1,
                    rootUri = root.absolutePath, canonicalRootPath = root.canonicalPath,
                    templateId = null, sourceTag = "DOWNLOAD", enabled = true, maxDepth = 2,
                    maxFileSizeBytes = 0L, includeGlobs = emptyList(), excludeGlobs = emptyList(),
                    status = SourceAccessState.AVAILABLE
                )
            )
        )
        val adapter = L1DirectStorageAdapter()
        val adapters = listOf(adapter)
        val scanner = IncrementalScannerImpl(
            indexRepository = repo,
            adapters = adapters,
            catalog = catalog,
            stabilityGate = StabilityGateImpl(),
            onDemandRelocator = OnDemandRelocatorImpl(repo, adapters, catalog)
        )

        val progress = scanner.foregroundCatchUp(3_000L)
        assertTrue(progress.finished)
        assertEquals(1, progress.fragmentsRecorded)
        assertEquals(1, progress.newOrChangedFiles)
        assertEquals(1, catalog.listFragments().size)
        assertEquals(".part", catalog.listFragments().first().fragmentExt)
        assertEquals(0, repo.snapshotAll().count { it.displayName == "movie.mp4.part" }, "残片绝不进入 files 表")

        assertEquals(1, scanner.reconcileStalledFragments(minAgeDays = 7), "超过 7 天未变化的残片应上报烂尾")
        fragment.writeText("resumed-download-changed-mtime")
        assertEquals(0, scanner.reconcileStalledFragments(minAgeDays = 7), "续传恢复后应移除陈旧残片记录")
        assertTrue(catalog.listFragments().isEmpty())
    }

    private fun fakeBridge(alive: Boolean, permitted: Boolean): ShizukuReadOnlyBridge =
        object : ShizukuReadOnlyBridge {
            override fun isBinderAlive(): Boolean = alive
            override fun hasReadPermission(): Boolean = permitted
            override fun canRead(path: String): Boolean = alive && permitted
            override fun listEntries(path: String): List<ShizukuReadOnlyEntry> = listOf(
                ShizukuReadOnlyEntry("mod.json", "$path/mod.json", false, 120L, 1000L),
                ShizukuReadOnlyEntry("sub", "$path/sub", true, 0L, 1000L),
                ShizukuReadOnlyEntry("game.zip.part", "$path/game.zip.part", false, 50L, 1000L),
                ShizukuReadOnlyEntry(InSituPaths.TMP_DIR_PREFIX + "x", "$path/${InSituPaths.TMP_DIR_PREFIX}x", false, 10L, 1000L)
            ).plus(
                if (path.endsWith("/sub")) listOf(ShizukuReadOnlyEntry("icon.png", "$path/icon.png", false, 64L, 1000L)) else emptyList()
            )
            override fun statEntry(path: String): ShizukuReadOnlyEntry? =
                ShizukuReadOnlyEntry(path.substringAfterLast('/'), path, false, 120L, 1000L)
            override fun openReadStream(path: String): InputStream = ByteArrayInputStream(byteArrayOf(1))
        }

    private fun entryFor(file: File, size: Long): DiscoveredEntry = DiscoveredEntry(
        location = FileLocation(canonicalPath = file.absolutePath, volumeId = "vol_test", channel = ChannelType.L1),
        displayName = file.name,
        extension = file.extension,
        sizeBytes = size,
        mtimeMs = 50_000L,
        inode = null,
        sourceId = "src_test",
        sourceTag = "TEST",
        templateId = if (file.absolutePath.replace('\\', '/').contains("/ai_output/")) "local_ai_output" else null
    )
}
