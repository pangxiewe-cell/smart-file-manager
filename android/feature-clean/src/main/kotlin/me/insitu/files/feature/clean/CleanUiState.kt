package me.insitu.files.feature.clean

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import me.insitu.files.core.domain.exec.ActionCreator
import me.insitu.files.core.domain.exec.ConflictStrategy
import me.insitu.files.core.domain.exec.PendingActionPreview
import me.insitu.files.core.domain.exec.PendingActionType
import me.insitu.files.core.domain.exec.PendingPreviewItem
import me.insitu.files.core.domain.model.InSituPaths
import me.insitu.files.core.domain.model.VirtualCategory

enum class CleanScreenState {
    S1_EMPTY_FIRST_RUN,
    S2_DEGRADED,
    S3_LOCAL_ONLY,
    S4_LOADING,
    S5_PARTIAL_ERROR,
    S6_READY
}

enum class CleanTab {
    OVERVIEW, RECYCLE_BIN, AUDIT_LOG
}

enum class StorageSegmentKind {
    APK, ARCHIVE, IMAGE, VIDEO, DOCUMENT, MOD_RESOURCE, OTHER, FREE
}

data class StorageSegment(
    val kind: StorageSegmentKind,
    val bytes: Long
)

data class AppStorageUsageEntry(
    val packageName: String,
    val appName: String,
    val totalBytes: Long,
    val appBytes: Long,
    val dataBytes: Long,
    val cacheBytes: Long
)

data class StorageOverview(
    val totalBytes: Long = 0L,
    val usedBytes: Long = 0L,
    val freeBytes: Long = 0L,
    val indexedAtMs: Long? = null,
    val segments: List<StorageSegment> = emptyList(),
    val systemAndAppPrivateBytes: Long = 0L,
    val hasUsageStatsAccess: Boolean = false,
    val appsTotalBytes: Long = 0L,
    val systemAndReservedBytes: Long = 0L,
    val topApps: List<AppStorageUsageEntry> = emptyList()
) {
    val usedPercent: Int
        get() = if (totalBytes <= 0L) 0 else ((usedBytes * 100.0) / totalBytes).toInt().coerceIn(0, 100)
}

data class ProtectionSummary(
    val modProtectedCount: Int = 0,
    val modProtectedBytes: Long = 0L,
    val sensitiveCount: Int = 0,
    val sensitiveBytes: Long = 0L
)

enum class CleanRuleKind {
    LARGE_FILES,
    EXPIRED_DOWNLOADS,
    DUPLICATE_FILES,
    INSTALLED_OR_OLD_APK,
    SCREENSHOTS,
    STALE_DOWNLOAD_FRAGMENTS,
    TORRENT_REMINDER
}

data class CleanCandidateFile(
    val fileId: String,
    val displayName: String,
    val physicalPath: String,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val category: VirtualCategory = VirtualCategory.OTHER,
    val isProtected: Boolean = false,
    val isSensitive: Boolean = false
)

data class CleanRuleCandidate(
    val kind: CleanRuleKind,
    val files: List<CleanCandidateFile> = emptyList(),
    val protectedCount: Int = 0,
    val selected: Boolean = false,
    val thresholdDays: Int? = null
) {
    val candidateCount: Int
        get() = files.count { !it.isProtected }
    val candidateBytes: Long
        get() = files.filterNot { it.isProtected }.sumOf { it.sizeBytes }
}

data class RecycleBinEntry(
    val entryId: String,
    val fileId: String?,
    val displayName: String,
    val originalPath: String,
    val recyclePath: String,
    val sizeBytes: Long,
    val deletedAtMs: Long,
    val expiresAtMs: Long,
    val retainedDays: Int = InSituPaths.RECYCLE_DEFAULT_RETAIN_DAYS,
    val isProtectedOrigin: Boolean = false
) {
    fun remainingDays(nowMs: Long): Int {
        val remainingMs = expiresAtMs - nowMs
        if (remainingMs <= 0L) return 0
        return ((remainingMs + DAY_MS - 1L) / DAY_MS).toInt()
    }
}

data class AuditLogEntry(
    val logId: String,
    val actionType: PendingActionType,
    val creator: ActionCreator,
    val itemCount: Int,
    val totalBytes: Long,
    val timestampMs: Long,
    val undoExpiresAtMs: Long? = null,
    val relatedEntries: List<RecycleBinEntry> = emptyList()
) {
    fun isUndoable(nowMs: Long): Boolean {
        if (undoExpiresAtMs == null || nowMs > undoExpiresAtMs) return false
        return actionType == PendingActionType.RECYCLE ||
            actionType == PendingActionType.RESIDUAL_CLEAN ||
            actionType == PendingActionType.RESTORE
    }

    fun undoRemainingHours(nowMs: Long): Int {
        val expiresAt = undoExpiresAtMs ?: return 0
        val remainingMs = expiresAt - nowMs
        if (remainingMs <= 0L) return 0
        return ((remainingMs + HOUR_MS - 1L) / HOUR_MS).toInt()
    }
}

enum class CleanSnackbarKind {
    RECYCLED, RESTORED, PURGED, UNDONE
}

data class CleanSnackbarUi(
    val id: Long,
    val kind: CleanSnackbarKind,
    val count: Int,
    val canUndo: Boolean = true
)

