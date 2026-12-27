package me.insitu.files.core.storage.scan

import android.content.Context
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.domain.model.DiscoveredEntry
import me.insitu.files.core.domain.model.FileId
import me.insitu.files.core.domain.model.FileRecord
import me.insitu.files.core.domain.model.FileState
import me.insitu.files.core.domain.model.ParseStatus
import me.insitu.files.core.domain.model.RelocateResult
import me.insitu.files.core.domain.model.ScanSourceSpec
import me.insitu.files.core.domain.model.SourceAccessState
import me.insitu.files.core.domain.model.SourceId
import me.insitu.files.core.domain.repo.IndexRepository
import me.insitu.files.core.domain.storage.IncrementalScanner
import me.insitu.files.core.domain.storage.OnDemandRelocator
import me.insitu.files.core.domain.storage.ScanMode
import me.insitu.files.core.domain.storage.ScanProgress
import me.insitu.files.core.domain.storage.StabilityDecision
import me.insitu.files.core.domain.storage.StorageChannelAdapter
import me.insitu.files.core.domain.model.FileIndexBundle
import me.insitu.files.core.storage.channel.DirCheckpointWalkSupport
import me.insitu.files.core.storage.channel.FragmentWalkSupport
import me.insitu.files.core.storage.util.Fingerprints

/**
 * 增量扫描与三阶段自愈实现（纯 JVM 逻辑 + 只读通道 + `IndexRepository` 接口）。
 *
 * 自愈矩阵：
- 原路径存在且 size/mtime 不变 → 保持 `active`，0 重哈希、0 重解析（标签/收藏/AI 备注天然保留）；
- 原路径消失但同卷 inode / (size+mtime+quickHash) / (size+quickHash) 命中新条目 → `applyRelocateInTx` 更新为 `moved`，保留原 `fileId` 与全部标注；
- 未配对的已知记录 → `markMissingInTx` 置 `missing` 并移出 FTS；
- 原 `missing` 路径被不同内容文件占用（或原路径重现但内容哈希不同）→ 旧身份置 `replaced`，新内容以新身份入库；
- 授权源 `UNAUTHORIZED` / `UNAVAILABLE` / `DISABLED` → 跳过整源遍历与 missing 判定，防止撤权误标。
 */
