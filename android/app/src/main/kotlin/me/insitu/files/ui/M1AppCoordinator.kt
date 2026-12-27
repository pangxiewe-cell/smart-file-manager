package me.insitu.files.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import android.util.Log
import android.os.StatFs
import androidx.core.content.FileProvider
import androidx.room.useReaderConnection
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.insitu.files.BuildConfig
import me.insitu.files.R
import me.insitu.files.core.data.db.FtsIndexStore
import me.insitu.files.core.data.db.InSituDatabase
import me.insitu.files.core.data.db.InSituDatabaseFactory
import me.insitu.files.core.data.db.dao.CategoryAggregateRow
import me.insitu.files.core.data.db.dao.VirtualCategoryWire
import me.insitu.files.core.data.diag.DiagLogEntry
import me.insitu.files.core.data.diag.InSituDiagLog
import me.insitu.files.core.data.db.entities.ActionLogEntity
import me.insitu.files.core.data.db.entities.FileEntity
import me.insitu.files.core.data.db.entities.ResidualCandidateEntity
import me.insitu.files.core.data.repo.DefaultScanSources
import me.insitu.files.core.data.repo.FtsQuerySql
import me.insitu.files.core.data.rules.BuiltInModSignatureRules
import me.insitu.files.core.storage.scan.FileNatureAnalyzer
import me.insitu.files.core.domain.exec.ActionCreator
import me.insitu.files.core.domain.exec.ConflictStrategy
import me.insitu.files.core.domain.exec.PendingActionCreateRequest
import me.insitu.files.core.domain.exec.PendingActionPreview
import me.insitu.files.core.domain.exec.PendingActionType
import me.insitu.files.core.domain.exec.PendingItemDraft
import me.insitu.files.core.domain.exec.SafeFileExecutor
import me.insitu.files.core.domain.model.ApkMeta
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.domain.model.FileRecord
import me.insitu.files.core.domain.model.FileState
import me.insitu.files.core.domain.model.InSituPaths
import me.insitu.files.core.domain.model.ModEvidence
import me.insitu.files.core.domain.model.ParseStatus
import me.insitu.files.core.domain.model.RelocateResult
import me.insitu.files.core.domain.custom.CustomCategoryNode
import me.insitu.files.core.domain.model.VirtualCategory
import me.insitu.files.core.domain.parser.ArchiveListRequest
import me.insitu.files.core.domain.parser.ArchiveReader
import me.insitu.files.core.domain.repo.IndexRepository
import me.insitu.files.core.domain.security.ExtractionLimits
import me.insitu.files.core.domain.storage.IncrementalScanner
import me.insitu.files.core.domain.storage.OnDemandRelocator
import me.insitu.files.core.domain.storage.ScanMode
import me.insitu.files.core.parser.apk.ApkManifestParser
import me.insitu.files.core.parser.torrent.TorrentFileAdapter
import me.insitu.files.core.storage.executor.RecycleBinState
import me.insitu.files.core.storage.executor.RecycleRecord
import me.insitu.files.core.storage.share.SafeShareUriFactory
import me.insitu.files.core.storage.share.ShareCandidate
import me.insitu.files.di.RoomCustomCategoryService
import me.insitu.files.di.RoomDirCheckpointStore
import me.insitu.files.di.RoomPendingActionStore
import me.insitu.files.di.RoomRecycleBinStore
import me.insitu.files.feature.classify.BaseCategoryTab
import me.insitu.files.feature.classify.ClassifyActions
import me.insitu.files.feature.classify.ClassifyScreenState
import me.insitu.files.feature.classify.ClassifyUiState
import me.insitu.files.feature.classify.CustomCategoryUi
import me.insitu.files.feature.classify.DetailFilter
import me.insitu.files.feature.classify.IndexHealth
import me.insitu.files.feature.classify.IndexStatusUi
import me.insitu.files.feature.classify.NetdiskSubFilter
import me.insitu.files.feature.classify.ScanProgressUi
import me.insitu.files.feature.classify.SourceFilter
import me.insitu.files.feature.classify.UndoKind
import me.insitu.files.feature.classify.UndoSnackbarUi
import me.insitu.files.feature.classify.filteredFiles
import me.insitu.files.feature.classify.selectedFiles
import me.insitu.files.feature.clean.AppStorageUsageEntry
import me.insitu.files.feature.clean.AuditLogEntry
import me.insitu.files.feature.clean.CleanActions
import me.insitu.files.feature.clean.CleanCandidateFile
import me.insitu.files.feature.clean.CleanFindingDetailUi
import me.insitu.files.feature.clean.CleanFindingKind
import me.insitu.files.feature.clean.CleanRuleCandidate
import me.insitu.files.feature.clean.CleanRuleKind
import me.insitu.files.feature.clean.CleanScreenState
import me.insitu.files.feature.clean.CleanSnackbarKind
import me.insitu.files.feature.clean.CleanSnackbarUi
import me.insitu.files.feature.clean.CleanTab
import me.insitu.files.feature.clean.CleanUiState
import me.insitu.files.feature.clean.RecycleBinEntry
import me.insitu.files.feature.clean.StorageOverview
import me.insitu.files.feature.clean.StorageSegment
import me.insitu.files.feature.clean.StorageSegmentKind
import me.insitu.files.feature.govern.DiagFilter
import me.insitu.files.feature.govern.DiagHealthSnapshot
import me.insitu.files.feature.govern.DiagLevel
import me.insitu.files.feature.govern.DiagLogItemUi
import me.insitu.files.feature.govern.GovernActions
import me.insitu.files.feature.govern.GovernUiState
import me.insitu.files.index.FullIndexForegroundService
import me.insitu.files.core.ui.component.ApkCompareData
import me.insitu.files.core.ui.component.ApkCompareStatus
import me.insitu.files.core.ui.component.ArchiveEntryUi
import me.insitu.files.core.ui.component.ArchivePreviewData
import me.insitu.files.core.ui.component.CategoryTileData
import me.insitu.files.core.ui.component.CategoryTileState
import me.insitu.files.core.ui.component.DuplicateGroupUi
import me.insitu.files.core.ui.component.DuplicatePathUi
import me.insitu.files.core.ui.component.FileAction
import me.insitu.files.core.ui.component.FileCardData
import me.insitu.files.core.ui.component.ImagePreviewData
import me.insitu.files.core.ui.component.KeepReason
import me.insitu.files.core.ui.component.ModEvidenceUi
import me.insitu.files.core.ui.component.ProtectionBadge
import me.insitu.files.core.ui.component.RelocateAction
import me.insitu.files.core.ui.component.RelocateFeedbackState
import me.insitu.files.core.ui.component.SourceBadge
import me.insitu.files.core.ui.component.TextPreviewData
import me.insitu.files.core.ui.component.categoryForExtension
import me.insitu.files.core.ui.component.sourceBadgeFromTag
import me.insitu.files.core.ui.component.defaultActionsFor
import me.insitu.files.core.ui.component.toArchiveEntryUi
import me.insitu.files.core.ui.component.toArchiveEntries
import me.insitu.files.core.ui.component.toFileCardData
import androidx.room.Transactor
import androidx.room.useWriterConnection

/**
 * M1 实景协调器：把 :app 的 UI 状态/动作桥接到本地 Room 索引、FTS5、只读通道、
 * 按需找回、解析器、安全分享与安全两阶段执行器。
 *
 * 约束：零官方云端、零遥测、零物理文件直写；所有写删只经 [SafeFileExecutor]。
 */