data class CleanUndoSnapshot(
    val recycleBin: List<RecycleBinEntry>,
    val auditLogs: List<AuditLogEntry>
)

data class CleanUiState(
    val screenState: CleanScreenState = CleanScreenState.S6_READY,
    val activeTab: CleanTab = CleanTab.OVERVIEW,
    val storage: StorageOverview = StorageOverview(),
    val protection: ProtectionSummary = ProtectionSummary(),
    val rules: List<CleanRuleCandidate> = emptyList(),
    val staleFragmentThresholdDays: Int = DEFAULT_STALE_DAYS,
    val recycleBin: List<RecycleBinEntry> = emptyList(),
    val auditLogs: List<AuditLogEntry> = emptyList(),
    val pendingAction: PendingActionPreview? = null,
    val purgeConfirmEntry: RecycleBinEntry? = null,
    val purgeConfirmChecked: Boolean = false,
    val snackbar: CleanSnackbarUi? = null,
    val snackbarCounter: Long = 0L,
    val undoSnapshot: CleanUndoSnapshot? = null,
    val failedItemCount: Int = 0,
    val lastScanAtMs: Long? = null,
    val uninstallResidualCount: Int = 0,
    val uninstallResidualBytes: Long = 0L,
    val activeFindingDetail: CleanFindingDetailUi? = null
) {
    val selectedRules: List<CleanRuleCandidate>
        get() = rules.filter { it.selected }

    val selectedRuleFileCount: Int
        get() = selectedRules.sumOf { it.candidateCount }

    val selectedRuleBytes: Long
        get() = selectedRules.sumOf { it.candidateBytes }
}

enum class CleanFindingKind {
    DUPLICATE_FILES,
    LARGE_FILES,
    UNINSTALL_RESIDUAL,
    STALE_DOWNLOAD_FRAGMENTS
}

data class CleanFindingDetailUi(
    val kind: CleanFindingKind,
    val files: List<CleanCandidateFile>
)

interface CleanActions {
    fun onTabSelect(tab: CleanTab) {}
    fun onRuleToggle(kind: CleanRuleKind, selected: Boolean) {}
    fun onStaleThresholdChange(days: Int) {}
    fun onGeneratePendingPreview() {}
    fun onPendingConfirm() {}
    fun onPendingCancel() {}
    fun onPendingDismiss() {}
    fun onRestoreEntry(entryId: String) {}
    fun onRequestPurge(entryId: String) {}
    fun onPurgeConfirmCheckedChange(checked: Boolean) {}
    fun onConfirmPurgeSecond(entryId: String) {}
    fun onDismissPurgeConfirm() {}
    fun onAuditUndo(logId: String) {}
    fun onSnackbarUndo() {}
    fun onSnackbarDismiss() {}
    fun onStartLocalScan() {}
    fun onCancelScan() {}
    fun onRetryFailed() {}
    fun onReauthorize() {}
    fun onConfigureByok() {}
    fun onViewSources() {}
    fun onViewPermissionGuide() {}
    fun onViewFailureQueue() {}
    fun onViewModProtection() {}
    fun onViewSensitive() {}
    fun onOpenRecycleBin() {
        onTabSelect(CleanTab.RECYCLE_BIN)
    }
    fun onViewFindingList(kind: CleanFindingKind) {}
    fun onDismissFindingDetail() {}
    fun onOpenFindingFile(file: CleanCandidateFile) {}
    fun onRecycleFindingFiles(kind: CleanFindingKind, files: List<CleanCandidateFile>) {}
    fun onRequestUsageStatsAccess() {}
    fun onOpenAppStorageSettings(packageName: String) {}
}

class CleanStateHolder(initial: CleanUiState = demoCleanState()) : CleanActions {

    var state by mutableStateOf(initial)
        private set

    private var counter: Long = initial.snackbarCounter
    private val stalePool: List<CleanCandidateFile> =
        initial.rules.firstOrNull { it.kind == CleanRuleKind.STALE_DOWNLOAD_FRAGMENTS }?.files.orEmpty()

    override fun onTabSelect(tab: CleanTab) {
        state = state.copy(activeTab = tab)
    }

    override fun onRuleToggle(kind: CleanRuleKind, selected: Boolean) {
        state = state.copy(
            rules = state.rules.map { rule ->
                if (rule.kind == kind) rule.copy(selected = selected) else rule
            }
        )
    }

    override fun onViewFindingList(kind: CleanFindingKind) {
        val ruleKind = when (kind) {
            CleanFindingKind.DUPLICATE_FILES -> CleanRuleKind.DUPLICATE_FILES
            CleanFindingKind.LARGE_FILES -> CleanRuleKind.LARGE_FILES
            CleanFindingKind.STALE_DOWNLOAD_FRAGMENTS -> CleanRuleKind.STALE_DOWNLOAD_FRAGMENTS
            CleanFindingKind.UNINSTALL_RESIDUAL -> return
        }
        state = state.copy(
            rules = state.rules.map { rule -> rule.copy(selected = rule.kind == ruleKind) }
        )
        onGeneratePendingPreview()
    }

