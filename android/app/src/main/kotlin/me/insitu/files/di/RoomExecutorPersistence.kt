package me.insitu.files.di

import androidx.room.Transactor
import androidx.room.useWriterConnection
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.insitu.files.core.data.db.InSituDatabase
import me.insitu.files.core.data.db.entities.ActionLogEntity
import me.insitu.files.core.data.db.entities.PendingActionEntity
import me.insitu.files.core.data.db.entities.PendingActionItemEntity
import me.insitu.files.core.data.db.entities.RecycleBinEntity
import me.insitu.files.core.domain.exec.ActionCreator
import me.insitu.files.core.domain.exec.ConflictStrategy
import me.insitu.files.core.domain.exec.ExecutionItemReport
import me.insitu.files.core.domain.exec.ExecutionOutcome
import me.insitu.files.core.domain.exec.PendingActionType
import me.insitu.files.core.domain.exec.PendingItemDraft
import me.insitu.files.core.domain.model.ActionId
import me.insitu.files.core.domain.model.PendingAction
import me.insitu.files.core.domain.model.PendingActionItem
import me.insitu.files.core.domain.model.PendingActionState
import me.insitu.files.core.domain.model.RecycleId
import me.insitu.files.core.storage.executor.ActionAuditEvent
import me.insitu.files.core.storage.executor.ActionAuditLogger
import me.insitu.files.core.storage.executor.PendingActionRecord
import me.insitu.files.core.storage.executor.PendingActionStore
import me.insitu.files.core.storage.executor.RecycleBinState
import me.insitu.files.core.storage.executor.RecycleBinStore
import me.insitu.files.core.storage.executor.RecycleRecord

/** 供 PendingActionStore 与 RecycleBinStore 共享 recycleId → actionId 归属映射，满足外键约束。 */
class ExecutorRecycleActionIndex {
    private val byRecycleId = ConcurrentHashMap<RecycleId, ActionId>()

    fun remember(recycleId: RecycleId, actionId: ActionId) {
        byRecycleId[recycleId] = actionId
    }

    fun actionIdOf(recycleId: RecycleId): ActionId? = byRecycleId[recycleId]
}

private val persistenceJson = Json { ignoreUnknownKeys = true }

@Serializable
private data class ReportDto(
    val itemId: String,
    val fileId: String? = null,
    val sourcePath: String,
    val resultPath: String? = null,
    val status: String,
    val errorMessage: String? = null,
    val recycleId: String? = null
)

@Serializable
private data class PendingAuxPayload(
    val zipPasswordEphemeralHandle: String? = null,
    val itemReports: List<ReportDto> = emptyList(),
    val lastOutcomeMessage: String? = null,
    val extractedPaths: List<String> = emptyList()
)

private fun ExecutionItemReport.toDto(): ReportDto = ReportDto(
    itemId = itemId,
    fileId = fileId,
    sourcePath = sourcePath,
    resultPath = resultPath,
    status = status,
    errorMessage = errorMessage,
    recycleId = recycleId
)

private fun ReportDto.toDomain(): ExecutionItemReport = ExecutionItemReport(
    itemId = itemId,
    fileId = fileId,
    sourcePath = sourcePath,
    resultPath = resultPath,
    status = status,
    errorMessage = errorMessage,
    recycleId = recycleId
)

