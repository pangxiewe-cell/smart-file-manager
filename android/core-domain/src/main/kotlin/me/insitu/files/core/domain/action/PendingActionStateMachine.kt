package me.insitu.files.core.domain.action

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.insitu.files.core.domain.model.PendingAction
import me.insitu.files.core.domain.model.PendingActionState

/**
 * Pending Action 状态机：严格校验合法状态跃迁，并通过 idempotencyKey 防 3 连击重复执行。
 * 纯 JVM 领域组件，不触碰任何文件系统或 SQLite。
 */
class PendingActionStateMachine {

    companion object {
        private val LEGAL_TRANSITIONS: Map<PendingActionState, Set<PendingActionState>> = mapOf(
            PendingActionState.PENDING to setOf(PendingActionState.CONFIRMED, PendingActionState.CANCELLED, PendingActionState.EXPIRED),
            PendingActionState.CONFIRMED to setOf(PendingActionState.EXECUTING, PendingActionState.CANCELLED, PendingActionState.EXPIRED),
            PendingActionState.EXECUTING to setOf(PendingActionState.DONE, PendingActionState.PARTIAL_FAILED, PendingActionState.FAILED),
            PendingActionState.DONE to setOf(PendingActionState.UNDONE),
            PendingActionState.PARTIAL_FAILED to setOf(PendingActionState.UNDONE),
            PendingActionState.CANCELLED to emptySet(),
            PendingActionState.EXPIRED to emptySet(),
            PendingActionState.FAILED to emptySet(),
            PendingActionState.UNDONE to emptySet()
        )

        val TERMINAL_STATES: Set<PendingActionState> =
            setOf(PendingActionState.CANCELLED, PendingActionState.EXPIRED, PendingActionState.FAILED, PendingActionState.UNDONE)

        fun canTransition(from: PendingActionState, to: PendingActionState): Boolean =
            LEGAL_TRANSITIONS[from].orEmpty().contains(to)

        fun isTerminal(state: PendingActionState): Boolean = state in TERMINAL_STATES
    }

    private val stateLock = Any()
    private val idempotencyMutex = Mutex()
    private val statesByActionId = HashMap<String, PendingActionState>()
    private val idempotencyResults = HashMap<String, Any?>()
    private val idempotencyActionStates = HashMap<String, PendingActionState>()

    fun initialState(): PendingActionState = PendingActionState.PENDING

    fun validateTransition(from: PendingActionState, to: PendingActionState): Boolean {
        if (!canTransition(from, to)) {
            throw IllegalStateException("Illegal pending action transition: $from -> $to")
        }
        return true
    }

    fun next(
        current: PendingActionState,
        target: PendingActionState,
        nowMs: Long = 0L,
        expiresAtMs: Long = Long.MAX_VALUE
    ): PendingActionState {
        if (current == PendingActionState.PENDING && target == PendingActionState.CONFIRMED && nowMs >= expiresAtMs) {
            return PendingActionState.EXPIRED
        }
        validateTransition(current, target)
        return target
    }

    fun transition(
        action: PendingAction,
        target: PendingActionState,
        nowMs: Long = System.currentTimeMillis()
    ): PendingAction = synchronized(stateLock) {
        val remembered = statesByActionId[action.actionId] ?: action.state
        val effectiveCurrent = if (remembered == PendingActionState.PENDING && nowMs >= action.expiresAtMs) {
            PendingActionState.EXPIRED
        } else remembered
        val nextState = next(effectiveCurrent, target, nowMs, action.expiresAtMs)
        statesByActionId[action.actionId] = nextState
        action.copy(
            state = nextState,
            confirmedAtMs = if (nextState == PendingActionState.CONFIRMED) nowMs else action.confirmedAtMs,
            finishedAtMs = if (nextState in setOf(PendingActionState.DONE, PendingActionState.PARTIAL_FAILED, PendingActionState.FAILED, PendingActionState.UNDONE)) nowMs else action.finishedAtMs
        )
    }

    fun stateOf(actionId: String): PendingActionState? = synchronized(stateLock) { statesByActionId[actionId] }

    /**
     * 同一 idempotencyKey 首次调用执行 block，后续重复确认直接幂等返回首次结果，绝不重复执行物理动作。
     */
    @Suppress("UNCHECKED_CAST")
    suspend fun <T> confirmAndExecuteOnce(
        idempotencyKey: String,
        nowMs: Long = System.currentTimeMillis(),
        expiresAtMs: Long = Long.MAX_VALUE,
        block: suspend () -> T
    ): T = idempotencyMutex.withLock {
        require(idempotencyKey.isNotBlank()) { "idempotencyKey must not be blank" }
        if (idempotencyResults.containsKey(idempotencyKey)) {
            return@withLock idempotencyResults[idempotencyKey] as T
        }
        if (nowMs >= expiresAtMs) {
            synchronized(stateLock) { idempotencyActionStates[idempotencyKey] = PendingActionState.EXPIRED }
            throw IllegalStateException("Pending action has expired")
        }
        synchronized(stateLock) { idempotencyActionStates[idempotencyKey] = PendingActionState.EXECUTING }
        val result = block()
        idempotencyResults[idempotencyKey] = result
        synchronized(stateLock) { idempotencyActionStates[idempotencyKey] = PendingActionState.DONE }
        result
    }

    fun idempotencyState(idempotencyKey: String): PendingActionState? =
        synchronized(stateLock) { idempotencyActionStates[idempotencyKey] }
}