    override fun onStaleThresholdChange(days: Int) {
        val clamped = days.coerceIn(MIN_STALE_DAYS, MAX_STALE_DAYS)
        val now = System.currentTimeMillis()
        val filtered = stalePool.filter { it.mtimeMs <= now - clamped.toLong() * DAY_MS }
        state = state.copy(
            staleFragmentThresholdDays = clamped,
            rules = state.rules.map { rule ->
                if (rule.kind == CleanRuleKind.STALE_DOWNLOAD_FRAGMENTS) {
                    rule.copy(thresholdDays = clamped, files = filtered)
                } else {
                    rule
                }
            }
        )
    }

    override fun onGeneratePendingPreview() {
        val selected = state.rules.filter { it.selected }
        if (selected.isEmpty()) return
        val now = System.currentTimeMillis()
        val items = mutableListOf<PendingPreviewItem>()
        selected.forEach { rule ->
            rule.files.filterNot { it.isProtected }.forEachIndexed { index, file ->
                items.add(
                    PendingPreviewItem(
                        itemId = "${rule.kind.name}-${file.fileId}-$index",
                        fileId = file.fileId,
                        displayName = file.displayName,
                        sourcePath = file.physicalPath,
                        targetPath = "${InSituPaths.RECYCLE_DIR_NAME}/${file.displayName}",
                        sizeBytes = file.sizeBytes,
                        conflictStrategy = ConflictStrategy.AUTO_RENAME,
                        selectable = true,
                        lockedReason = null,
                        sensitiveFlag = file.isSensitive
                    )
                )
            }
        }
        if (items.isEmpty()) return
        val totalBytes = items.sumOf { it.sizeBytes }
        val onlyResidual = selected.all { it.kind == CleanRuleKind.STALE_DOWNLOAD_FRAGMENTS }
        val actionType = if (onlyResidual) PendingActionType.RESIDUAL_CLEAN else PendingActionType.RECYCLE
        state = state.copy(
            pendingAction = PendingActionPreview(
                actionId = "clean-${actionType.wire.lowercase()}-$now",
                actionType = actionType,
                creator = ActionCreator.CLEAN_RULE,
                state = "PENDING",
                title = "",
                canExecute = true,
                disableReason = null,
                totalCount = items.size,
                totalBytes = totalBytes,
                estimatedReleasableBytes = totalBytes,
                createdAtMs = now,
                expiresAtMs = now + InSituPaths.PENDING_TTL_MS,
                reversibilityNote = "",
                crossVolumeWarning = null,
                items = items,
                omittedItemCount = 0
            )
        )
    }