/** PendingAction / 执行结果持久化到 Room（pending_actions + pending_action_items）。 */
class RoomPendingActionStore(
    private val db: InSituDatabase,
    private val recycleActionIndex: ExecutorRecycleActionIndex
) : PendingActionStore {

    override suspend fun findByIdempotencyKey(key: String): PendingActionRecord? =
        db.pendingActionDao().findByIdempotencyKey(key)?.let { load(it) }

    override suspend fun get(actionId: ActionId): PendingActionRecord? =
        db.pendingActionDao().getById(actionId)?.let { load(it) }

    override suspend fun insert(record: PendingActionRecord) = persist(record)

    override suspend fun update(record: PendingActionRecord) = persist(record)

    override suspend fun listAll(): List<PendingActionRecord> =
        db.pendingActionDao().listRecent(MAX_ACTIONS, 0).mapNotNull { load(it) }

    private suspend fun persist(record: PendingActionRecord) {
        val action = record.action
        val now = System.currentTimeMillis()
        val aux = PendingAuxPayload(
            zipPasswordEphemeralHandle = record.zipPasswordEphemeralHandle,
            itemReports = record.itemReports.map { it.toDto() },
            lastOutcomeMessage = record.lastOutcome?.message,
            extractedPaths = record.extractedPaths
        )
        val entity = PendingActionEntity(
            actionId = action.actionId,
            actionType = action.actionType.name,
            creator = action.creator.name,
            state = action.state.name,
            idempotencyKey = action.idempotencyKey,
            batchId = action.batchId,
            undoOfActionId = action.undoOfActionId,
            totalCount = action.items.size,
            totalBytes = record.drafts.sumOf { it.sizeBytes.coerceAtLeast(0L) },
            payloadJson = persistenceJson.encodeToString(aux),
            createdAtMs = action.createdAtMs,
            updatedAtMs = now,
            expiresAtMs = action.expiresAtMs,
            confirmedAtMs = action.confirmedAtMs,
            finishedAtMs = action.finishedAtMs
        )
        val items = action.items.mapIndexed { index, item ->
            val report = record.itemReports.firstOrNull { it.itemId == item.itemId }
            PendingActionItemEntity(
                itemId = item.itemId,
                actionId = action.actionId,
                ordinal = index,
                fileId = item.fileId,
                sourcePath = item.sourcePath,
                targetPath = item.targetPath,
                sizeBytes = item.sizeBytes,
                mtimeMs = item.mtimeMs,
                contentHash = item.contentHash,
                quickXxhash64 = record.drafts.getOrNull(index)?.quickXxhash64,
                conflictStrategy = item.conflictStrategy.name,
                itemState = item.itemState,
                resultPath = record.resultPathsByItemId[item.itemId] ?: report?.resultPath,
                recycleId = record.recycleIdsByItemId[item.itemId] ?: report?.recycleId,
                errorMessage = report?.errorMessage,
                updatedAtMs = now
            )
        }
        db.useWriterConnection { transactor ->
            transactor.withTransaction(Transactor.SQLiteTransactionType.IMMEDIATE) {
                db.pendingActionDao().upsert(entity)
                db.pendingActionItemDao().upsertItems(items)
            }
        }
        for ((_, recycleId) in record.recycleIdsByItemId) {
            recycleActionIndex.remember(recycleId, action.actionId)
        }
        for (report in record.itemReports) {
            report.recycleId?.let { recycleActionIndex.remember(it, action.actionId) }
        }
    }

    private suspend fun load(entity: PendingActionEntity): PendingActionRecord? {
        val itemEntities = db.pendingActionItemDao().listByAction(entity.actionId)
        val actionType = runCatching { PendingActionType.valueOf(entity.actionType) }.getOrNull() ?: return null
        val creator = runCatching { ActionCreator.valueOf(entity.creator) }.getOrDefault(ActionCreator.USER_MANUAL)
        val state = runCatching { PendingActionState.valueOf(entity.state) }.getOrDefault(PendingActionState.PENDING)
        val aux = runCatching { persistenceJson.decodeFromString<PendingAuxPayload>(entity.payloadJson) }
            .getOrDefault(PendingAuxPayload())
        val reports = aux.itemReports.map { it.toDomain() }
        val items = itemEntities.map { row ->
            PendingActionItem(
                itemId = row.itemId,
                fileId = row.fileId,
                sourcePath = row.sourcePath,
                targetPath = row.targetPath,
                sizeBytes = row.sizeBytes,
                mtimeMs = row.mtimeMs,
                contentHash = row.contentHash,
                conflictStrategy = runCatching { ConflictStrategy.valueOf(row.conflictStrategy) }
                    .getOrDefault(ConflictStrategy.AUTO_RENAME),
                protectLocked = row.itemState == "PROTECTED_LOCKED",
                itemState = row.itemState
            )
        }
        val drafts = items.map { item ->
            PendingItemDraft(
                fileId = item.fileId,
                sourcePath = item.sourcePath,
                targetPath = item.targetPath,
                conflictStrategy = item.conflictStrategy,
                sizeBytes = item.sizeBytes,
                mtimeMs = item.mtimeMs,
                contentHash = item.contentHash,
                quickXxhash64 = itemEntities.firstOrNull { it.itemId == item.itemId }?.quickXxhash64,
                protectLocked = item.protectLocked
            )
        }
        val action = PendingAction(
            actionId = entity.actionId,
            actionType = actionType,
            creator = creator,
            state = state,
            idempotencyKey = entity.idempotencyKey,
            items = items,
            createdAtMs = entity.createdAtMs,
            expiresAtMs = entity.expiresAtMs,
            confirmedAtMs = entity.confirmedAtMs,
            finishedAtMs = entity.finishedAtMs,
            batchId = entity.batchId,
            undoOfActionId = entity.undoOfActionId
        )
        val lastOutcome: ExecutionOutcome? = aux.lastOutcomeMessage?.let { msg ->
            ExecutionOutcome(
                actionId = entity.actionId,
                finalState = state.name,
                executedCount = reports.count { it.status == "EXECUTED" },
                failedCount = reports.count { it.status == "FAILED" },
                skippedCount = reports.count { it.status == "SKIPPED" },
                undoable = false,
                message = msg,
                items = reports
            )
        }
        return PendingActionRecord(
            action = action,
            drafts = drafts,
            zipPasswordEphemeralHandle = aux.zipPasswordEphemeralHandle,
            itemReports = reports,
            lastOutcome = lastOutcome,
            extractedPaths = aux.extractedPaths,
            resultPathsByItemId = itemEntities.mapNotNull { row -> row.resultPath?.let { row.itemId to it } }.toMap(),
            recycleIdsByItemId = itemEntities.mapNotNull { row -> row.recycleId?.let { row.itemId to it } }.toMap()
        )
    }

    companion object {
        private const val MAX_ACTIONS: Int = 5_000
    }
}