@Singleton
class M1AppCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val db: InSituDatabase,
    private val indexRepository: IndexRepository,
    private val incrementalScanner: IncrementalScanner,
    private val onDemandRelocator: OnDemandRelocator,
    private val safeFileExecutor: SafeFileExecutor,
    private val pendingStore: RoomPendingActionStore,
    private val recycleStore: RoomRecycleBinStore,
    private val archiveReader: ArchiveReader,
    private val torrentFileAdapter: TorrentFileAdapter,
    private val apkManifestParser: ApkManifestParser,
    private val shareUriFactory: SafeShareUriFactory,
    private val natureAnalyzer: FileNatureAnalyzer,
    private val customCategoryService: RoomCustomCategoryService,
    private val dirCheckpointStore: RoomDirCheckpointStore,
    private val appStorageStatsReader: AppStorageStatsReader,
    private val taskScheduler: AppTaskScheduler,
    private val storageCheckupScanner: StorageCheckupScanner
) : ClassifyActions {

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, t ->
            Log.e(TAG, "coordinator action failed (non-fatal)", t)
        }
    )
    private val ftsStore = FtsIndexStore()

    private val _classifyState = MutableStateFlow(ClassifyUiState(screenState = ClassifyScreenState.S1_EMPTY_FIRST_RUN))
    val classifyState: StateFlow<ClassifyUiState> = _classifyState.asStateFlow()

    private val _cleanState = MutableStateFlow(CleanUiState(screenState = CleanScreenState.S1_EMPTY_FIRST_RUN))
    val cleanState: StateFlow<CleanUiState> = _cleanState.asStateFlow()

    private val _governState = MutableStateFlow(GovernUiState())
    val governState: StateFlow<GovernUiState> = _governState.asStateFlow()

    val cleanActions: CleanActions = CleanActionAdapter()
    val governActions: GovernActions = GovernActionAdapter()

    private val _snackbarMessages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val snackbarMessages: SharedFlow<String> = _snackbarMessages.asSharedFlow()

    /** 由 M2AiCoordinator 在 start() 中接入 D5 外发预演弹窗。 */
    var onClusterPreviewRequired: ((String) -> Unit)? = null

    init {
        scope.launch {
            InSituDiagLog.entries.collect { entries -> updateGovernLogs(entries) }
        }
    }

    private var scanJob: Job? = null
    private var classifyUndoActionId: String? = null
    private var cleanUndoActionId: String? = null
    private var cleanUndoMode: Boolean = false
    private var classifySnackbarCounter: Long = 0L
    private var cleanSnackbarCounter: Long = 0L

    private var fileEntityCache: Map<String, FileEntity> = emptyMap()
    private var entityByPathCache: Map<String, FileEntity> = emptyMap()
    private var baseAllFiles: List<FileCardData> = emptyList()
    private var unifiedScanActive: Boolean = false
    private var searchJob: Job? = null
    private var categoryJob: Job? = null
    private var lastHostResumeHandledAtMs: Long = 0L
    private var lastScanUiRefreshAtMs: Long = 0L
    private var lastLocalScanStartAtMs: Long = 0L
    private var lastObservedAllFilesAccess: Boolean = Environment.isExternalStorageManager()
    private var pendingStorageAction: PendingStorageAction = PendingStorageAction.NONE
    private var cachedAppStorageSnapshot: AppStorageSnapshot? = null
    private var cachedAppStorageAtMs: Long = 0L
    private var cachedDuplicates: List<CleanCandidateFile>? = null
    private var cachedResiduals: List<ResidualCandidateEntity>? = null
    private var cachedFragments: List<CleanCandidateFile>? = null
    private var cachedLargeFiles: List<CleanCandidateFile>? = null
    private var cachedCheckupAtMs: Long = 0L

    private fun clearCheckupCache() {
        cachedDuplicates = null
        cachedResiduals = null
        cachedFragments = null
        cachedLargeFiles = null
        cachedCheckupAtMs = 0L
    }

    private suspend fun ensureCheckupCache() {
        val now = System.currentTimeMillis()
        if (cachedDuplicates != null && cachedResiduals != null &&
            cachedFragments != null && cachedLargeFiles != null &&
            now - cachedCheckupAtMs < CHECKUP_CACHE_TTL_MS
        ) return
        withContext(Dispatchers.IO) {
            cachedLargeFiles = runCatching { storageCheckupScanner.findLargeFiles() }.getOrDefault(emptyList())
            cachedDuplicates = runCatching { storageCheckupScanner.findFullDeviceDuplicates() }.getOrDefault(emptyList())
            cachedFragments = runCatching { storageCheckupScanner.scanDownloadFragments() }.getOrDefault(emptyList())
            cachedResiduals = runCatching { storageCheckupScanner.scanUninstallResiduals() }.getOrDefault(emptyList())
            cachedCheckupAtMs = System.currentTimeMillis()
        }
    }

    /** 由宿主 Activity 注入的跳转/权限申请钩子；回调内不做任何物理文件写入。 */
    var storageSettingsLauncher: ((Intent) -> Unit)? = null
    var usageSettingsLauncher: ((Intent) -> Unit)? = null
    var onOpenSettingsRequested: (() -> Unit)? = null
    var notificationPermissionRequester: (() -> Unit)? = null

    fun start() {
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    try {
                        safeFileExecutor.reconcileInterruptedActions()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        InSituDiagLog.warn(InSituDiagLog.TAG_APP, "reconcile interrupted actions failed", t)
                    }
                    ensureDefaultSources(Environment.isExternalStorageManager())
                    try {
                        natureAnalyzer.setRules(BuiltInModSignatureRules.load(db))
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        InSituDiagLog.warn(InSituDiagLog.TAG_SCAN, "load mod signature rules failed", t)
                    }
                }
                refreshAll()
                refreshCustomCategoryState(reloadActiveView = true)
                InSituDiagLog.info(InSituDiagLog.TAG_APP, "coordinator started")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                InSituDiagLog.error(InSituDiagLog.TAG_APP, "coordinator start failed (non-fatal)", t)
                Log.e(TAG, "coordinator start failed (non-fatal)", t)
            }
        }
    }

    private suspend fun ensureDefaultSources(hasL1: Boolean): Int = withContext(Dispatchers.IO) {
        try {
            DefaultScanSources.ensureSources(db, hasL1, context)
            db.scanSourceDao().listAll().count { it.enabled }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            InSituDiagLog.error(
                InSituDiagLog.TAG_SCAN,
                "ensure default scan sources failed: hasL1=$hasL1",
                t
            )
            0
        }
    }

    /** 宿主 `onResume`：检测全部文件访问权限变化、自动续扫被授权页打断的动作，并做轻量刷新。 */
    fun handleHostResume() {
        val now = System.currentTimeMillis()
        if (now - lastHostResumeHandledAtMs < 500L) return
        lastHostResumeHandledAtMs = now
        cachedAppStorageSnapshot = null
        cachedAppStorageAtMs = 0L
        val granted = Environment.isExternalStorageManager()
        lastObservedAllFilesAccess = granted
        val pending = pendingStorageAction
        pendingStorageAction = PendingStorageAction.NONE

        when (pending) {
            PendingStorageAction.START_SCAN,
            PendingStorageAction.IMMEDIATE_RESCAN -> {
                if (granted) {
                    launchUnifiedScan(ScanMode.INCREMENTAL, l0Only = false, showStartToast = true)
                } else {
                    showToast(R.string.storage_permission_denied_scan_l0)
                    launchUnifiedScan(ScanMode.INCREMENTAL, l0Only = true)
                }
            }
            PendingStorageAction.DEEP_RESCAN -> {
                if (granted) {
                    launchUnifiedScan(ScanMode.FULL, l0Only = false, showStartToast = true)
                } else {
                    showToast(R.string.storage_permission_denied_scan_l0)
                    launchUnifiedScan(ScanMode.INCREMENTAL, l0Only = true)
                }
            }
            PendingStorageAction.OPEN_PHYSICAL_BROWSER -> {
                if (granted) openPhysicalBrowserInternal() else showToast(R.string.permission_guide_text)
            }
            PendingStorageAction.VIEW_SOURCES -> showSourcesSummary()
            PendingStorageAction.NONE -> Unit
        }

        if (pending == PendingStorageAction.NONE || !granted) {
            scope.launch { runCatching { refreshAll() } }
        }
    }

    fun stop() {
        scanJob?.cancel()
        scanJob = null
    }

    // ------------------------------------------------------------------
    // 本地实景数据装配
    // ------------------------------------------------------------------

    private suspend fun refreshAll() = withContext(Dispatchers.IO) {
        clearCheckupCache()
        val sources = db.scanSourceDao().listAll()
        val aggregates = db.classificationDao().aggregateByPrimaryCategory()
        val entities = db.fileDao().listFtsVisible(MAX_UI_FILES, 0)
        cacheEntities(entities)
        val classifications = if (entities.isEmpty()) emptyMap() else
            entities.map { it.fileId }.distinct().chunked(500)
                .flatMap { db.classificationDao().listByFileIds(it) }
                .associateBy { it.fileId }
        val dupGroups = buildDuplicateGroups(entities)
        val acceptedPaths = queryAcceptedPathsByFile()
        val cards = entities.map { entity ->
            val record = entity.toDomainRecord()
            val categoryHint = classifications[entity.fileId]?.primaryCategory?.let {
                VirtualCategoryWire.fromWire(it)
            } ?: categoryForExtension(entity.extension)
            val badges = buildProtectionBadges(record)
            record.toFileCardData(
                duplicateGroup = dupGroups[entity.contentHash],
                protectionBadges = badges,
                availActions = defaultActionsFor(record).let { actions ->
                    val result = LinkedHashSet(actions)
                    if (ProtectionBadge.MOD_PROTECTION in badges) result.add(FileAction.VIEW_PROTECTION_EVIDENCE)
                    if (categoryHint == VirtualCategory.MOD_RESOURCE) result.add(FileAction.VIEW_PROTECTION_EVIDENCE)
                    result
                }
            ).copy(
                categoryHint = categoryHint,
                mimeType = entity.mimeType ?: displayMimeType(entity.displayName, entity.mimeType),
                protectReason = entity.protectReason,
                lastIndexedAtMs = entity.lastSeenAtMs,
                customCategoryPaths = acceptedPaths[entity.fileId].orEmpty()
            )
        }
        val lastScanAtMs = sources.mapNotNull { it.lastScanAtMs }.maxOrNull()
        val hasL0Only = sources.isNotEmpty() && sources.all { it.channel == ChannelType.L0.name }
        val onlyDegradedSources = sources.isNotEmpty() && sources.all { it.status != "AVAILABLE" }
        val classifyScreen = when {
            cards.isEmpty() && sources.isEmpty() -> ClassifyScreenState.S1_EMPTY_FIRST_RUN
            cards.isEmpty() && (hasL0Only || onlyDegradedSources) -> ClassifyScreenState.S2_DEGRADED
            cards.isEmpty() -> ClassifyScreenState.S4_LOADING
            hasL0Only -> ClassifyScreenState.S2_DEGRADED
            sources.none { it.channel == ChannelType.L2.name || it.channel == ChannelType.L3.name } ->
                ClassifyScreenState.S3_LOCAL_ONLY
            else -> ClassifyScreenState.S6_READY
        }
        val cleanScreen = when (classifyScreen) {
            ClassifyScreenState.S1_EMPTY_FIRST_RUN -> CleanScreenState.S1_EMPTY_FIRST_RUN
            ClassifyScreenState.S2_DEGRADED -> CleanScreenState.S2_DEGRADED
            ClassifyScreenState.S3_LOCAL_ONLY -> CleanScreenState.S3_LOCAL_ONLY
            ClassifyScreenState.S4_LOADING -> CleanScreenState.S4_LOADING
            else -> CleanScreenState.S6_READY
        }
        val failedCount = sources.count { it.status != "AVAILABLE" } +
            entities.count { it.parseErrorCode != null && it.parseStatus == ParseStatus.FAILED.name }
        val status = IndexStatusUi(
            lastScanAtMs = lastScanAtMs,
            channelsSummary = channelsSummary(sources),
            health = if (failedCount > 0 && cards.isEmpty()) IndexHealth.NOT_READY
            else if (failedCount > 0) IndexHealth.PARTIAL else IndexHealth.GOOD
        )
        val tiles = buildCategoryTiles(aggregates, cards)
        baseAllFiles = cards
        val inboxFavCount = runCatching { db.fileDao().countInboxOrFavorites() }.getOrDefault(0)
        val inboxCount = entities.count { it.isInboxCopy }
        _classifyState.update { previousClassify ->
            val keepDetailList = previousClassify.activeCategory != null ||
                previousClassify.activeBaseCategory != null ||
                previousClassify.isInboxAndFavoritesActive
            previousClassify.copy(
                screenState = if (unifiedScanActive && cards.isEmpty() && previousClassify.allFiles.isEmpty()) {
                    ClassifyScreenState.S4_LOADING
                } else classifyScreen,
                indexStatus = status,
                categories = tiles,
                allFiles = if (keepDetailList) previousClassify.allFiles else cards,
                inboxCount = inboxCount,
                inboxAndFavoritesCount = inboxFavCount,
                failedItemCount = failedCount,
                lastRecycledFiles = if (previousClassify.snackbar == null) emptyList() else previousClassify.lastRecycledFiles
            )
        }
        val cleanSnapshot = _cleanState.value
        val applyCleanState = buildCleanState(
            screenState = if (unifiedScanActive && cards.isEmpty()) CleanScreenState.S4_LOADING else cleanScreen,
            entities = entities,
            aggregates = aggregates,
            selectedRuleState = cleanSnapshot.rules.associate { it.kind to it.selected },
            staleDays = cleanSnapshot.staleFragmentThresholdDays,
            lastScanAtMs = lastScanAtMs,
            failedItemCount = failedCount
        )
        _cleanState.update(applyCleanState)
        try {
            refreshGovernHealth()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            InSituDiagLog.warn(InSituDiagLog.TAG_APP, "refresh govern health failed", t)
        }
    }

    /** 只读刷新治理页健康快照；FTS5 真实验证仅在自检动作中执行。 */
    private suspend fun refreshGovernHealth(ftsReady: Boolean? = null, checkedAtMs: Long? = null) {
        val sources = runCatching { db.scanSourceDao().listAll() }.getOrDefault(emptyList())
        val indexed = runCatching { db.fileDao().countFtsVisible() }.getOrDefault(0)
        val lastScanAtMs = sources.mapNotNull { it.lastScanAtMs }.maxOrNull()
        val l0Path = DefaultScanSources.l0InboxDirPath(context)
        val l0Writable = runCatching {
            val dir = File(l0Path)
            dir.isDirectory && dir.canWrite()
        }.getOrDefault(false)
        val summary = if (lastScanAtMs != null && lastScanAtMs > 0L) {
            context.getString(
                R.string.govern_last_scan_summary,
                InSituDiagLog.formatTime(lastScanAtMs),
                indexed
            )
        } else null
        _governState.update { current ->
            val previous = current.health
            current.copy(
                health = DiagHealthSnapshot(
                    dbFtsReady = ftsReady ?: previous.dbFtsReady,
                    l0InboxPath = l0Path,
                    l0InboxWritable = l0Writable,
                    hasAllFilesAccess = Environment.isExternalStorageManager(),
                    scanSourceCount = sources.size,
                    indexedFileCount = indexed,
                    lastScanSummary = summary,
                    errorCount = InSituDiagLog.entries.value.count { it.level == InSituDiagLog.LEVEL_ERROR },
                    lastCheckedAtMs = checkedAtMs ?: previous.lastCheckedAtMs
                )
            )
        }
    }

    private fun updateGovernLogs(entries: List<DiagLogEntry>) {
        val filter = _governState.value.selectedFilter
        val items = entries.filter { matchesGovernFilter(it, filter) }.map { it.toUi() }
        _governState.update { current ->
            current.copy(
                logs = items,
                health = current.health.copy(
                    errorCount = entries.count { it.level == InSituDiagLog.LEVEL_ERROR }
                )
            )
        }
    }

    private fun matchesGovernFilter(entry: DiagLogEntry, filter: DiagFilter): Boolean = when (filter) {
        DiagFilter.ALL -> true
        DiagFilter.ERRORS -> entry.level == InSituDiagLog.LEVEL_ERROR
        DiagFilter.SCAN -> entry.tag.contains("SCAN", ignoreCase = true)
        DiagFilter.SHARE -> entry.tag.contains("SHARE", ignoreCase = true)
        DiagFilter.DB -> entry.tag.contains("DB", ignoreCase = true) ||
            entry.tag.contains("FTS", ignoreCase = true)
    }

    private fun DiagLogEntry.toUi(): DiagLogItemUi = DiagLogItemUi(
        id = id.toString(),
        timestampMs = timestampMs,
        level = when (level) {
            InSituDiagLog.LEVEL_ERROR -> DiagLevel.ERROR
            InSituDiagLog.LEVEL_WARN -> DiagLevel.WARN
            else -> DiagLevel.INFO
        },
        tag = tag,
        message = message,
        detail = detailText
    )

    private fun channelsSummary(sources: List<me.insitu.files.core.data.db.entities.ScanSourceEntity>): String {
        val channels = sources.mapNotNull { runCatching { ChannelType.valueOf(it.channel) }.getOrNull() }
            .map { it.name }.distinct().sorted()
        return if (channels.isEmpty()) "L0–L3" else channels.joinToString(" / ")
    }

    private fun cacheEntities(entities: List<FileEntity>) {
        if (entities.isEmpty()) return
        fileEntityCache = HashMap(fileEntityCache).apply { entities.forEach { put(it.fileId, it) } }
        entityByPathCache = HashMap(entityByPathCache).apply { entities.forEach { put(it.physicalPath, it) } }
    }

    private fun displayMimeType(displayName: String, mimeType: String?): String? =
        mimeType ?: SafeShareUriFactory.guessMimeType(displayName, null).takeIf { it != "*/*" }

    private fun buildCategoryTiles(
        aggregates: List<CategoryAggregateRow>,
        cards: List<FileCardData>
    ): List<CategoryTileData> {
        val countByCategory = mutableMapOf<VirtualCategory, Int>()
        val bytesByCategory = mutableMapOf<VirtualCategory, Long>()
        for (row in aggregates) {
            val cat = VirtualCategoryWire.fromWire(row.primaryCategory)
            countByCategory[cat] = (countByCategory[cat] ?: 0) + row.fileCount
            bytesByCategory[cat] = (bytesByCategory[cat] ?: 0L) + row.totalBytes
        }
        return VirtualCategory.entries.map { category ->
            val count = countByCategory[category] ?: 0
            CategoryTileData(
                category = category,
                itemCount = count,
                totalSizeBytes = bytesByCategory[category] ?: 0L,
                protectedCount = if (category == VirtualCategory.MOD_RESOURCE) count else 0,
                state = if (count > 0) CategoryTileState.READY else CategoryTileState.EMPTY
            )
        }
    }

    private suspend fun buildDuplicateGroups(entities: List<FileEntity>): Map<String, DuplicateGroupUi> {
        val hashCounts = entities.mapNotNull { it.contentHash }.groupingBy { it }.eachCount()
        val hashes = hashCounts.filter { it.value > 1 }.keys.toList()
        if (hashes.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, DuplicateGroupUi>()
        for (hash in hashes.take(MAX_DUPLICATE_GROUPS)) {
            val copies = indexRepository.listCopies(contentHash = hash, anchorFileId = null)
            if (copies.size < 2) continue
            val anchor = copies.firstOrNull { it.canSelectForDedup } ?: copies.first()
            val paths = copies.map { copy ->
                DuplicatePathUi(
                    fileId = copy.fileId,
                    physicalPath = copy.physicalPath,
                    sizeBytes = copy.sizeBytes,
                    mtimeMs = copy.mtimeMs,
                    sourceBadge = sourceBadgeFromTag(copy.sourceTag),
                    isFavorite = copy.isFavorite,
                    protectionBadges = if (copy.protectedFlag) listOf(ProtectionBadge.MOD_PROTECTION) else emptyList(),
                    protectReason = copy.protectReason,
                    canSelectForDedup = copy.canSelectForDedup,
                    recommendedKeep = copy.fileId == anchor.fileId,
                    keepReason = if (copy.fileId == anchor.fileId) KeepReason.CANONICAL_PATH else KeepReason.NONE
                )
            }
            result[hash] = DuplicateGroupUi(count = copies.size, paths = paths)
        }
        return result
    }

    private fun buildProtectionBadges(record: FileRecord): List<ProtectionBadge> {
        val badges = mutableListOf<ProtectionBadge>()
        if (record.sensitiveFlag) badges.add(ProtectionBadge.LOCAL_ONLY)
        if (record.protectedFlag) badges.add(ProtectionBadge.MOD_PROTECTION)
        val ext = record.extension.trimStart('.').lowercase()
        if (ext == "torrent") badges.add(ProtectionBadge.TORRENT_METADATA)
        if (StabilityFragments.isFragment(record.displayName)) badges.add(ProtectionBadge.STALE_DOWNLOAD_FRAGMENT)
        if (ext in setOf("apk", "apks", "xapk") && record.state == FileState.ACTIVE.wire) {
            badges.add(ProtectionBadge.OLD_APK)
        }
        return badges
    }

    private suspend fun buildCleanState(
        screenState: CleanScreenState,
        entities: List<FileEntity>,
        aggregates: List<CategoryAggregateRow>,
        selectedRuleState: Map<CleanRuleKind, Boolean>,
        staleDays: Int,
        lastScanAtMs: Long?,
        failedItemCount: Int
    ): (CleanUiState) -> CleanUiState {
        ensureCheckupCache()
        val largeFiles = cachedLargeFiles.orEmpty()
        val duplicateFiles = cachedDuplicates.orEmpty()
        val fragmentFiles = cachedFragments.orEmpty()
        val residualRows = cachedResiduals.orEmpty().filter { !it.protectedFlag }
        val appStorageSnapshot = loadAppStorageSnapshot()
        val storage = buildStorageOverview(aggregates, lastScanAtMs, appStorageSnapshot)
        val protection = me.insitu.files.feature.clean.ProtectionSummary(
            modProtectedCount = entities.count { it.protectedFlag },
            modProtectedBytes = entities.filter { it.protectedFlag }.sumOf { it.sizeBytes },
            sensitiveCount = entities.count { it.sensitiveFlag },
            sensitiveBytes = entities.filter { it.sensitiveFlag }.sumOf { it.sizeBytes }
        )
        val now = System.currentTimeMillis()
        val rules = listOf(
            CleanRuleCandidate(
                kind = CleanRuleKind.LARGE_FILES,
                files = largeFiles,
                protectedCount = largeFiles.count { it.isProtected },
                selected = selectedRuleState[CleanRuleKind.LARGE_FILES] == true
            ),
            CleanRuleCandidate(
                kind = CleanRuleKind.EXPIRED_DOWNLOADS,
                files = entities.filter { isDownloadPath(it.physicalPath) && it.mtimeMs <= now - EXPIRED_DAYS * DAY_MS }
                    .map { it.toCandidate() },
                protectedCount = entities.count { isDownloadPath(it.physicalPath) && it.mtimeMs <= now - EXPIRED_DAYS * DAY_MS && it.protectedFlag },
                selected = selectedRuleState[CleanRuleKind.EXPIRED_DOWNLOADS] == true
            ),
            CleanRuleCandidate(
                kind = CleanRuleKind.DUPLICATE_FILES,
                files = duplicateFiles,
                protectedCount = duplicateFiles.count { it.isProtected },
                selected = selectedRuleState[CleanRuleKind.DUPLICATE_FILES] == true
            ),
            CleanRuleCandidate(
                kind = CleanRuleKind.INSTALLED_OR_OLD_APK,
                files = installedOrOldApkCandidates(entities),
                protectedCount = installedOrOldApkCandidates(entities).count { it.isProtected },
                selected = selectedRuleState[CleanRuleKind.INSTALLED_OR_OLD_APK] == true
            ),
            CleanRuleCandidate(
                kind = CleanRuleKind.SCREENSHOTS,
                files = entities.filter { isScreenshot(it) }.map { it.toCandidate() },
                protectedCount = entities.count { isScreenshot(it) && it.protectedFlag },
                selected = selectedRuleState[CleanRuleKind.SCREENSHOTS] == true
            ),
            CleanRuleCandidate(
                kind = CleanRuleKind.STALE_DOWNLOAD_FRAGMENTS,
                files = fragmentFiles,
                protectedCount = fragmentFiles.count { it.isProtected },
                selected = selectedRuleState[CleanRuleKind.STALE_DOWNLOAD_FRAGMENTS] == true,
                thresholdDays = staleDays
            ),
            CleanRuleCandidate(
                kind = CleanRuleKind.TORRENT_REMINDER,
                files = entities.filter { it.extension.equals("torrent", ignoreCase = true) && it.mtimeMs <= now - TORRENT_DAYS * DAY_MS }
                    .map { it.toCandidate() },
                protectedCount = 0,
                selected = selectedRuleState[CleanRuleKind.TORRENT_REMINDER] == true
            )
        )
        val recycleBin = recycleStore.listInBin().map { it.toUiEntry() }
        val auditLogs = buildAuditLogs()
        return { current ->
            current.copy(
                screenState = screenState,
                storage = storage,
                protection = protection,
                rules = rules,
                staleFragmentThresholdDays = staleDays,
                recycleBin = recycleBin,
                auditLogs = auditLogs,
                failedItemCount = failedItemCount,
                lastScanAtMs = lastScanAtMs,
                uninstallResidualCount = residualRows.size,
                uninstallResidualBytes = residualRows.sumOf { it.sizeBytes }
            )
        }
    }

    private suspend fun loadAppStorageSnapshot(): AppStorageSnapshot {
        val now = System.currentTimeMillis()
        val cached = cachedAppStorageSnapshot
        if (cached != null && now - cachedAppStorageAtMs < APP_STORAGE_CACHE_TTL_MS) return cached
        val snapshot = withContext(Dispatchers.IO) {
            runCatching { appStorageStatsReader.readSnapshot() }
                .getOrDefault(AppStorageSnapshot(hasUsageAccess = false, appsTotalBytes = 0L, topApps = emptyList()))
        }
        cachedAppStorageSnapshot = snapshot
        cachedAppStorageAtMs = now
        return snapshot
    }

    private fun buildStorageOverview(
        aggregates: List<CategoryAggregateRow>,
        lastScanAtMs: Long?,
        appStorageSnapshot: AppStorageSnapshot
    ): StorageOverview {
        return try {
            val stat = StatFs(Environment.getExternalStorageDirectory().absolutePath)
            val total = stat.totalBytes.coerceAtLeast(0L)
            val free = stat.availableBytes.coerceAtLeast(0L)
            val used = (total - free).coerceAtLeast(0L)
            val bytesByKind = LinkedHashMap<StorageSegmentKind, Long>()
            for (row in aggregates) {
                val kind = when (VirtualCategoryWire.fromWire(row.primaryCategory)) {
                    VirtualCategory.APK -> StorageSegmentKind.APK
                    VirtualCategory.ARCHIVE -> StorageSegmentKind.ARCHIVE
                    VirtualCategory.IMAGE -> StorageSegmentKind.IMAGE
                    VirtualCategory.VIDEO, VirtualCategory.AUDIO -> StorageSegmentKind.VIDEO
                    VirtualCategory.DOCUMENT -> StorageSegmentKind.DOCUMENT
                    VirtualCategory.MOD_RESOURCE -> StorageSegmentKind.MOD_RESOURCE
                    VirtualCategory.OTHER -> StorageSegmentKind.OTHER
                }
                bytesByKind[kind] = (bytesByKind[kind] ?: 0L) + row.totalBytes
            }
            val segments = bytesByKind.map { (kind, bytes) -> StorageSegment(kind, bytes) }.toMutableList()
            val indexedTotal = segments.sumOf { it.bytes }
            val systemAndAppPrivateBytes = (used - indexedTotal).coerceAtLeast(0L)
            val systemAndReservedBytes = if (appStorageSnapshot.hasUsageAccess) {
                (used - indexedTotal - appStorageSnapshot.appsTotalBytes).coerceAtLeast(0L)
            } else {
                (used - indexedTotal).coerceAtLeast(0L)
            }
            val topApps = appStorageSnapshot.topApps.map { entry ->
                AppStorageUsageEntry(
                    packageName = entry.packageName,
                    appName = entry.appName,
                    totalBytes = entry.totalBytes,
                    appBytes = entry.appBytes,
                    dataBytes = entry.dataBytes,
                    cacheBytes = entry.cacheBytes
                )
            }
            segments.add(StorageSegment(StorageSegmentKind.FREE, free))
            StorageOverview(
                totalBytes = total,
                usedBytes = used,
                freeBytes = free,
                indexedAtMs = lastScanAtMs,
                segments = segments,
                systemAndAppPrivateBytes = systemAndAppPrivateBytes,
                hasUsageStatsAccess = appStorageSnapshot.hasUsageAccess,
                appsTotalBytes = appStorageSnapshot.appsTotalBytes,
                systemAndReservedBytes = systemAndReservedBytes,
                topApps = topApps
            )
        } catch (_: Exception) {
            StorageOverview(indexedAtMs = lastScanAtMs)
        }
    }

    private fun installedOrOldApkCandidates(entities: List<FileEntity>): List<CleanCandidateFile> =
        entities.filter { it.extension.trimStart('.').lowercase() in setOf("apk", "apks", "xapk") }
            .map { entity ->
                entity.toCandidate().copy(
                    category = VirtualCategory.APK,
                    isProtected = entity.protectedFlag || entity.isFavorite || entity.sensitiveFlag
                )
            }

    private suspend fun staleFragmentCandidates(cutoffMs: Long): List<CleanCandidateFile> =
        withContext(Dispatchers.IO) {
            db.stalledFragmentDao().listOlderThan(cutoffMs, MAX_FRAGMENT_CANDIDATES).map { row ->
                CleanCandidateFile(
                    fileId = row.fragmentId,
                    displayName = row.path.substringAfterLast('/'),
                    physicalPath = row.path,
                    sizeBytes = row.sizeBytes,
                    mtimeMs = row.mtimeMs,
                    category = VirtualCategory.OTHER
                )
            }
        }

    private suspend fun buildAuditLogs(): List<AuditLogEntry> = withContext(Dispatchers.IO) {
        val rows = db.actionLogDao().listRecent(MAX_AUDIT_ROWS, 0)
        val byAction = rows.groupBy { it.actionId ?: it.logId }
        val pendingByAction = pendingStore.listAll().associateBy { it.action.actionId }
        val recycleById = recycleStore.listInBin().associateBy { it.recycleId }
        val now = System.currentTimeMillis()
        byAction.mapNotNull { (actionId, events) ->
            val pending = pendingByAction[actionId]
            val actionType = pending?.action?.actionType
                ?: runCatching { PendingActionType.valueOf(events.first().actionType) }.getOrNull()
                ?: return@mapNotNull null
            val creator = pending?.action?.creator
                ?: runCatching { ActionCreator.valueOf(events.first().triggerSource) }.getOrDefault(ActionCreator.USER_MANUAL)
            val timestamp = events.minOf { it.createdAtMs }
            val undoableType = actionType in setOf(
                PendingActionType.RECYCLE, PendingActionType.RESIDUAL_CLEAN, PendingActionType.RESTORE
            )
            val executed = pending?.action?.state?.name in setOf("DONE", "PARTIAL_FAILED")
            AuditLogEntry(
                logId = actionId,
                actionType = actionType,
                creator = creator,
                itemCount = events.count { it.result == "SUCCESS" }.takeIf { it > 0 } ?: events.size,
                totalBytes = events.sumOf { it.bytesAffected },
                timestampMs = timestamp,
                undoExpiresAtMs = if (undoableType && executed) timestamp + UNDO_WINDOW_MS else null,
                relatedEntries = pending?.itemReports.orEmpty().mapNotNull { report ->
                    report.recycleId?.let { recycleById[it]?.toUiEntry() }
                }
            )
        }.sortedByDescending { it.timestampMs }.take(MAX_AUDIT_GROUPS)
    }

    // ------------------------------------------------------------------
    // 分类页动作
    // ------------------------------------------------------------------

    override fun onQueryChange(value: String) {
        _classifyState.update { it.copy(query = value) }
        searchJob?.cancel()
        if (value.isNotBlank()) {
            searchJob = scope.launch { runCatching { searchFts(value) } }
        } else {
            _classifyState.update { it.copy(allFiles = baseAllFiles) }
        }
    }

    private suspend fun searchFts(rawQuery: String) {
        val keyword = rawQuery.trim()
        if (keyword.isEmpty()) {
            _classifyState.update { it.copy(allFiles = baseAllFiles) }
            return
        }
        val spec = FtsQuerySql.buildSearchSpec(keyword, limit = MAX_UI_FILES, offset = 0, collapsed = false)
        val (ftsIds, likeEntities) = withContext(Dispatchers.IO) {
            val ids = if (spec != null) {
                runCatching {
                    db.useWriterConnection { transactor ->
                        transactor.withTransaction(Transactor.SQLiteTransactionType.DEFERRED) {
                            ftsStore.search(this, spec).map { hit -> hit.fileId }
                        }
                    }
                }.getOrDefault(emptyList())
            } else emptyList()
            val likeRows = runCatching {
                db.fileDao().searchVisibleByNameOrPath(keyword, MAX_UI_FILES)
            }.getOrDefault(emptyList())
            Pair(ids, likeRows)
        }
        if (_classifyState.value.query.trim() != keyword) return

        val baseIds = baseAllFiles.mapTo(HashSet()) { it.fileId }
        val knownExtraIds = likeEntities.map { it.fileId }.toSet()
        val missingFtsIds = ftsIds.filter { it !in baseIds && it !in knownExtraIds }
        val extraEntities = likeEntities.filter { it.fileId !in baseIds } + withContext(Dispatchers.IO) {
            if (missingFtsIds.isEmpty()) emptyList()
            else runCatching {
                missingFtsIds.distinct().chunked(500).flatMap { db.fileDao().listByIds(it) }
            }.getOrDefault(emptyList())
        }
        val extraClassifications = if (extraEntities.isEmpty()) emptyMap() else withContext(Dispatchers.IO) {
            runCatching {
                extraEntities.map { it.fileId }.distinct().chunked(500)
                    .flatMap { db.classificationDao().listByFileIds(it) }
                    .associateBy { it.fileId }
            }.getOrDefault(emptyMap())
        }
        cacheEntities(extraEntities)
        val extraCards = extraEntities.map { entity ->
            val record = entity.toDomainRecord()
            val categoryHint = extraClassifications[entity.fileId]?.primaryCategory?.let {
                VirtualCategoryWire.fromWire(it)
            } ?: categoryForExtension(entity.extension)
            record.toFileCardData(
                protectionBadges = buildProtectionBadges(record),
                availActions = defaultActionsFor(record)
            ).copy(
                categoryHint = categoryHint,
                mimeType = displayMimeType(entity.displayName, entity.mimeType),
                protectReason = entity.protectReason,
                lastIndexedAtMs = entity.lastSeenAtMs
            )
        }
        val mergedIds = baseIds.toHashSet()
        val dedupExtras = extraCards.filter { mergedIds.add(it.fileId) }
        _classifyState.update { it.copy(allFiles = baseAllFiles + dedupExtras) }
    }

    override fun onImmediateRescan() {
        requestStorageGate(PendingStorageAction.IMMEDIATE_RESCAN)
    }

    override fun onCancelScan() {
        val wasActive = scanJob?.isActive == true || unifiedScanActive
        scanJob?.cancel()
        scanJob = null
        unifiedScanActive = false
        resetScanUiStateSynchronously()
        if (wasActive) showToast(R.string.scan_cancelled_summary)
        scope.launch {
            withContext(NonCancellable) {
                withTimeoutOrNull(6_000L) { runCatching { refreshAll() } }
            }
            resetScanUiStateSynchronously()
        }
    }

    override fun onStartLocalScan() {
        val now = System.currentTimeMillis()
        if (now - lastLocalScanStartAtMs < 4_000L) return
        lastLocalScanStartAtMs = now
        cachedAppStorageSnapshot = null
        cachedAppStorageAtMs = 0L
        requestStorageGate(PendingStorageAction.START_SCAN)
    }

    /** 深度重扫：清空目录 mtime 检查点并执行一次 FULL 全量扫描。 */
    fun onDeepRescan() {
        requestStorageGate(PendingStorageAction.DEEP_RESCAN)
    }

    /** 供 AppAgentSkillExecutor 触发真实扫描（按当前可用通道执行）。 */
    fun triggerScanFromAssistant(full: Boolean) {
        launchUnifiedScan(
            if (full) ScanMode.FULL else ScanMode.INCREMENTAL,
            l0Only = false,
            showStartToast = true
        )
    }

    // ------------------------------------------------------------------
    // 统一存储权限门禁与真实扫描执行（进程内收集 Flow，确保 finally 清理）
    // ------------------------------------------------------------------

    private fun requestStorageGate(action: PendingStorageAction) {
        if (Environment.isExternalStorageManager()) {
            lastObservedAllFilesAccess = true
            pendingStorageAction = PendingStorageAction.NONE
            when (action) {
                PendingStorageAction.START_SCAN,
                PendingStorageAction.IMMEDIATE_RESCAN -> launchUnifiedScan(ScanMode.INCREMENTAL, l0Only = false, showStartToast = true)
                PendingStorageAction.DEEP_RESCAN -> launchUnifiedScan(ScanMode.FULL, l0Only = false, showStartToast = true)
                PendingStorageAction.OPEN_PHYSICAL_BROWSER -> openPhysicalBrowserInternal()
                PendingStorageAction.VIEW_SOURCES -> showSourcesSummary()
                PendingStorageAction.NONE -> Unit
            }
        } else {
            pendingStorageAction = action
            scope.launch {
                if (action == PendingStorageAction.START_SCAN ||
                    action == PendingStorageAction.IMMEDIATE_RESCAN ||
                    action == PendingStorageAction.DEEP_RESCAN
                ) {
                    showToast(R.string.permission_guide_text)
                }
                openStorageSettings()
            }
        }
    }

    private fun openStorageSettings() {
        val packageUri = Uri.parse("package:${context.packageName}")
        val appIntent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri)
        if (tryLaunchIntent(appIntent)) return
        val fallback = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        if (tryLaunchIntent(fallback)) return
        showToast(R.string.storage_settings_unavailable)
        val pending = pendingStorageAction
        pendingStorageAction = PendingStorageAction.NONE
        if (pending == PendingStorageAction.START_SCAN ||
            pending == PendingStorageAction.IMMEDIATE_RESCAN ||
            pending == PendingStorageAction.DEEP_RESCAN
        ) {
            showToast(R.string.storage_permission_denied_scan_l0)
            launchUnifiedScan(ScanMode.INCREMENTAL, l0Only = true)
        }
    }

    private fun tryLaunchIntent(intent: Intent): Boolean {
        val hook = storageSettingsLauncher
        if (hook != null) {
            val launchedByHook = runCatching {
                hook(intent)
                true
            }.getOrDefault(false)
            if (launchedByHook) return true
        }
        return runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun launchUnifiedScan(mode: ScanMode, l0Only: Boolean, showStartToast: Boolean = false) {
        if (scanJob?.isActive == true) return
        pendingStorageAction = PendingStorageAction.NONE
        scanJob = scope.launch {
            val dbCountBeforeScan = withContext(Dispatchers.IO) {
                runCatching { db.fileDao().countFtsVisible() }.getOrDefault(0)
            }
            val estimatedTotal = maxOf(_classifyState.value.allFiles.size, dbCountBeforeScan)
            val scanStartedAtMs = System.currentTimeMillis()
            val stageLabel = context.getString(R.string.scan_stage_running)
            unifiedScanActive = true
            _classifyState.update { currentClassify ->
                currentClassify.copy(
                    screenState = if (currentClassify.allFiles.isNotEmpty() || estimatedTotal > 0) {
                        currentClassify.screenState
                    } else {
                        ClassifyScreenState.S4_LOADING
                    },
                    isScanning = true,
                    scanProgress = ScanProgressUi(
                        indexedCount = 0,
                        cancellable = true,
                        totalEstimate = estimatedTotal,
                        stageLabel = stageLabel,
                        isIndeterminate = estimatedTotal <= 0
                    )
                )
            }
            _governState.update { currentGovern ->
                currentGovern.copy(
                    isScanning = true,
                    scanScannedCount = 0,
                    scanTotalEstimate = estimatedTotal,
                    scanStageText = stageLabel
                )
            }
            _cleanState.update { currentClean ->
                currentClean.copy(
                    screenState = if (estimatedTotal > 0) currentClean.screenState else CleanScreenState.S4_LOADING
                )
            }
            runCatching { notificationPermissionRequester?.invoke() }

            try {
                if (mode == ScanMode.FULL) {
                    runCatching { dirCheckpointStore.clear() }
                }
                val hasL1 = Environment.isExternalStorageManager() && !l0Only
                val targetIds: List<String>? = if (hasL1) null else listOf(DefaultScanSources.L0_INBOX_SOURCE_ID)
                val sourceCount = withContext(Dispatchers.IO) {
                    runCatching { natureAnalyzer.setRules(BuiltInModSignatureRules.load(db)) }
                        .onFailure {
                            InSituDiagLog.warn(InSituDiagLog.TAG_SCAN, "load mod signature rules failed", it)
                        }
                    ensureDefaultSources(hasL1)
                }
                InSituDiagLog.info(
                    InSituDiagLog.TAG_SCAN,
                    "scan start: mode=${mode.name}, hasL1=$hasL1, enabledSources=$sourceCount, " +
                        "targetIds=${targetIds?.joinToString(",") ?: "all"}"
                )
                if (!hasL1) {
                    showToast(R.string.storage_permission_denied_scan_l0)
                } else if (showStartToast) {
                    showToast(R.string.scan_started_l1)
                }

                var lastIndexedCount = 0
                lastScanUiRefreshAtMs = 0L
                val scanCompleted = withTimeoutOrNull(600_000L) {
                    incrementalScanner.scan(sourceIds = targetIds, mode = mode).collect { progress ->
                        val now = System.currentTimeMillis()
                        if (progress.finished || now - lastScanUiRefreshAtMs >= 350L) {
                            lastScanUiRefreshAtMs = now
                            InSituDiagLog.info(
                                InSituDiagLog.TAG_SCAN,
                                "scan progress: mode=${mode.name}, finished=${progress.finished}, " +
                                    "scanned=${progress.scannedEntries}, processed=${progress.processedEntries}, " +
                                    "newOrChanged=${progress.newOrChangedFiles}, " +
                                    "fragments=${progress.fragmentsRecorded}, deferred=${progress.deferredStability}, " +
                                    "relocated=${progress.relocatedFiles}, missing=${progress.markedMissing}"
                            )
                        }
                        val isProcessing = progress.scannedEntries > 0 && progress.processedEntries > 0
                        val isInserting = !isProcessing && progress.scannedEntries > 0 &&
                            progress.newOrChangedFiles > 0 &&
                            progress.newOrChangedFiles <= progress.scannedEntries
                        val scannedCount = when {
                            isProcessing -> progress.processedEntries
                            isInserting -> progress.newOrChangedFiles
                            else -> progress.scannedEntries
                        }
                        val scanTotal = if (isProcessing || isInserting) {
                            progress.scannedEntries
                        } else {
                            estimatedTotal
                        }
                        val scanIndeterminate = if (isProcessing || isInserting) false else estimatedTotal <= 0
                        val liveStageLabel = when {
                            isProcessing -> "正在核对与入库 ${progress.processedEntries} / ${progress.scannedEntries}"
                            isInserting -> "正在入库 ${progress.newOrChangedFiles} / ${progress.scannedEntries}"
                            else -> "正在遍历目录 (${progress.scannedEntries} 项)"
                        }
                        lastIndexedCount = scannedCount
                        _classifyState.update { current ->
                            current.copy(
                                isScanning = true,
                                scanProgress = ScanProgressUi(
                                    indexedCount = scannedCount,
                                    cancellable = true,
                                    totalEstimate = scanTotal,
                                    stageLabel = liveStageLabel,
                                    isIndeterminate = scanIndeterminate
                                )
                            )
                        }
                        _governState.update { current ->
                            current.copy(
                                isScanning = true,
                                scanScannedCount = scannedCount,
                                scanTotalEstimate = scanTotal,
                                scanStageText = liveStageLabel
                            )
                        }
                    }
                    true
                }
                val elapsedSec = ((System.currentTimeMillis() - scanStartedAtMs) / 1000L).coerceAtLeast(0L)
                val dbCountAfterScan = withContext(Dispatchers.IO) {
                    runCatching { db.fileDao().countFtsVisible() }.getOrDefault(0)
                }
                val totalIndexed = maxOf(lastIndexedCount, dbCountAfterScan)
                if (scanCompleted == true) {
                    showToast(R.string.scan_completed_summary, totalIndexed, elapsedSec)
                } else {
                    showToast(R.string.scan_timeout_summary, totalIndexed)
                }
                InSituDiagLog.info(
                    InSituDiagLog.TAG_SCAN,
                    "scan finished: mode=${mode.name}, timedOut=${scanCompleted != true}, indexed=$totalIndexed"
                )

                runCatching {
                    incrementalScanner.reconcileStalledFragments(_cleanState.value.staleFragmentThresholdDays)
                }
                withContext(Dispatchers.IO) {
                    val scannedIds = targetIds
                        ?: runCatching { db.scanSourceDao().listAll().filter { it.enabled }.map { it.sourceId } }
                            .getOrDefault(emptyList())
                    val nowMs = System.currentTimeMillis()
                    for (id in scannedIds) {
                        runCatching { db.scanSourceDao().updateScanCursor(id, null, nowMs, nowMs) }
                    }
                }
                withContext(Dispatchers.IO) {
                    val counts = runCatching {
                        val grouped = mutableMapOf<VirtualCategory, Int>()
                        for (row in db.classificationDao().aggregateByPrimaryCategory()) {
                            val cat = VirtualCategoryWire.fromWire(row.primaryCategory)
                            grouped[cat] = (grouped[cat] ?: 0) + row.fileCount
                        }
                        grouped
                    }.getOrDefault(emptyMap())
                    fun countOf(cat: VirtualCategory): Int = counts[cat] ?: 0
                    InSituDiagLog.info(
                        InSituDiagLog.TAG_SCAN,
                        "category summary: APK=${countOf(VirtualCategory.APK)}, " +
                            "ARCHIVE=${countOf(VirtualCategory.ARCHIVE)}, " +
                            "IMAGE=${countOf(VirtualCategory.IMAGE)}, " +
                            "VIDEO=${countOf(VirtualCategory.VIDEO)}, " +
                            "DOCUMENT=${countOf(VirtualCategory.DOCUMENT)}, " +
                            "MOD=${countOf(VirtualCategory.MOD_RESOURCE)}, " +
                            "AUDIO=${countOf(VirtualCategory.AUDIO)}, " +
                            "OTHER=${countOf(VirtualCategory.OTHER)}"
                    )
                }
            } catch (ce: CancellationException) {
                InSituDiagLog.warn(InSituDiagLog.TAG_SCAN, "scan cancelled: mode=${mode.name}")
                throw ce
            } catch (t: Throwable) {
                InSituDiagLog.error(InSituDiagLog.TAG_SCAN, "scan failed: mode=${mode.name}", t)
                Log.w(TAG, "unified scan finished with non-fatal error", t)
                showToast(R.string.scan_failed_see_diag)
            } finally {
                unifiedScanActive = false
                resetScanUiStateSynchronously()
                withContext(NonCancellable) {
                    withTimeoutOrNull(6_000L) { runCatching { refreshAll() } }
                }
                resetScanUiStateSynchronously()
                scope.launch(Dispatchers.IO) {
                    taskScheduler.runCoalescedBackground {
                        runCatching { customCategoryService.rebuildRelationsAndLocalSuggestions() }
                            .onFailure { InSituDiagLog.warn(InSituDiagLog.TAG_APP, "post-scan relation rebuild failed", it) }
                    }
                    runCatching { refreshCustomCategoryState(reloadActiveView = true) }
                }
            }
        }
    }

    private fun resetScanUiStateSynchronously() {
        val allFilesEmpty = _classifyState.value.allFiles.isEmpty()
        _classifyState.update { currentClassify ->
            currentClassify.copy(
                screenState = if (currentClassify.screenState == ClassifyScreenState.S4_LOADING) {
                    if (allFilesEmpty) ClassifyScreenState.S2_DEGRADED else ClassifyScreenState.S3_LOCAL_ONLY
                } else currentClassify.screenState,
                isScanning = false,
                scanProgress = null
            )
        }
        _cleanState.update { currentClean ->
            currentClean.copy(
                screenState = if (currentClean.screenState == CleanScreenState.S4_LOADING) {
                    if (allFilesEmpty) CleanScreenState.S2_DEGRADED else CleanScreenState.S3_LOCAL_ONLY
                } else currentClean.screenState
            )
        }
        _governState.update { currentGovern ->
            currentGovern.copy(
                isScanning = false,
                scanScannedCount = 0,
                scanTotalEstimate = 0,
                scanStageText = ""
            )
        }
    }

    private fun showToast(@androidx.annotation.StringRes resId: Int, vararg args: Any) {
        runCatching {
            _snackbarMessages.tryEmit(context.getString(resId, *args))
        }
    }

    internal fun emitSnackbar(message: String) {
        if (message.isNotBlank()) _snackbarMessages.tryEmit(message)
    }

    private fun showSourcesSummary() {
        scope.launch {
            val sources = withContext(Dispatchers.IO) {
                runCatching { db.scanSourceDao().listAll() }.getOrDefault(emptyList())
            }
            if (sources.isEmpty()) {
                showToast(R.string.sources_empty)
                return@launch
            }
            val l1Count = sources.count { it.channel == ChannelType.L1.name }
            val preview = sources.take(4).joinToString("、") { it.name } + if (sources.size > 4) "…" else ""
            showToast(R.string.sources_summary, sources.size, l1Count, preview)
        }
    }

    private fun openPhysicalBrowserInternal() {
        showToast(R.string.physical_browser_guide)
        val treeIntent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (tryLaunchIntent(treeIntent)) return
        val fallback = Intent(Intent.ACTION_GET_CONTENT).setType("*/*")
        if (tryLaunchIntent(fallback)) return
        showToast(R.string.physical_browser_unavailable)
    }

    override fun onSourceFilterSelect(filter: SourceFilter) {
        _classifyState.update { it.copy(
            activeSourceFilter = filter,
            activeNetdiskFilter = if (filter == SourceFilter.NETDISK) _classifyState.value.activeNetdiskFilter else null,
            isInboxAndFavoritesActive = false
        ) }
    }

    override fun onNetdiskFilterSelect(filter: NetdiskSubFilter?) {
        _classifyState.update { it.copy(activeNetdiskFilter = filter) }
    }

    override fun onCategoryClick(category: VirtualCategory) {
        _classifyState.update { it.copy(
            activeCategory = category,
            activeBaseCategory = null,
            activeCustomCategoryPath = null,
            isInboxAndFavoritesActive = false,
            detailQuery = "",
            detailFilter = DetailFilter.ALL,
            selectionMode = false,
            selectedFileIds = emptySet(),
            apkCompare = null,
            imagePreview = null,
            textPreview = null
        ) }
        categoryJob?.cancel()
        categoryJob = scope.launch {
            val (entities, dupGroups) = withContext(Dispatchers.IO) {
                val rows = runCatching {
                    db.fileDao().listVisibleByCategory(category.name.lowercase(), MAX_CATEGORY_FILES, 0)
                }.getOrDefault(emptyList())
                val dups = runCatching { buildDuplicateGroups(rows) }.getOrDefault(emptyMap())
                Pair(rows, dups)
            }
            cacheEntities(entities)
            val cards = entities.map { entity ->
                val record = entity.toDomainRecord()
                val badges = buildProtectionBadges(record)
                record.toFileCardData(
                    duplicateGroup = dupGroups[entity.contentHash],
                    protectionBadges = badges,
                    availActions = defaultActionsFor(record).let { actions ->
                        val result = LinkedHashSet(actions)
                        if (ProtectionBadge.MOD_PROTECTION in badges || category == VirtualCategory.MOD_RESOURCE) {
                            result.add(FileAction.VIEW_PROTECTION_EVIDENCE)
                        }
                        result
                    }
                ).copy(
                    categoryHint = category,
                    mimeType = displayMimeType(entity.displayName, entity.mimeType),
                    protectReason = entity.protectReason,
                    lastIndexedAtMs = entity.lastSeenAtMs
                )
            }
            if (_classifyState.value.activeCategory == category) {
                _classifyState.update { it.copy(allFiles = cards) }
            }
        }
    }

    override fun onCategoryProtectedClick(category: VirtualCategory) {
        val candidate = _classifyState.value.allFiles.firstOrNull {
            ProtectionBadge.MOD_PROTECTION in it.protectionBadges
        }
        if (candidate != null) {
            _classifyState.update { it.copy(
                modEvidence = ModEvidenceUi(
                    fileId = candidate.fileId,
                    displayName = candidate.displayName,
                    physicalPath = candidate.physicalPath,
                    evidence = ModEvidence(
                        hostApp = entityByPathCache[candidate.physicalPath]?.protectReason,
                        evidenceItems = listOfNotNull(entityByPathCache[candidate.physicalPath]?.protectReason),
                        confidence = 1.0,
                        protectedByDefault = true
                    ),
                    sensitive = ProtectionBadge.LOCAL_ONLY in candidate.protectionBadges
                )
            ) }
        } else {
            onCategoryClick(category)
        }
    }

    override fun onBackToGrid() {
        categoryJob?.cancel()
        categoryJob = null
        _classifyState.update { it.copy(
            activeCategory = null,
            activeBaseCategory = null,
            activeCustomCategoryPath = null,
            isInboxAndFavoritesActive = false,
            detailQuery = "",
            detailFilter = DetailFilter.ALL,
            selectionMode = false,
            selectedFileIds = emptySet(),
            apkCompare = null,
            query = ""
        ) }
        scope.launch { refreshAll() }
    }

    override fun onDetailQueryChange(value: String) {
        _classifyState.update { it.copy(detailQuery = value) }
    }

    override fun onDetailFilterChange(filter: DetailFilter) {
        _classifyState.update { it.copy(detailFilter = filter) }
    }

    override fun onToggleLayout() {
        val current = _classifyState.value.layout
        _classifyState.update { it.copy(
            layout = if (current == me.insitu.files.feature.classify.ClassifyLayout.LIST)
                me.insitu.files.feature.classify.ClassifyLayout.GRID
            else me.insitu.files.feature.classify.ClassifyLayout.LIST
        ) }
    }

    override fun onEnterSelectionMode(fileId: String?) {
        val selected = _classifyState.value.selectedFileIds.toMutableSet()
        if (fileId != null) {
            val file = _classifyState.value.allFiles.firstOrNull { it.fileId == fileId }
            if (file != null && !file.isSelectionLocked) selected.add(fileId)
        }
        _classifyState.update { it.copy(selectionMode = true, selectedFileIds = selected) }
    }

    override fun onExitSelectionMode() {
        _classifyState.update { it.copy(selectionMode = false, selectedFileIds = emptySet()) }
    }

    override fun onFileSelectionChange(fileId: String, selected: Boolean) {
        val file = _classifyState.value.allFiles.firstOrNull { it.fileId == fileId } ?: return
        if (selected && file.isSelectionLocked) return
        val updated = if (selected) _classifyState.value.selectedFileIds + fileId else _classifyState.value.selectedFileIds - fileId
        _classifyState.update { it.copy(selectionMode = true, selectedFileIds = updated) }
    }

    override fun onSelectAllUnprotected() {
        val ids = _classifyState.value.filteredFiles().filterNot { it.isSelectionLocked }.map { it.fileId }.toSet()
        _classifyState.update { it.copy(selectionMode = true, selectedFileIds = ids) }
    }

    override fun onFileClick(file: FileCardData) {
        if (_classifyState.value.selectionMode) {
            onFileSelectionChange(file.fileId, file.fileId !in _classifyState.value.selectedFileIds)
            return
        }
        loadRelatedItemsFor(file.fileId)
        val entity = fileEntityCache[file.fileId] ?: entityByPathCache[file.physicalPath]
        val ext = file.displayName.substringAfterLast('.', "").lowercase()
        val mime = entity?.mimeType ?: file.mimeType
        val protectReason = entity?.protectReason?.takeUnless { it.isNullOrBlank() }
        when {
            entity == null || file.sourceUnavailable -> {
                _classifyState.update { it.copy(
                    relocateFeedback = RelocateFeedbackState.SourceUnavailable(file.fileId, file.displayName, file.physicalPath)
                ) }
            }
            file.state == FileState.MISSING || file.state == FileState.MOVED || file.state == FileState.REPLACED -> {
                runRelocate(file)
            }
            file.isTorrent || ext == "torrent" -> showTorrentPreview(file)
            ext == "zip" -> showZipPreview(file)
            ext in APK_PREVIEW_EXTENSIONS -> showApkCompare(file)
            file.categoryHint == VirtualCategory.IMAGE || mime?.startsWith("image/") == true ||
                ext in IMAGE_PREVIEW_EXTENSIONS -> showImagePreview(file, entity)
            ext in TEXT_PREVIEW_EXTENSIONS -> showTextPreview(file)
            ProtectionBadge.MOD_PROTECTION in file.protectionBadges && protectReason != null -> {
                showModEvidence(file, protectReason)
            }
            else -> openOrShare(file, share = false)
        }
    }

    private fun runRelocate(file: FileCardData) {
        scope.launch {
            when (val result = onDemandRelocator.relocateOnDemand(file.fileId, budgetMs = 400L)) {
                is RelocateResult.Found -> {
                    _classifyState.update { it.copy(
                        relocateFeedback = RelocateFeedbackState.Found(
                            fileId = file.fileId,
                            displayName = file.displayName,
                            oldPath = file.physicalPath,
                            newPath = result.newPath
                        )
                    ) }
                }
                RelocateResult.NotFound -> {
                    _classifyState.update { it.copy(
                        relocateFeedback = RelocateFeedbackState.NotFound(
                            fileId = file.fileId,
                            displayName = file.displayName,
                            oldPath = file.physicalPath,
                            lastIndexedAtMs = file.lastIndexedAtMs
                        )
                    ) }
                }
                is RelocateResult.BudgetExceeded -> {
                    _classifyState.update { it.copy(
                        relocateFeedback = RelocateFeedbackState.SourceUnavailable(
                            fileId = file.fileId,
                            displayName = file.displayName,
                            path = file.physicalPath
                        )
                    ) }
                }
            }
        }
    }

    override fun onFileAction(file: FileCardData, action: FileAction) {
        loadRelatedItemsFor(file.fileId)
        when (action) {
            FileAction.PREVIEW -> onFileClick(file)
            FileAction.EXTRACT -> when {
                file.displayName.endsWith(".zip", ignoreCase = true) -> showZipPreview(file)
                else -> openOrShare(file, share = false)
            }
            FileAction.OPEN_WITH -> openOrShare(file, share = false)
            FileAction.SHARE -> openOrShare(file, share = true)
            FileAction.LOCATE -> runRelocate(file)
            FileAction.COMPARE_VERSIONS -> showApkCompare(file)
            FileAction.VIEW_PROTECTION_EVIDENCE -> {
                val reason = (fileEntityCache[file.fileId] ?: entityByPathCache[file.physicalPath])?.protectReason
                if (reason != null) showModEvidence(file, reason) else openOrShare(file, share = false)
            }
            FileAction.MOVE -> _classifyState.update { it.copy(moveDialogFile = file) }
            FileAction.MORE -> _classifyState.update { it.copy(moreDialogFile = file) }
        }
    }

    override fun onDismissMoveDialog() {
        _classifyState.update { it.copy(moveDialogFile = null) }
    }

    override fun onConfirmMoveFile(file: FileCardData, targetDir: String) {
        val dir = targetDir.trim().trimEnd('/')
        if (dir.isEmpty()) return
        val entity = fileEntityCache[file.fileId] ?: entityByPathCache[file.physicalPath]
        val draft = PendingItemDraft(
            fileId = file.fileId,
            sourcePath = file.physicalPath,
            targetPath = "$dir/${file.displayName}",
            conflictStrategy = ConflictStrategy.AUTO_RENAME,
            sizeBytes = entity?.sizeBytes ?: file.sizeBytes,
            mtimeMs = entity?.mtimeMs ?: file.mtimeMs,
            contentHash = entity?.contentHash,
            quickXxhash64 = entity?.quickXxhash64,
            protectLocked = file.isSelectionLocked
        )
        _classifyState.update { it.copy(moveDialogFile = null) }
        scope.launch {
            val preview = createPending(PendingActionType.MOVE, ActionCreator.USER_MANUAL, listOf(draft), "move")
            if (preview != null) _classifyState.update { it.copy(pendingAction = preview) }
        }
    }

    override fun onDismissMoreDialog() {
        _classifyState.update { it.copy(moreDialogFile = null) }
    }

    override fun onOpenRenameDialog(file: FileCardData) {
        _classifyState.update { it.copy(moreDialogFile = null, renameDialogFile = file) }
    }

    override fun onDismissRenameDialog() {
        _classifyState.update { it.copy(renameDialogFile = null) }
    }

    override fun onConfirmRenameFile(file: FileCardData, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty() || trimmed.contains('/')) return
        val parent = file.physicalPath.substringBeforeLast('/', "")
        val targetPath = if (parent.isEmpty()) trimmed else "$parent/$trimmed"
        if (targetPath == file.physicalPath) {
            _classifyState.update { it.copy(renameDialogFile = null) }
            return
        }
        val entity = fileEntityCache[file.fileId] ?: entityByPathCache[file.physicalPath]
        val draft = PendingItemDraft(
            fileId = file.fileId,
            sourcePath = file.physicalPath,
            targetPath = targetPath,
            conflictStrategy = ConflictStrategy.AUTO_RENAME,
            sizeBytes = entity?.sizeBytes ?: file.sizeBytes,
            mtimeMs = entity?.mtimeMs ?: file.mtimeMs,
            contentHash = entity?.contentHash,
            quickXxhash64 = entity?.quickXxhash64,
            protectLocked = file.isSelectionLocked
        )
        _classifyState.update { it.copy(renameDialogFile = null) }
        scope.launch {
            val preview = createPending(PendingActionType.RENAME, ActionCreator.USER_MANUAL, listOf(draft), "rename")
            if (preview != null) _classifyState.update { it.copy(pendingAction = preview) }
        }
    }

    override fun onMoveToRecycle(file: FileCardData) {
        if (file.isSelectionLocked || file.state == FileState.RECYCLED || file.state == FileState.MISSING) return
        scope.launch {
            val preview = createPending(
                PendingActionType.RECYCLE,
                ActionCreator.USER_MANUAL,
                listOf(fileDraft(file)),
                "single_recycle"
            )
            if (preview != null) {
                _classifyState.update { it.copy(pendingAction = preview) }
            }
        }
    }

    override fun onDismissImagePreview() {
        _classifyState.update { it.copy(imagePreview = null) }
    }

    override fun onDismissTextPreview() {
        _classifyState.update { it.copy(textPreview = null) }
    }

    override fun onImagePreviewOpenWith() {
        val preview = _classifyState.value.imagePreview ?: return
        resolveCardForPreview(preview.fileId, preview.physicalPath)?.let { openOrShare(it, share = false) }
    }

    override fun onImagePreviewShare() {
        val preview = _classifyState.value.imagePreview ?: return
        resolveCardForPreview(preview.fileId, preview.physicalPath)?.let { openOrShare(it, share = true) }
    }

    override fun onTextPreviewOpenWith() {
        val preview = _classifyState.value.textPreview ?: return
        resolveCardForPreview(preview.fileId, preview.physicalPath)?.let { openOrShare(it, share = false) }
    }

    override fun onTextPreviewShare() {
        val preview = _classifyState.value.textPreview ?: return
        resolveCardForPreview(preview.fileId, preview.physicalPath)?.let { openOrShare(it, share = true) }
    }

    private fun resolveCardForPreview(fileId: String?, physicalPath: String): FileCardData? {
        val current = _classifyState.value
        val found = current.allFiles.firstOrNull {
            (fileId != null && it.fileId == fileId) || it.physicalPath == physicalPath
        } ?: baseAllFiles.firstOrNull {
            (fileId != null && it.fileId == fileId) || it.physicalPath == physicalPath
        }
        if (found != null) return found
        val entity = (fileId?.let { fileEntityCache[it] }) ?: entityByPathCache[physicalPath] ?: return null
        return entity.toDomainRecord().toFileCardData().copy(
            categoryHint = categoryForExtension(entity.extension),
            mimeType = displayMimeType(entity.displayName, entity.mimeType)
        )
    }

    private fun openOrShare(file: FileCardData, share: Boolean) {
        val entity = fileEntityCache[file.fileId] ?: entityByPathCache[file.physicalPath]
        if (entity == null || file.sourceUnavailable || file.state == FileState.MISSING) {
            InSituDiagLog.warn(
                TAG_PREVIEW,
                "open/share unavailable: name=${file.displayName}, share=$share, " +
                    "hasEntity=${entity != null}, state=${file.state}"
            )
            _classifyState.update { it.copy(
                relocateFeedback = RelocateFeedbackState.SourceUnavailable(file.fileId, file.displayName, file.physicalPath)
            ) }
            showToast(R.string.preview_open_failed)
            return
        }
        scope.launch {
            try {
                val candidate = ShareCandidate(
                    fileId = file.fileId,
                    canonicalPath = entity.physicalPath,
                    contentUri = entity.contentUri,
                    displayName = file.displayName,
                    mimeType = entity.mimeType,
                    sizeBytes = file.sizeBytes,
                    channel = runCatching { ChannelType.valueOf(entity.channel) }.getOrDefault(ChannelType.L1)
                )
                val prepared = shareUriFactory.prepare(listOf(candidate))
                if (prepared.isEmpty()) throw IllegalStateException("empty prepared share target")
                if (share) shareUriFactory.launchShare(prepared) else shareUriFactory.launchView(prepared.first())
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                withContext(Dispatchers.IO) {
                    InSituDiagLog.warn(
                        TAG_PREVIEW,
                        "open/share failed: name=${file.displayName}, share=$share",
                        t
                    )
                }
                showToast(R.string.preview_open_failed)
            }
        }
    }

    private fun showImagePreview(file: FileCardData, entity: FileEntity?) {
        val resolvedEntity = entity ?: fileEntityCache[file.fileId] ?: entityByPathCache[file.physicalPath]
        _classifyState.update { it.copy(
            imagePreview = ImagePreviewData(
                displayName = file.displayName,
                physicalPath = resolvedEntity?.physicalPath ?: file.physicalPath,
                fileId = file.fileId,
                mimeType = displayMimeType(file.displayName, resolvedEntity?.mimeType ?: file.mimeType),
                sizeBytes = file.sizeBytes,
                contentUri = resolvedEntity?.contentUri?.takeIf { it.startsWith("content://") }
            ),
            textPreview = null
        ) }
    }

    private fun showTextPreview(file: FileCardData) {
        scope.launch {
            val decoded = withContext(Dispatchers.IO) {
                runCatching {
                    openRead(file)?.use { input -> readTextPrefix(input, TEXT_PREVIEW_MAX_BYTES) }
                }.onFailure {
                    InSituDiagLog.warn(TAG_PREVIEW, "text preview read failed: name=${file.displayName}", it)
                }.getOrNull()
            }
            if (decoded == null) {
                openOrShare(file, share = false)
                return@launch
            }
            val entity = fileEntityCache[file.fileId] ?: entityByPathCache[file.physicalPath]
            _classifyState.update { it.copy(
                textPreview = TextPreviewData(
                    displayName = file.displayName,
                    physicalPath = entity?.physicalPath ?: file.physicalPath,
                    text = decoded.first,
                    fileId = file.fileId,
                    mimeType = displayMimeType(file.displayName, entity?.mimeType ?: file.mimeType) ?: "text/plain",
                    truncated = decoded.second
                ),
                imagePreview = null
            ) }
        }
    }

    private fun showModEvidence(file: FileCardData, reason: String) {
        _classifyState.update { it.copy(
            modEvidence = ModEvidenceUi(
                fileId = file.fileId,
                displayName = file.displayName,
                physicalPath = file.physicalPath,
                evidence = ModEvidence(
                    hostApp = reason,
                    evidenceItems = listOf(reason),
                    confidence = 1.0,
                    protectedByDefault = true
                ),
                sensitive = ProtectionBadge.LOCAL_ONLY in file.protectionBadges
            )
        ) }
    }

    private fun showTorrentPreview(file: FileCardData) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    openRead(file)?.use { input ->
                        torrentFileAdapter.parse(input.readBytes(), file.displayName)
                    }
                }.onFailure {
                    InSituDiagLog.warn(TAG_PREVIEW, "torrent parse failed: name=${file.displayName}", it)
                }.getOrNull()
            }
            val meta = result?.let { torrentFileAdapter.toDomainMeta(it) } ?: return@launch
            _classifyState.update { it.copy(
                archivePreview = ArchivePreviewData(
                    archiveName = file.displayName,
                    physicalPath = file.physicalPath,
                    archiveSizeBytes = file.sizeBytes,
                    entries = meta.toArchiveEntries(),
                    isTorrent = true,
                    torrentMeta = meta
                )
            ) }
        }
    }

    private fun showZipPreview(file: FileCardData) {
        scope.launch {
            val entity = fileEntityCache[file.fileId] ?: entityByPathCache[file.physicalPath] ?: return@launch
            val request = ArchiveListRequest(
                fileId = entity.fileId,
                fileSizeBytes = entity.sizeBytes,
                displayName = entity.displayName,
                openStream = { openRead(file) ?: throw java.io.IOException("source unavailable") }
            )
            val data = withContext(Dispatchers.IO) { runCatching {
                val listing = archiveReader.listEntries(request)
                val targetDir = file.physicalPath.substringBeforeLast('/') + "/Extract_" + file.displayName.substringBeforeLast('.')
                val (_, safety) = archiveReader.buildExtractionPlan(request, targetDir, ExtractionLimits())
                ArchivePreviewData(
                    archiveName = file.displayName,
                    physicalPath = file.physicalPath,
                    archiveSizeBytes = file.sizeBytes,
                    entries = listing.entries.map { it.toArchiveEntryUi() },
                    suggestedTargetDir = targetDir,
                    availableFreeBytes = availableBytes(),
                    requiredFreeBytes = safety.requiredFreeBytes,
                    safetyReport = safety,
                    internalModHint = listing.featureHits.isNotEmpty(),
                    encrypted = listing.isEncrypted,
                    unsupportedFormat = if (listing.unsupportedInP0)
                        me.insitu.files.core.ui.component.ArchiveFormatSupport.P1_RAR_7Z_OPEN_ONLY else null
                )
            }.onFailure {
                InSituDiagLog.warn(TAG_PREVIEW, "zip preview failed: name=${file.displayName}", it)
            }.getOrNull() } ?: return@launch
            _classifyState.update { it.copy(archivePreview = data) }
        }
    }

    private fun showApkCompare(file: FileCardData) {
        scope.launch {
            val (meta, installed) = withContext(Dispatchers.IO) {
                val parseResult = runCatching {
                    openRead(file)?.let { input ->
                        apkManifestParser.parseStream({ input }, file.displayName)
                    }
                }.onFailure {
                    InSituDiagLog.warn(TAG_PREVIEW, "apk parse failed: name=${file.displayName}", it)
                }.getOrNull()
                val parsedMeta: ApkMeta? = parseResult?.takeIf { it.success }?.let {
                    apkManifestParser.toApkMeta(it)
                }
                val installedSnapshot = parsedMeta?.packageName?.takeIf { it.isNotBlank() }?.let { pkg ->
                    runCatching {
                        ApkManifestParser.AndroidPackageManagerStateProvider(context).findInstalled(pkg)
                    }.getOrNull()
                }
                Pair(parsedMeta, installedSnapshot)
            }
            val status = when (meta?.installState) {
                "NOT_INSTALLED" -> ApkCompareStatus.NOT_INSTALLED
                "SAME_VERSION" -> ApkCompareStatus.SAME_VERSION
                "OLD_VERSION" -> ApkCompareStatus.OLD_VERSION
                "NEWER_THAN_INSTALLED" -> ApkCompareStatus.NEWER_INSTALLED
                else -> ApkCompareStatus.UNKNOWN
            }
            _classifyState.update { it.copy(
                apkCompare = ApkCompareData(
                    displayName = file.displayName,
                    physicalPath = file.physicalPath,
                    meta = meta,
                    sizeBytes = file.sizeBytes,
                    status = status,
                    installedVersionName = installed?.versionName,
                    installedVersionCode = installed?.versionCode,
                    parseFailed = meta == null,
                    canSendToCleanPreview = status == ApkCompareStatus.OLD_VERSION ||
                        status == ApkCompareStatus.NOT_INSTALLED
                )
            ) }
        }
    }

    private fun openRead(file: FileCardData): InputStream? {
        val entity = fileEntityCache[file.fileId] ?: entityByPathCache[file.physicalPath] ?: return null
        entity.contentUri?.let { uri ->
            runCatching { context.contentResolver.openInputStream(android.net.Uri.parse(uri)) }.getOrNull()?.let { return it }
        }
        return runCatching { File(entity.physicalPath).inputStream() }.getOrNull()
    }

    private fun readTextPrefix(input: InputStream, maxBytes: Int): Pair<String, Boolean> {
        val buffer = ByteArray(maxBytes + 1)
        var total = 0
        while (total < buffer.size) {
            val read = input.read(buffer, total, buffer.size - total)
            if (read < 0) break
            total += read
        }
        val count = minOf(total, maxBytes)
        val truncated = total > maxBytes || input.read() != -1
        fun u8(i: Int): Int = buffer[i].toInt() and 0xFF
        return when {
            count >= 3 && u8(0) == 0xEF && u8(1) == 0xBB && u8(2) == 0xBF ->
                Pair(String(buffer, 3, count - 3, Charsets.UTF_8), truncated)
            count >= 2 && u8(0) == 0xFF && u8(1) == 0xFE ->
                Pair(String(buffer, 2, count - 2, Charsets.UTF_16LE), truncated)
            count >= 2 && u8(0) == 0xFE && u8(1) == 0xFF ->
                Pair(String(buffer, 2, count - 2, Charsets.UTF_16BE), truncated)
            else -> {
                val sample = minOf(count, 512)
                var evenNuls = 0
                var oddNuls = 0
                for (i in 0 until sample) {
                    if (u8(i) == 0) {
                        if (i % 2 == 0) evenNuls++ else oddNuls++
                    }
                }
                when {
                    sample >= 4 && oddNuls > sample / 8 && evenNuls == 0 ->
                        Pair(String(buffer, 0, count, Charsets.UTF_16LE), truncated)
                    sample >= 4 && evenNuls > sample / 8 && oddNuls == 0 ->
                        Pair(String(buffer, 0, count, Charsets.UTF_16BE), truncated)
                    else -> {
                        for (trim in 0..minOf(3, count)) {
                            val utf8 = decodeStrictUtf8(buffer, count - trim)
                            if (utf8 != null) {
                                return Pair(if (trim > 0) "$utf8…" else utf8, truncated || trim > 0)
                            }
                        }
                        val gbk = runCatching { Charset.forName("GBK") }.getOrDefault(Charsets.UTF_8)
                        Pair(String(buffer, 0, count, gbk), truncated)
                    }
                }
            }
        }
    }

    private fun decodeStrictUtf8(bytes: ByteArray, length: Int): String? = try {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes, 0, length)).toString()
    } catch (_: CharacterCodingException) {
        null
    }

    private fun availableBytes(): Long = try {
        StatFs(Environment.getExternalStorageDirectory().absolutePath).availableBytes
    } catch (_: Exception) {
        0L
    }

    private suspend fun createPending(
        actionType: PendingActionType,
        creator: ActionCreator,
        drafts: List<PendingItemDraft>,
        keyPrefix: String
    ): PendingActionPreview? {
        if (drafts.isEmpty()) return null
        val key = "$keyPrefix:${System.currentTimeMillis()}:${drafts.joinToString("|") { it.sourcePath }.hashCode()}"
        return runCatching {
            safeFileExecutor.createPendingAction(
                PendingActionCreateRequest(
                    actionType = actionType,
                    creator = creator,
                    items = drafts,
                    idempotencyKey = key
                )
            )
        }.getOrNull()
    }

    private fun fileDraft(file: FileCardData): PendingItemDraft {
        val entity = fileEntityCache[file.fileId] ?: entityByPathCache[file.physicalPath]
        return PendingItemDraft(
            fileId = file.fileId,
            sourcePath = file.physicalPath,
            targetPath = "${InSituPaths.RECYCLE_DIR_NAME}/${file.displayName}",
            conflictStrategy = ConflictStrategy.AUTO_RENAME,
            sizeBytes = entity?.sizeBytes ?: file.sizeBytes,
            mtimeMs = entity?.mtimeMs ?: file.mtimeMs,
            contentHash = entity?.contentHash,
            quickXxhash64 = entity?.quickXxhash64,
            protectLocked = file.isSelectionLocked
        )
    }

    override fun onDuplicateDedup(keepPath: String, recyclePaths: List<String>) {
        val drafts = recyclePaths.filter { it != keepPath }.mapNotNull { path ->
            _classifyState.value.allFiles.firstOrNull { it.physicalPath == path }?.let { fileDraft(it) }
        }
        scope.launch {
            val preview = createPending(PendingActionType.RECYCLE, ActionCreator.USER_MANUAL, drafts, "dedup")
            if (preview != null) _classifyState.update { it.copy(pendingAction = preview) }
        }
    }

    override fun onGeneratePendingPreview() {
        val cards = _classifyState.value.selectedFiles().filterNot { it.isSelectionLocked }
        val drafts = cards.map { fileDraft(it) }
        scope.launch {
            val preview = createPending(PendingActionType.RECYCLE, ActionCreator.USER_MANUAL, drafts, "classify_recycle")
            if (preview != null) _classifyState.update { it.copy(pendingAction = preview) }
        }
    }

    override fun onPendingConfirm() {
        val pending = _classifyState.value.pendingAction ?: return
        scope.launch {
            val outcome = try {
                safeFileExecutor.confirmAndExecute(pending.actionId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                InSituDiagLog.error(InSituDiagLog.TAG_APP, "confirm pending action failed", t)
                null
            }
            refreshAll()
            if (outcome != null && outcome.executedCount > 0) {
                classifyUndoActionId = pending.actionId.takeIf { outcome.undoable }
                classifySnackbarCounter += 1L
                val kind = when (pending.actionType) {
                    PendingActionType.MOVE, PendingActionType.RENAME -> UndoKind.MOVED
                    PendingActionType.RESTORE -> UndoKind.RESTORED
                    else -> UndoKind.RECYCLED
                }
                val removed = _classifyState.value.allFiles.filter { it.physicalPath in pending.items.map { item -> item.sourcePath }.toSet() }
                _classifyState.update { it.copy(
                    pendingAction = null,
                    selectionMode = false,
                    selectedFileIds = emptySet(),
                    lastRecycledFiles = removed,
                    snackbarCounter = classifySnackbarCounter,
                    snackbar = UndoSnackbarUi(classifySnackbarCounter, kind, outcome.executedCount)
                ) }
            } else {
                _classifyState.update { it.copy(pendingAction = null) }
            }
        }
    }

    override fun onPendingCancel() {
        val actionId = _classifyState.value.pendingAction?.actionId
        scope.launch {
            if (actionId != null) {
                try {
                    safeFileExecutor.cancelPendingAction(actionId)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    InSituDiagLog.warn(InSituDiagLog.TAG_APP, "cancel pending action failed", t)
                }
            }
            _classifyState.update { it.copy(pendingAction = null) }
        }
    }

    override fun onPendingDismiss() {
        _classifyState.update { it.copy(pendingAction = null) }
    }

    override fun onRelocateAction(feedback: RelocateFeedbackState, action: RelocateAction) {
        when (action) {
            RelocateAction.UPDATE_INDEX_AND_OPEN, RelocateAction.UPDATE_INDEX_ONLY -> {
                val found = feedback as? RelocateFeedbackState.Found
                scope.launch {
                    if (found != null) {
                        withContext(Dispatchers.IO) {
                            indexRepository.applyRelocateInTx(found.fileId, found.newPath, null, System.currentTimeMillis())
                        }
                        refreshAll()
                        if (action == RelocateAction.UPDATE_INDEX_AND_OPEN) {
                            _classifyState.value.allFiles.firstOrNull { it.fileId == found.fileId }?.let {
                                openOrShare(it, share = false)
                            }
                        }
                    }
                    _classifyState.update { it.copy(relocateFeedback = null) }
                }
            }
            RelocateAction.RESCAN, RelocateAction.REPARSE_AND_OPEN, RelocateAction.REAUTHORIZE -> {
                onImmediateRescan()
                _classifyState.update { it.copy(relocateFeedback = null) }
            }
            RelocateAction.REMOVE_FROM_INDEX -> {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        db.fileDao().updateState(feedback.fileId, FileState.MISSING.wire)
                    }
                    refreshAll()
                    _classifyState.update { it.copy(relocateFeedback = null) }
                }
            }
            else -> _classifyState.update { it.copy(relocateFeedback = null) }
        }
    }

    override fun onRelocateDismiss() {
        _classifyState.update { it.copy(relocateFeedback = null) }
    }

    override fun onSnackbarUndo() {
        val actionId = classifyUndoActionId ?: return
        scope.launch {
            val outcome = runCatching { safeFileExecutor.undo(actionId) }.getOrNull()
            classifyUndoActionId = null
            refreshAll()
            _classifyState.update { current ->
                current.copy(
                    snackbar = null,
                    lastRecycledFiles = emptyList(),
                    pendingAction = outcome?.takeIf { it.failedCount > 0 }?.let { current.pendingAction }
                )
            }
        }
    }

    override fun onSnackbarDismiss() {
        classifyUndoActionId = null
        _classifyState.update { it.copy(snackbar = null, lastRecycledFiles = emptyList()) }
    }

    override fun onDismissModEvidence() {
        _classifyState.update { it.copy(modEvidence = null) }
    }

    override fun onCorrectModCategory(fileId: String, target: VirtualCategory) {
        scope.launch {
            withContext(Dispatchers.IO) {
                val entity = db.fileDao().getById(fileId)
                    ?: entityByPathCache[fileId]?.let { db.fileDao().getById(it.fileId) ?: it }
                    ?: return@withContext
                val realFileId = entity.fileId
                val now = System.currentTimeMillis()
                val classification = db.classificationDao().getByFileId(realFileId)
                val updated = classification?.copy(
                    primaryCategory = target.wire,
                    manualOverride = true,
                    updatedAtMs = now
                ) ?: me.insitu.files.core.data.db.entities.VirtualClassificationEntity(
                    fileId = realFileId,
                    primaryCategory = target.wire,
                    manualOverride = true,
                    updatedAtMs = now
                )
                db.classificationDao().upsert(updated)
                if (target != VirtualCategory.MOD_RESOURCE) {
                    db.fileDao().updateFile(entity.copy(protectedFlag = false))
                }
            }
            refreshAll()
            _classifyState.update { it.copy(modEvidence = null) }
        }
    }

    override fun onUnlockModProtection(fileId: String) {
        scope.launch {
            withContext(Dispatchers.IO) {
                val entity = db.fileDao().getById(fileId)
                    ?: entityByPathCache[fileId]?.let { db.fileDao().getById(it.fileId) ?: it }
                val realFileId = entity?.fileId ?: fileId
                db.classificationDao().updateProtectionUnlocked(realFileId, true, System.currentTimeMillis())
                entity?.let { db.fileDao().updateFile(it.copy(protectedFlag = false)) }
            }
            refreshAll()
            _classifyState.update { it.copy(modEvidence = null) }
        }
    }

    override fun onArchiveDismiss() {
        _classifyState.update { it.copy(archivePreview = null) }
    }

    override fun onArchiveNextPreview() {
        val archive = _classifyState.value.archivePreview ?: return
        if (archive.isZipSlipRejected || archive.isTorrent) {
            _classifyState.update { it.copy(archivePreview = null) }
            return
        }
        val targetDir = archive.suggestedTargetDir
            ?: (archive.physicalPath.substringBeforeLast('/') + "/Extract_" + archive.archiveName.substringBeforeLast('.'))
        val entity = entityByPathCache[archive.physicalPath]
        val draft = PendingItemDraft(
            fileId = entity?.fileId,
            sourcePath = archive.physicalPath,
            targetPath = targetDir,
            conflictStrategy = ConflictStrategy.AUTO_RENAME,
            sizeBytes = entity?.sizeBytes ?: archive.archiveSizeBytes,
            mtimeMs = entity?.mtimeMs ?: 0L,
            contentHash = entity?.contentHash,
            quickXxhash64 = entity?.quickXxhash64
        )
        scope.launch {
            val preview = createPending(PendingActionType.EXTRACT_ZIP, ActionCreator.USER_MANUAL, listOf(draft), "extract")
            _classifyState.update { it.copy(archivePreview = null, pendingAction = preview) }
        }
    }

    override fun onArchiveSaveEntry(entry: ArchiveEntryUi) {
        val archive = _classifyState.value.archivePreview ?: return
        val targetDir = archive.suggestedTargetDir?.takeIf { it.isNotBlank() }
            ?: (archive.physicalPath.substringBeforeLast('/') + "/Extract_" + archive.archiveName.substringBeforeLast('.'))
        onConfirmArchiveExtract(archive, targetDir)
    }

    override fun onArchiveChooseTargetDir() {
        val archive = _classifyState.value.archivePreview ?: return
        _classifyState.update { it.copy(archiveTargetDialog = archive) }
    }

    override fun onDismissArchiveTargetDialog() {
        _classifyState.update { it.copy(archiveTargetDialog = null) }
    }

    override fun onConfirmArchiveExtract(archive: ArchivePreviewData, targetDir: String) {
        val dir = targetDir.trim().trimEnd('/')
        if (dir.isEmpty()) return
        val entity = entityByPathCache[archive.physicalPath]
        val draft = PendingItemDraft(
            fileId = entity?.fileId,
            sourcePath = archive.physicalPath,
            targetPath = dir,
            conflictStrategy = ConflictStrategy.AUTO_RENAME,
            sizeBytes = entity?.sizeBytes ?: archive.archiveSizeBytes,
            mtimeMs = entity?.mtimeMs ?: 0L,
            contentHash = entity?.contentHash,
            quickXxhash64 = entity?.quickXxhash64
        )
        _classifyState.update { it.copy(archiveTargetDialog = null, archivePreview = null) }
        scope.launch {
            val preview = createPending(
                PendingActionType.EXTRACT_ZIP,
                ActionCreator.USER_MANUAL,
                listOf(draft),
                "extract_target"
            )
            if (preview != null) _classifyState.update { it.copy(pendingAction = preview) }
        }
    }

    override fun onArchiveOpenExternalBt() {
        val archive = _classifyState.value.archivePreview ?: return
        val card = resolveCardForPreview(null, archive.physicalPath)
        if (card == null) {
            emitSnackbar("未能定位该文件，请重新扫描后重试")
            return
        }
        openOrShare(card, share = false)
    }

    override fun onArchiveOpenModEvidence() {
        val archive = _classifyState.value.archivePreview ?: return
        val evidence = archive.modEvidence ?: return
        val realFileId = entityByPathCache[archive.physicalPath]?.fileId ?: archive.physicalPath
        _classifyState.update { it.copy(
            archivePreview = null,
            modEvidence = ModEvidenceUi(
                fileId = realFileId,
                displayName = archive.archiveName,
                physicalPath = archive.physicalPath,
                evidence = evidence
            )
        ) }
    }

    override fun onArchiveOpenWithOtherApp() {
        val archive = _classifyState.value.archivePreview ?: return
        val card = resolveCardForPreview(null, archive.physicalPath)
        if (card == null) {
            emitSnackbar("未能定位该文件，请重新扫描后重试")
            return
        }
        _classifyState.update { it.copy(archivePreview = null) }
        openOrShare(card, share = false)
    }

    override fun onApkDismiss() {
        _classifyState.update { it.copy(apkCompare = null) }
    }

    override fun onApkOpenInstaller() {
        val apk = _classifyState.value.apkCompare ?: return
        val card = resolveCardForPreview(null, apk.physicalPath)
        if (card == null) {
            emitSnackbar("未能定位该文件，请重新扫描后重试")
            return
        }
        _classifyState.update { it.copy(apkCompare = null) }
        openOrShare(card, share = false)
    }

    override fun onApkSendToCleanPreview() {
        val apk = _classifyState.value.apkCompare ?: return
        val card = resolveCardForPreview(null, apk.physicalPath)
        if (card == null) {
            emitSnackbar("未能定位该文件，请重新扫描后重试")
            return
        }
        _classifyState.update { it.copy(apkCompare = null) }
        scope.launch {
            val preview = createPending(PendingActionType.RECYCLE, ActionCreator.USER_MANUAL, listOf(fileDraft(card)), "apk_recycle")
            if (preview != null) _classifyState.update { it.copy(pendingAction = preview) }
        }
    }

    override fun onApkOpenGovernPermission() {
        _classifyState.update { it.copy(apkCompare = null) }
        onOpenSettingsRequested?.invoke()
    }

    // ------------------------------------------------------------------
    // 清理页动作
    // ------------------------------------------------------------------

    fun onCleanTabSelect(tab: me.insitu.files.feature.clean.CleanTab) {
        clearCheckupCache()
        cachedAppStorageSnapshot = null
        cachedAppStorageAtMs = 0L
        _cleanState.update { it.copy(activeTab = tab) }
        scope.launch {
            val aggregates = withContext(Dispatchers.IO) {
                runCatching { db.classificationDao().aggregateByPrimaryCategory() }.getOrDefault(emptyList())
            }
            val snapshot = loadAppStorageSnapshot()
            _cleanState.update { current ->
                current.copy(storage = buildStorageOverview(aggregates, current.lastScanAtMs, snapshot))
            }
        }
    }

    fun onCleanRuleToggle(kind: CleanRuleKind, selected: Boolean) {
        _cleanState.update { it.copy(
            rules = _cleanState.value.rules.map { if (it.kind == kind) it.copy(selected = selected) else it }
        ) }
    }

    fun onCleanStaleThresholdChange(days: Int) {
        val clamped = days.coerceIn(MIN_STALE_DAYS, MAX_STALE_DAYS)
        scope.launch {
            val cutoff = System.currentTimeMillis() - clamped.toLong() * DAY_MS
            val files = staleFragmentCandidates(cutoff)
            _cleanState.update { it.copy(
                staleFragmentThresholdDays = clamped,
                rules = _cleanState.value.rules.map { rule ->
                    if (rule.kind == CleanRuleKind.STALE_DOWNLOAD_FRAGMENTS)
                        rule.copy(thresholdDays = clamped, files = files)
                    else rule
                }
            ) }
        }
    }

    fun onCleanGeneratePendingPreview() {
        val selected = _cleanState.value.selectedRules
        if (selected.isEmpty()) return
        val dedup = LinkedHashMap<String, PendingItemDraft>()
        selected.forEach { rule ->
            rule.files.filterNot { it.isProtected }.forEach { candidate ->
                dedup.putIfAbsent(candidate.physicalPath, candidate.toDraft())
            }
        }
        val drafts = dedup.values.toList()
        if (drafts.isEmpty()) {
            showToast(R.string.failure_queue_empty)
            return
        }
        val onlyResidual = selected.all { it.kind == CleanRuleKind.STALE_DOWNLOAD_FRAGMENTS }
        scope.launch {
            val preview = createPending(
                actionType = if (onlyResidual) PendingActionType.RESIDUAL_CLEAN else PendingActionType.RECYCLE,
                creator = ActionCreator.CLEAN_RULE,
                drafts = drafts,
                keyPrefix = "clean_rule"
            )
            if (preview != null) _cleanState.update { it.copy(pendingAction = preview) }
        }
    }

    private fun CleanCandidateFile.toDraft(): PendingItemDraft {
        val entity = entityByPathCache[physicalPath]
        return PendingItemDraft(
            fileId = entity?.fileId,
            sourcePath = physicalPath,
            targetPath = "${InSituPaths.RECYCLE_DIR_NAME}/${displayName}",
            conflictStrategy = ConflictStrategy.AUTO_RENAME,
            sizeBytes = entity?.sizeBytes ?: sizeBytes,
            mtimeMs = entity?.mtimeMs ?: mtimeMs,
            contentHash = entity?.contentHash,
            quickXxhash64 = entity?.quickXxhash64,
            protectLocked = isProtected
        )
    }

    fun onCleanPendingConfirm() {
        val pending = _cleanState.value.pendingAction ?: return
        scope.launch {
            val outcome = if (cleanUndoMode) {
                val targetId = cleanUndoActionId ?: return@launch
                cleanUndoMode = false
                cleanUndoActionId = null
                try {
                    safeFileExecutor.undo(targetId)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    InSituDiagLog.error(InSituDiagLog.TAG_APP, "clean undo failed", t)
                    null
                }
            } else {
                try {
                    safeFileExecutor.confirmAndExecute(pending.actionId)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    InSituDiagLog.error(InSituDiagLog.TAG_APP, "confirm clean pending action failed", t)
                    null
                }
            }
            refreshAll()
            if (outcome == null) {
                _cleanState.update { it.copy(pendingAction = null, undoSnapshot = null) }
                return@launch
            }
            cleanSnackbarCounter += 1L
            val kind = when (pending.actionType) {
                PendingActionType.PURGE_RECYCLE -> CleanSnackbarKind.PURGED
                PendingActionType.RESTORE -> CleanSnackbarKind.RESTORED
                PendingActionType.UNDO -> CleanSnackbarKind.UNDONE
                else -> CleanSnackbarKind.RECYCLED
            }
            _cleanState.update { previous ->
                previous.copy(
                    pendingAction = null,
                    rules = if (kind == CleanSnackbarKind.RECYCLED) previous.rules.map { it.copy(selected = false) } else previous.rules,
                    snackbarCounter = cleanSnackbarCounter,
                    snackbar = CleanSnackbarUi(
                        id = cleanSnackbarCounter,
                        kind = kind,
                        count = outcome.executedCount,
                        canUndo = outcome.undoable
                    ),
                    undoSnapshot = if (outcome.undoable) me.insitu.files.feature.clean.CleanUndoSnapshot(
                        previous.recycleBin, previous.auditLogs
                    ) else null
                )
            }
            cleanUndoActionId = pending.actionId.takeIf { outcome.undoable && !cleanUndoMode }
        }
    }

    fun onCleanPendingCancel() {
        val actionId = _cleanState.value.pendingAction?.actionId
        scope.launch {
            if (actionId != null && !cleanUndoMode) runCatching { safeFileExecutor.cancelPendingAction(actionId) }
            cleanUndoMode = false
            cleanUndoActionId = null
            _cleanState.update { it.copy(pendingAction = null) }
        }
    }

    fun onCleanPendingDismiss() {
        cleanUndoMode = false
        _cleanState.update { it.copy(pendingAction = null) }
    }

    fun onCleanRestoreEntry(entryId: String) {
        val entry = _cleanState.value.recycleBin.firstOrNull { it.entryId == entryId } ?: return
        val draft = PendingItemDraft(
            fileId = entry.fileId,
            sourcePath = entry.recyclePath,
            targetPath = entry.originalPath,
            conflictStrategy = ConflictStrategy.AUTO_RENAME,
            sizeBytes = entry.sizeBytes,
            mtimeMs = 0L
        )
        scope.launch {
            val preview = createPending(PendingActionType.RESTORE, ActionCreator.USER_MANUAL, listOf(draft), "clean_restore")
            if (preview != null) _cleanState.update { it.copy(pendingAction = preview) }
        }
    }

    fun onCleanRequestPurge(entryId: String) {
        val entry = _cleanState.value.recycleBin.firstOrNull { it.entryId == entryId } ?: return
        _cleanState.update { it.copy(purgeConfirmEntry = entry, purgeConfirmChecked = false) }
    }

    fun onCleanPurgeConfirmCheckedChange(checked: Boolean) {
        _cleanState.update { it.copy(purgeConfirmChecked = checked) }
    }

    fun onCleanDismissPurgeConfirm() {
        _cleanState.update { it.copy(purgeConfirmEntry = null, purgeConfirmChecked = false) }
    }

    fun onCleanConfirmPurgeSecond(entryId: String) {
        val entry = _cleanState.value.recycleBin.firstOrNull { it.entryId == entryId } ?: return
        if (!_cleanState.value.purgeConfirmChecked) return
        val draft = PendingItemDraft(
            fileId = entry.fileId,
            sourcePath = entry.recyclePath,
            conflictStrategy = ConflictStrategy.SKIP,
            sizeBytes = entry.sizeBytes,
            mtimeMs = 0L
        )
        scope.launch {
            val preview = createPending(PendingActionType.PURGE_RECYCLE, ActionCreator.USER_MANUAL, listOf(draft), "clean_purge")
            _cleanState.update { it.copy(
                purgeConfirmEntry = null,
                purgeConfirmChecked = false,
                pendingAction = preview
            ) }
        }
    }

    fun onCleanAuditUndo(logId: String) {
        val entry = _cleanState.value.auditLogs.firstOrNull { it.logId == logId } ?: return
        if (!entry.isUndoable(System.currentTimeMillis())) return
        scope.launch {
            val pending = withContext(Dispatchers.IO) {
                pendingStore.listAll().firstOrNull { it.action.actionId == logId }
            } ?: return@launch
            if (pending.action.state != me.insitu.files.core.domain.model.PendingActionState.DONE &&
                pending.action.state != me.insitu.files.core.domain.model.PendingActionState.PARTIAL_FAILED
            ) return@launch
            val recycleById = withContext(Dispatchers.IO) {
                recycleStore.listInBin().associateBy { it.recycleId }
            }
            val items = pending.itemReports.mapNotNull { report ->
                val rc = report.recycleId?.let { recycleById[it] } ?: return@mapNotNull null
                me.insitu.files.core.domain.exec.PendingPreviewItem(
                    itemId = report.itemId,
                    fileId = report.fileId,
                    displayName = rc.originalPath.substringAfterLast('/'),
                    sourcePath = rc.trashPath,
                    targetPath = rc.originalPath,
                    sizeBytes = rc.sizeBytes,
                    conflictStrategy = ConflictStrategy.AUTO_RENAME,
                    selectable = true,
                    lockedReason = null,
                    sensitiveFlag = false
                )
            }
            if (items.isEmpty()) return@launch
            val now = System.currentTimeMillis()
            cleanUndoMode = true
            cleanUndoActionId = logId
            _cleanState.update { it.copy(
                pendingAction = PendingActionPreview(
                    actionId = "undo_preview_$logId",
                    actionType = PendingActionType.UNDO,
                    creator = ActionCreator.USER_MANUAL,
                    state = "PENDING",
                    title = pending.action.actionType.name,
                    canExecute = true,
                    disableReason = null,
                    totalCount = items.size,
                    totalBytes = items.sumOf { it.sizeBytes },
                    estimatedReleasableBytes = 0L,
                    createdAtMs = now,
                    expiresAtMs = now + InSituPaths.PENDING_TTL_MS,
                    reversibilityNote = "",
                    crossVolumeWarning = null,
                    items = items
                )
            ) }
        }
    }

    fun onCleanSnackbarUndo() {
        val actionId = cleanUndoActionId
        val snapshot = _cleanState.value.undoSnapshot
        if (actionId == null || snapshot == null || _cleanState.value.snackbar?.canUndo != true) {
            _cleanState.update { it.copy(snackbar = null, undoSnapshot = null) }
            return
        }
        scope.launch {
            try {
                safeFileExecutor.undo(actionId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                InSituDiagLog.error(InSituDiagLog.TAG_APP, "clean snackbar undo failed", t)
            }
            cleanUndoActionId = null
            refreshAll()
            cleanSnackbarCounter += 1L
            _cleanState.update { it.copy(
                snackbar = CleanSnackbarUi(cleanSnackbarCounter, CleanSnackbarKind.UNDONE, snapshot.recycleBin.size),
                undoSnapshot = null
            ) }
        }
    }

    fun onCleanSnackbarDismiss() {
        cleanUndoActionId = null
        _cleanState.update { it.copy(snackbar = null, undoSnapshot = null) }
    }

    override fun onRetryFailed() {
        onImmediateRescan()
    }

    // ------------------------------------------------------------------
    // 仅导航/说明类动作：M1 不弹窗、不联网、不越权
    // ------------------------------------------------------------------

    override fun onOpenPhysicalBrowser() = requestStorageGate(PendingStorageAction.OPEN_PHYSICAL_BROWSER)
    override fun onOpenInbox() = onOpenInboxAndFavorites()

    // ------------------------------------------------------------------
    // v0.2 自定义虚拟分类、7 大基础分类、收件箱+收藏统一视图与关联文件
    // ------------------------------------------------------------------

    override fun onOpenInboxAndFavorites() {
        categoryJob?.cancel()
        _classifyState.update { it.copy(
            isInboxAndFavoritesActive = true,
            activeCategory = null,
            activeBaseCategory = null,
            activeCustomCategoryPath = null,
            activeSourceFilter = SourceFilter.ALL,
            activeNetdiskFilter = null,
            detailQuery = "",
            query = "",
            detailFilter = DetailFilter.ALL,
            selectionMode = false,
            selectedFileIds = emptySet()
        ) }
        categoryJob = scope.launch {
            val cards = loadInboxFavCards()
            if (_classifyState.value.isInboxAndFavoritesActive) {
                _classifyState.update { it.copy(allFiles = cards) }
            }
        }
    }

    override fun onBaseCategorySelect(tab: BaseCategoryTab) {
        categoryJob?.cancel()
        _classifyState.update { it.copy(
            activeBaseCategory = tab,
            activeCategory = null,
            activeCustomCategoryPath = null,
            isInboxAndFavoritesActive = false,
            activeSourceFilter = SourceFilter.ALL,
            activeNetdiskFilter = null,
            detailQuery = "",
            query = "",
            detailFilter = DetailFilter.ALL,
            selectionMode = false,
            selectedFileIds = emptySet()
        ) }
        categoryJob = scope.launch {
            val cards = loadBaseCategoryCards(tab)
            if (_classifyState.value.activeBaseCategory == tab) {
                _classifyState.update { it.copy(allFiles = cards) }
            }
        }
    }

    override fun onCustomCategorySelect(categoryPath: String?) {
        val normalized = categoryPath?.let { CustomCategoryNode.normalizePath(it) }.orEmpty()
        if (normalized.isEmpty()) {
            _classifyState.update { it.copy(activeCustomCategoryPath = null) }
            return
        }
        categoryJob?.cancel()
        _classifyState.update { it.copy(
            activeCustomCategoryPath = normalized,
            activeCategory = null,
            activeBaseCategory = null,
            isInboxAndFavoritesActive = false,
            detailQuery = "",
            selectionMode = false,
            selectedFileIds = emptySet()
        ) }
        categoryJob = scope.launch {
            val cards = loadCustomCategoryCards(normalized)
            _classifyState.update { state ->
                if (state.activeCustomCategoryPath == normalized) {
                    state.copy(
                        customCategoryFiles = state.customCategoryFiles + (normalized to cards)
                    )
                } else state
            }
        }
    }

    override fun onCreateCustomCategory(categoryPath: String, memoryHint: String?) {
        val normalized = CustomCategoryNode.normalizePath(categoryPath)
        if (normalized.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val created = runCatching {
                customCategoryService.createCategory(
                    rawPath = normalized,
                    memoryHint = memoryHint.orEmpty(),
                    createdBy = CustomCategoryNode.CREATED_BY_USER
                )
            }.getOrNull()
            if (created != null) {
                // 新建顶层分类时回到根目录，确保新分类磁贴立即可见而非被隐藏在子目录内。
                _classifyState.update { it.copy(activeCustomCategoryPath = created.parentPath) }
            }
            refreshCustomCategoryState(reloadActiveView = true)
            if (created != null) {
                emitSnackbar(context.getString(R.string.custom_category_created, created.categoryPath))
            }
        }
    }

    /** 仅删除逻辑分类节点与绑定关系，物理文件保持原位。 */
    fun onDeleteCustomCategory(path: String) {
        val normalized = CustomCategoryNode.normalizePath(path)
        if (normalized.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            runCatching { customCategoryService.deleteCategory(normalized) }
            _classifyState.update { state ->
                val active = state.activeCustomCategoryPath
                state.copy(
                    activeCustomCategoryPath = if (active == normalized || active?.startsWith("$normalized/") == true) null else active,
                    customCategoryFiles = state.customCategoryFiles.filterKeys { key ->
                        key != normalized && !key.startsWith("$normalized/")
                    }
                )
            }
            refreshCustomCategoryState(reloadActiveView = true)
            emitSnackbar(context.getString(R.string.custom_category_deleted, normalized))
        }
    }

    override fun onDeleteCustomCategoryAction(categoryPath: String) {
        onDeleteCustomCategory(categoryPath)
    }

    override fun onUpdateCustomCategoryHint(categoryPath: String, memoryHint: String) {
        val normalized = CustomCategoryNode.normalizePath(categoryPath)
        if (normalized.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val ok = runCatching {
                customCategoryService.createCategory(
                    categoryPath = normalized,
                    memoryHint = memoryHint.trim()
                )
            }.getOrDefault(false)
            refreshCustomCategoryState(reloadActiveView = false)
            if (ok) {
                emitSnackbar("已更新「$normalized」的记忆提示")
            }
        }
    }

    override fun onSmartMatchCustomCategory(categoryPath: String) {
        val normalized = CustomCategoryNode.normalizePath(categoryPath)
        if (normalized.isEmpty()) return
        emitSnackbar(context.getString(R.string.custom_cluster_analyzing))
        scope.launch(Dispatchers.IO) {
            val report = runCatching {
                customCategoryService.runPrecisionUserCategoryIndexing(
                    targetCategoryPath = normalized,
                    extraIntent = ""
                )
            }.getOrNull()
            _classifyState.update { it.copy(activeCustomCategoryPath = normalized) }
            refreshCustomCategoryState(reloadActiveView = true)
            emitSnackbar(report?.message ?: "精准归类失败，请重试。")
        }
    }

    override fun onAssignCustomCategory(file: FileCardData, categoryPath: String, memoryNote: String?) {
        onAssignCustomCategory(file.fileId, categoryPath, memoryNote)
    }

    fun onAssignCustomCategory(fileId: String, categoryPath: String, memoryNote: String? = null) {
        assignCustomCategoryById(fileId, categoryPath, memoryNote)
    }

    private fun assignCustomCategoryById(fileId: String, categoryPath: String, memoryNote: String?) {
        val normalized = CustomCategoryNode.normalizePath(categoryPath)
        if (fileId.isBlank() || normalized.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val ok = runCatching {
                customCategoryService.assignFileToCategory(
                    fileId = fileId,
                    rawPath = normalized,
                    memoryNote = memoryNote.orEmpty()
                )
            }.getOrDefault(false)
            refreshCustomCategoryState(reloadActiveView = true)
            if (ok) {
                emitSnackbar(context.getString(R.string.custom_category_assigned, normalized))
            } else {
                showToast(R.string.custom_category_assign_failed)
            }
        }
    }

    override fun onAiClusterRequest(intent: String?) {
        emitSnackbar(context.getString(R.string.custom_cluster_analyzing))
        scope.launch(Dispatchers.IO) {
            val effectiveIntent = intent?.trim()?.takeIf { it.isNotEmpty() } ?: "按用途与主题智能归类"
            val targetPath = extractPrecisionTargetPath(effectiveIntent)
            val report = runCatching {
                customCategoryService.runPrecisionUserCategoryIndexing(
                    targetCategoryPath = targetPath.orEmpty(),
                    extraIntent = effectiveIntent
                )
            }.getOrNull()
            _classifyState.update { it.copy(activeCustomCategoryPath = targetPath) }
            refreshCustomCategoryState(reloadActiveView = true)
            emitSnackbar(report?.message ?: "精准归类失败，请重试。")
        }
    }

    private suspend fun extractPrecisionTargetPath(intent: String): String? {
        val tokens = Regex("「([^」]+)」").findAll(intent).map { it.groupValues[1] }.toList()
        if (tokens.isEmpty()) return null
        val nodes = runCatching { customCategoryService.listAllCategories() }.getOrDefault(emptyList())
        for (token in tokens) {
            val normalized = CustomCategoryNode.normalizePath(token)
            val exact = nodes.firstOrNull { it.categoryPath.equals(normalized, ignoreCase = true) }
            if (exact != null) return exact.categoryPath
            val byName = nodes.firstOrNull { it.displayName.equals(token.trim(), ignoreCase = true) }
            if (byName != null) return byName.categoryPath
        }
        return null
    }

    fun onTriggerAiClustering(intent: String? = null) = onAiClusterRequest(intent)

    override fun onAcceptSuggestion(suggestionId: String) {
        val pair = resolveSuggestionPair(suggestionId) ?: return
        scope.launch(Dispatchers.IO) {
            try {
                customCategoryService.acceptSuggestion(pair.first, pair.second)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                InSituDiagLog.warn(InSituDiagLog.TAG_APP, "accept suggestion failed", t)
            }
            refreshCustomCategoryState(reloadActiveView = true)
        }
    }

    fun onAcceptSuggestion(fileId: String, categoryPath: String) {
        scope.launch(Dispatchers.IO) {
            try {
                customCategoryService.acceptSuggestion(fileId, categoryPath)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                InSituDiagLog.warn(InSituDiagLog.TAG_APP, "accept suggestion failed", t)
            }
            refreshCustomCategoryState(reloadActiveView = true)
        }
    }

    override fun onRejectSuggestion(suggestionId: String) {
        val pair = resolveSuggestionPair(suggestionId) ?: return
        scope.launch(Dispatchers.IO) {
            try {
                customCategoryService.rejectSuggestion(pair.first, pair.second)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                InSituDiagLog.warn(InSituDiagLog.TAG_APP, "reject suggestion failed", t)
            }
            refreshCustomCategoryState(reloadActiveView = true)
        }
    }

    fun onRejectSuggestion(fileId: String, categoryPath: String) {
        scope.launch(Dispatchers.IO) {
            try {
                customCategoryService.rejectSuggestion(fileId, categoryPath)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                InSituDiagLog.warn(InSituDiagLog.TAG_APP, "reject suggestion failed", t)
            }
            refreshCustomCategoryState(reloadActiveView = true)
        }
    }

    override fun onAcceptAllSuggestions() {
        scope.launch(Dispatchers.IO) {
            val count = try {
                customCategoryService.acceptAllSuggestions()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                InSituDiagLog.warn(InSituDiagLog.TAG_APP, "accept all suggestions failed", t)
                0
            }
            refreshCustomCategoryState(reloadActiveView = true)
            // MainActivity 的 SnackbarDuration.Long 约 3.5s 展示时长。
            emitSnackbar(context.getString(R.string.custom_suggestions_accepted, count))
        }
    }

    override fun onRejectAllSuggestions() {
        scope.launch(Dispatchers.IO) {
            val count = try {
                customCategoryService.rejectAllSuggestions()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                InSituDiagLog.warn(InSituDiagLog.TAG_APP, "reject all suggestions failed", t)
                0
            }
            refreshCustomCategoryState(reloadActiveView = true)
            emitSnackbar(context.getString(R.string.custom_suggestions_rejected, count))
        }
    }

    override fun onToggleFavorite(fileId: String) {
        if (fileId.isBlank()) return
        scope.launch(Dispatchers.IO) {
            val entity = runCatching { db.fileDao().getById(fileId) }.getOrNull() ?: return@launch
            val newFavorite = !entity.isFavorite
            runCatching { db.fileDao().setFavorite(fileId, newFavorite) }
            cacheEntities(listOf(entity.copy(isFavorite = newFavorite)))
            val count = runCatching { db.fileDao().countInboxOrFavorites() }.getOrDefault(
                _classifyState.value.inboxAndFavoritesCount
            )
            baseAllFiles = baseAllFiles.map { card ->
                if (card.fileId == fileId) card.copy(isFavorite = newFavorite) else card
            }
            _classifyState.update { current ->
                current.copy(
                    inboxAndFavoritesCount = count,
                    allFiles = current.allFiles.map { card ->
                        if (card.fileId == fileId) card.copy(isFavorite = newFavorite) else card
                    },
                    customCategoryFiles = current.customCategoryFiles.mapValues { (_, cards) ->
                        cards.map { card -> if (card.fileId == fileId) card.copy(isFavorite = newFavorite) else card }
                    },
                    activeFileRelatedItems = current.activeFileRelatedItems.map { card ->
                        if (card.fileId == fileId) card.copy(isFavorite = newFavorite) else card
                    }
                )
            }
            if (_classifyState.value.isInboxAndFavoritesActive) {
                val inboxCards = loadInboxFavCards()
                _classifyState.update { current ->
                    if (current.isInboxAndFavoritesActive) current.copy(allFiles = inboxCards) else current
                }
            }
        }
    }

    /** 供 M2 对话工具执行后刷新自定义分类树、建议与当前分类视图。 */
    fun refreshCustomCategoriesFromAi() {
        scope.launch(Dispatchers.IO) {
            runCatching { refreshCustomCategoryState(reloadActiveView = true) }
        }
    }

    fun onCleanViewFindingList(kind: CleanFindingKind) {
        scope.launch(Dispatchers.IO) {
            ensureCheckupCache()
            val files = when (kind) {
                CleanFindingKind.DUPLICATE_FILES,
                CleanFindingKind.LARGE_FILES,
                CleanFindingKind.STALE_DOWNLOAD_FRAGMENTS -> {
                    val ruleKind = when (kind) {
                        CleanFindingKind.DUPLICATE_FILES -> CleanRuleKind.DUPLICATE_FILES
                        CleanFindingKind.LARGE_FILES -> CleanRuleKind.LARGE_FILES
                        else -> CleanRuleKind.STALE_DOWNLOAD_FRAGMENTS
                    }
                    _cleanState.value.rules.firstOrNull { it.kind == ruleKind }
                        ?.files.orEmpty()
                        .sortedByDescending { it.sizeBytes }
                }
                CleanFindingKind.UNINSTALL_RESIDUAL -> {
                    val rows = cachedResiduals.orEmpty().filter { !it.protectedFlag }
                    rows.map { row ->
                        val entity = entityByPathCache[row.path]
                        val displayName = row.path.substringAfterLast('/').ifBlank { row.path }
                        CleanCandidateFile(
                            fileId = entity?.fileId ?: row.candidateId,
                            displayName = displayName,
                            physicalPath = row.path,
                            sizeBytes = entity?.sizeBytes ?: row.sizeBytes,
                            mtimeMs = entity?.mtimeMs ?: row.lastScannedAtMs,
                            isProtected = row.protectedFlag || row.hasUserAssets
                        )
                    }.sortedByDescending { it.sizeBytes }
                }
            }
            if (files.isEmpty()) {
                emitSnackbar(context.getString(me.insitu.files.feature.clean.R.string.insitu_clean_finding_detail_empty))
                return@launch
            }
            _cleanState.update { it.copy(activeFindingDetail = CleanFindingDetailUi(kind, files)) }
        }
    }

    fun onCleanDismissFindingDetail() {
        _cleanState.update { it.copy(activeFindingDetail = null) }
    }

    fun onCleanOpenFindingFile(file: CleanCandidateFile) {
        val card = resolveCardForPreview(file.fileId, file.physicalPath) ?: run {
            emitSnackbar(context.getString(R.string.preview_open_failed))
            return
        }
        openOrShare(card, share = false)
    }

    fun onCleanRecycleFindingFiles(kind: CleanFindingKind, files: List<CleanCandidateFile>) {
        val drafts = files.filterNot { it.isProtected }.map { it.toDraft() }
        if (drafts.isEmpty()) return
        val actionType = if (
            kind == CleanFindingKind.STALE_DOWNLOAD_FRAGMENTS ||
            kind == CleanFindingKind.UNINSTALL_RESIDUAL
        ) {
            PendingActionType.RESIDUAL_CLEAN
        } else {
            PendingActionType.RECYCLE
        }
        scope.launch {
            val preview = createPending(
                actionType = actionType,
                creator = ActionCreator.CLEAN_RULE,
                drafts = drafts,
                keyPrefix = "clean_finding_${kind.name.lowercase()}"
            )
            _cleanState.update { it.copy(activeFindingDetail = null) }
            if (preview != null) {
                _cleanState.update { it.copy(pendingAction = preview) }
            } else {
                showToast(R.string.residual_preview_empty)
            }
        }
    }

    private suspend fun loadInboxFavCards(): List<FileCardData> {
        val entities = withContext(Dispatchers.IO) {
            runCatching { db.fileDao().listInboxOrFavorites(MAX_CATEGORY_FILES, 0) }.getOrDefault(emptyList())
        }
        return entitiesToCards(entities)
    }

    private suspend fun loadBaseCategoryCards(tab: BaseCategoryTab): List<FileCardData> {
        val entities = withContext(Dispatchers.IO) {
            val merged = LinkedHashMap<String, FileEntity>()
            for (category in tab.categories) {
                val rows = runCatching {
                    db.fileDao().listVisibleByCategory(category.name.lowercase(), MAX_CATEGORY_FILES, 0)
                }.getOrDefault(emptyList())
                for (row in rows) merged[row.fileId] = row
            }
            merged.values.sortedByDescending { it.mtimeMs }
        }
        return entitiesToCards(entities)
    }

    private suspend fun loadCustomCategoryCards(path: String): List<FileCardData> {
        val entities = withContext(Dispatchers.IO) {
            val ids = runCatching { customCategoryService.listFileIdsInCategory(path, includeDescendants = true) }
                .getOrDefault(emptyList())
            if (ids.isEmpty()) emptyList()
            else runCatching {
                ids.distinct().chunked(500).flatMap { db.fileDao().listByIds(it) }
            }.getOrDefault(emptyList())
                .sortedByDescending { it.mtimeMs }
        }
        return entitiesToCards(entities)
    }

    private suspend fun entitiesToCards(entities: List<FileEntity>): List<FileCardData> = withContext(Dispatchers.IO) {
        cacheEntities(entities)
        val classifications = if (entities.isEmpty()) emptyMap() else runCatching {
            entities.map { it.fileId }.distinct().chunked(500)
                .flatMap { db.classificationDao().listByFileIds(it) }
                .associateBy { it.fileId }
        }.getOrDefault(emptyMap())
        val acceptedPaths = queryAcceptedPathsByFile()
        entities.map { entity ->
            val record = entity.toDomainRecord()
            val categoryHint = classifications[entity.fileId]?.primaryCategory?.let {
                VirtualCategoryWire.fromWire(it)
            } ?: categoryForExtension(entity.extension)
            val badges = buildProtectionBadges(record)
            record.toFileCardData(
                protectionBadges = badges,
                availActions = defaultActionsFor(record).let { actions ->
                    val result = LinkedHashSet(actions)
                    if (ProtectionBadge.MOD_PROTECTION in badges || categoryHint == VirtualCategory.MOD_RESOURCE) {
                        result.add(FileAction.VIEW_PROTECTION_EVIDENCE)
                    }
                    result
                }
            ).copy(
                categoryHint = categoryHint,
                mimeType = displayMimeType(entity.displayName, entity.mimeType),
                protectReason = entity.protectReason,
                lastIndexedAtMs = entity.lastSeenAtMs,
                customCategoryPaths = acceptedPaths[entity.fileId].orEmpty()
            )
        }
    }

    private suspend fun queryAcceptedPathsByFile(): Map<String, List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            db.useReaderConnection { transactor ->
                transactor.usePrepared(
                    "SELECT file_id, category_path FROM file_custom_categories WHERE status = 'ACCEPTED'"
                ) { stmt ->
                    val acc = HashMap<String, MutableList<String>>()
                    while (stmt.step()) {
                        val fid = stmt.getText(0).orEmpty()
                        val path = stmt.getText(1).orEmpty()
                        if (fid.isNotEmpty() && path.isNotEmpty()) {
                            acc.getOrPut(fid) { ArrayList() }.add(path)
                        }
                    }
                    acc.mapValues { (_, paths) -> paths.distinct() }
                }
            }
        }.getOrDefault(emptyMap())
    }

    internal suspend fun refreshCustomCategoryState(reloadActiveView: Boolean) = withContext(Dispatchers.IO) {
        val nodes = runCatching { customCategoryService.listAllCategories() }.getOrDefault(emptyList())
        val categoriesUi = nodes.map { node ->
            CustomCategoryUi(
                categoryPath = node.categoryPath,
                parentPath = node.parentPath,
                displayName = node.displayName,
                memoryHint = node.memoryHint.ifBlank { null },
                fileCount = node.fileCount,
                isAiSuggested = node.createdBy.uppercase() != CustomCategoryNode.CREATED_BY_USER
            )
        }
        val inboxFavCount = runCatching { db.fileDao().countInboxOrFavorites() }.getOrDefault(0)
        _classifyState.update { state ->
            state.copy(
                customCategories = categoriesUi,
                pendingSuggestions = emptyList(),
                inboxAndFavoritesCount = inboxFavCount
            )
        }
        if (!reloadActiveView) return@withContext

        val activeCustom = _classifyState.value.activeCustomCategoryPath
        if (activeCustom != null) {
            val cards = loadCustomCategoryCards(activeCustom)
            _classifyState.update { state ->
                state.copy(customCategoryFiles = state.customCategoryFiles + (activeCustom to cards))
            }
        }
        val state = _classifyState.value
        val activeBase = state.activeBaseCategory
        when {
            state.isInboxAndFavoritesActive -> {
                val cards = loadInboxFavCards()
                _classifyState.update { current ->
                    if (current.isInboxAndFavoritesActive) current.copy(allFiles = cards) else current
                }
            }
            activeBase != null -> {
                val cards = loadBaseCategoryCards(activeBase)
                _classifyState.update { current ->
                    if (current.activeBaseCategory == activeBase) current.copy(allFiles = cards) else current
                }
            }
            else -> {
                val accepted = queryAcceptedPathsByFile()
                baseAllFiles = baseAllFiles.map { card ->
                    card.copy(customCategoryPaths = accepted[card.fileId].orEmpty())
                }
                _classifyState.update { current ->
                    if (current.activeBaseCategory == null && !current.isInboxAndFavoritesActive) {
                        current.copy(
                            allFiles = current.allFiles.map { card ->
                                card.copy(customCategoryPaths = accepted[card.fileId].orEmpty())
                            }
                        )
                    } else {
                        current
                    }
                }
            }
        }
    }

    private fun loadRelatedItemsFor(fileId: String) {
        if (fileId.isBlank()) return
        scope.launch {
            val cards = withContext(Dispatchers.IO) {
                val briefs = runCatching { customCategoryService.listRelatedFiles(fileId, 3) }
                    .getOrDefault(emptyList())
                if (briefs.isEmpty()) emptyList()
                else {
                    val order = briefs.mapIndexed { index, brief -> brief.fileId to index }.toMap()
                    val entities = runCatching {
                        briefs.map { it.fileId }.distinct().chunked(500)
                            .flatMap { db.fileDao().listByIds(it) }
                    }.getOrDefault(emptyList())
                    entitiesToCards(entities)
                        .sortedBy { order[it.fileId] ?: Int.MAX_VALUE }
                        .take(3)
                }
            }
            _classifyState.update { it.copy(activeFileRelatedItems = cards) }
        }
    }

    private fun resolveSuggestionPair(suggestionId: String): Pair<String, String>? {
        val idx = suggestionId.indexOf(SUGGESTION_ID_SEPARATOR)
        if (idx <= 0) return null
        val fileId = suggestionId.substring(0, idx)
        val path = suggestionId.substring(idx + SUGGESTION_ID_SEPARATOR.length)
        return if (fileId.isNotBlank() && path.isNotBlank()) Pair(fileId, path) else null
    }

    override fun onShareToInboxInfo() = showToast(R.string.share_inbox_info_text)
    override fun onViewSources() = requestStorageGate(PendingStorageAction.VIEW_SOURCES)
    override fun onViewPermissionGuide() = showToast(R.string.permission_guide_text)
    override fun onViewFailureQueue() = if (_classifyState.value.failedItemCount > 0) {
        showToast(R.string.failure_queue_summary, _classifyState.value.failedItemCount)
    } else {
        showToast(R.string.failure_queue_empty)
    }
    override fun onReauthorize() = requestStorageGate(PendingStorageAction.START_SCAN)
    override fun onConfigureByok() {
        onOpenSettingsRequested?.invoke()
    }
    fun onCleanViewModProtection() = Unit
    fun onCleanViewSensitive() = Unit

    private inner class GovernActionAdapter : GovernActions() {
        override fun onCancelScan() = this@M1AppCoordinator.onCancelScan()
        override fun onDeepRescan() = this@M1AppCoordinator.onDeepRescan()
        override fun onRunSelfCheck() {
            if (_governState.value.isChecking) return
            _governState.update { it.copy(isChecking = true) }
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    val ftsReady = runCatching { InSituDatabaseFactory.verifyFtsTableExists(db) }
                        .onFailure {
                            InSituDiagLog.error(
                                InSituDiagLog.TAG_DB,
                                "self-check FTS5 table verification failed",
                                it
                            )
                        }
                        .getOrDefault(false)
                    val checkedAt = System.currentTimeMillis()
                    runCatching { refreshGovernHealth(ftsReady = ftsReady, checkedAtMs = checkedAt) }
                    val h = _governState.value.health
                    InSituDiagLog.info(
                        InSituDiagLog.TAG_APP,
                        "self-check: dbFtsReady=$ftsReady, l0Writable=${h.l0InboxWritable}, " +
                            "l1=${h.hasAllFilesAccess}, sources=${h.scanSourceCount}, " +
                            "indexed=${h.indexedFileCount}, errors=${h.errorCount}"
                    )
                    ftsReady to h
                }
                _governState.update { it.copy(isChecking = false) }
                updateGovernLogs(InSituDiagLog.entries.value)
                val ftsReady = result.first
                val h = result.second
                when {
                    !h.hasAllFilesAccess -> {
                        showToast(R.string.govern_self_check_missing_permission)
                        onOpenAllFilesSettings()
                    }
                    !ftsReady -> showToast(R.string.govern_self_check_db_not_ready)
                    else -> showToast(R.string.govern_self_check_ok, h.indexedFileCount)
                }
            }
        }

        override fun onOpenAllFilesSettings() {
            showToast(R.string.govern_open_all_files_settings_note)
            runCatching { notificationPermissionRequester?.invoke() }
            InSituDiagLog.info(InSituDiagLog.TAG_PERM, "open all files access settings page")
            val packageIntent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
            val genericIntent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            if (!tryLaunchIntent(packageIntent) && !tryLaunchIntent(genericIntent)) {
                showToast(R.string.storage_settings_unavailable)
            }
        }

        override fun onOpenBatterySettings() {
            val batteryIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            val appDetailsIntent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}")
            )
            if (!tryLaunchIntent(batteryIntent) && !tryLaunchIntent(appDetailsIntent)) {
                showToast(R.string.storage_settings_unavailable)
            }
        }

        override fun onOpenAppListPermissionSettings() {
            val appDetailsIntent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}")
            )
            if (!tryLaunchIntent(appDetailsIntent)) {
                showToast(R.string.storage_settings_unavailable)
            }
        }

        override fun onRefreshLogs() {
            scope.launch {
                withContext(Dispatchers.IO) { runCatching { refreshGovernHealth() } }
                updateGovernLogs(InSituDiagLog.entries.value)
            }
        }

        override fun onFilterChange(filter: DiagFilter) {
            _governState.update { it.copy(selectedFilter = filter) }
            updateGovernLogs(InSituDiagLog.entries.value)
        }

        override fun onCopyReport() {
            scope.launch {
                val report = withContext(Dispatchers.IO) {
                    InSituDiagLog.exportReport(deviceSummary())
                }
                val copied = runCatching {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    if (clipboard == null) {
                        false
                    } else {
                        clipboard.setPrimaryClip(ClipData.newPlainText("InSitu diagnostic report", report))
                        true
                    }
                }.onFailure {
                    InSituDiagLog.error(InSituDiagLog.TAG_APP, "copy diagnostic report failed", it)
                }.getOrDefault(false)
                showToast(if (copied) R.string.govern_copy_success else R.string.govern_copy_failed)
            }
        }

        override fun onShareLogFile() {
            scope.launch {
                val prepared = withContext(Dispatchers.IO) {
                    val report = InSituDiagLog.exportReport(deviceSummary())
                    val logFile = File(context.filesDir, "logs/insitu_diag.log")
                    val uri = if (logFile.isFile) {
                        runCatching {
                            FileProvider.getUriForFile(context, SafeShareUriFactory.DEFAULT_AUTHORITY, logFile)
                        }.getOrNull()
                    } else null
                    report to uri
                }
                val report = prepared.first
                val uri = prepared.second
                val sendIntent = if (uri != null) {
                    Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_TEXT, report)
                        clipData = ClipData.newRawUri("insitu_diag.log", uri)
                    }
                } else {
                    Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, report)
                    }
                }
                sendIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                val chooser = Intent.createChooser(sendIntent, context.getString(R.string.govern_share_log_title))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                val launched = withContext(Dispatchers.Main.immediate) {
                    runCatching { context.startActivity(chooser) }
                        .onFailure {
                            InSituDiagLog.error(InSituDiagLog.TAG_APP, "share diagnostic log failed", it)
                        }.isSuccess
                }
                if (!launched) showToast(R.string.govern_share_failed)
            }
        }

        override fun onClearLogs() {
            InSituDiagLog.clear()
            updateGovernLogs(InSituDiagLog.entries.value)
        }

        override fun onRequestAllFilesPermission() {
            InSituDiagLog.info(InSituDiagLog.TAG_PERM, "request all files access settings page")
            requestStorageGate(PendingStorageAction.NONE)
        }
    }

    private fun deviceSummary(): String {
        val h = _governState.value.health
        return "InSitu ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) | " +
            "API ${android.os.Build.VERSION.SDK_INT} | allFilesAccess=${h.hasAllFilesAccess} | " +
            "l0Writable=${h.l0InboxWritable} | dbFtsReady=${h.dbFtsReady} | " +
            "sources=${h.scanSourceCount} | indexed=${h.indexedFileCount} | errors=${h.errorCount}"
    }

    private inner class CleanActionAdapter : CleanActions {
        override fun onTabSelect(tab: me.insitu.files.feature.clean.CleanTab) = onCleanTabSelect(tab)
        override fun onRuleToggle(kind: CleanRuleKind, selected: Boolean) = onCleanRuleToggle(kind, selected)
        override fun onStaleThresholdChange(days: Int) = onCleanStaleThresholdChange(days)
        override fun onGeneratePendingPreview() = onCleanGeneratePendingPreview()
        override fun onPendingConfirm() = onCleanPendingConfirm()
        override fun onPendingCancel() = onCleanPendingCancel()
        override fun onPendingDismiss() = onCleanPendingDismiss()
        override fun onRestoreEntry(entryId: String) = onCleanRestoreEntry(entryId)
        override fun onRequestPurge(entryId: String) = onCleanRequestPurge(entryId)
        override fun onPurgeConfirmCheckedChange(checked: Boolean) = onCleanPurgeConfirmCheckedChange(checked)
        override fun onConfirmPurgeSecond(entryId: String) = onCleanConfirmPurgeSecond(entryId)
        override fun onDismissPurgeConfirm() = onCleanDismissPurgeConfirm()
        override fun onAuditUndo(logId: String) = onCleanAuditUndo(logId)
        override fun onSnackbarUndo() = onCleanSnackbarUndo()
        override fun onSnackbarDismiss() = onCleanSnackbarDismiss()
        override fun onStartLocalScan() = this@M1AppCoordinator.onStartLocalScan()
        override fun onCancelScan() = this@M1AppCoordinator.onCancelScan()
        override fun onRetryFailed() = this@M1AppCoordinator.onRetryFailed()
        override fun onReauthorize() = this@M1AppCoordinator.onReauthorize()
        override fun onConfigureByok() = this@M1AppCoordinator.onConfigureByok()
        override fun onViewSources() = this@M1AppCoordinator.onViewSources()
        override fun onViewPermissionGuide() = this@M1AppCoordinator.onViewPermissionGuide()
        override fun onViewFailureQueue() = this@M1AppCoordinator.onViewFailureQueue()
        override fun onViewModProtection() = onCleanViewModProtection()
        override fun onViewSensitive() = onCleanViewSensitive()
        override fun onViewFindingList(kind: CleanFindingKind) = onCleanViewFindingList(kind)
        override fun onDismissFindingDetail() = onCleanDismissFindingDetail()
        override fun onOpenFindingFile(file: CleanCandidateFile) = onCleanOpenFindingFile(file)
        override fun onRecycleFindingFiles(kind: CleanFindingKind, files: List<CleanCandidateFile>) =
            onCleanRecycleFindingFiles(kind, files)
        override fun onRequestUsageStatsAccess() {
            val packageIntent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
            if (tryLaunchUsageIntent(packageIntent)) return
            val plainIntent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            if (!tryLaunchUsageIntent(plainIntent)) {
                showToast(R.string.storage_settings_unavailable)
            }
        }

        override fun onOpenAppStorageSettings(packageName: String) {
            if (packageName.isBlank()) return
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            )
            if (!tryLaunchIntent(intent)) {
                showToast(R.string.storage_settings_unavailable)
            }
        }
    }

    private fun tryLaunchUsageIntent(intent: Intent): Boolean {
        val hook = usageSettingsLauncher
        if (hook != null) {
            val launchedByHook = runCatching {
                hook(intent)
                true
            }.getOrDefault(false)
            if (launchedByHook) return true
        }
        return runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}