    override fun onPendingConfirm() {
        val pending = state.pendingAction ?: return
        val now = System.currentTimeMillis()
        when (pending.actionType) {
            PendingActionType.PURGE_RECYCLE -> {
                val ids = pending.items.map { it.itemId }.toSet()
                val purged = state.recycleBin.filter { it.entryId in ids }
                val freed = purged.sumOf { it.sizeBytes }
                val log = AuditLogEntry(
                    logId = "log-purge-$now",
                    actionType = PendingActionType.PURGE_RECYCLE,
                    creator = ActionCreator.USER_MANUAL,
                    itemCount = purged.size,
                    totalBytes = freed,
                    timestampMs = now,
                    undoExpiresAtMs = null,
                    relatedEntries = purged
                )
                counter += 1L
                state = state.copy(
                    pendingAction = null,
                    recycleBin = state.recycleBin.filterNot { it.entryId in ids },
                    auditLogs = listOf(log) + state.auditLogs,
                    storage = reduceStorage(state.storage, freed),
                    snackbarCounter = counter,
                    snackbar = CleanSnackbarUi(counter, CleanSnackbarKind.PURGED, purged.size, canUndo = false),
                    undoSnapshot = null
                )
            }
            PendingActionType.RESTORE -> {
                val ids = pending.items.map { it.itemId }.toSet()
                val restored = state.recycleBin.filter { it.entryId in ids }
                val log = AuditLogEntry(
                    logId = "log-restore-$now",
                    actionType = PendingActionType.RESTORE,
                    creator = ActionCreator.USER_MANUAL,
                    itemCount = restored.size,
                    totalBytes = restored.sumOf { it.sizeBytes },
                    timestampMs = now,
                    undoExpiresAtMs = now + UNDO_WINDOW_MS,
                    relatedEntries = restored
                )
                val snapshot = CleanUndoSnapshot(state.recycleBin, state.auditLogs)
                counter += 1L
                state = state.copy(
                    pendingAction = null,
                    recycleBin = state.recycleBin.filterNot { it.entryId in ids },
                    auditLogs = listOf(log) + state.auditLogs,
                    snackbarCounter = counter,
                    snackbar = CleanSnackbarUi(counter, CleanSnackbarKind.RESTORED, restored.size, canUndo = true),
                    undoSnapshot = snapshot
                )
            }
            PendingActionType.RECYCLE, PendingActionType.RESIDUAL_CLEAN -> {
                val created = pending.items.map { item ->
                    RecycleBinEntry(
                        entryId = "rc-$now-${item.itemId}",
                        fileId = item.fileId,
                        displayName = item.displayName,
                        originalPath = item.sourcePath,
                        recyclePath = item.targetPath ?: "${InSituPaths.RECYCLE_DIR_NAME}/${item.displayName}",
                        sizeBytes = item.sizeBytes,
                        deletedAtMs = now,
                        expiresAtMs = now + InSituPaths.RECYCLE_DEFAULT_RETAIN_DAYS * DAY_MS,
                        retainedDays = InSituPaths.RECYCLE_DEFAULT_RETAIN_DAYS,
                        isProtectedOrigin = false
                    )
                }
                val log = AuditLogEntry(
                    logId = "log-recycle-$now",
                    actionType = pending.actionType,
                    creator = pending.creator,
                    itemCount = created.size,
                    totalBytes = created.sumOf { it.sizeBytes },
                    timestampMs = now,
                    undoExpiresAtMs = now + UNDO_WINDOW_MS,
                    relatedEntries = created
                )
                val snapshot = CleanUndoSnapshot(state.recycleBin, state.auditLogs)
                counter += 1L
                state = state.copy(
                    pendingAction = null,
                    rules = state.rules.map { it.copy(selected = false) },
                    recycleBin = created + state.recycleBin,
                    auditLogs = listOf(log) + state.auditLogs,
                    snackbarCounter = counter,
                    snackbar = CleanSnackbarUi(counter, CleanSnackbarKind.RECYCLED, created.size, canUndo = true),
                    undoSnapshot = snapshot
                )
            }
            PendingActionType.UNDO -> {
                val restoreFromRecycle = pending.items.isNotEmpty() &&
                    pending.items.all { it.sourcePath.startsWith("${InSituPaths.RECYCLE_DIR_NAME}/") }
                val snapshot = CleanUndoSnapshot(state.recycleBin, state.auditLogs)
                counter += 1L
                if (restoreFromRecycle) {
                    val ids = pending.items.map { it.itemId }.toSet()
                    val moved = state.recycleBin.filter { it.entryId in ids }
                    val log = AuditLogEntry(
                        logId = "log-undo-$now",
                        actionType = PendingActionType.UNDO,
                        creator = ActionCreator.USER_MANUAL,
                        itemCount = moved.size,
                        totalBytes = moved.sumOf { it.sizeBytes },
                        timestampMs = now,
                        undoExpiresAtMs = null,
                        relatedEntries = moved
                    )
                    state = state.copy(
                        pendingAction = null,
                        recycleBin = state.recycleBin.filterNot { it.entryId in ids },
                        auditLogs = listOf(log) + state.auditLogs,
                        snackbarCounter = counter,
                        snackbar = CleanSnackbarUi(counter, CleanSnackbarKind.UNDONE, moved.size, canUndo = true),
                        undoSnapshot = snapshot
                    )
                } else {
                    val created = pending.items.map { item ->
                        RecycleBinEntry(
                            entryId = item.itemId,
                            fileId = item.fileId,
                            displayName = item.displayName,
                            originalPath = item.sourcePath,
                            recyclePath = item.targetPath ?: "${InSituPaths.RECYCLE_DIR_NAME}/${item.displayName}",
                            sizeBytes = item.sizeBytes,
                            deletedAtMs = now,
                            expiresAtMs = now + InSituPaths.RECYCLE_DEFAULT_RETAIN_DAYS * DAY_MS,
                            retainedDays = InSituPaths.RECYCLE_DEFAULT_RETAIN_DAYS
                        )
                    }
                    val log = AuditLogEntry(
                        logId = "log-undo-$now",
                        actionType = PendingActionType.UNDO,
                        creator = ActionCreator.USER_MANUAL,
                        itemCount = created.size,
                        totalBytes = created.sumOf { it.sizeBytes },
                        timestampMs = now,
                        undoExpiresAtMs = null,
                        relatedEntries = created
                    )
                    state = state.copy(
                        pendingAction = null,
                        recycleBin = created + state.recycleBin,
                        auditLogs = listOf(log) + state.auditLogs,
                        snackbarCounter = counter,
                        snackbar = CleanSnackbarUi(counter, CleanSnackbarKind.UNDONE, created.size, canUndo = true),
                        undoSnapshot = snapshot
                    )
                }
            }
            else -> {
                state = state.copy(pendingAction = null)
            }
        }
    }

    override fun onPendingCancel() {
        state = state.copy(pendingAction = null)
    }

    override fun onPendingDismiss() {
        state = state.copy(pendingAction = null)
    }

    override fun onRestoreEntry(entryId: String) {
        val entry = state.recycleBin.firstOrNull { it.entryId == entryId } ?: return
        val now = System.currentTimeMillis()
        state = state.copy(
            pendingAction = PendingActionPreview(
                actionId = "clean-restore-$now",
                actionType = PendingActionType.RESTORE,
                creator = ActionCreator.USER_MANUAL,
                state = "PENDING",
                title = "",
                canExecute = true,
                disableReason = null,
                totalCount = 1,
                totalBytes = entry.sizeBytes,
                estimatedReleasableBytes = 0L,
                createdAtMs = now,
                expiresAtMs = now + InSituPaths.PENDING_TTL_MS,
                reversibilityNote = "",
                crossVolumeWarning = null,
                items = listOf(
                    PendingPreviewItem(
                        itemId = entry.entryId,
                        fileId = entry.fileId,
                        displayName = entry.displayName,
                        sourcePath = entry.recyclePath,
                        targetPath = entry.originalPath,
                        sizeBytes = entry.sizeBytes,
                        conflictStrategy = ConflictStrategy.AUTO_RENAME,
                        selectable = true,
                        lockedReason = null,
                        sensitiveFlag = false
                    )
                ),
                omittedItemCount = 0
            )
        )
    }

