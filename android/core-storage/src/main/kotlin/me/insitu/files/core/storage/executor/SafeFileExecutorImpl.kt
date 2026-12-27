package me.insitu.files.core.storage.executor

import android.content.Context
import android.media.MediaScannerConnection
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.insitu.files.core.domain.InSituPaths
import me.insitu.files.core.domain.action.PendingActionStateMachine
import me.insitu.files.core.domain.exec.ActionCreator
import me.insitu.files.core.domain.exec.ConflictStrategy
import me.insitu.files.core.domain.exec.ExecutionItemReport
import me.insitu.files.core.domain.exec.ExecutionOutcome
import me.insitu.files.core.domain.exec.PendingActionCreateRequest
import me.insitu.files.core.domain.exec.PendingActionPreview
import me.insitu.files.core.domain.exec.PendingActionType
import me.insitu.files.core.domain.exec.PendingItemDraft
import me.insitu.files.core.domain.exec.PendingPreviewItem
import me.insitu.files.core.domain.exec.SafeFileExecutor
import me.insitu.files.core.domain.exec.SnapshotCheck
import me.insitu.files.core.domain.model.ActionId
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.domain.model.FileId
import me.insitu.files.core.domain.model.FileRecord
import me.insitu.files.core.domain.model.FileState
import me.insitu.files.core.domain.model.PendingAction
import me.insitu.files.core.domain.model.PendingActionItem
import me.insitu.files.core.domain.model.PendingActionState
import me.insitu.files.core.domain.model.RecycleId
import me.insitu.files.core.domain.repo.IndexRepository
import me.insitu.files.core.storage.scan.FileBundleFactory
import me.insitu.files.core.storage.util.Fingerprints

/**
 * 全应用唯一物理写入口实现（`SafeFileExecutor`）。
 *
 * - 创建 `PendingAction` 时只做快照登记、保护预检与文件锁登记，物理文件系统 0 变更；
 * - `confirmAndExecute` 严格走 `PendingActionStateMachine` 合法跃迁与 `idempotencyKey` 防重：
 *   过期置 `EXPIRED`，重复确认幂等返回首次 `ExecutionOutcome`；
 * - 快照 `sizeBytes` / `mtimeMs` / 已提供哈希任一不一致 → 整单 `FAILED` 中止、0 项物理执行；
 * - 执行器层独立二次保护（模组/资源/敏感/收藏/`protectLocked`/系统目录/BT 保种目录）硬拒绝，绕过 UI 也无效；
 * - 密码仅以内存 `CharArray` 经 `EphemeralPasswordVault` 句柄传递，用完立即清零；
 * - 所有写后动作同步索引状态、回收箱台账、审计日志与 `MediaStore` 扫描通知。
 */