/** 安全回收箱台账持久化到 Room（recycle_bin）。 */
class RoomRecycleBinStore(
    private val db: InSituDatabase,
    private val recycleActionIndex: ExecutorRecycleActionIndex
) : RecycleBinStore {

    override suspend fun insert(record: RecycleRecord) {
        val actionId = recycleActionIndex.actionIdOf(record.recycleId) ?: ensureMetaAction(record.recycleId)
        db.recycleBinDao().upsert(record.toEntity(actionId))
    }

    override suspend fun get(recycleId: RecycleId): RecycleRecord? =
        db.recycleBinDao().getById(recycleId)?.toDomain()

    override suspend fun update(record: RecycleRecord) {
        val existingActionId = db.recycleBinDao().getById(record.recycleId)?.actionId
        val actionId = existingActionId ?: recycleActionIndex.actionIdOf(record.recycleId)
        ?: ensureMetaAction(record.recycleId)
        db.recycleBinDao().upsert(record.toEntity(actionId))
    }

    override suspend fun listAll(): List<RecycleRecord> = listInBin()

    override suspend fun listInBin(): List<RecycleRecord> =
        db.recycleBinDao().listInBin(MAX_ENTRIES, 0).map { it.toDomain() }

    override suspend fun countInBin(): Int = db.recycleBinDao().countInBin()

    /** 无主动作记录时补一条最小化审计壳，确保 recycle_bin.action_id 外键成立。 */
    private suspend fun ensureMetaAction(recycleId: RecycleId): ActionId {
        val actionId = "act_meta_$recycleId"
        val now = System.currentTimeMillis()
        val entity = PendingActionEntity(
            actionId = actionId,
            actionType = PendingActionType.RECYCLE.name,
            creator = ActionCreator.SYSTEM_EXPIRE.name,
            state = PendingActionState.DONE.name,
            idempotencyKey = "meta:$recycleId",
            totalCount = 1,
            payloadJson = "{}",
            createdAtMs = now,
            updatedAtMs = now,
            expiresAtMs = now,
            confirmedAtMs = now,
            finishedAtMs = now
        )
        if (db.pendingActionDao().getById(actionId) == null) {
            db.pendingActionDao().upsert(entity)
        }
        return actionId
    }

    companion object {
        private const val MAX_ENTRIES: Int = 20_000
    }
}

private fun RecycleRecord.toEntity(actionId: ActionId): RecycleBinEntity = RecycleBinEntity(
    recycleId = recycleId,
    actionId = actionId,
    fileId = fileId,
    originalPath = originalPath,
    trashPath = trashPath,
    volumeId = volumeId,
    originalName = trashPath.substringAfterLast('/'),
    sizeBytes = sizeBytes,
    sha256 = sha256,
    deletedAtMs = deletedAtMs,
    retainUntilMs = retainUntilMs,
    state = state.wire,
    restoredPath = restoredPath
)

private fun RecycleBinEntity.toDomain(): RecycleRecord = RecycleRecord(
    recycleId = recycleId,
    originalPath = originalPath,
    trashPath = trashPath,
    sizeBytes = sizeBytes,
    mtimeMs = deletedAtMs,
    sha256 = sha256,
    fileId = fileId,
    volumeId = volumeId,
    deletedAtMs = deletedAtMs,
    retainUntilMs = retainUntilMs,
    state = runCatching { RecycleBinState.fromWire(state) }.getOrDefault(RecycleBinState.IN_BIN),
    restoredPath = restoredPath
)

/** 物理操作审计事件落库到 Room（action_logs）。 */
class RoomActionAuditLogger(
    private val db: InSituDatabase
) : ActionAuditLogger {
    override suspend fun record(event: ActionAuditEvent) {
        val now = event.occurredAtMs
        db.actionLogDao().insert(
            ActionLogEntity(
                logId = "log_" + UUID.randomUUID().toString().replace("-", ""),
                actionId = event.actionId,
                itemId = event.itemId,
                actionType = event.actionType.name,
                triggerSource = event.creatorWire.ifBlank { ActionCreator.USER_MANUAL.wire },
                eventKind = event.eventKind,
                sourcePath = event.sourcePath,
                targetPath = event.targetPath,
                result = event.result,
                errorReason = event.reasonCode?.let { code ->
                    listOfNotNull(code, event.detail).joinToString(": ")
                } ?: event.detail,
                bytesAffected = event.bytesAffected,
                crossVolume = event.crossVolume,
                createdAtMs = now
            )
        )
    }
}