    override fun onRequestPurge(entryId: String) {
        val entry = state.recycleBin.firstOrNull { it.entryId == entryId } ?: return
        state = state.copy(purgeConfirmEntry = entry, purgeConfirmChecked = false)
    }

    override fun onPurgeConfirmCheckedChange(checked: Boolean) {
        state = state.copy(purgeConfirmChecked = checked)
    }

    override fun onDismissPurgeConfirm() {
        state = state.copy(purgeConfirmEntry = null, purgeConfirmChecked = false)
    }

    override fun onConfirmPurgeSecond(entryId: String) {
        val entry = state.recycleBin.firstOrNull { it.entryId == entryId } ?: return
        if (!state.purgeConfirmChecked) return
        val now = System.currentTimeMillis()
        state = state.copy(
            purgeConfirmEntry = null,
            purgeConfirmChecked = false,
            pendingAction = PendingActionPreview(
                actionId = "clean-purge-$now",
                actionType = PendingActionType.PURGE_RECYCLE,
                creator = ActionCreator.USER_MANUAL,
                state = "PENDING",
                title = "",
                canExecute = true,
                disableReason = null,
                totalCount = 1,
                totalBytes = entry.sizeBytes,
                estimatedReleasableBytes = entry.sizeBytes,
                createdAtMs = now,
                expiresAtMs = now + InSituPaths.PENDING_TTL_MS,
                reversibilityNote = "",
                crossVolumeWarning = null,
                items = listOf(
                    PendingPreviewItem(
                        itemId = entry.entryId,
                        fileId = entry.fileId,
                        displayName = entry.displayName,
                        sourcePath = entry.recyclePath,
                        targetPath = null,
                        sizeBytes = entry.sizeBytes,
                        conflictStrategy = ConflictStrategy.SKIP,
                        selectable = true,
                        lockedReason = null,
                        sensitiveFlag = false
                    )
                ),
                omittedItemCount = 0
            )
        )
    }

    override fun onAuditUndo(logId: String) {
        val entry = state.auditLogs.firstOrNull { it.logId == logId } ?: return
        val now = System.currentTimeMillis()
        if (!entry.isUndoable(now)) return
        val restoringFromRecycle = entry.actionType != PendingActionType.RESTORE
        val items = entry.relatedEntries.map { rc ->
            PendingPreviewItem(
                itemId = rc.entryId,
                fileId = rc.fileId,
                displayName = rc.displayName,
                sourcePath = if (restoringFromRecycle) rc.recyclePath else rc.originalPath,
                targetPath = if (restoringFromRecycle) rc.originalPath else rc.recyclePath,
                sizeBytes = rc.sizeBytes,
                conflictStrategy = ConflictStrategy.AUTO_RENAME,
                selectable = true,
                lockedReason = null,
                sensitiveFlag = false
            )
        }
        if (items.isEmpty()) return
        val totalBytes = items.sumOf { it.sizeBytes }
        state = state.copy(
            pendingAction = PendingActionPreview(
                actionId = "clean-undo-$now",
                actionType = PendingActionType.UNDO,
                creator = ActionCreator.USER_MANUAL,
                state = "PENDING",
                title = "",
                canExecute = true,
                disableReason = null,
                totalCount = items.size,
                totalBytes = totalBytes,
                estimatedReleasableBytes = 0L,
                createdAtMs = now,
                expiresAtMs = now + InSituPaths.PENDING_TTL_MS,
                reversibilityNote = "",
                crossVolumeWarning = null,
                items = items,
                omittedItemCount = 0
            )
        )
    }

    override fun onSnackbarUndo() {
        val snackbar = state.snackbar ?: return
        val snapshot = state.undoSnapshot
        state = if (snackbar.canUndo && snapshot != null) {
            state.copy(
                recycleBin = snapshot.recycleBin,
                auditLogs = snapshot.auditLogs,
                snackbar = null,
                undoSnapshot = null
            )
        } else {
            state.copy(snackbar = null, undoSnapshot = null)
        }
    }

    override fun onSnackbarDismiss() {
        state = state.copy(snackbar = null, undoSnapshot = null)
    }

    override fun onStartLocalScan() {
        state = state.copy(screenState = CleanScreenState.S4_LOADING)
    }

    override fun onCancelScan() {
        val hasData = state.rules.any { it.files.isNotEmpty() } || state.storage.totalBytes > 0L
        state = state.copy(
            screenState = if (hasData) CleanScreenState.S6_READY else CleanScreenState.S1_EMPTY_FIRST_RUN
        )
    }

    override fun onRetryFailed() {
        state = state.copy(screenState = CleanScreenState.S6_READY, failedItemCount = 0)
    }

    override fun onReauthorize() {
        state = state.copy(screenState = CleanScreenState.S6_READY)
    }
}

