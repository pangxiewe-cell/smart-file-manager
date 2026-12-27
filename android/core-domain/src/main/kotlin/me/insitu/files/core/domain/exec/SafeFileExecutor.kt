package me.insitu.files.core.domain.exec

import me.insitu.files.core.domain.model.ActionId
import me.insitu.files.core.domain.model.FileId
import me.insitu.files.core.domain.model.InSituPaths
import me.insitu.files.core.domain.model.RecycleId

enum class PendingActionType(val wire: String) {
    MOVE("MOVE"), RENAME("RENAME"), RECYCLE("RECYCLE"), RESTORE("RESTORE"),
    UNDO("UNDO"), CREATE_DIR("CREATE_DIR"), EXTRACT_ZIP("EXTRACT_ZIP"),
    RESIDUAL_CLEAN("RESIDUAL_CLEAN"), PURGE_RECYCLE("PURGE_RECYCLE"), INBOX_INGEST("INBOX_INGEST")
}

enum class ActionCreator(val wire: String) {
    USER_MANUAL("USER_MANUAL"), AI_CHAT("AI_CHAT"), CLEAN_RULE("CLEAN_RULE"),
    RULE_SUGGESTION("RULE_SUGGESTION"), SYSTEM_EXPIRE("SYSTEM_EXPIRE")
}

enum class ConflictStrategy(val wire: String) {
    SKIP("SKIP"), AUTO_RENAME("AUTO_RENAME"), ASK_PER_ITEM("ASK_PER_ITEM")
}

enum class SnapshotCheck { STRICT_ABORT_ON_MISMATCH }

data class PendingItemDraft(
    val fileId: FileId? = null,
    val sourcePath: String,
    val targetPath: String? = null,
    val conflictStrategy: ConflictStrategy = ConflictStrategy.AUTO_RENAME,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val contentHash: String? = null,
    val quickXxhash64: String? = null,
    val protectLocked: Boolean = false
)

data class PendingActionCreateRequest(
    val actionType: PendingActionType,
    val creator: ActionCreator,
    val items: List<PendingItemDraft>,
    val idempotencyKey: String,
    val ttlMs: Long = InSituPaths.PENDING_TTL_MS,
    val batchId: String? = null,
    val undoOfActionId: ActionId? = null,
    val zipPasswordEphemeralHandle: String? = null,
    val note: String? = null
)

data class PendingPreviewItem(
    val itemId: String,
    val fileId: FileId?,
    val displayName: String,
    val sourcePath: String,
    val targetPath: String?,
    val sizeBytes: Long,
    val conflictStrategy: ConflictStrategy,
    val selectable: Boolean,
    val lockedReason: String?,
    val sensitiveFlag: Boolean
)

data class PendingActionPreview(
    val actionId: ActionId,
    val actionType: PendingActionType,
    val creator: ActionCreator,
    val state: String,
    val title: String,
    val canExecute: Boolean,
    val disableReason: String?,
    val totalCount: Int,
    val totalBytes: Long,
    val estimatedReleasableBytes: Long,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val reversibilityNote: String,
    val crossVolumeWarning: String?,
    val items: List<PendingPreviewItem>,
    val omittedItemCount: Int = 0
)

data class ExecutionItemReport(
    val itemId: String,
    val fileId: FileId?,
    val sourcePath: String,
    val resultPath: String?,
    val status: String,
    val errorMessage: String?,
    val recycleId: RecycleId?
)

data class ExecutionOutcome(
    val actionId: ActionId,
    val finalState: String,
    val executedCount: Int,
    val failedCount: Int,
    val skippedCount: Int,
    val undoable: Boolean,
    val undoOfActionId: ActionId? = null,
    val message: String,
    val items: List<ExecutionItemReport>
)

interface SafeFileExecutor {
    suspend fun createPendingAction(request: PendingActionCreateRequest): PendingActionPreview

    suspend fun confirmAndExecute(
        actionId: ActionId,
        snapshotCheck: SnapshotCheck = SnapshotCheck.STRICT_ABORT_ON_MISMATCH
    ): ExecutionOutcome

    suspend fun undo(actionId: ActionId): ExecutionOutcome
    suspend fun restoreFromRecycleBin(recycleId: RecycleId): ExecutionOutcome
    suspend fun cancelPendingAction(actionId: ActionId): Boolean
    suspend fun reconcileInterruptedActions(): Int
}
