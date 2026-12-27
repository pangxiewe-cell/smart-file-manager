package me.insitu.files.core.storage.scan

import java.io.File
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.withContext
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.domain.model.FileId
import me.insitu.files.core.domain.model.FileLocation
import me.insitu.files.core.domain.model.RelocateResult
import me.insitu.files.core.domain.model.ScanSourceSpec
import me.insitu.files.core.domain.model.SourceAccessState
import me.insitu.files.core.domain.repo.IndexRepository
import me.insitu.files.core.domain.storage.OnDemandRelocator
import me.insitu.files.core.domain.storage.StorageChannelAdapter
import me.insitu.files.core.storage.util.Fingerprints

/** 前台 FileObserver / ContentObserver 维护的最近移动事件环形缓冲（容量 200，零 IO 命中）。 */
class MoveEventBuffer(private val capacity: Int = 200) {
    private data class MoveEvent(val oldPath: String, val newPath: String, val timestampMs: Long)
    private val lock = Any()
    private val events = ArrayDeque<MoveEvent>()

    fun recordMove(oldPath: String, newPath: String, timestampMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            events.addLast(MoveEvent(oldPath, newPath, timestampMs))
            while (events.size > capacity) events.removeFirst()
        }
    }

    fun lookupNewPath(oldPath: String): String? = synchronized(lock) {
        events.lastOrNull { it.oldPath == oldPath }?.newPath
    }

    fun clear() {
        synchronized(lock) { events.clear() }
    }
}

/**
 * 外部挪动后的点击瞬间局部找回：移动事件缓冲 → 原目录/兄弟目录浅扫 → 源根有限深度遍历，
 * 全程受 `budgetMs` 硬预算约束，仅以 `size + quickXxhash64`（或 SHA-256）双重核验后才落库。
 */