private enum class PendingStorageAction {
    NONE,
    START_SCAN,
    IMMEDIATE_RESCAN,
    DEEP_RESCAN,
    OPEN_PHYSICAL_BROWSER,
    VIEW_SOURCES
}

private const val TAG: String = "M1AppCoordinator"
private const val TAG_PREVIEW: String = "PREVIEW"
private const val DAY_MS: Long = 24L * 60L * 60L * 1000L
private const val APP_STORAGE_CACHE_TTL_MS: Long = 30_000L
private const val CHECKUP_CACHE_TTL_MS: Long = 60_000L
private const val UNDO_WINDOW_MS: Long = DAY_MS
private const val MAX_UI_FILES: Int = 3_000
private const val MAX_CATEGORY_FILES: Int = 50_000
private const val SUGGESTION_ID_SEPARATOR: String = "::"
private const val TEXT_PREVIEW_MAX_BYTES: Int = 128 * 1024

private val APK_PREVIEW_EXTENSIONS: Set<String> = setOf("apk", "apks", "xapk")

private val IMAGE_PREVIEW_EXTENSIONS: Set<String> = setOf(
    "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif",
    "dng", "raw", "cr2", "nef", "arw", "svg", "ico", "tif", "tiff"
)

private val TEXT_PREVIEW_EXTENSIONS: Set<String> = setOf(
    "txt", "md", "markdown", "json", "jsonl", "csv", "tsv", "xml", "yaml", "yml",
    "log", "ini", "cfg", "conf", "properties", "srt", "vtt", "html", "htm",
    "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx", "c", "cpp", "h", "hpp",
    "go", "rs", "sql", "sh", "bat", "ps1"
)
private const val MAX_DUPLICATE_GROUPS: Int = 200
private const val MAX_FRAGMENT_CANDIDATES: Int = 500
private const val MAX_AUDIT_ROWS: Int = 300
private const val MAX_AUDIT_GROUPS: Int = 60
private const val LARGE_FILE_BYTES: Long = 100L * 1024L * 1024L
private const val EXPIRED_DAYS: Long = 30L
private const val TORRENT_DAYS: Long = 7L
private const val MIN_STALE_DAYS: Int = 7
private const val MAX_STALE_DAYS: Int = 30