private const val HOUR_MS = 60L * 60L * 1000L
private const val DAY_MS = 24L * HOUR_MS
private const val UNDO_WINDOW_MS = 24L * HOUR_MS
private const val DEFAULT_STALE_DAYS = 7
private const val MIN_STALE_DAYS = 7
private const val MAX_STALE_DAYS = 30

private fun mb(value: Long): Long = value * 1024L * 1024L
private fun gb(value: Double): Long = (value * 1024.0 * 1024.0 * 1024.0).toLong()

private fun reduceStorage(storage: StorageOverview, freedBytes: Long): StorageOverview {
    if (freedBytes <= 0L) return storage
    val newUsed = (storage.usedBytes - freedBytes).coerceAtLeast(0L)
    val newFree = storage.freeBytes + freedBytes
    var remainingReduction = freedBytes
    val newSegments = storage.segments.map { segment ->
        if (segment.kind == StorageSegmentKind.FREE) {
            segment.copy(bytes = newFree)
        } else if (remainingReduction > 0L && segment.kind == StorageSegmentKind.OTHER) {
            val cut = segment.bytes.coerceAtMost(remainingReduction)
            remainingReduction -= cut
            segment.copy(bytes = segment.bytes - cut)
        } else {
            segment
        }
    }
    return storage.copy(usedBytes = newUsed, freeBytes = newFree, segments = newSegments)
}