class SafeFileExecutorImpl(
    private val context: Context? = null,
    private val indexRepository: IndexRepository? = null,
    private val engine: LocalFileOpsEngine = LocalFileOpsEngine(),
    private val pendingStore: PendingActionStore = InMemoryPendingActionStore(),
    private val recycleStore: RecycleBinStore = InMemoryRecycleBinStore(),
    private val passwordVault: EphemeralPasswordVault = EphemeralPasswordVault(),
    private val auditLogger: ActionAuditLogger = InMemoryActionAuditLogger(),
    private val stateMachine: PendingActionStateMachine = PendingActionStateMachine(),
    private val retainDays: Int = InSituPaths.RECYCLE_DEFAULT_RETAIN_DAYS,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : SafeFileExecutor {

    private val executionMutex = Mutex()

    /** 供调用方在内存中登记 ZIP 密码，返回句柄字符串供 `zipPasswordEphemeralHandle` 使用。 */
    fun registerZipPassword(password: CharArray): String = passwordVault.put(password)

    suspend fun listRecycleRecords(): List<RecycleRecord> = recycleStore.listAll()

    suspend fun getPendingRecord(actionId: ActionId): PendingActionRecord? = pendingStore.get(actionId)

    // ------------------------------------------------------------------
    // 1. 创建 Pending Action（0 物理写）
    // ------------------------------------------------------------------

    override suspend fun createPendingAction(request: PendingActionCreateRequest): PendingActionPreview =
        executionMutex.withLock { createPendingActionLocked(request) }

    private suspend fun createPendingActionLocked(request: PendingActionCreateRequest): PendingActionPreview {
        require(request.idempotencyKey.isNotBlank()) { "idempotencyKey must not be blank" }

        pendingStore.findByIdempotencyKey(request.idempotencyKey)?.let { existing ->
            return buildPreview(existing, omittedCount = (request.items.size - existing.drafts.size).coerceAtLeast(0))
        }

        val now = clockMs()
        val actionId: ActionId = "act_" + UUID.randomUUID().toString().replace("-", "")
        val cappedDrafts = request.items.take(InSituPaths.MAX_BATCH_ITEMS)
        val batchOmitted = (request.items.size - cappedDrafts.size).coerceAtLeast(0)
        val domainItems = ArrayList<PendingActionItem>(cappedDrafts.size)
        val previewItems = ArrayList<PendingPreviewItem>(cappedDrafts.size)
        var crossVolumeDetected = false

        for ((index, draft) in cappedDrafts.withIndex()) {
            val itemId = "item_$index"
            val record = findRecordFor(draft)
            val lockReason = protectionBlockReason(draft, request.actionType, record)
            domainItems.add(draft.toDomainItem(itemId))
            previewItems.add(
                PendingPreviewItem(
                    itemId = itemId,
                    fileId = draft.fileId,
                    displayName = File(draft.sourcePath).name,
                    sourcePath = draft.sourcePath,
                    targetPath = draft.targetPath,
                    sizeBytes = draft.sizeBytes,
                    conflictStrategy = draft.conflictStrategy,
                    selectable = lockReason == null,
                    lockedReason = lockReason,
                    sensitiveFlag = record?.sensitiveFlag == true
                )
            )
            val targetPath = draft.targetPath
            if ((request.actionType == PendingActionType.MOVE || request.actionType == PendingActionType.RENAME) &&
                targetPath != null && isCrossVolumeHint(draft.sourcePath, targetPath)
            ) {
                crossVolumeDetected = true
            }
        }

        val action = PendingAction(
            actionId = actionId,
            actionType = request.actionType,
            creator = request.creator,
            state = stateMachine.initialState(),
            idempotencyKey = request.idempotencyKey,
            items = domainItems,
            createdAtMs = now,
            expiresAtMs = now + request.ttlMs,
            batchId = request.batchId,
            undoOfActionId = request.undoOfActionId
        )
        val initialRecord = PendingActionRecord(
            action = action,
            drafts = cappedDrafts,
            zipPasswordEphemeralHandle = request.zipPasswordEphemeralHandle
        )
        pendingStore.insert(initialRecord)

        val fileIds = cappedDrafts.mapNotNull { it.fileId }.distinct()
        if (fileIds.isNotEmpty()) {
            runCatching { indexRepository?.acquireFileLocks(actionId, fileIds) }
        }

        return buildPreview(
            record = initialRecord,
            omittedCount = batchOmitted,
            crossVolume = crossVolumeDetected,
            previewItems = previewItems,
            lockedReasons = previewItems.associate { it.itemId to it.lockedReason }
        )
    }

    private fun buildPreview(
        record: PendingActionRecord,
        omittedCount: Int,
        crossVolume: Boolean? = null,
        previewItems: List<PendingPreviewItem>? = null,
        lockedReasons: Map<String, String?> = emptyMap()
    ): PendingActionPreview {
        val action = record.action
        val items = previewItems ?: action.items.mapIndexed { idx, item ->
            val draft = record.drafts.getOrNull(idx)
            val lockReason = draft?.let { protectionBlockReasonNonSuspend(it, action.actionType) }
            PendingPreviewItem(
                itemId = item.itemId,
                fileId = item.fileId,
                displayName = File(item.sourcePath).name,
                sourcePath = item.sourcePath,
                targetPath = item.targetPath,
                sizeBytes = item.sizeBytes,
                conflictStrategy = item.conflictStrategy,
                selectable = lockReason == null,
                lockedReason = lockReason,
                sensitiveFlag = false
            )
        }
        val selectableCount = items.count { it.selectable }
        val now = clockMs()
        val expired = now >= action.expiresAtMs
        val canExecute = action.state == PendingActionState.PENDING && !expired && selectableCount > 0
        val disableReason = when {
            action.state != PendingActionState.PENDING -> "动作当前状态为 ${action.state.name}，不可重复确认"
            expired -> "令牌已过期，请重新生成预览"
            selectableCount == 0 -> "全部条目均处于保护锁定或不可执行状态"
            else -> null
        }
        val releasable = when (action.actionType) {
            PendingActionType.RECYCLE, PendingActionType.RESIDUAL_CLEAN, PendingActionType.PURGE_RECYCLE ->
                items.filter { it.selectable }.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            else -> 0L
        }
        val isCross = crossVolume ?: (action.actionType in setOf(PendingActionType.MOVE, PendingActionType.RENAME) &&
            record.drafts.any { d ->
                val targetPath = d.targetPath
                targetPath != null && isCrossVolumeHint(d.sourcePath, targetPath)
            })

        return PendingActionPreview(
            actionId = action.actionId,
            actionType = action.actionType,
            creator = action.creator,
            state = action.state.name,
            title = actionTitle(action.actionType),
            canExecute = canExecute,
            disableReason = disableReason,
            totalCount = action.items.size + omittedCount,
            totalBytes = record.drafts.sumOf { it.sizeBytes.coerceAtLeast(0L) },
            estimatedReleasableBytes = releasable,
            createdAtMs = action.createdAtMs,
            expiresAtMs = action.expiresAtMs,
            reversibilityNote = reversibilityNote(action.actionType),
            crossVolumeWarning = if (isCross) "包含跨存储卷移动：将先复制临时文件并做 SHA-256 校验一致后再删除源文件，耗时可能较长" else null,
            items = items.map { p -> if (lockedReasons.containsKey(p.itemId)) p.copy(lockedReason = lockedReasons[p.itemId], selectable = lockedReasons[p.itemId] == null) else p },
            omittedItemCount = omittedCount
        )
    }

    // ------------------------------------------------------------------
    // 2. 确认并执行
    // ------------------------------------------------------------------

    override suspend fun confirmAndExecute(actionId: ActionId, snapshotCheck: SnapshotCheck): ExecutionOutcome =
        executionMutex.withLock { confirmAndExecuteLocked(actionId) }

    private suspend fun confirmAndExecuteLocked(actionId: ActionId): ExecutionOutcome =
        withContext(Dispatchers.IO) {
            val record = pendingStore.get(actionId) ?: return@withContext ExecutionOutcome(
                actionId = actionId,
                finalState = PendingActionState.FAILED.name,
                executedCount = 0,
                failedCount = 0,
                skippedCount = 0,
                undoable = false,
                message = "PendingAction 不存在：$actionId",
                items = emptyList()
            )
            val action = record.action
            val now = clockMs()

            // 已终态：幂等返回首次执行摘要，绝不二次触碰物理文件。
            if (action.state != PendingActionState.PENDING && action.state != PendingActionState.CONFIRMED) {
                return@withContext record.lastOutcome ?: ExecutionOutcome(
                    actionId = actionId,
                    finalState = action.state.name,
                    executedCount = 0,
                    failedCount = 0,
                    skippedCount = 0,
                    undoable = false,
                    message = "动作已处于终态 ${action.state.name}，幂等返回",
                    items = record.itemReports
                )
            }

            // 令牌有效期强校验（绕过 UI 也无效）。
            if (now >= action.expiresAtMs) {
                val expiredAction = action.copy(state = PendingActionState.EXPIRED, finishedAtMs = now)
                pendingStore.update(record.copy(action = expiredAction))
                passwordVault.wipe(record.zipPasswordEphemeralHandle)
                runCatching { indexRepository?.releaseFileLocks(actionId) }
                auditLogger.record(
                    ActionAuditEvent(actionId, action.actionType, action.creator.wire, now, null, null, null, "SKIPPED", reasonCode = "PENDING_EXPIRED")
                )
                return@withContext ExecutionOutcome(
                    actionId = actionId,
                    finalState = PendingActionState.EXPIRED.name,
                    executedCount = 0,
                    failedCount = 0,
                    skippedCount = 0,
                    undoable = false,
                    message = "PendingAction 令牌已过期（expiresAtMs=${action.expiresAtMs}），已拒绝执行",
                    items = emptyList()
                )
            }

            val confirmed = if (action.state == PendingActionState.PENDING) {
                stateMachine.transition(action, PendingActionState.CONFIRMED, now)
            } else action
            pendingStore.update(record.copy(action = confirmed))
            val executing = stateMachine.transition(confirmed, PendingActionState.EXECUTING, now)
            pendingStore.update(record.copy(action = executing))

            executeConfirmedItems(executing, record.copy(action = executing))
        }

    private suspend fun executeConfirmedItems(executing: PendingAction, record: PendingActionRecord): ExecutionOutcome {
        val action = executing
        val actionType = action.actionType

        // 快照复核（STRICT_ABORT_ON_MISMATCH）：任一不一致整单中止，0 项执行。
        val snapshotFailure = findSnapshotMismatch(action, record.drafts)
        if (snapshotFailure != null) {
            val now = clockMs()
            val aborted = stateMachine.transition(action, PendingActionState.FAILED, now)
            val abortReports = record.drafts.mapIndexed { idx, d ->
                val itemId = action.items.getOrNull(idx)?.itemId ?: "item_$idx"
                ExecutionItemReport(
                    itemId = itemId,
                    fileId = d.fileId,
                    sourcePath = d.sourcePath,
                    resultPath = null,
                    status = "SKIPPED",
                    errorMessage = "SNAPSHOT_MISMATCH_ABORTED: $snapshotFailure",
                    recycleId = null
                )
            }
            val outcome = ExecutionOutcome(
                actionId = action.actionId,
                finalState = PendingActionState.FAILED.name,
                executedCount = 0,
                failedCount = 0,
                skippedCount = abortReports.size,
                undoable = false,
                undoOfActionId = action.undoOfActionId,
                message = "源文件快照校验不一致，已整单中止（0 项写入）：$snapshotFailure",
                items = abortReports
            )
            pendingStore.update(record.copy(action = aborted, itemReports = abortReports, lastOutcome = outcome))
            for (idx in record.drafts.indices) {
                val itemId = action.items.getOrNull(idx)?.itemId
                auditLogger.record(
                    ActionAuditEvent(action.actionId, actionType, action.creator.wire, now, itemId,
                        record.drafts[idx].sourcePath, record.drafts[idx].targetPath, "SKIPPED", reasonCode = "SNAPSHOT_MISMATCH")
                )
            }
            runCatching { indexRepository?.releaseFileLocks(action.actionId) }
            return outcome
        }

        var zipPassword: CharArray? = null
        if (actionType == PendingActionType.EXTRACT_ZIP) {
            val handle = record.zipPasswordEphemeralHandle
            if (!handle.isNullOrBlank() && passwordVault.contains(handle)) {
                zipPassword = passwordVault.consumeAndWipe(handle)
            }
        }

        val reports = ArrayList<ExecutionItemReport>(record.drafts.size)
        val extractedFilesByZipItem = LinkedHashMap<String, List<String>>()
        val allExtractedPaths = ArrayList<String>()
        val resultPathsByItemId = HashMap<String, String>()
        val recycleIdsByItemId = HashMap<String, RecycleId>()

        try {
            for ((index, draft) in record.drafts.withIndex()) {
                val domainItem = action.items.getOrNull(index)
                val itemId = domainItem?.itemId ?: "item_$index"
                val nowItem = clockMs()

                val recordForProtection = findRecordFor(draft)
                val blockReason = protectionBlockReason(draft, actionType, recordForProtection)
                if (blockReason != null) {
                    reports.add(
                        ExecutionItemReport(
                            itemId = itemId,
                            fileId = draft.fileId,
                            sourcePath = draft.sourcePath,
                            resultPath = null,
                            status = "FAILED",
                            errorMessage = "REJECTED_PROTECTED: $blockReason",
                            recycleId = null
                        )
                    )
                    auditLogger.record(
                        ActionAuditEvent(
                            actionId = action.actionId, actionType = actionType, creatorWire = action.creator.wire,
                            occurredAtMs = nowItem, itemId = itemId, sourcePath = draft.sourcePath, targetPath = draft.targetPath,
                            result = "REJECTED_PROTECTED", eventKind = "PROTECTION_BLOCK", reasonCode = blockReason.substringBefore(':')
                        )
                    )
                    continue
                }

                val itemZipFiles = ArrayList<String>()
                val report = executeSingleDraft(action.actionId, actionType, draft, itemId, domainItem?.conflictStrategy ?: draft.conflictStrategy, zipPassword, itemZipFiles)
                if (itemZipFiles.isNotEmpty()) extractedFilesByZipItem[itemId] = itemZipFiles.toList()
                reports.add(report)
                report.resultPath?.let { resultPathsByItemId[itemId] = it }
                report.recycleId?.let { recycleIdsByItemId[itemId] = it }
                allExtractedPaths.addAll(itemZipFiles)

                val auditResult = when (report.status) {
                    "EXECUTED" -> "SUCCESS"
                    "SKIPPED" -> "SKIPPED"
                    else -> "FAILED"
                }
                auditLogger.record(
                    ActionAuditEvent(
                        actionId = action.actionId, actionType = actionType, creatorWire = action.creator.wire,
                        occurredAtMs = clockMs(), itemId = itemId, sourcePath = draft.sourcePath, targetPath = report.resultPath ?: draft.targetPath,
                        result = auditResult, eventKind = "FILE_OP",
                        reasonCode = report.errorMessage?.substringBefore(':')?.takeIf { report.status != "EXECUTED" },
                        detail = report.errorMessage,
                        bytesAffected = if (report.status == "EXECUTED") draft.sizeBytes.coerceAtLeast(0L) else 0L
                    )
                )
            }
        } finally {
            zipPassword?.fill('\u0000')
            passwordVault.wipe(record.zipPasswordEphemeralHandle)
            runCatching { indexRepository?.releaseFileLocks(action.actionId) }
        }

        val executedCount = reports.count { it.status == "EXECUTED" }
        val failedCount = reports.count { it.status == "FAILED" }
        val skippedCount = reports.count { it.status == "SKIPPED" }
        val finalState = when {
            failedCount == 0 && skippedCount == 0 -> PendingActionState.DONE
            executedCount == 0 && failedCount > 0 -> PendingActionState.FAILED
            else -> PendingActionState.PARTIAL_FAILED
        }
        val finished = stateMachine.transition(action, finalState, clockMs())
        val undoable = (finalState == PendingActionState.DONE || finalState == PendingActionState.PARTIAL_FAILED) &&
            action.undoOfActionId == null &&
            actionType in setOf(PendingActionType.MOVE, PendingActionType.RENAME, PendingActionType.RECYCLE, PendingActionType.RESIDUAL_CLEAN, PendingActionType.EXTRACT_ZIP)

        val outcome = ExecutionOutcome(
            actionId = action.actionId,
            finalState = finalState.name,
            executedCount = executedCount,
            failedCount = failedCount,
            skippedCount = skippedCount,
            undoable = undoable,
            undoOfActionId = action.undoOfActionId,
            message = "执行完成：成功 $executedCount，失败 $failedCount，跳过 $skippedCount",
            items = reports
        )
        pendingStore.update(
            record.copy(
                action = finished,
                itemReports = reports,
                lastOutcome = outcome,
                extractedPaths = allExtractedPaths,
                resultPathsByItemId = resultPathsByItemId,
                recycleIdsByItemId = recycleIdsByItemId
            )
        )
        extractedFilesByZipItem.clear()
        return outcome
    }

    private suspend fun executeSingleDraft(
        actionId: ActionId,
        actionType: PendingActionType,
        draft: PendingItemDraft,
        itemId: String,
        strategy: ConflictStrategy,
        zipPassword: CharArray?,
        outZipExtractedPaths: MutableList<String>
    ): ExecutionItemReport {
        return when (actionType) {
            PendingActionType.MOVE, PendingActionType.RENAME -> {
                val target = draft.targetPath ?: return failedReport(itemId, draft, "MISSING_TARGET_PATH: 未指定目标路径")
                when (val r = engine.moveFile(draft.sourcePath, target, actionId, strategy, draft.sizeBytes, draft.mtimeMs.takeIf { it > 0L })) {
                    is LocalOpResult.Success -> {
                        updateIndexMoved(draft.fileId, draft.sourcePath, r.path)
                        notifyMediaStore(listOf(draft.sourcePath, r.path))
                        ExecutionItemReport(itemId, draft.fileId, draft.sourcePath, r.path, "EXECUTED", null, null)
                    }
                    is LocalOpResult.Skipped -> ExecutionItemReport(itemId, draft.fileId, draft.sourcePath, null, "SKIPPED", "${r.reasonCode}: ${r.reason}", null)
                    is LocalOpResult.Failure -> ExecutionItemReport(itemId, draft.fileId, draft.sourcePath, null, "FAILED", "${r.reasonCode}: ${r.reason}", null)
                }
            }
            PendingActionType.RECYCLE, PendingActionType.RESIDUAL_CLEAN -> {
                val recycleId = LocalFileOpsEngine.newRecycleId()
                val trashDir = engine.recycleDirForPath(draft.sourcePath)
                when (val r = engine.moveToRecycle(draft.sourcePath, trashDir, recycleId, draft.sizeBytes, draft.mtimeMs.takeIf { it > 0L })) {
                    is LocalOpResult.Success -> {
                        val now = clockMs()
                        val trashFile = File(r.path)
                        val record = RecycleRecord(
                            recycleId = r.recycleId ?: recycleId,
                            originalPath = draft.sourcePath,
                            trashPath = r.path,
                            sizeBytes = r.sizeBytes,
                            mtimeMs = trashFile.lastModified(),
                            sha256 = r.sha256,
                            fileId = draft.fileId,
                            volumeId = Fingerprints.defaultVolumeIdForPath(draft.sourcePath),
                            deletedAtMs = now,
                            retainUntilMs = now + retainDays.coerceAtLeast(1) * DAY_MS
                        )
                        recycleStore.insert(record)
                        draft.fileId?.let { fid ->
                            indexRepository?.let { repo -> runCatching { repo.setFileStateWithFts(fid, FileState.RECYCLED.wire) } }
                        }
                        notifyMediaStore(listOf(draft.sourcePath, r.path))
                        ExecutionItemReport(itemId, draft.fileId, draft.sourcePath, r.path, "EXECUTED", null, record.recycleId)
                    }
                    is LocalOpResult.Skipped -> ExecutionItemReport(itemId, draft.fileId, draft.sourcePath, null, "SKIPPED", "${r.reasonCode}: ${r.reason}", null)
                    is LocalOpResult.Failure -> ExecutionItemReport(itemId, draft.fileId, draft.sourcePath, null, "FAILED", "${r.reasonCode}: ${r.reason}", null)
                }
            }
            PendingActionType.RESTORE -> {
                val existingRecycle = recycleStore.listInBin().firstOrNull { it.trashPath == draft.sourcePath }
                if (existingRecycle != null) {
                    val restoreReport = restoreRecycleLocked(existingRecycle, strategy, itemId)
                    auditLogger.record(
                        ActionAuditEvent(actionId, actionType, ActionCreator.USER_MANUAL.wire, clockMs(), itemId, draft.sourcePath, restoreReport.resultPath,
                            if (restoreReport.status == "EXECUTED") "SUCCESS" else "FAILED", detail = restoreReport.errorMessage)
                    )
                    restoreReport
                } else {
                    val target = draft.targetPath ?: return failedReport(itemId, draft, "MISSING_TARGET_PATH: 未指定恢复目标路径")
                    val root = engine.recycleDirForPath(draft.sourcePath)
                    when (val r = engine.restoreRecycleTrash(draft.sourcePath, root, target, strategy)) {
                        is LocalOpResult.Success -> ExecutionItemReport(itemId, draft.fileId, draft.sourcePath, r.path, "EXECUTED", null, null)
                        is LocalOpResult.Skipped -> ExecutionItemReport(itemId, draft.fileId, draft.sourcePath, null, "SKIPPED", "${r.reasonCode}: ${r.reason}", null)
                        is LocalOpResult.Failure -> ExecutionItemReport(itemId, draft.fileId, draft.sourcePath, null, "FAILED", "${r.reasonCode}: ${r.reason}", null)
                    }
                }
            }
            PendingActionType.CREATE_DIR -> {
                val dirPath = draft.targetPath ?: draft.sourcePath
                try {
                    Files.createDirectories(File(dirPath).toPath())
                    ExecutionItemReport(itemId, draft.fileId, draft.sourcePath, dirPath, "EXECUTED", null, null)
                } catch (e: Exception) {
                    failedReport(itemId, draft, "CREATE_DIR_FAILED: ${e.message}")
                }
            }
            PendingActionType.EXTRACT_ZIP -> {
                val targetDir = draft.targetPath ?: ((File(draft.sourcePath).parent ?: ".") + File.separator + "extracted")
                val result = engine.extractZip(
                    zipPath = draft.sourcePath,
                    targetDirPath = targetDir,
                    actionId = actionId,
                    password = zipPassword,
                    conflictStrategy = strategy,
                    expectedSize = draft.sizeBytes,
                    expectedMtimeMs = draft.mtimeMs.takeIf { it > 0L }
                )
                if (result.success) {
                    outZipExtractedPaths.addAll(result.extractedFiles.map { it.path })
                    for (f in result.extractedFiles) {
                        val repo = indexRepository
                        if (repo != null) {
                            runCatching {
                                val tf = File(f.path)
                                val bundle = FileBundleFactory.buildForNew(
                                    entryPath = f.path, displayName = tf.name, sizeBytes = f.sizeBytes,
                                    mtimeMs = tf.lastModified(), volumeId = Fingerprints.defaultVolumeIdForPath(f.path),
                                    inode = null, quickXxhash64 = runCatching { Fingerprints.quickXxhash64Hex(tf) }.getOrNull(),
                                    contentHash = f.sha256, channel = ChannelType.L1,
                                    sourceId = null, sourceTag = "zip_extract", headBytes = FileBundleFactory.readHead(tf), nowMs = clockMs()
                                )
                                repo.upsertFileBundle(bundle)
                            }
                        }
                    }
                    notifyMediaStore(result.extractedFiles.map { it.path })
                    ExecutionItemReport(itemId, draft.fileId, draft.sourcePath, targetDir, "EXECUTED", null, null)
                } else {
                    failedReport(itemId, draft, "${result.reasonCode ?: "ZIP_FAILED"}: ${result.message}")
                }
            }
            PendingActionType.PURGE_RECYCLE -> {
                val existingRecycle = recycleStore.listAll().firstOrNull { it.trashPath == draft.sourcePath && it.state == RecycleBinState.IN_BIN }
                val root = if (existingRecycle != null) recycleRootDirOf(existingRecycle) else engine.recycleDirForPath(draft.sourcePath)
                when (val r = engine.purgeRecycleTrash(draft.sourcePath, root)) {
                    is LocalOpResult.Success -> {
                        if (existingRecycle != null) {
                            recycleStore.update(existingRecycle.copy(state = RecycleBinState.PURGED))
                            existingRecycle.fileId?.let { fid ->
                                indexRepository?.let { repo -> runCatching { repo.setFileStateWithFts(fid, FileState.MISSING.wire) } }
                            }
                        }
                        ExecutionItemReport(itemId, draft.fileId, draft.sourcePath, null, "EXECUTED", null, existingRecycle?.recycleId)
                    }
                    is LocalOpResult.Skipped -> ExecutionItemReport(itemId, draft.fileId, draft.sourcePath, null, "SKIPPED", "${r.reasonCode}: ${r.reason}", null)
                    is LocalOpResult.Failure -> ExecutionItemReport(itemId, draft.fileId, draft.sourcePath, null, "FAILED", "${r.reasonCode}: ${r.reason}", null)
                }
            }
            PendingActionType.UNDO, PendingActionType.INBOX_INGEST -> {
                failedReport(itemId, draft, "UNSUPPORTED_DIRECT_DISPATCH: $actionType 请使用专用入口")
            }
        }
    }

    // ------------------------------------------------------------------
    // 3. Undo（24h 窗口，生成 UNDO 子动作）
    // ------------------------------------------------------------------

    override suspend fun undo(actionId: ActionId): ExecutionOutcome = executionMutex.withLock {
        withContext(Dispatchers.IO) {
            val record = pendingStore.get(actionId)
                ?: return@withContext simpleOutcome(actionId, PendingActionState.FAILED, "原动作不存在：$actionId")
            val action = record.action
            if (action.state != PendingActionState.DONE && action.state != PendingActionState.PARTIAL_FAILED) {
                return@withContext simpleOutcome(actionId, PendingActionState.FAILED, "仅 DONE / PARTIAL_FAILED 状态的动作可撤销（当前 ${action.state.name}）")
            }
            val finishedAt = action.finishedAtMs ?: action.createdAtMs
            val now = clockMs()
            if (now > finishedAt + UNDO_WINDOW_MS) {
                return@withContext simpleOutcome(actionId, PendingActionState.FAILED, "已超过 24 小时撤销窗口")
            }

            val undoDrafts = ArrayList<PendingItemDraft>()
            val undoDomainItems = ArrayList<PendingActionItem>()
            val reports = ArrayList<ExecutionItemReport>()
            var reverseIndex = 0

            for (origReport in record.itemReports.filter { it.status == "EXECUTED" }) {
                val origIdx = action.items.indexOfFirst { it.itemId == origReport.itemId }.takeIf { it >= 0 } ?: continue
                val origDraft = record.drafts.getOrNull(origIdx) ?: continue
                val undoItemId = "undo_item_$reverseIndex"
                reverseIndex++

                when (action.actionType) {
                    PendingActionType.MOVE, PendingActionType.RENAME -> {
                        val reverseDraft = PendingItemDraft(
                            fileId = origDraft.fileId,
                            sourcePath = origReport.resultPath ?: origDraft.sourcePath,
                            targetPath = origDraft.sourcePath,
                            conflictStrategy = origDraft.conflictStrategy,
                            sizeBytes = origDraft.sizeBytes,
                            mtimeMs = 0L,
                            contentHash = origDraft.contentHash,
                            protectLocked = origDraft.protectLocked
                        )
                        undoDrafts.add(reverseDraft)
                        undoDomainItems.add(reverseDraft.toDomainItem(undoItemId))
                        val srcFile = File(reverseDraft.sourcePath)
                        val r = if (srcFile.isFile && !origDraft.protectLocked) {
                            engine.moveFile(
                                reverseDraft.sourcePath, reverseDraft.targetPath!!,
                                "undo${undoActionIdFragment()}$reverseIndex", reverseDraft.conflictStrategy,
                                expectedSize = reverseDraft.sizeBytes.takeIf { it >= 0L }, expectedMtimeMs = null
                            )
                        } else {
                            LocalOpResult.Failure("反向源文件已不存在或已锁定：${reverseDraft.sourcePath}", "UNDO_SOURCE_MISSING")
                        }
                        when (r) {
                            is LocalOpResult.Success -> {
                                updateIndexMoved(origDraft.fileId, origDraft.sourcePath, r.path)
                                notifyMediaStore(listOf(reverseDraft.sourcePath, r.path))
                                reports.add(ExecutionItemReport(undoItemId, origDraft.fileId, reverseDraft.sourcePath, r.path, "EXECUTED", null, null))
                            }
                            is LocalOpResult.Skipped -> reports.add(ExecutionItemReport(undoItemId, origDraft.fileId, reverseDraft.sourcePath, null, "SKIPPED", "${r.reasonCode}: ${r.reason}", null))
                            is LocalOpResult.Failure -> reports.add(ExecutionItemReport(undoItemId, origDraft.fileId, reverseDraft.sourcePath, null, "FAILED", "${r.reasonCode}: ${r.reason}", null))
                        }
                    }
                    PendingActionType.RECYCLE, PendingActionType.RESIDUAL_CLEAN -> {
                        val rcId = origReport.recycleId
                        val recycleRecord = rcId?.let { recycleStore.get(it) }
                        if (recycleRecord == null || recycleRecord.state != RecycleBinState.IN_BIN) {
                            reports.add(ExecutionItemReport(undoItemId, origDraft.fileId, origDraft.sourcePath, null, "FAILED", "回收箱记录不存在或已清理", rcId))
                        } else {
                            reports.add(restoreRecycleLocked(recycleRecord, origDraft.conflictStrategy, undoItemId))
                        }
                    }
                    PendingActionType.EXTRACT_ZIP -> {
                        val files = record.extractedPaths.filter { p -> File(p).isFile }
                        if (files.isEmpty()) {
                            continue
                        } else {
                            var okCount = 0
                            var failCount = 0
                            for (p in files) {
                                val rcId = LocalFileOpsEngine.newRecycleId()
                                val r = engine.moveToRecycle(p, engine.recycleDirForPath(p), rcId)
                                if (r is LocalOpResult.Success) {
                                    val ts = clockMs()
                                    recycleStore.insert(
                                        RecycleRecord(
                                            recycleId = r.recycleId ?: rcId, originalPath = p, trashPath = r.path,
                                            sizeBytes = r.sizeBytes, mtimeMs = File(r.path).lastModified(), sha256 = r.sha256,
                                            fileId = null, volumeId = Fingerprints.defaultVolumeIdForPath(p),
                                            deletedAtMs = ts, retainUntilMs = ts + retainDays * DAY_MS
                                        )
                                    )
                                    okCount++
                                } else failCount++
                            }
                            val ok = failCount == 0
                            reports.add(
                                ExecutionItemReport(
                                    undoItemId, origDraft.fileId, origDraft.sourcePath, null,
                                    if (ok) "EXECUTED" else "FAILED",
                                    if (ok) null else "部分解压文件回收失败（成功 $okCount 失败 $failCount）", null
                                )
                            )
                        }
                    }
                    else -> {
                        reports.add(ExecutionItemReport(undoItemId, origDraft.fileId, origDraft.sourcePath, null, "SKIPPED", "该动作类型不支持自动撤销", null))
                    }
                }
            }

            val execCount = reports.count { it.status == "EXECUTED" }
            val failCount = reports.count { it.status == "FAILED" }
            val skipCount = reports.count { it.status == "SKIPPED" }
            val childState = when {
                failCount == 0 && skipCount == 0 -> PendingActionState.DONE
                execCount > 0 -> PendingActionState.PARTIAL_FAILED
                else -> PendingActionState.FAILED
            }
            val undoActionId: ActionId = "act_undo_" + UUID.randomUUID().toString().replace("-", "").take(24)
            val undoAction = PendingAction(
                actionId = undoActionId,
                actionType = PendingActionType.UNDO,
                creator = action.creator,
                state = childState,
                idempotencyKey = "undo:$actionId",
                items = undoDomainItems,
                createdAtMs = now,
                expiresAtMs = now + InSituPaths.PENDING_TTL_MS,
                confirmedAtMs = now,
                finishedAtMs = clockMs(),
                batchId = action.batchId,
                undoOfActionId = action.actionId
            )
            pendingStore.insert(PendingActionRecord(action = undoAction, drafts = undoDrafts, itemReports = reports))

            val finalOrigState = if (failCount == 0 && skipCount == 0) PendingActionState.UNDONE else action.state
            val updatedOrig = if (finalOrigState == PendingActionState.UNDONE) {
                stateMachine.transition(action, PendingActionState.UNDONE, clockMs())
            } else action
            val childOutcome = ExecutionOutcome(
                actionId = undoActionId,
                finalState = childState.name,
                executedCount = execCount,
                failedCount = failCount,
                skippedCount = skipCount,
                undoable = false,
                undoOfActionId = action.actionId,
                message = "撤销完成：成功 $execCount，失败 $failCount，跳过 $skipCount",
                items = reports
            )
            pendingStore.update(record.copy(action = updatedOrig))
            auditLogger.record(
                ActionAuditEvent(action.actionId, PendingActionType.UNDO, action.creator.wire, clockMs(), null, null, null,
                    if (childState == PendingActionState.DONE) "SUCCESS" else "PARTIAL", detail = "undo_of_action_id=${action.actionId}")
            )
            childOutcome
        }
    }

    // ------------------------------------------------------------------
    // 4. 回收箱恢复 / 到期清理 / 取消 / 对账
    // ------------------------------------------------------------------

    override suspend fun restoreFromRecycleBin(recycleId: RecycleId): ExecutionOutcome = executionMutex.withLock {
        withContext(Dispatchers.IO) {
            val record = recycleStore.get(recycleId)
                ?: return@withContext simpleOutcome("rc_$recycleId", PendingActionState.FAILED, "回收箱记录不存在：$recycleId")
            val report = restoreRecycleLocked(record, ConflictStrategy.AUTO_RENAME)
            val ok = report.status == "EXECUTED"
            auditLogger.record(
                ActionAuditEvent(record.recycleId, PendingActionType.RESTORE, ActionCreator.USER_MANUAL.wire, clockMs(), record.recycleId,
                    record.trashPath, report.resultPath, if (ok) "SUCCESS" else "FAILED", detail = report.errorMessage)
            )
            ExecutionOutcome(
                actionId = record.recycleId,
                finalState = if (ok) PendingActionState.DONE.name else PendingActionState.FAILED.name,
                executedCount = if (ok) 1 else 0,
                failedCount = if (ok) 0 else 1,
                skippedCount = 0,
                undoable = false,
                message = if (ok) "已从回收箱恢复至：${report.resultPath}" else "回收箱恢复失败：${report.errorMessage}",
                items = listOf(report)
            )
        }
    }

    private suspend fun restoreRecycleLocked(
        record: RecycleRecord,
        strategy: ConflictStrategy,
        itemId: String = record.recycleId
    ): ExecutionItemReport {
        if (record.state == RecycleBinState.RESTORED && !record.restoredPath.isNullOrBlank() && File(record.restoredPath).isFile) {
            return ExecutionItemReport(itemId, record.fileId, record.originalPath, record.restoredPath, "EXECUTED", null, record.recycleId)
        }
        if (record.state != RecycleBinState.IN_BIN) {
            return ExecutionItemReport(itemId, record.fileId, record.originalPath, null, "FAILED", "回收箱条目状态为 ${record.state.wire}，不可恢复", record.recycleId)
        }
        val trash = File(record.trashPath)
        if (trash.isFile && !record.sha256.isNullOrBlank() && !Fingerprints.sha256Hex(trash).equals(record.sha256, ignoreCase = true)) {
            return ExecutionItemReport(itemId, record.fileId, record.originalPath, null, "FAILED", "SNAPSHOT_MISMATCH: 回收箱文件哈希已变化", record.recycleId)
        }
        val root = recycleRootDirOf(record)
        return when (val r = engine.restoreRecycleTrash(record.trashPath, root, record.originalPath, strategy)) {
            is LocalOpResult.Success -> {
                recycleStore.update(record.copy(state = RecycleBinState.RESTORED, restoredPath = r.path))
                val repo = indexRepository
                record.fileId?.let { fid ->
                    if (repo != null) {
                        runCatching {
                            repo.applyRelocateInTx(fid, r.path, null, clockMs())
                            repo.setFileStateWithFts(fid, FileState.ACTIVE.wire)
                        }
                    }
                }
                notifyMediaStore(listOf(record.trashPath, r.path))
                ExecutionItemReport(itemId, record.fileId, record.originalPath, r.path, "EXECUTED", null, record.recycleId)
            }
            is LocalOpResult.Skipped -> ExecutionItemReport(itemId, record.fileId, record.originalPath, null, "SKIPPED", "${r.reasonCode}: ${r.reason}", record.recycleId)
            is LocalOpResult.Failure -> ExecutionItemReport(itemId, record.fileId, record.originalPath, null, "FAILED", "${r.reasonCode}: ${r.reason}", record.recycleId)
        }
    }

    /** 供 `RecycleBinExpiryWorker` 调用：到期清理一律以 `SYSTEM_EXPIRE` + `PURGE_RECYCLE` 受控通道执行并写审计。 */
    suspend fun purgeExpiredRecycleEntries(): Int = executionMutex.withLock {
        val now = clockMs()
        val expired = recycleStore.listInBin().filter { it.retainUntilMs <= now }
        if (expired.isEmpty()) return 0
        val drafts = expired.map { r ->
            PendingItemDraft(
                fileId = r.fileId, sourcePath = r.trashPath, targetPath = null,
                conflictStrategy = ConflictStrategy.SKIP, sizeBytes = r.sizeBytes, mtimeMs = 0L
            )
        }
        val preview = createPendingActionLocked(
            PendingActionCreateRequest(
                actionType = PendingActionType.PURGE_RECYCLE,
                creator = ActionCreator.SYSTEM_EXPIRE,
                items = drafts,
                idempotencyKey = "purge_expired_${now}",
                note = "回收箱到期自动清理"
            )
        )
        val outcome = confirmAndExecuteLocked(preview.actionId)
        outcome.items.count { it.status == "EXECUTED" }
    }

    override suspend fun cancelPendingAction(actionId: ActionId): Boolean = executionMutex.withLock {
        val record = pendingStore.get(actionId) ?: return false
        val action = record.action
        val now = clockMs()
        if (action.state == PendingActionState.PENDING && now >= action.expiresAtMs) {
            pendingStore.update(record.copy(action = action.copy(state = PendingActionState.EXPIRED, finishedAtMs = now)))
            passwordVault.wipe(record.zipPasswordEphemeralHandle)
            runCatching { indexRepository?.releaseFileLocks(actionId) }
            return false
        }
        if (action.state != PendingActionState.PENDING && action.state != PendingActionState.CONFIRMED) return false
        val cancelled = stateMachine.transition(action, PendingActionState.CANCELLED, now).copy(finishedAtMs = now)
        pendingStore.update(record.copy(action = cancelled))
        passwordVault.wipe(record.zipPasswordEphemeralHandle)
        runCatching { indexRepository?.releaseFileLocks(actionId) }
        true
    }

    override suspend fun reconcileInterruptedActions(): Int = executionMutex.withLock {
        withContext(Dispatchers.IO) {
            val now = clockMs()
            var reconciled = 0
            val parentDirs = LinkedHashSet<File>()

            for (record in pendingStore.listAll()) {
                val a = record.action
                record.drafts.firstOrNull()?.sourcePath?.let { p -> File(p).parentFile?.let { parentDirs.add(it) } }
                record.drafts.firstOrNull()?.targetPath?.let { p -> File(p).parentFile?.let { parentDirs.add(it) } }

                if (a.state == PendingActionState.EXECUTING || a.state == PendingActionState.CONFIRMED) {
                    if (a.actionType == PendingActionType.MOVE || a.actionType == PendingActionType.RENAME) {
                        for (d in record.drafts) {
                            val t = d.targetPath ?: continue
                            runCatching { engine.completeInterruptedMove(d.sourcePath, t) }
                        }
                    }
                    val targetState = if (a.state == PendingActionState.CONFIRMED) PendingActionState.FAILED else PendingActionState.PARTIAL_FAILED
                    val finalAction = if (a.state == PendingActionState.CONFIRMED) {
                        stateMachine.transition(a, PendingActionState.EXECUTING, now).let { exec -> stateMachine.transition(exec, targetState, now) }
                    } else {
                        stateMachine.transition(a, targetState, now)
                    }
                    val outcome = ExecutionOutcome(
                        actionId = a.actionId, finalState = targetState.name, executedCount = 0,
                        failedCount = record.drafts.size, skippedCount = 0, undoable = false,
                        message = "启动对账：发现上次未完结的执行中动作，已收敛到终态并释放文件锁", items = record.itemReports
                    )
                    pendingStore.update(record.copy(action = finalAction.copy(finishedAtMs = now), lastOutcome = outcome))
                    passwordVault.wipe(record.zipPasswordEphemeralHandle)
                    runCatching { indexRepository?.releaseFileLocks(a.actionId) }
                    reconciled++
                }
            }

            System.getProperty("java.io.tmpdir")?.let { parentDirs.add(File(it)) }
            var cleanedOrphans = 0
            for (dir in parentDirs.filter { it.exists() && it.isDirectory }.take(64)) {
                if (engine.isSystemProtectedPath(dir.absolutePath)) continue
                cleanedOrphans += engine.cleanupOrphanTempFiles(dir, ORPHAN_TMP_MIN_AGE_MS, now)
            }
            reconciled
        }
    }

    // ------------------------------------------------------------------
    // 校验、索引、保护辅助
    // ------------------------------------------------------------------

    private fun findSnapshotMismatch(action: PendingAction, drafts: List<PendingItemDraft>): String? {
        for ((idx, draft) in drafts.withIndex()) {
            if (action.actionType == PendingActionType.CREATE_DIR || action.actionType == PendingActionType.PURGE_RECYCLE) continue
            val f = File(draft.sourcePath)
            if (!f.exists()) return "第 ${idx + 1} 项源文件已不存在：${draft.sourcePath}"
            if (draft.sizeBytes >= 0L && f.length() != draft.sizeBytes) {
                return "第 ${idx + 1} 项大小不一致（当前 ${f.length()}，快照 ${draft.sizeBytes}）"
            }
            if (draft.mtimeMs > 0L && f.lastModified() != draft.mtimeMs) {
                return "第 ${idx + 1} 项修改时间已变化（可能下载已恢复或文件被外部修改）"
            }
            if (action.actionType in setOf(PendingActionType.RECYCLE, PendingActionType.RESIDUAL_CLEAN, PendingActionType.EXTRACT_ZIP)) {
                val expectedSha = draft.contentHash?.takeIf { it.length == 64 && it.all { ch -> ch.isDigit() || ch.lowercaseChar() in 'a'..'f' } }
                if (expectedSha != null && !Fingerprints.sha256Hex(f).equals(expectedSha, ignoreCase = true)) {
                    return "第 ${idx + 1} 项 SHA-256 与快照不一致"
                }
                val expectedQuick = draft.quickXxhash64
                if (expectedSha == null && !expectedQuick.isNullOrBlank() && f.isFile) {
                    val actualQuick = runCatching { Fingerprints.quickXxhash64Hex(f) }.getOrNull()
                    if (actualQuick != null && !actualQuick.equals(expectedQuick, ignoreCase = true)) {
                        return "第 ${idx + 1} 项快速指纹与快照不一致"
                    }
                }
            }
        }
        return null
    }

    private fun protectionBlockReason(draft: PendingItemDraft, actionType: PendingActionType, record: FileRecord?): String? =
        evaluateProtection(draft, actionType, record?.protectedFlag == true, record?.sensitiveFlag == true, record?.isFavorite == true)

    private fun protectionBlockReasonNonSuspend(draft: PendingItemDraft, actionType: PendingActionType): String? {
        if (draft.protectLocked && actionType in PROTECTED_SOURCE_ACTIONS) return "PROTECTED_LOCKED: 条目已显式锁定保护"
        return evaluatePathProtection(draft, actionType)
    }

    private fun evaluateProtection(
        draft: PendingItemDraft,
        actionType: PendingActionType,
        protectedFlag: Boolean,
        sensitiveFlag: Boolean,
        isFavorite: Boolean
    ): String? {
        if (actionType in setOf(PendingActionType.PURGE_RECYCLE, PendingActionType.RESTORE, PendingActionType.UNDO)) return null

        if (actionType in PROTECTED_SOURCE_ACTIONS) {
            if (draft.protectLocked) return "PROTECTED_LOCKED: 条目已显式锁定保护"
            if (protectedFlag) return "PROTECTED_FLAG: 软件/游戏模组或受保护依赖资源，默认禁止移动或清理"
            if (sensitiveFlag) return "PROTECTED_SENSITIVE: 高敏隐私文件禁止外移或清理"
            if (isFavorite) return "PROTECTED_FAVORITE: 已收藏文件默认禁止清理或移出"
            if (engine.isBtKeepSeedingPath(draft.sourcePath)) return "PROTECTED_BT_SEEDING: BT 保种目录遵循原位只读原则"
        }
        return evaluatePathProtection(draft, actionType)
    }

    private fun evaluatePathProtection(draft: PendingItemDraft, actionType: PendingActionType): String? {
        if (engine.isSystemProtectedPath(draft.sourcePath) && actionType != PendingActionType.CREATE_DIR) {
            return "PROTECTED_SYSTEM_DIR: 系统目录文件禁止操作"
        }
        val target = draft.targetPath
        if ((actionType == PendingActionType.MOVE || actionType == PendingActionType.RENAME || actionType == PendingActionType.CREATE_DIR) && target != null) {
            if (engine.isSystemProtectedPath(target)) return "PROTECTED_TARGET_SYSTEM_DIR: 目标位于系统保护目录"
            if (actionType != PendingActionType.CREATE_DIR && engine.isBtKeepSeedingPath(target)) return "PROTECTED_TARGET_BT_SEEDING: 目标位于 BT 保种目录"
        }
        return null
    }

    private suspend fun findRecordFor(draft: PendingItemDraft): FileRecord? = runCatching {
        indexRepository?.let { repo ->
            draft.fileId?.let { repo.getFile(it) } ?: repo.findActiveByPath(draft.sourcePath)
        }
    }.getOrNull()

    private suspend fun updateIndexMoved(fileId: FileId?, oldPath: String, newPath: String) {
        val repo = indexRepository ?: return
        val fid = fileId ?: runCatching { repo.findActiveByPath(oldPath)?.fileId }.getOrNull() ?: return
        runCatching {
            repo.applyRelocateInTx(fid, newPath, null, clockMs())
            repo.setFileStateWithFts(fid, FileState.ACTIVE.wire)
        }
    }

    private fun recycleRootDirOf(record: RecycleRecord): File {
        val trashParent = File(record.trashPath).parentFile
        if (trashParent != null && trashParent.name == InSituPaths.RECYCLE_DIR_NAME) return trashParent
        return engine.recycleDirForPath(record.originalPath)
    }

    private fun isCrossVolumeHint(sourcePath: String, targetPath: String): Boolean {
        val s = sourcePath.replace('\\', '/')
        val t = targetPath.replace('\\', '/')
        if (s.startsWith("/storage/") && t.startsWith("/storage/")) {
            val sp = s.split('/')
            val tp = t.split('/')
            return sp.getOrNull(1) != tp.getOrNull(1) || sp.getOrNull(2) != tp.getOrNull(2)
        }
        val sr = File(sourcePath).absoluteFile.toPath().root?.toString()
        val tr = File(targetPath).absoluteFile.toPath().root?.toString()
        return sr != null && tr != null && !sr.equals(tr, ignoreCase = true)
    }

    private fun actionTitle(type: PendingActionType): String = when (type) {
        PendingActionType.MOVE -> "移动文件"
        PendingActionType.RENAME -> "重命名文件"
        PendingActionType.RECYCLE -> "移入安全回收箱"
        PendingActionType.RESIDUAL_CLEAN -> "清理卸载残留"
        PendingActionType.RESTORE -> "从回收箱恢复"
        PendingActionType.UNDO -> "撤销上次操作"
        PendingActionType.CREATE_DIR -> "新建目录"
        PendingActionType.EXTRACT_ZIP -> "安全解压 ZIP"
        PendingActionType.PURGE_RECYCLE -> "彻底清理回收箱文件"
        PendingActionType.INBOX_INGEST -> "导入收件箱"
    }

    private fun reversibilityNote(type: PendingActionType): String = when (type) {
        PendingActionType.MOVE, PendingActionType.RENAME -> "同卷原子改名 / 跨卷校验复制，可在 24 小时内一键撤销"
        PendingActionType.RECYCLE, PendingActionType.RESIDUAL_CLEAN -> "软删除至应用内安全回收箱（${InSituPaths.RECYCLE_DIR_NAME}），保留 $retainDays 天可随时恢复原路径"
        PendingActionType.EXTRACT_ZIP -> "不改动原压缩包；解压写入前整包安全校验与 1.1x 空间预检，冲突自动改名不覆盖，24 小时内可撤销"
        PendingActionType.RESTORE -> "恢复至原路径，若原路径被占用自动改名为「名称 (1).ext」，绝不覆盖现有文件"
        PendingActionType.PURGE_RECYCLE -> "彻底删除回收箱内文件，不可撤销，操作前需二次确认"
        else -> "受控安全执行，全程写入审计日志"
    }

    private fun notifyMediaStore(paths: List<String?>) {
        val ctx = context ?: return
        val arr = paths.filterNotNull().filter { it.isNotBlank() }.toTypedArray()
        if (arr.isEmpty()) return
        runCatching { MediaScannerConnection.scanFile(ctx, arr, null, null) }
    }

    private fun failedReport(itemId: String, draft: PendingItemDraft, message: String): ExecutionItemReport =
        ExecutionItemReport(itemId, draft.fileId, draft.sourcePath, null, "FAILED", message, null)

    private fun simpleOutcome(actionId: ActionId, state: PendingActionState, message: String): ExecutionOutcome =
        ExecutionOutcome(actionId, state.name, 0, 0, 0, false, null, message, emptyList())

    private fun undoActionIdFragment(): String = UUID.randomUUID().toString().replace("-", "").take(12)

    companion object {
        private const val DAY_MS = 86_400_000L
        private const val UNDO_WINDOW_MS = 24L * 60L * 60L * 1000L
        private const val ORPHAN_TMP_MIN_AGE_MS = 60L * 60L * 1000L
        private val PROTECTED_SOURCE_ACTIONS = setOf(
            PendingActionType.MOVE,
            PendingActionType.RENAME,
            PendingActionType.RECYCLE,
            PendingActionType.RESIDUAL_CLEAN,
            PendingActionType.EXTRACT_ZIP
        )
    }
}
