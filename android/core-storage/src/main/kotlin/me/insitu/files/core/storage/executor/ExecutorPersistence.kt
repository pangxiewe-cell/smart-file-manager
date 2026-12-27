package me.insitu.files.core.storage.executor

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import me.insitu.files.core.domain.exec.ConflictStrategy
import me.insitu.files.core.domain.exec.ExecutionOutcome
import me.insitu.files.core.domain.exec.ExecutionItemReport
import me.insitu.files.core.domain.exec.PendingActionType
import me.insitu.files.core.domain.exec.PendingItemDraft
import me.insitu.files.core.domain.model.ActionId
import me.insitu.files.core.domain.model.PendingAction
import me.insitu.files.core.domain.model.PendingActionItem
import me.insitu.files.core.domain.model.PendingActionState
import me.insitu.files.core.domain.model.RecycleId

/**
 * `SafeFileExecutor` 的持久化端口与默认线程安全内存实现。
 *
 * 领域层 `IndexRepository` 聚焦文件索引与 FTS，不覆盖 `pending_actions` / `recycle_bin` / `action_logs`；
 * 为避免反向依赖 `:core-data`（Room），此处定义端口，由 `:app` 后续注入 Room 实现。
 * 默认实现纯 JVM 可运行，且不含任何物理文件写原语。
 */

data class PendingActionRecord(
    val action: PendingAction,
    val drafts: List<PendingItemDraft>,
    val zipPasswordEphemeralHandle: String? = null,
    val itemReports: List<ExecutionItemReport> = emptyList(),
    val lastOutcome: ExecutionOutcome? = null,
    val extractedPaths: List<String> = emptyList(),
    val resultPathsByItemId: Map<String, String> = emptyMap(),
    val recycleIdsByItemId: Map<String, RecycleId> = emptyMap()
)

interface PendingActionStore {
    suspend fun findByIdempotencyKey(key: String): PendingActionRecord?
    suspend fun get(actionId: ActionId): PendingActionRecord?
    suspend fun insert(record: PendingActionRecord)
    suspend fun update(record: PendingActionRecord)
    suspend fun listAll(): List<PendingActionRecord>
}

class InMemoryPendingActionStore : PendingActionStore {
    private val lock = Any()
    private val byId = LinkedHashMap<String, PendingActionRecord>()

    override suspend fun findByIdempotencyKey(key: String): PendingActionRecord? = synchronized(lock) {
        byId.values.firstOrNull { it.action.idempotencyKey == key }
    }

    override suspend fun get(actionId: ActionId): PendingActionRecord? = synchronized(lock) {
        byId[actionId]
    }

    override suspend fun insert(record: PendingActionRecord) {
        synchronized(lock) { byId[record.action.actionId] = record }
    }

    override suspend fun update(record: PendingActionRecord) {
        synchronized(lock) { byId[record.action.actionId] = record }
    }

    override suspend fun listAll(): List<PendingActionRecord> = synchronized(lock) { byId.values.toList() }
}

enum class RecycleBinState(val wire: String) {
    IN_BIN("IN_BIN"), RESTORED("RESTORED"), PURGED("PURGED");

    companion object {
        fun fromWire(value: String): RecycleBinState =
            entries.firstOrNull { it.wire == value } ?: IN_BIN
    }
}

data class RecycleRecord(
    val recycleId: RecycleId,
    val originalPath: String,
    val trashPath: String,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val sha256: String?,
    val fileId: String?,
    val volumeId: String,
    val deletedAtMs: Long,
    val retainUntilMs: Long,
    val state: RecycleBinState = RecycleBinState.IN_BIN,
    val restoredPath: String? = null
)

interface RecycleBinStore {
    suspend fun insert(record: RecycleRecord)
    suspend fun get(recycleId: RecycleId): RecycleRecord?
    suspend fun update(record: RecycleRecord)
    suspend fun listAll(): List<RecycleRecord>
    suspend fun listInBin(): List<RecycleRecord>
    suspend fun countInBin(): Int
}

class InMemoryRecycleBinStore : RecycleBinStore {
    private val lock = Any()
    private val byId = LinkedHashMap<String, RecycleRecord>()