class IncrementalScannerImpl(
    private val indexRepository: IndexRepository,
    private val adapters: List<StorageChannelAdapter>,
    private val catalog: ScannerCatalog,
    private val stabilityGate: StabilityGateImpl = StabilityGateImpl(),
    private val onDemandRelocator: OnDemandRelocator = OnDemandRelocatorImpl(indexRepository, adapters, catalog),
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val context: Context? = null,
    private val natureAnalyzer: FileNatureAnalyzer? = null,
    private val diagLogger: ((level: String, tag: String, message: String, error: Throwable?) -> Unit)? = null,
    private val dirCheckpointStore: DirCheckpointStore = InMemoryDirCheckpointStore()
) : IncrementalScanner {

    private fun diag(level: String, message: String, error: Throwable? = null) {
        val logger = diagLogger ?: return
        runCatching { logger.invoke(level, DIAG_TAG, message, error) }
    }

    private data class SourceCounters(
        var scanned: Int = 0,
        var newOrChanged: Int = 0,
        var fragments: Int = 0,
        var deferred: Int = 0,
        var relocated: Int = 0,
        var missing: Int = 0,
        var processed: Int = 0
    )

    private data class PendingIndexWrite(
        val bundle: FileIndexBundle,
        val countAsNew: Boolean
    )

    override fun scan(sourceIds: List<SourceId>?, mode: ScanMode): Flow<ScanProgress> = flow {
        checkTimeoutHandoffFlag()
        val startedAt = monotonicMs()
        val sources = catalog.getSources(sourceIds).filter { it.enabled }
        val totals = SourceCounters()
        diag(
            DIAG_INFO,
            "扫描启动: mode=${mode.name}, 请求源数=${sourceIds?.size ?: "全部"}, 启用源数=${sources.size}"
        )

        if (sources.isEmpty()) {
            diag(DIAG_WARN, "扫描源为空：未索引任何文件，请检查授权状态与默认扫描源初始化")
            emit(totals.toProgress(null, finished = true, elapsedMs = elapsedSince(startedAt)))
            return@flow
        }

        for (source in sources) {
            // 每 50 个文件分批推送一次进度，供 UI 实时刷新进度与 8 类计数；
            // 分批计数在 DB 中按文件事务即时落库，单文件失败仅跳过不中断。
            diag(
                DIAG_INFO,
                "开始扫描源: sourceId=${source.sourceId}, name=${source.name}, channel=${source.channel}, " +
                    "root=${source.canonicalRootPath}, maxDepth=${source.maxDepth}"
            )
            val perSource = try {
                scanSingleSource(source, mode) { batchCounters ->
                    val snapshot = totals.copy(
                        scanned = totals.scanned + batchCounters.scanned,
                        newOrChanged = totals.newOrChanged + batchCounters.newOrChanged,
                        fragments = totals.fragments + batchCounters.fragments,
                        deferred = totals.deferred + batchCounters.deferred,
                        relocated = totals.relocated + batchCounters.relocated,
                        missing = totals.missing + batchCounters.missing,
                        processed = totals.processed + batchCounters.processed
                    )
                    emit(snapshot.toProgress(source.sourceId, finished = false, elapsedMs = elapsedSince(startedAt)))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                diag(
                    DIAG_ERROR,
                    "扫描源异常中断: sourceId=${source.sourceId}, channel=${source.channel}, root=${source.canonicalRootPath}",
                    e
                )
                SourceCounters()
            }
            totals.scanned += perSource.scanned
            totals.newOrChanged += perSource.newOrChanged
            totals.fragments += perSource.fragments
            totals.deferred += perSource.deferred
            totals.relocated += perSource.relocated
            totals.missing += perSource.missing
            totals.processed += perSource.processed
            emit(totals.toProgress(source.sourceId, finished = false, elapsedMs = elapsedSince(startedAt)))
        }
        emit(totals.toProgress(null, finished = true, elapsedMs = elapsedSince(startedAt)))
    }.flowOn(Dispatchers.IO)

    override suspend fun foregroundCatchUp(budgetMs: Long): ScanProgress = withContext(Dispatchers.IO) {
        val started = monotonicMs()
        var last: ScanProgress? = null
        val completed = withTimeoutOrNull(budgetMs.coerceAtLeast(1L)) {
            try {
                scan(sourceIds = null, mode = ScanMode.FOREGROUND_CATCH_UP).collect { p -> last = p }
                true
            } catch (_: CancellationException) {
                false
            }
        } ?: false

        val snapshot = last
        if (snapshot != null) {
            snapshot.copy(
                finished = completed && snapshot.finished,
                elapsedMs = elapsedSince(started)
            )
        } else {
            ScanProgress(
                sourceId = null, scannedEntries = 0, newOrChangedFiles = 0, fragmentsRecorded = 0,
                deferredStability = 0, relocatedFiles = 0, markedMissing = 0,
                finished = completed, elapsedMs = elapsedSince(started)
            )
        }
    }

    override suspend fun relocateOnDemand(fileId: FileId, budgetMs: Long): RelocateResult =
        onDemandRelocator.relocateOnDemand(fileId, budgetMs)

    override suspend fun reconcileStalledFragments(minAgeDays: Int): Int = withContext(Dispatchers.IO) {
        val now = wallClockMs()
        val cutoffMs = now - minAgeDays.coerceAtLeast(0).toLong() * DAY_MS
        val toPrune = ArrayList<String>()
        var agedUnchanged = 0
        for (fragment in catalog.listFragments()) {
            val f = File(fragment.path)
            if (!f.isFile) {
                toPrune.add(fragment.fragmentId)
                continue
            }
            if (f.lastModified() != fragment.mtimeMs) {
                // mtime 变化代表下载续传已恢复，移除陈旧残片记录避免误清。
                toPrune.add(fragment.fragmentId)
                continue
            }
            if (f.length() == fragment.sizeBytes && fragment.mtimeMs < cutoffMs) {
                agedUnchanged++
            }
        }
        if (toPrune.isNotEmpty()) catalog.removeFragments(toPrune)
        agedUnchanged
    }

    private suspend fun scanSingleSource(
        source: ScanSourceSpec,
        mode: ScanMode,
        onBatchProgress: suspend (SourceCounters) -> Unit = {}
    ): SourceCounters {
        val counters = SourceCounters()
        var indexedSuccess = 0
        var indexedFailure = 0
        var firstError: Throwable? = null
        var firstErrorStage: String? = null

        fun noteFailure(stage: String, error: Throwable) {
            indexedFailure++
            if (firstError == null) {
                firstError = error
                firstErrorStage = stage
                diag(
                    DIAG_ERROR,
                    "扫描入库失败（首条真实异常）: sourceId=${source.sourceId}, stage=$stage, " +
                        "error=${error.javaClass.name}: ${error.message.orEmpty()}",
                    error
                )
            }
        }

        suspend fun persist(stage: String, block: suspend () -> Unit): Boolean = try {
            block()
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            noteFailure(stage, e)
            false
        }

        suspend fun <T> buildOrNull(stage: String, block: suspend () -> T): T? = try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            noteFailure(stage, e)
            null
        }

        val adapter = adapters.firstOrNull { it.channel == source.channel }
        if (adapter == null) {
            diag(
                DIAG_WARN,
                "未找到可用通道适配器: sourceId=${source.sourceId}, channel=${source.channel}, " +
                    "available=${adapters.map { it.channel }}"
            )
            return counters
        }
        val access: SourceAccessState = try {
            adapter.probeAccess(source)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            diag(
                DIAG_ERROR,
                "源权限探测异常: sourceId=${source.sourceId}, channel=${source.channel}, root=${source.canonicalRootPath}",
                e
            )
            source.status
        }
        val rootProbe = runCatching {
            val dir = File(source.canonicalRootPath)
            "exists=${dir.exists()}, isDirectory=${dir.isDirectory}, canRead=${dir.canRead()}, canWrite=${dir.canWrite()}"
        }.getOrElse { "probeError=${it.javaClass.simpleName}: ${it.message.orEmpty()}" }
        val probeLevel = if (access == SourceAccessState.AVAILABLE) DIAG_INFO else DIAG_WARN
        diag(
            probeLevel,
            "源探测: sourceId=${source.sourceId}, channel=${source.channel}, root=${source.canonicalRootPath}, " +
                "access=${access.name}, $rootProbe"
        )
        if (access != SourceAccessState.AVAILABLE) {
            diag(DIAG_WARN, "源不可用，跳过扫描: sourceId=${source.sourceId}, access=${access.name}")
            return counters
        }

        val isL0Source = source.channel == ChannelType.L0
        val inboxRoot = runCatching { File(me.insitu.files.core.domain.InSituPaths.inboxPath()).canonicalPath }
            .getOrDefault(me.insitu.files.core.domain.InSituPaths.inboxPath())

        val useDirCheckpoints = mode == ScanMode.INCREMENTAL || mode == ScanMode.FOREGROUND_CATCH_UP
        val skippedUnchangedDirs = LinkedHashSet<String>()
        val pendingDirCheckpoints = HashMap<String, Long>()
        val dirUnchangedChecker: (String, Long) -> Boolean = { dirPath, mtimeMs ->
            val normDir = normalizeSlashPath(dirPath)
            val cpKey = dirCheckpointKey(source.sourceId, normDir)
            val savedMtime = if (useDirCheckpoints) runCatching { dirCheckpointStore.get(cpKey) }.getOrNull() else null
            val stableEnough = mtimeMs > 0L && (wallClockMs() - mtimeMs) >= DIR_CHECKPOINT_MIN_AGE_MS
            val unchanged = savedMtime != null && savedMtime == mtimeMs && stableEnough
            if (unchanged) {
                skippedUnchangedDirs.add(normDir)
            } else {
                pendingDirCheckpoints[cpKey] = mtimeMs
            }
            unchanged
        }

        val discovered = ArrayList<DiscoveredEntry>()
        var lastWalkProgressMs = monotonicMs()
        try {
            val walkFlow = if (useDirCheckpoints && adapter is DirCheckpointWalkSupport) {
                adapter.walkWithDirCheckpoints(source, source.maxDepth, dirUnchangedChecker)
            } else {
                adapter.walk(source, source.maxDepth)
            }
            walkFlow.collect { entry ->
                // L1 目录扫描跳过原位收件箱物理目录，避免收件箱文件被当作 L1 外来文件重复建身份。
                if (!isL0Source && entry.physicalPath.startsWith("$inboxRoot/")) return@collect
                discovered.add(entry)
                val now = monotonicMs()
                // 遍历阶段实时上报进度，避免全盘 walk 期间进度条长时间停在 scanned=0。
                if (discovered.size % WALK_PROGRESS_BATCH == 0 || now - lastWalkProgressMs >= WALK_PROGRESS_INTERVAL_MS) {
                    lastWalkProgressMs = now
                    onBatchProgress(SourceCounters(scanned = discovered.size))
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            // 目录遍历中途异常（权限/挂载变化）：已发现的条目继续处理，绝不卡死扫描状态。
            diag(
                DIAG_WARN,
                "目录遍历中途异常（已发现 ${discovered.size} 条将继续处理）: sourceId=${source.sourceId}, root=${source.canonicalRootPath}",
                e
            )
        }
        // 遍历阶段已实时上报 scanned=discovered.size；阶段 A 沿用此单调基线，既不回退也不重复计数。
        counters.scanned = discovered.size
        diag(
            if (discovered.isEmpty()) DIAG_WARN else DIAG_INFO,
            "遍历发现条目: sourceId=${source.sourceId}, channel=${source.channel}, 发现条目数=${discovered.size}"
        )
        if (discovered.isEmpty()) {
            diag(DIAG_WARN, "源未发现任何文件: sourceId=${source.sourceId}, root=${source.canonicalRootPath}, $rootProbe")
        }

        // 残片单独入 `stalled_fragments` 台账，绝不写入 `files` / FTS。
        // 全存储根上 walk() 已覆盖整盘，跳过 walkFragments() 避免第二次全设备遍历；
        // 仅 Download 等专用下载源或 L0 收件箱才追加残片遍历。
        val canonicalRoot = (runCatching { File(source.canonicalRootPath).canonicalPath }
            .getOrDefault(source.canonicalRootPath)).orEmpty()
        val isFullStorageRoot = canonicalRoot == "/storage/emulated/0" ||
            canonicalRoot == "/sdcard" ||
            canonicalRoot.endsWith("/storage/emulated/0") ||
            canonicalRoot.endsWith("/sdcard")
        if (adapter is FragmentWalkSupport && !isFullStorageRoot) {
            try {
                adapter.walkFragments(source, source.maxDepth).collect { fragEntry ->
                    when (val decision = stabilityGate.evaluate(fragEntry, bypassStability = true)) {
                        is StabilityDecision.IgnoreFragment -> {
                            runCatching { catalog.recordFragment(decision.fragment) }
                            counters.fragments++
                        }
                        else -> Unit
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                // 残片台账失败不影响主文件索引，但必须留痕便于排障。
                diag(DIAG_WARN, "残片台账遍历失败: sourceId=${source.sourceId}", e)
            }
        }

        val known = try {
            catalog.listKnownFiles(source.sourceId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            diag(DIAG_ERROR, "读取已知文件台账失败: sourceId=${source.sourceId}", e)
            emptyList()
        }
        val knownByPath = HashMap<String, FileRecord>()
        for (k in known) {
            val prev = knownByPath[k.physicalPath]
            if (prev == null || (k.state in listOf("active", "moved") && prev.state !in listOf("active", "moved"))) {
                knownByPath[k.physicalPath] = k
            }
        }

        val seenPaths = discovered.map { it.physicalPath }.toSet()
        val foldedPrefixes = discovered.filter { it.isSoftwareFolded }
            .map { normalizeSlashPath(it.physicalPath) }
            .toSet()
        fun isInsideFoldedFolder(path: String): Boolean {
            val norm = normalizeSlashPath(path)
            return foldedPrefixes.any { prefix -> norm.startsWith("$prefix/") }
        }
        val handledExistingIds = HashSet<FileId>()
        val unmatchedNew = ArrayList<DiscoveredEntry>()
        val pendingWrites = ArrayList<PendingIndexWrite>()
        val existingCategoryById = if (mode == ScanMode.FULL) {
            indexRepository.listPrimaryCategoriesByFileIds(knownByPath.values.map { it.fileId })
        } else emptyMap()
        var examinedInBatch = 0
        var lastBatchEmitMs = monotonicMs()

        suspend fun emitBatchIfNeeded(force: Boolean = false) {
            val now = monotonicMs()
            if (force || examinedInBatch >= PHASE_A_PROGRESS_BATCH || now - lastBatchEmitMs >= PHASE_A_PROGRESS_INTERVAL_MS) {
                examinedInBatch = 0
                lastBatchEmitMs = now
                onBatchProgress(counters.copy())
            }
        }

        suspend fun flushPendingWrites() {
            if (pendingWrites.isEmpty()) return
            val batch = pendingWrites.toList()
            pendingWrites.clear()
            val bundleList = batch.map { it.bundle }
            val batchOk = try {
                indexRepository.upsertFileBundlesBatch(bundleList)
                true
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                diag(DIAG_WARN, "批量索引入库失败，降级逐条重试: sourceId=${source.sourceId}, 条数=${batch.size}", e)
                false
            }
            if (batchOk) {
                for (item in batch) {
                    runCatching { catalog.recordKnownFile(item.bundle.file) }
                    if (item.countAsNew) {
                        counters.newOrChanged++
                        indexedSuccess++
                    }
                }
                onBatchProgress(counters.copy())
                return
            }
            // 单条坏文件不应拖累同批其余条目：事务回滚后逐条降级写入并留痕。
            for (item in batch) {
                if (persist("批量降级单条入库") { indexRepository.upsertFileBundle(item.bundle) }) {
                    runCatching { catalog.recordKnownFile(item.bundle.file) }
                    if (item.countAsNew) {
                        counters.newOrChanged++
                        indexedSuccess++
                    }
                }
            }
            onBatchProgress(counters.copy())
        }

        // 阶段 A：原路径仍在 → 无变化保持 active；内容变化走稳定防抖；missing/replaced 同内容重现恢复 active。
        for (entry in discovered) {
            examinedInBatch++
            counters.processed++
            val existing = knownByPath[entry.physicalPath]
                ?: runCatching { indexRepository.findActiveByPath(entry.physicalPath) }.getOrNull()
            if (existing != null) {
                val prevState = FileState.fromWire(existing.state)
                if (prevState == FileState.MISSING || prevState == FileState.REPLACED) {
                    val currentQuick = computeQuickHash(adapter, entry)
                    val sameIdentity = existing.sizeBytes == entry.sizeBytes &&
                        (existing.quickXxhash64 == null || currentQuick.equals(existing.quickXxhash64, ignoreCase = true))
                    if (sameIdentity) {
                        handledExistingIds.add(existing.fileId)
                        val bundle = buildOrNull("恢复同内容文件构建索引包") {
                            FileBundleFactory.buildFromExisting(
                                existing = existing,
                                newPath = entry.physicalPath,
                                displayName = entry.displayName,
                                sizeBytes = entry.sizeBytes,
                                mtimeMs = entry.mtimeMs,
                                inode = entry.inode ?: entry.location.inode,
                                quickXxhash64 = currentQuick ?: existing.quickXxhash64,
                                contentHash = existing.contentHash,
                                contentUri = entry.location.contentUri,
                                state = FileState.ACTIVE,
                                incrementVersion = true,
                                parseStatus = ParseStatus.PENDING,
                                sourceId = source.sourceId,
                                sourceTag = source.sourceTag,
                                headBytes = readHeadIfLocal(adapter, entry),
                                natureAnalyzer = natureAnalyzer
                            )
                        }
                        if (bundle != null && persist("恢复同内容文件入库") { indexRepository.upsertFileBundle(bundle) }) {
                            runCatching { catalog.recordKnownFile(bundle.file) }
                            counters.newOrChanged++
                            indexedSuccess++
                        }
                        emitBatchIfNeeded()
                        continue
                    } else {
                        if (persist("标记旧身份为 replaced") { indexRepository.setFileStateWithFts(existing.fileId, FileState.REPLACED.wire) }) {
                            runCatching { catalog.recordKnownFile(existing.copy(state = FileState.REPLACED.wire)) }
                        }
                        unmatchedNew.add(entry)
                        continue
                    }
                }

                handledExistingIds.add(existing.fileId)
                val sameMeta = existing.sizeBytes == entry.sizeBytes && existing.mtimeMs == entry.mtimeMs
                if (sameMeta) {
                    // 全量扫描时对旧库已入库文件重算分类与来源标签：覆盖安装后旧碎片源与旧
                    // virtual_classifications 不会因 sameMeta 跳过而残留错误分类；复用原 fileId
                    // 通过 upsertFileBundle 幂等更新，不产生重复行，且保留手工分类与内容哈希。
                    if (mode == ScanMode.FULL) {
                        val targetSourceTag = if (isL0Source) "INBOX" else entry.sourceTag.ifBlank { source.sourceTag }
                        // 已明确分类的未变更文件无需再读文件头，避免 Android 15 FUSE 上万个 open/read 系统调用拖慢全量扫描。
                        val existingCategory = existingCategoryById[existing.fileId]
                        val headBytes = if (
                            existingCategory.isNullOrBlank() ||
                            existingCategory.equals("OTHER", ignoreCase = true) ||
                            entry.displayName.substringAfterLast('.', "").isBlank()
                        ) {
                            readHeadIfLocal(adapter, entry)
                        } else {
                            ByteArray(0)
                        }
                        val reclassified = buildOrNull("全量重算旧分类") {
                            FileBundleFactory.buildFromExisting(
                                existing = existing,
                                newPath = entry.physicalPath,
                                displayName = entry.displayName,
                                sizeBytes = entry.sizeBytes,
                                mtimeMs = entry.mtimeMs,
                                inode = entry.inode ?: entry.location.inode,
                                quickXxhash64 = existing.quickXxhash64,
                                contentHash = existing.contentHash,
                                contentUri = entry.location.contentUri,
                                state = FileState.ACTIVE,
                                incrementVersion = false,
                                sourceId = source.sourceId,
                                sourceTag = targetSourceTag,
                                headBytes = headBytes,
                                natureAnalyzer = natureAnalyzer
                            )
                        }
                        if (reclassified != null) {
                            val categoryUnchanged = existingCategoryById[existing.fileId] ==
                                reclassified.classification.primaryCategory.wire
                            // FileBundleFactory 会将 sourceTag 归一化为小写，须与入库值同口径比较
                            val tagUnchanged = existing.sourceTag == reclassified.file.sourceTag
                            if (!categoryUnchanged || !tagUnchanged) {
                                pendingWrites.add(PendingIndexWrite(reclassified, countAsNew = false))
                                if (pendingWrites.size >= BATCH_FLUSH_FILES) flushPendingWrites()
                            }
                        }
                    }
                    emitBatchIfNeeded()
                    continue
                }

                val changeDecision = if (entry.isSoftwareFolded) {
                    StabilityDecision.Ready(entry)
                } else {
                    stabilityGate.evaluate(entry, bypassStability = isL0Source || isStableByAge(entry))
                }
                when (changeDecision) {
                    is StabilityDecision.IgnoreFragment -> {
                        runCatching { catalog.recordFragment(changeDecision.fragment) }
                        counters.fragments++
                    }
                    is StabilityDecision.Defer -> counters.deferred++
                    is StabilityDecision.Ready -> {
                        val updated = buildOrNull("内容变化文件构建索引包") {
                            FileBundleFactory.buildFromExisting(
                                existing = existing,
                                newPath = entry.physicalPath,
                                displayName = entry.displayName,
                                sizeBytes = entry.sizeBytes,
                                mtimeMs = entry.mtimeMs,
                                inode = entry.inode ?: entry.location.inode,
                                quickXxhash64 = computeQuickHash(adapter, entry),
                                contentHash = null,
                                contentUri = entry.location.contentUri,
                                state = FileState.ACTIVE,
                                incrementVersion = true,
                                parseStatus = ParseStatus.PENDING,
                                sourceId = source.sourceId,
                                sourceTag = source.sourceTag,
                                headBytes = readHeadIfLocal(adapter, entry),
                                natureAnalyzer = natureAnalyzer
                            )
                        }
                        if (updated != null && persist("内容变化文件入库") { indexRepository.upsertFileBundle(updated) }) {
                            runCatching { catalog.recordKnownFile(updated.file) }
                            counters.newOrChanged++
                            indexedSuccess++
                        }
                    }
                }
            } else {
                unmatchedNew.add(entry)
            }
            emitBatchIfNeeded()
        }
        flushPendingWrites()

        // 阶段 B：缺失候选与新发现条目按 inode / size+mtime+quickHash / size+quickHash 配对。
        val pairableMissing = known.filter { record ->
            val insideFolded = isInsideFoldedFolder(record.physicalPath)
            record.state in setOf(FileState.ACTIVE.wire, FileState.MOVED.wire, FileState.MISSING.wire) &&
                record.physicalPath !in seenPaths &&
                record.fileId !in handledExistingIds &&
                // 新折叠软件目录内的旧 v1 散文件不受目录检查点保护，必须走 missing 清理出 files/OTHER
                (insideFolded || skippedUnchangedDirs.none { skippedDir -> isInsideDir(record.physicalPath, skippedDir) })
        }

        // 仅在确有可配对缺失记录时才预计算 quickHash，避免首次全量扫描前为每个新文件读 1MB 导致迟迟不入库。
        val candidateQuickHashes = HashMap<String, String?>()
        if (pairableMissing.isNotEmpty()) {
            for (cand in unmatchedNew) {
                candidateQuickHashes[cand.physicalPath] = computeQuickHash(adapter, cand)
            }
        }

        val matchedPairs = ArrayList<Pair<FileRecord, DiscoveredEntry>>()
        val pairedOldIds = HashSet<FileId>()
        val pairedNewPaths = HashSet<String>()

        for (old in pairableMissing) {
            if (old.inode == null || old.fileId in pairedOldIds) continue
            val match = unmatchedNew.firstOrNull { new ->
                new.physicalPath !in pairedNewPaths &&
                    new.inode == old.inode &&
                    (old.volumeId.isBlank() || new.location.volumeId == old.volumeId)
            }
            if (match != null) {
                matchedPairs.add(old to match)
                pairedOldIds.add(old.fileId)
                pairedNewPaths.add(match.physicalPath)
            }
        }

        val remainingOld = pairableMissing.filter { it.fileId !in pairedOldIds && !it.quickXxhash64.isNullOrBlank() }
        for (strictMtime in listOf(true, false)) {
            val buckets = remainingOld.filter { it.fileId !in pairedOldIds }
                .groupBy { old -> if (strictMtime) "${old.sizeBytes}:${old.mtimeMs}:${old.quickXxhash64}" else "${old.sizeBytes}::${old.quickXxhash64}" }
            for ((_, group) in buckets) {
                val candidates = unmatchedNew.filter { new ->
                    new.physicalPath !in pairedNewPaths &&
                        new.sizeBytes == group.first().sizeBytes &&
                        candidateQuickHashes[new.physicalPath]?.let { qh -> group.first().let { old -> qh.equals(old.quickXxhash64, true) } } == true &&
                        (!strictMtime || new.mtimeMs == group.first().mtimeMs)
                }
                for (old in group.filter { o -> candidates.isNotEmpty() }) {
                    val pool = unmatchedNew.filter { new ->
                        new.physicalPath !in pairedNewPaths &&
                            new.sizeBytes == old.sizeBytes &&
                            candidateQuickHashes[new.physicalPath]?.equals(old.quickXxhash64!!, true) == true &&
                            (!strictMtime || new.mtimeMs == old.mtimeMs)
                    }
                    if (pool.isEmpty()) continue
                    val chosen = pool.minByOrNull { candidateNameDistance(old, it) } ?: pool.first()
                    matchedPairs.add(old to chosen)
                    pairedOldIds.add(old.fileId)
                    pairedNewPaths.add(chosen.physicalPath)
                }
            }
        }

        for (old in pairableMissing.filter { it.fileId !in pairedOldIds && it.quickXxhash64.isNullOrBlank() }) {
            val pool = unmatchedNew.filter { new ->
                new.physicalPath !in pairedNewPaths &&
                    new.sizeBytes == old.sizeBytes &&
                    new.displayName == old.displayName
            }
            if (pool.size == 1) {
                matchedPairs.add(old to pool.first())
                pairedOldIds.add(old.fileId)
                pairedNewPaths.add(pool.first().physicalPath)
            }
        }

        val now = wallClockMs()
        for ((old, newEntry) in matchedPairs) {
            val relocated = persist("迁移文件路径入库") {
                val applied = indexRepository.applyRelocateInTx(old.fileId, newEntry.physicalPath, newEntry.location.contentUri, now)
                if (applied) {
                    indexRepository.setFileStateWithFts(old.fileId, FileState.MOVED.wire)
                } else {
                    indexRepository.markMovedPairInTx(old.fileId, null, newEntry.physicalPath, now)
                }
            }
            if (relocated) {
                runCatching {
                    catalog.recordKnownFile(
                        old.copy(
                            physicalPath = newEntry.physicalPath,
                            displayName = newEntry.displayName,
                            contentUri = newEntry.location.contentUri,
                            mtimeMs = newEntry.mtimeMs,
                            sizeBytes = newEntry.sizeBytes,
                            state = FileState.MOVED.wire
                        )
                    )
                }
                handledExistingIds.add(old.fileId)
                counters.relocated++
            }
        }

        for (old in pairableMissing) {
            if (old.fileId !in pairedOldIds) {
                if (persist("标记文件缺失") { indexRepository.markMissingInTx(old.fileId, now) }) {
                    runCatching { catalog.recordKnownFile(old.copy(state = FileState.MISSING.wire)) }
                    counters.missing++
                }
            }
        }

        // 剩余未配对的新条目：真实入库（含性质自动分类）后按 400 个一批入库并推送进度；单文件失败仅跳过。
        examinedInBatch = 0
        var newProcessedInBatch = 0
        for (entry in unmatchedNew) {
            if (entry.physicalPath in pairedNewPaths) continue
            newProcessedInBatch++
            val decision = if (entry.isSoftwareFolded) {
                StabilityDecision.Ready(entry)
            } else {
                stabilityGate.evaluate(entry, bypassStability = isL0Source || isStableByAge(entry))
            }
            when (decision) {
                is StabilityDecision.IgnoreFragment -> {
                    runCatching { catalog.recordFragment(decision.fragment) }
                    counters.fragments++
                }
                is StabilityDecision.Defer -> counters.deferred++
                is StabilityDecision.Ready -> {
                    val bundle: FileIndexBundle? = buildOrNull("新发现文件构建索引包") {
                        FileBundleFactory.buildForNew(
                            entryPath = entry.physicalPath,
                            displayName = entry.displayName,
                            sizeBytes = entry.sizeBytes,
                            mtimeMs = entry.mtimeMs,
                            volumeId = entry.location.volumeId,
                            inode = entry.inode ?: entry.location.inode,
                            // 大文件（>64KB）在无缺失配对时跳过全盘哈希以加速首扫；小文件（≤64KB）轻量计算指纹以支持外部移动找回
                            quickXxhash64 = when {
                                entry.isSoftwareFolded -> null
                                pairableMissing.isNotEmpty() ->
                                    candidateQuickHashes[entry.physicalPath] ?: computeQuickHash(adapter, entry)
                                entry.sizeBytes in 1L..65_536L -> computeQuickHash(adapter, entry)
                                else -> null
                            },
                            contentHash = null,
                            channel = if (isL0Source) ChannelType.L0 else entry.location.channel,
                            sourceId = source.sourceId,
                            sourceTag = if (isL0Source) "INBOX" else entry.sourceTag.ifBlank { source.sourceTag },
                            templateId = entry.templateId ?: source.templateId,
                            contentUri = entry.location.contentUri,
                            isInboxCopy = isL0Source,
                            state = FileState.ACTIVE,
                            parseStatus = ParseStatus.PENDING,
                            headBytes = readHeadIfLocal(adapter, entry),
                            nowMs = now,
                            natureAnalyzer = natureAnalyzer
                        )
                    }
                    if (bundle != null) {
                        pendingWrites.add(PendingIndexWrite(bundle, countAsNew = true))
                        if (pendingWrites.size >= BATCH_FLUSH_FILES) flushPendingWrites()
                    }
                }
            }
            if (newProcessedInBatch >= PROGRESS_BATCH_FILES) {
                newProcessedInBatch = 0
                onBatchProgress(counters.copy())
            }
        }
        flushPendingWrites()
        emitBatchIfNeeded(force = true)
        onBatchProgress(counters.copy())

        val firstErrorText = firstError?.let { "${it.javaClass.name}: ${it.message.orEmpty()}" } ?: "无"
        if (indexedFailure > 0) {
            diag(
                DIAG_ERROR,
                "源扫描完成(含失败): sourceId=${source.sourceId}, 发现=${discovered.size}, 扫描=${counters.scanned}, " +
                    "入库成功=$indexedSuccess, 入库失败=$indexedFailure, 新增/变更=${counters.newOrChanged}, " +
                    "迁移=${counters.relocated}, 缺失=${counters.missing}, 残片=${counters.fragments}, 延迟=${counters.deferred}, " +
                    "首条失败阶段=${firstErrorStage ?: "未知"}, 首条异常=$firstErrorText",
                firstError
            )
        } else {
            diag(
                DIAG_INFO,
                "源扫描完成: sourceId=${source.sourceId}, 发现=${discovered.size}, 扫描=${counters.scanned}, " +
                    "入库成功=$indexedSuccess, 入库失败=0, 新增/变更=${counters.newOrChanged}, " +
                    "迁移=${counters.relocated}, 缺失=${counters.missing}, 残片=${counters.fragments}, 延迟=${counters.deferred}"
            )
        }

        for ((cpKey, mtime) in pendingDirCheckpoints) {
            runCatching { dirCheckpointStore.put(cpKey, mtime) }
        }
        return counters
    }

    private fun normalizeSlashPath(path: String): String = path.replace('\\', '/').trimEnd('/')

    private fun isInsideDir(filePath: String, dirPath: String): Boolean =
        normalizeSlashPath(filePath).startsWith("$dirPath/")

    private fun dirCheckpointKey(sourceId: SourceId, dirPath: String): String = "dir:$sourceId:$dirPath"

    private fun candidateNameDistance(old: FileRecord, newEntry: DiscoveredEntry): Int {
        if (old.displayName == newEntry.displayName) return 0
        val a = old.displayName
        val b = newEntry.displayName
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val tmp = dp[j]
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return 1 + dp[b.length]
    }

    private suspend fun computeQuickHash(adapter: StorageChannelAdapter, entry: DiscoveredEntry): String? {
        if (entry.isSoftwareFolded) return entry.quickXxhash64
        if (!entry.quickXxhash64.isNullOrBlank()) return entry.quickXxhash64
        return runCatching {
            adapter.openRead(entry.location).use { input ->
                val data = ByteArray(Fingerprints.QUICK_HASH_MAX_BYTES.toInt())
                var offset = 0
                while (offset < data.size) {
                    val n = input.read(data, offset, data.size - offset)
                    if (n < 0) break
                    offset += n
                }
                Fingerprints.xxHash64Hex(data, 0, offset)
            }
        }.getOrNull()
    }

    private fun readHeadIfLocal(adapter: StorageChannelAdapter, entry: DiscoveredEntry): ByteArray {
        if (adapter.channel != ChannelType.L1 && adapter.channel != ChannelType.L0) return ByteArray(0)
        if (entry.isSoftwareFolded) return ByteArray(0)
        val ext = entry.extension.ifBlank { entry.displayName.substringAfterLast('.', "") }
        if (FileNatureAnalyzer.isFastPathExtension(ext) || FileNatureAnalyzer.isFastApkExtension(ext)) {
            return ByteArray(0)
        }
        return runCatching { FileBundleFactory.readHead(File(entry.physicalPath)) }.getOrDefault(ByteArray(0))
    }

    private fun SourceCounters.toProgress(sourceId: SourceId?, finished: Boolean, elapsedMs: Long): ScanProgress =
        ScanProgress(
            sourceId = sourceId,
            scannedEntries = scanned,
            newOrChangedFiles = newOrChanged,
            fragmentsRecorded = fragments,
            deferredStability = deferred,
            relocatedFiles = relocated,
            markedMissing = missing,
            finished = finished,
            elapsedMs = elapsedMs,
            processedEntries = processed
        )

    private fun isStableByAge(entry: DiscoveredEntry): Boolean {
        val window = stabilityGate.resolveWindowMs(entry)
        return (wallClockMs() - entry.mtimeMs) >= window
    }

    private fun elapsedSince(startMonotonicMs: Long): Long = (monotonicMs() - startMonotonicMs).coerceAtLeast(0L)

    private fun checkTimeoutHandoffFlag() {
        val ctx = context ?: return
        runCatching {
            val prefs = ctx.getSharedPreferences(HANDOFF_PREFS, Context.MODE_PRIVATE)
            if (prefs.getBoolean(KEY_PENDING_TIMEOUT_HANDOFF, false)) {
                prefs.edit().putBoolean(KEY_PENDING_TIMEOUT_HANDOFF, false).apply()
            }
        }
    }

    companion object {
        private const val DAY_MS = 86_400_000L
        private const val PROGRESS_BATCH_FILES = 50
        private const val PHASE_A_PROGRESS_BATCH = 200
        private const val PHASE_A_PROGRESS_INTERVAL_MS = 300L
        private const val WALK_PROGRESS_BATCH = 100
        private const val WALK_PROGRESS_INTERVAL_MS = 250L
        private const val BATCH_FLUSH_FILES = 400
        private const val DIR_CHECKPOINT_MIN_AGE_MS = 3_000L
        private const val HANDOFF_PREFS = "insitu_index_runtime_state"
        private const val KEY_PENDING_TIMEOUT_HANDOFF = "pending_full_index_timeout_handoff"
        private const val DIAG_TAG = "SCAN"
        private const val DIAG_INFO = "INFO"
        private const val DIAG_WARN = "WARN"
        private const val DIAG_ERROR = "ERROR"
    }
}