fun demoCleanState(nowMs: Long = System.currentTimeMillis()): CleanUiState {
    val now = nowMs
    val storage = StorageOverview(
        totalBytes = gb(128.0),
        usedBytes = gb(69.7),
        freeBytes = gb(58.3),
        indexedAtMs = now - HOUR_MS,
        segments = listOf(
            StorageSegment(StorageSegmentKind.VIDEO, gb(42.3) + mb(420)),
            StorageSegment(StorageSegmentKind.IMAGE, gb(18.6)),
            StorageSegment(StorageSegmentKind.MOD_RESOURCE, gb(3.1)),
            StorageSegment(StorageSegmentKind.ARCHIVE, gb(2.4)),
            StorageSegment(StorageSegmentKind.APK, gb(1.9)),
            StorageSegment(StorageSegmentKind.DOCUMENT, mb(860)),
            StorageSegment(StorageSegmentKind.OTHER, mb(120)),
            StorageSegment(StorageSegmentKind.FREE, gb(58.3))
        )
    )

    val rules = listOf(
        CleanRuleCandidate(
            kind = CleanRuleKind.LARGE_FILES,
            files = listOf(
                CleanCandidateFile(
                    fileId = "c-large-1",
                    displayName = "movie-4k.mkv",
                    physicalPath = "Download/Thunder/movie-4k.mkv",
                    sizeBytes = mb(1_280),
                    mtimeMs = now - 45L * DAY_MS,
                    category = VirtualCategory.VIDEO
                ),
                CleanCandidateFile(
                    fileId = "c-large-2",
                    displayName = "game-data.obb",
                    physicalPath = "Android/obb/com.example.game/main.1.com.example.game.obb",
                    sizeBytes = mb(1_800),
                    mtimeMs = now - 60L * DAY_MS,
                    category = VirtualCategory.MOD_RESOURCE,
                    isProtected = true
                ),
                CleanCandidateFile(
                    fileId = "c-large-3",
                    displayName = "backup-2025.zip",
                    physicalPath = "Download/BaiduNetdisk/backup-2025.zip",
                    sizeBytes = mb(640),
                    mtimeMs = now - 90L * DAY_MS,
                    category = VirtualCategory.ARCHIVE
                ),
                CleanCandidateFile(
                    fileId = "c-large-4",
                    displayName = "lecture-recording.mp4",
                    physicalPath = "Download/WeiXin/lecture-recording.mp4",
                    sizeBytes = mb(420),
                    mtimeMs = now - 30L * DAY_MS,
                    category = VirtualCategory.VIDEO
                ),
                CleanCandidateFile(
                    fileId = "c-large-5",
                    displayName = "dataset-export.csv",
                    physicalPath = "Documents/dataset-export.csv",
                    sizeBytes = mb(180),
                    mtimeMs = now - 20L * DAY_MS,
                    category = VirtualCategory.DOCUMENT
                )
            ),
            protectedCount = 1
        ),
        CleanRuleCandidate(
            kind = CleanRuleKind.EXPIRED_DOWNLOADS,
            files = listOf(
                CleanCandidateFile(
                    fileId = "c-exp-1",
                    displayName = "old-driver.zip",
                    physicalPath = "Download/old-driver.zip",
                    sizeBytes = mb(180),
                    mtimeMs = now - 75L * DAY_MS,
                    category = VirtualCategory.ARCHIVE
                ),
                CleanCandidateFile(
                    fileId = "c-exp-2",
                    displayName = "tutorial-2024.pdf",
                    physicalPath = "Download/tutorial-2024.pdf",
                    sizeBytes = mb(12),
                    mtimeMs = now - 110L * DAY_MS,
                    category = VirtualCategory.DOCUMENT
                ),
                CleanCandidateFile(
                    fileId = "c-exp-3",
                    displayName = "sample-data.csv",
                    physicalPath = "Download/Quark/sample-data.csv",
                    sizeBytes = mb(45),
                    mtimeMs = now - 64L * DAY_MS,
                    category = VirtualCategory.DOCUMENT
                )
            )
        ),
        CleanRuleCandidate(
            kind = CleanRuleKind.DUPLICATE_FILES,
            files = listOf(
                CleanCandidateFile(
                    fileId = "c-dup-1",
                    displayName = "a(1).apk",
                    physicalPath = "Download/a(1).apk",
                    sizeBytes = mb(58),
                    mtimeMs = now - 20L * DAY_MS,
                    category = VirtualCategory.APK
                ),
                CleanCandidateFile(
                    fileId = "c-dup-2",
                    displayName = "photo-copy.jpg",
                    physicalPath = "Pictures/photo-copy.jpg",
                    sizeBytes = mb(3),
                    mtimeMs = now - 15L * DAY_MS,
                    category = VirtualCategory.IMAGE
                ),
                CleanCandidateFile(
                    fileId = "c-dup-3",
                    displayName = "a.apk",
                    physicalPath = "Download/Quark/a.apk",
                    sizeBytes = mb(58),
                    mtimeMs = now - 9L * DAY_MS,
                    category = VirtualCategory.APK,
                    isProtected = true
                )
            ),
            protectedCount = 1
        ),
        CleanRuleCandidate(
            kind = CleanRuleKind.INSTALLED_OR_OLD_APK,
            files = listOf(
                CleanCandidateFile(
                    fileId = "c-apk-1",
                    displayName = "demo-app-1.2.0.apk",
                    physicalPath = "Download/WeiXin/demo-app-1.2.0.apk",
                    sizeBytes = mb(58),
                    mtimeMs = now - 40L * DAY_MS,
                    category = VirtualCategory.APK
                ),
                CleanCandidateFile(
                    fileId = "c-apk-2",
                    displayName = "chat-app-3.0.apk",
                    physicalPath = "Download/Quark/chat-app-3.0.apk",
                    sizeBytes = mb(92),
                    mtimeMs = now - 18L * DAY_MS,
                    category = VirtualCategory.APK
                )
            )
        ),
        CleanRuleCandidate(
            kind = CleanRuleKind.SCREENSHOTS,
            files = listOf(
                CleanCandidateFile(
                    fileId = "c-shot-1",
                    displayName = "Screenshot_20260101.png",
                    physicalPath = "DCIM/Screenshots/Screenshot_20260101.png",
                    sizeBytes = mb(2),
                    mtimeMs = now - 50L * DAY_MS,
                    category = VirtualCategory.IMAGE
                ),
                CleanCandidateFile(
                    fileId = "c-shot-2",
                    displayName = "Screenshot_20260102.png",
                    physicalPath = "DCIM/Screenshots/Screenshot_20260102.png",
                    sizeBytes = mb(2),
                    mtimeMs = now - 48L * DAY_MS,
                    category = VirtualCategory.IMAGE
                ),
                CleanCandidateFile(
                    fileId = "c-shot-3",
                    displayName = "Screenshot_20260103.png",
                    physicalPath = "DCIM/Screenshots/Screenshot_20260103.png",
                    sizeBytes = mb(3),
                    mtimeMs = now - 46L * DAY_MS,
                    category = VirtualCategory.IMAGE
                )
            )
        ),
        CleanRuleCandidate(
            kind = CleanRuleKind.STALE_DOWNLOAD_FRAGMENTS,
            files = listOf(
                CleanCandidateFile(
                    fileId = "c-frag-1",
                    displayName = "movie.mp4.crdownload",
                    physicalPath = "Download/Thunder/movie.mp4.crdownload",
                    sizeBytes = mb(520),
                    mtimeMs = now - 10L * DAY_MS,
                    category = VirtualCategory.OTHER
                ),
                CleanCandidateFile(
                    fileId = "c-frag-2",
                    displayName = "archive.zip.part",
                    physicalPath = "Download/archive.zip.part",
                    sizeBytes = mb(86),
                    mtimeMs = now - 9L * DAY_MS,
                    category = VirtualCategory.OTHER
                ),
                CleanCandidateFile(
                    fileId = "c-frag-3",
                    displayName = "ubuntu.iso.!qb",
                    physicalPath = "Download/BT/ubuntu.iso.!qb",
                    sizeBytes = mb(640),
                    mtimeMs = now - 8L * DAY_MS,
                    category = VirtualCategory.OTHER
                ),
                CleanCandidateFile(
                    fileId = "c-frag-4",
                    displayName = "old.iso.aria2",
                    physicalPath = "Download/old.iso.aria2",
                    sizeBytes = mb(300),
                    mtimeMs = now - 22L * DAY_MS,
                    category = VirtualCategory.OTHER
                ),
                CleanCandidateFile(
                    fileId = "c-frag-5",
                    displayName = "new-download.zip.crdownload",
                    physicalPath = "Download/new-download.zip.crdownload",
                    sizeBytes = mb(120),
                    mtimeMs = now - 2L * DAY_MS,
                    category = VirtualCategory.OTHER
                )
            ).filter { it.mtimeMs <= now - DEFAULT_STALE_DAYS * DAY_MS },
            selected = false,
            thresholdDays = DEFAULT_STALE_DAYS
        ),
        CleanRuleCandidate(
            kind = CleanRuleKind.TORRENT_REMINDER,
            files = listOf(
                CleanCandidateFile(
                    fileId = "c-tor-1",
                    displayName = "linux-distro.torrent",
                    physicalPath = "Download/Thunder/linux-distro.torrent",
                    sizeBytes = 48_000L,
                    mtimeMs = now - 12L * DAY_MS,
                    category = VirtualCategory.ARCHIVE
                ),
                CleanCandidateFile(
                    fileId = "c-tor-2",
                    displayName = "old-game.torrent",
                    physicalPath = "Download/BT/old-game.torrent",
                    sizeBytes = 32_000L,
                    mtimeMs = now - 35L * DAY_MS,
                    category = VirtualCategory.ARCHIVE
                )
            )
        )
    )

    val recycleBin = listOf(
        RecycleBinEntry(
            entryId = "rc-1",
            fileId = "f-rec-1",
            displayName = "meeting-recording.m4a",
            originalPath = "Download/WeiXin/meeting-recording.m4a",
            recyclePath = "${InSituPaths.RECYCLE_DIR_NAME}/meeting-recording.m4a",
            sizeBytes = mb(18),
            deletedAtMs = now - 2L * DAY_MS,
            expiresAtMs = now - 2L * DAY_MS + InSituPaths.RECYCLE_DEFAULT_RETAIN_DAYS * DAY_MS,
            retainedDays = InSituPaths.RECYCLE_DEFAULT_RETAIN_DAYS
        ),
        RecycleBinEntry(
            entryId = "rc-2",
            fileId = "f-rec-2",
            displayName = "duplicate-copy.apk",
            originalPath = "Download/Quark/duplicate-copy.apk",
            recyclePath = "${InSituPaths.RECYCLE_DIR_NAME}/duplicate-copy.apk",
            sizeBytes = mb(58),
            deletedAtMs = now - 6L * DAY_MS,
            expiresAtMs = now - 6L * DAY_MS + InSituPaths.RECYCLE_DEFAULT_RETAIN_DAYS * DAY_MS,
            retainedDays = InSituPaths.RECYCLE_DEFAULT_RETAIN_DAYS
        )
    )

    val restoredEntry = RecycleBinEntry(
        entryId = "rc-restored-1",
        fileId = "f-rec-3",
        displayName = "annual-report-draft.pdf",
        originalPath = "Documents/annual-report-draft.pdf",
        recyclePath = "${InSituPaths.RECYCLE_DIR_NAME}/annual-report-draft.pdf",
        sizeBytes = mb(12),
        deletedAtMs = now - 3L * DAY_MS,
        expiresAtMs = now - 3L * DAY_MS + InSituPaths.RECYCLE_DEFAULT_RETAIN_DAYS * DAY_MS,
        retainedDays = InSituPaths.RECYCLE_DEFAULT_RETAIN_DAYS
    )

    val auditLogs = listOf(
        AuditLogEntry(
            logId = "log-1",
            actionType = PendingActionType.RECYCLE,
            creator = ActionCreator.CLEAN_RULE,
            itemCount = 2,
            totalBytes = mb(76),
            timestampMs = now - 3L * HOUR_MS,
            undoExpiresAtMs = now - 3L * HOUR_MS + UNDO_WINDOW_MS,
            relatedEntries = recycleBin
        ),
        AuditLogEntry(
            logId = "log-2",
            actionType = PendingActionType.RESTORE,
            creator = ActionCreator.USER_MANUAL,
            itemCount = 1,
            totalBytes = mb(12),
            timestampMs = now - 20L * HOUR_MS,
            undoExpiresAtMs = now - 20L * HOUR_MS + UNDO_WINDOW_MS,
            relatedEntries = listOf(restoredEntry)
        ),
        AuditLogEntry(
            logId = "log-3",
            actionType = PendingActionType.RECYCLE,
            creator = ActionCreator.CLEAN_RULE,
            itemCount = 4,
            totalBytes = mb(120),
            timestampMs = now - 30L * HOUR_MS,
            undoExpiresAtMs = now - 30L * HOUR_MS + UNDO_WINDOW_MS,
            relatedEntries = emptyList()
        ),
        AuditLogEntry(
            logId = "log-4",
            actionType = PendingActionType.PURGE_RECYCLE,
            creator = ActionCreator.SYSTEM_EXPIRE,
            itemCount = 3,
            totalBytes = mb(45),
            timestampMs = now - 2L * DAY_MS,
            undoExpiresAtMs = null,
            relatedEntries = emptyList()
        )
    )

    return CleanUiState(
        screenState = CleanScreenState.S6_READY,
        activeTab = CleanTab.OVERVIEW,
        storage = storage,
        protection = ProtectionSummary(
            modProtectedCount = 24,
            modProtectedBytes = gb(3.1),
            sensitiveCount = 3,
            sensitiveBytes = mb(48)
        ),
        rules = rules,
        staleFragmentThresholdDays = DEFAULT_STALE_DAYS,
        recycleBin = recycleBin,
        auditLogs = auditLogs,
        failedItemCount = 9,
        lastScanAtMs = now - HOUR_MS
    )
}