    override suspend fun insert(record: RecycleRecord) {
        synchronized(lock) { byId[record.recycleId] = record }
    }

    override suspend fun get(recycleId: RecycleId): RecycleRecord? = synchronized(lock) {
        byId[recycleId]
    }

    override suspend fun update(record: RecycleRecord) {
        synchronized(lock) { byId[record.recycleId] = record }
    }

    override suspend fun listAll(): List<RecycleRecord> = synchronized(lock) { byId.values.toList() }

    override suspend fun listInBin(): List<RecycleRecord> = synchronized(lock) {
        byId.values.filter { it.state == RecycleBinState.IN_BIN }
    }

    override suspend fun countInBin(): Int = synchronized(lock) {
        byId.values.count { it.state == RecycleBinState.IN_BIN }
    }
}

data class ActionAuditEvent(
    val actionId: ActionId,
    val actionType: PendingActionType,
    val creatorWire: String,
    val occurredAtMs: Long,
    val itemId: String?,
    val sourcePath: String?,
    val targetPath: String?,
    /** 对齐 `action_logs.result` CHECK：SUCCESS / FAILED / PARTIAL / SKIPPED / REJECTED_PROTECTED */
    val result: String,
    /** 对齐 `action_logs.event_kind` CHECK：FILE_OP / PROTECTION_BLOCK / SECURITY_EVENT */
    val eventKind: String = "FILE_OP",
    val reasonCode: String? = null,
    val detail: String? = null,
    val bytesAffected: Long = 0L,
    val crossVolume: Boolean = false
)

interface ActionAuditLogger {
    suspend fun record(event: ActionAuditEvent)
}

class InMemoryActionAuditLogger : ActionAuditLogger {
    private val events = ArrayList<ActionAuditEvent>()

    override suspend fun record(event: ActionAuditEvent) {
        synchronized(events) { events.add(event) }
    }

    fun snapshot(): List<ActionAuditEvent> = synchronized(events) { events.toList() }
}

/**
 * ZIP 密码临时内存保险箱：密码明文 `CharArray` 只活在内存 Map 中，
 * `PendingAction` / SQLite / 日志里只存随机句柄字符串；消费后由调用方立即清零原数组。
 */
class EphemeralPasswordVault {
    private val passwords = ConcurrentHashMap<String, CharArray>()

    fun put(password: CharArray): String {
        require(password.isNotEmpty()) { "password must not be empty" }
        val handle = "pwd_" + UUID.randomUUID().toString().replace("-", "")
        passwords[handle] = password.copyOf()
        return handle
    }

    fun consumeAndWipe(handle: String?): CharArray? {
        if (handle.isNullOrBlank()) return null
        val value = passwords.remove(handle) ?: return null
        return value
    }

    fun wipe(handle: String?) {
        if (handle.isNullOrBlank()) return
        val existing = passwords.remove(handle)
        existing?.fill('\u0000')
    }

    fun contains(handle: String?): Boolean = handle != null && passwords.containsKey(handle)

    /** 测试与诊断只读检查：确认内存中已无指定句柄。 */
    fun handleCount(): Int = passwords.size
}

/** 将草稿映射为领域持久化模型 `PendingActionItem`（纯函数）。 */
internal fun PendingItemDraft.toDomainItem(itemId: String): PendingActionItem = PendingActionItem(
    itemId = itemId,
    fileId = fileId,
    sourcePath = sourcePath,
    targetPath = targetPath,
    sizeBytes = sizeBytes,
    mtimeMs = mtimeMs,
    contentHash = contentHash,
    conflictStrategy = conflictStrategy,
    protectLocked = protectLocked,
    itemState = "PENDING"
)

internal fun PendingActionItem.effectiveConflictStrategy(): ConflictStrategy = conflictStrategy

internal fun PendingActionState.isFinalized(): Boolean =
    this == PendingActionState.DONE || this == PendingActionState.PARTIAL_FAILED ||
        this == PendingActionState.FAILED || this == PendingActionState.CANCELLED ||
        this == PendingActionState.EXPIRED || this == PendingActionState.UNDONE