class OnDemandRelocatorImpl(
    private val indexRepository: IndexRepository,
    private val adapters: List<StorageChannelAdapter>,
    private val catalog: ScannerCatalog? = null,
    private val moveEventBuffer: MoveEventBuffer = MoveEventBuffer(),
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallClockMs: () -> Long = { System.currentTimeMillis() }
) : OnDemandRelocator {

    override suspend fun relocateOnDemand(fileId: FileId, budgetMs: Long): RelocateResult =
        withContext(Dispatchers.IO) {
            val record = indexRepository.getFile(fileId) ?: return@withContext RelocateResult.NotFound
            val adapter = adapters.firstOrNull { it.channel == record.channel }
                ?: adapters.firstOrNull { it.channel == ChannelType.L1 }
                ?: adapters.firstOrNull()
            if (adapter == null) {
                indexRepository.markMissingInTx(fileId, wallClockMs())
                return@withContext RelocateResult.NotFound
            }

            val effectiveBudget = budgetMs.coerceAtLeast(1L)
            val deadline = monotonicMs() + effectiveBudget
            var budgetCut = false

            // 原路径仍有效且指纹一致时直接返回（0 改库）。
            val originalLoc = FileLocation(
                canonicalPath = record.physicalPath,
                volumeId = record.volumeId,
                channel = record.channel,
                contentUri = record.contentUri
            )
            val originalStat = runCatching { adapter.stat(originalLoc) }.getOrNull()
            if (originalStat != null && !originalStat.isDirectory && originalStat.sizeBytes == record.sizeBytes) {
                if (fingerprintMatches(adapter, originalLoc, record.sizeBytes, record.quickXxhash64, record.contentHash)) {
                    val uri = record.contentUri ?: adapter.resolveOpenUri(originalLoc) ?: "file://${record.physicalPath}"
                    return@withContext RelocateResult.Found(record.physicalPath, uri, 1)
                }
            }

            val candidates = LinkedHashMap<String, FileLocation>()
            fun addCandidate(loc: FileLocation?) {
                if (loc != null && loc.canonicalPath != record.physicalPath) candidates[loc.canonicalPath] = loc
            }

            // 1. 内存移动缓冲（零 IO）
            moveEventBuffer.lookupNewPath(record.physicalPath)?.let { newPath ->
                addCandidate(FileLocation(newPath, record.volumeId, record.channel))
            }

            // 2. 同目录 + 兄弟目录浅扫（预算内），兼容 Unix `/` 与 Windows `\` 路径分隔符
            val parentDir = File(record.physicalPath).parent.orEmpty()
            if (parentDir.isNotEmpty()) {
                runCatching {
                    val dirLoc = FileLocation(parentDir, record.volumeId, record.channel)
                    adapter.findChildren(dirLoc, record.displayName, 16).forEach { addCandidate(it.location) }
                }
                if (monotonicMs() <= deadline) {
                    val siblingDirs = runCatching { adapter.listSiblingDirs(parentDir, 12) }.getOrDefault(emptyList())
                    for (sib in siblingDirs) {
                        if (monotonicMs() > deadline || candidates.size >= 64) {
                            budgetCut = monotonicMs() > deadline
                            break
                        }
                        runCatching {
                            adapter.findChildren(FileLocation(sib, record.volumeId, record.channel), record.displayName, 12)
                                .forEach { addCandidate(it.location) }
                        }
                        // 兼容重命名后加了 ` (1)` 后缀或改为其他名的同大小候选
                        if (candidates.size < 16) {
                            runCatching {
                                adapter.findChildren(FileLocation(sib, record.volumeId, record.channel), null, 40)
                                    .filter { it.sizeBytes == record.sizeBytes }
                                    .forEach { addCandidate(it.location) }
                            }
                        }
                    }
                } else {
                    budgetCut = true
                }
            }

            // 3. 来源根有限深度（≤2）同名/同大小搜索，严格受剩余预算约束
            if (monotonicMs() <= deadline && candidates.size < 32) {
                val sources = runCatching { catalog?.getSources(null).orEmpty() }.getOrDefault(emptyList())
                val matchedSource = sources.firstOrNull { it.sourceId == record.sourceId }
                    ?: sources.firstOrNull { it.channel == record.channel && it.canonicalRootPath != null }

                if (matchedSource != null) {
                    var seen = 0
                    val sourceFlow = adapter.walk(matchedSource, maxDepth = 2)
                    sourceFlow.takeWhile { monotonicMs() <= deadline && seen < 500 && candidates.size < 32 }
                        .collect { entry ->
                            seen++
                            if (entry.sizeBytes == record.sizeBytes) addCandidate(entry.location)
                        }
                    if (monotonicMs() > deadline) budgetCut = true
                } else if (record.channel == ChannelType.L1 || record.channel == adapter.channel) {
                    // 无 source 元数据时的本地浅层兜底：向上最多 2 层父目录
                    var root = parentDir.takeIf { it.isNotEmpty() }?.let { File(it) }
                    var hop = 0
                    while (root != null && hop < 2 && root.parentFile != null) {
                        root = root.parentFile
                        hop++
                    }
                    root?.let { r ->
                        val pseudo = ScanSourceSpec(
                            sourceId = record.sourceId ?: "local_fallback",
                            name = r.name,
                            channel = record.channel,
                            rootUri = r.absolutePath,
                            canonicalRootPath = r.absolutePath,
                            templateId = null,
                            sourceTag = record.sourceTag,
                            enabled = true,
                            maxDepth = 2,
                            maxFileSizeBytes = 0L,
                            includeGlobs = emptyList(),
                            excludeGlobs = emptyList(),
                            status = SourceAccessState.AVAILABLE
                        )
                        var seen = 0
                        adapter.walk(pseudo, maxDepth = 2)
                            .takeWhile { monotonicMs() <= deadline && seen < 500 && candidates.size < 32 }
                            .collect { entry ->
                                seen++
                                if (entry.sizeBytes == record.sizeBytes) addCandidate(entry.location)
                            }
                        if (monotonicMs() > deadline) budgetCut = true
                    }
                }
            }

            // 4. 对最多 32 个候选做 size + 指纹核验
            val verified = ArrayList<Triple<String, String, String?>>()
            val ordered = candidates.values
                .sortedByDescending { sameFileNameScore(it.canonicalPath, record.displayName) }
                .take(32)
            for (loc in ordered) {
                if (monotonicMs() > deadline && verified.isEmpty()) {
                    budgetCut = true
                    break
                }
                val stat = runCatching { adapter.stat(loc) }.getOrNull() ?: continue
                if (stat.isDirectory || stat.sizeBytes != record.sizeBytes) continue
                if (!fingerprintMatches(adapter, loc, record.sizeBytes, record.quickXxhash64, record.contentHash)) continue
                val openUri = loc.contentUri ?: adapter.resolveOpenUri(loc) ?: "file://${loc.canonicalPath}"
                verified.add(Triple(loc.canonicalPath, openUri, loc.contentUri))
            }

            if (verified.isNotEmpty()) {
                val best = verified.first()
                indexRepository.applyRelocateInTx(fileId, best.first, best.third, wallClockMs())
                indexRepository.setFileStateWithFts(fileId, me.insitu.files.core.domain.model.FileState.MOVED.wire)
                return@withContext RelocateResult.Found(
                    newPath = best.first,
                    openUri = best.second,
                    ambiguousCopies = verified.size.coerceAtLeast(1)
                )
            }

            if (budgetCut || monotonicMs() > deadline) {
                return@withContext RelocateResult.BudgetExceeded(retryBudgetMs = effectiveBudget)
            }

            indexRepository.markMissingInTx(fileId, wallClockMs())
            RelocateResult.NotFound
        }

    private fun sameFileNameScore(path: String, targetName: String): Int {
        val name = path.substringAfterLast('/').substringAfterLast('\\')
        return when {
            name == targetName -> 2
            else -> 1
        }
    }

    private fun fingerprintMatches(
        adapter: StorageChannelAdapter,
        loc: FileLocation,
        expectedSize: Long,
        expectedQuickXxhash64: String?,
        expectedSha256: String?
    ): Boolean {
        if (expectedQuickXxhash64 != null) {
            val hex = runCatching {
                adapter.openRead(loc).use { input -> quickHashHexOfStream(input) }
            }.getOrNull() ?: return false
            if (!hex.equals(expectedQuickXxhash64, ignoreCase = true)) return false
            if (expectedSha256 == null) return true
        }
        if (expectedSha256 != null) {
            val sha = runCatching {
                adapter.openRead(loc).use { input -> sha256HexOfStream(input) }
            }.getOrNull() ?: return false
            return sha.equals(expectedSha256, ignoreCase = true)
        }
        return true
    }

    private fun quickHashHexOfStream(input: InputStream): String {
        val data = ByteArray(Fingerprints.QUICK_HASH_MAX_BYTES.toInt())
        var offset = 0
        while (offset < data.size) {
            val n = input.read(data, offset, data.size - offset)
            if (n < 0) break
            offset += n
        }
        return Fingerprints.xxHash64Hex(data, 0, offset)
    }

    private fun sha256HexOfStream(input: InputStream): String {
        val digest = Fingerprints.sha256StreamDigest()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n > 0) digest.update(buf, 0, n)
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