private object StabilityFragments {
    private val suffixes = listOf(
        ".crdownload", ".part", ".tmp", ".!bt", ".!qb", ".aria2", ".xltd"
    )
    fun isFragment(name: String): Boolean =
        suffixes.any { name.endsWith(it, ignoreCase = true) }
}

private fun isDownloadPath(path: String): Boolean =
    path.startsWith("Download/", ignoreCase = true) ||
        path.contains("/Download/", ignoreCase = true) ||
        path.contains("BaiduNetdisk", ignoreCase = true) ||
        path.contains("Quark", ignoreCase = true) ||
        path.contains("AliYunPan", ignoreCase = true) ||
        path.contains("ThunderDownload", ignoreCase = true) ||
        path.contains("123pan", ignoreCase = true)

private fun isScreenshot(entity: FileEntity): Boolean =
    entity.displayName.startsWith("Screenshot", ignoreCase = true) ||
        entity.physicalPath.contains("/Screenshots/", ignoreCase = true)

private fun FileEntity.toDomainRecord(): FileRecord = FileRecord(
    fileId = fileId,
    physicalPath = physicalPath,
    contentUri = contentUri,
    displayName = displayName,
    extension = extension,
    magicType = magicType,
    sizeBytes = sizeBytes,
    mtimeMs = mtimeMs,
    volumeId = volumeId,
    inode = inode,
    quickXxhash64 = quickXxhash64,
    contentHash = contentHash,
    state = state,
    contentVersion = contentVersion,
    channel = runCatching { ChannelType.valueOf(channel) }.getOrDefault(ChannelType.L1),
    sourceId = sourceId,
    sourceTag = sourceTag,
    isInboxCopy = isInboxCopy,
    sensitiveFlag = sensitiveFlag,
    protectedFlag = protectedFlag,
    isFavorite = isFavorite,
    parseStatus = runCatching { ParseStatus.valueOf(parseStatus) }.getOrDefault(ParseStatus.PENDING)
)

private fun FileEntity.toCandidate(): CleanCandidateFile = CleanCandidateFile(
    fileId = fileId,
    displayName = displayName,
    physicalPath = physicalPath,
    sizeBytes = sizeBytes,
    mtimeMs = mtimeMs,
    category = categoryForExtension(extension),
    isProtected = protectedFlag || isFavorite || sensitiveFlag,
    isSensitive = sensitiveFlag
)

private fun RecycleRecord.toUiEntry(): RecycleBinEntry {
    val retainDays = ((retainUntilMs - deletedAtMs) / DAY_MS).coerceAtLeast(1L).toInt()
    return RecycleBinEntry(
        entryId = recycleId,
        fileId = fileId,
        displayName = originalPath.substringAfterLast('/'),
        originalPath = originalPath,
        recyclePath = trashPath,
        sizeBytes = sizeBytes,
        deletedAtMs = deletedAtMs,
        expiresAtMs = retainUntilMs,
        retainedDays = retainDays,
        isProtectedOrigin = state == RecycleBinState.IN_BIN && retainDays > 0
    )
}
