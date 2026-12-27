package me.insitu.files.core.domain.budget

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.insitu.files.core.domain.ai.BudgetReservation
import me.insitu.files.core.domain.ai.MonotonicPeriodClock
import me.insitu.files.core.domain.ai.ReservationOutcome
import me.insitu.files.core.domain.ai.ReservationState
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

data class BudgetWarningEvent(
    val scope: String,
    val periodType: String,
    val periodKey: String,
    val usedAndReservedTokens: Long,
    val limitTokens: Long,
    val threshold: Double = 0.8
)

data class BudgetLedgerSnapshot(
    val scope: String,
    val dayKey: String,
    val monthKey: String,
    val dayUsed: Long,
    val dayReserved: Long,
    val monthUsed: Long,
    val monthReserved: Long,
    val dailyLimit: Long,
    val monthlyLimit: Long,
    val dayPeriodResets: Long,
    val monthPeriodResets: Long,
    val activeReservations: Int
)

open class MonotonicPeriodClockImpl(
    initialMaxEpochDay: Long? = null,
    private val zoneId: ZoneId = ZoneId.of("Asia/Shanghai"),
    private val onMaxEpochDayChanged: (Long) -> Unit = {}
) : MonotonicPeriodClock {
    private var maxEpochDay: Long? = initialMaxEpochDay

    @Synchronized
    fun effectiveEpochDay(nowWallMs: Long): Long {
        val candidate = Instant.ofEpochMilli(nowWallMs).atZone(zoneId).toLocalDate().toEpochDay()
        val current = maxEpochDay
        if (current == null || candidate > current) {
            maxEpochDay = candidate
            onMaxEpochDayChanged(candidate)
            return candidate
        }
        return current
    }

    @Synchronized
    override fun dayKey(nowWallMs: Long): String = LocalDate.ofEpochDay(effectiveEpochDay(nowWallMs)).toString()

    @Synchronized
    override fun monthKey(nowWallMs: Long): String =
        LocalDate.ofEpochDay(effectiveEpochDay(nowWallMs)).toString().take(7)
}

typealias DefaultMonotonicPeriodClock = MonotonicPeriodClockImpl

/**
 * 并发安全预算账本：单互斥锁保护「日/月用量 + 在途预占」不变式 U + R <= L。
 * 预占与结算通过 reservationId 幂等；80% 告警在锁内原子翻转标记，每周期每 scope 仅一次。
 */
open class BudgetLedger(
    private val dailyLimitTokens: Long = 100_000L,
    private val monthlyLimitTokens: Long = 2_000_000L,
    private val roleDailyLimits: Map<String, Long> = emptyMap(),
    private val roleMonthlyLimits: Map<String, Long> = emptyMap(),
    private val warnThreshold: Double = 0.8,
    private val nowWallMs: () -> Long = { System.currentTimeMillis() },
    private val clock: MonotonicPeriodClock = MonotonicPeriodClockImpl()
) {
    private data class Bucket(var limit: Long, var used: Long = 0L, var reserved: Long = 0L, var warnNotified: Boolean = false)
    private data class StoredReservation(val data: BudgetReservation, val globalBucketKeys: Boolean)

    private val mutex = Mutex()
    private var activeDailyLimit: Long = dailyLimitTokens
    private var activeMonthlyLimit: Long = monthlyLimitTokens
    private val dayBuckets = HashMap<Triple<String, String, String>, Bucket>()
    private val monthBuckets = HashMap<Triple<String, String, String>, Bucket>()
    private val reservations = HashMap<String, StoredReservation>()
    private val dayResetsByScope = HashMap<String, Long>()
    private val monthResetsByScope = HashMap<String, Long>()
    private val lastDayKeyByScope = HashMap<String, String>()
    private val lastMonthKeyByScope = HashMap<String, String>()
    private val warningLog = ArrayList<BudgetWarningEvent>()
    private var globalPausedFlag = false

    private val _warnings = MutableSharedFlow<BudgetWarningEvent>(extraBufferCapacity = 64)
    val warnings: SharedFlow<BudgetWarningEvent> = _warnings.asSharedFlow()

    open suspend fun reserve(scope: String, estimatedMaxTokens: Long, ttlMs: Long = 300_000L): ReservationOutcome =
        mutex.withLock {
            require(scope.isNotBlank()) { "scope must not be blank" }
            require(estimatedMaxTokens >= 0L) { "estimatedMaxTokens must be non-negative" }
            require(ttlMs > 0L) { "ttlMs must be positive" }

            val now = nowWallMs()
            val dayKey = clock.dayKey(now)
            val monthKey = clock.monthKey(now)
            trackPeriodChange(scope, dayKey, monthKey)

            val targets = mutableListOf<Pair<String, MutableList<Bucket>>>()
            targets.add(scope to mutableListOf(dayBucket(dayKey, scope), monthBucket(monthKey, scope)))
            if (scope != "GLOBAL") {
                targets.add("GLOBAL" to mutableListOf(dayBucket(dayKey, "GLOBAL"), monthBucket(monthKey, "GLOBAL")))
            }

            for ((targetScope, pair) in targets) {
                val dayB = pair[0]
                val monthB = pair[1]
                if (dayB.limit <= 0L || dayB.used + dayB.reserved + estimatedMaxTokens > dayB.limit) {
                    return@withLock ReservationOutcome.Blocked(
                        targetScope, "DAY", dayB.limit, dayB.used, dayB.reserved
                    )
                }
                if (monthB.limit <= 0L || monthB.used + monthB.reserved + estimatedMaxTokens > monthB.limit) {
                    return@withLock ReservationOutcome.Blocked(
                        targetScope, "MONTH", monthB.limit, monthB.used, monthB.reserved
                    )
                }
            }

            for ((_, pair) in targets) {
                pair[0].reserved += estimatedMaxTokens
                pair[1].reserved += estimatedMaxTokens
            }
            for ((targetScope, pair) in targets) {
                maybeEmit80Warning(targetScope, dayKey, "DAY", pair[0])
                maybeEmit80Warning(targetScope, monthKey, "MONTH", pair[1])
            }

            val reservationId = UUID.randomUUID().toString()
            val record = BudgetReservation(
                reservationId = reservationId,
                scope = scope,
                dayKey = dayKey,
                monthKey = monthKey,
                reservedTokens = estimatedMaxTokens,
                state = ReservationState.RESERVED,
                createdAtMs = now,
                expiresAtMs = now + ttlMs
            )
            reservations[reservationId] = StoredReservation(record, scope != "GLOBAL")
            ReservationOutcome.Reserved(record)
        }

    open suspend fun settle(reservationId: String, actualTotalTokens: Long, isEstimated: Boolean = false) {
        require(actualTotalTokens >= 0L) { "actualTotalTokens must be non-negative" }
        mutex.withLock {
            val stored = reservations[reservationId] ?: return@withLock
            if (stored.data.state != ReservationState.RESERVED) return@withLock
            val amount = stored.data.reservedTokens
            val scopes = if (stored.globalBucketKeys) listOf(stored.data.scope, "GLOBAL") else listOf(stored.data.scope)
            for (s in scopes) {
                val dayB = dayBuckets[Triple(stored.data.dayKey, "DAY", s)]
                val monthB = monthBuckets[Triple(stored.data.monthKey, "MONTH", s)]
                if (dayB != null) {
                    dayB.reserved = (dayB.reserved - amount).coerceAtLeast(0L)
                    dayB.used = safeAdd(dayB.used, actualTotalTokens)
                    maybeEmit80Warning(s, stored.data.dayKey, "DAY", dayB)
                }
                if (monthB != null) {
                    monthB.reserved = (monthB.reserved - amount).coerceAtLeast(0L)
                    monthB.used = safeAdd(monthB.used, actualTotalTokens)
                    maybeEmit80Warning(s, stored.data.monthKey, "MONTH", monthB)
                }
            }
            reservations[reservationId] = stored.copy(data = stored.data.copy(state = ReservationState.SETTLED))
        }
    }

    open suspend fun release(reservationId: String) {
        mutex.withLock { releaseLocked(reservationId, ReservationState.RELEASED) }
    }

    open suspend fun releaseExpiredReservations(nowMs: Long): Int = mutex.withLock {
        val expiredIds = reservations.values
            .filter { it.data.state == ReservationState.RESERVED && it.data.expiresAtMs <= nowMs }
            .map { it.data.reservationId }
        expiredIds.forEach { releaseLocked(it, ReservationState.EXPIRED) }
        expiredIds.size
    }

    open suspend fun warn80TriggeredAndMark(scope: String): Boolean = mutex.withLock {
        val now = nowWallMs()
        val dayKey = clock.dayKey(now)
        val monthKey = clock.monthKey(now)
        trackPeriodChange(scope, dayKey, monthKey)
        var marked = false
        val dayB = dayBucket(dayKey, scope)
        val monthB = monthBucket(monthKey, scope)
        if (crossedThreshold(dayB)) {
            if (!dayB.warnNotified) {
                dayB.warnNotified = true
                marked = true
                recordWarning(BudgetWarningEvent(scope, "DAY", dayKey, dayB.used + dayB.reserved, dayB.limit, warnThreshold))
            }
        }
        if (crossedThreshold(monthB)) {
            if (!monthB.warnNotified) {
                monthB.warnNotified = true
                marked = true
                recordWarning(BudgetWarningEvent(scope, "MONTH", monthKey, monthB.used + monthB.reserved, monthB.limit, warnThreshold))
            }
        }
        marked
    }

    open suspend fun isAiGloballyPaused(): Boolean = mutex.withLock {
        if (globalPausedFlag || activeDailyLimit <= 0L || activeMonthlyLimit <= 0L) return@withLock true
        val now = nowWallMs()
        val dayKey = clock.dayKey(now)
        val monthKey = clock.monthKey(now)
        val db = dayBucket(dayKey, "GLOBAL")
        val mb = monthBucket(monthKey, "GLOBAL")
        db.used + db.reserved >= db.limit || mb.used + mb.reserved >= mb.limit
    }

    suspend fun setGlobalPaused(paused: Boolean) {
        mutex.withLock { globalPausedFlag = paused }
    }

    /** 更新 GLOBAL 生效日/月上限，以及之后新建的桶上限；保留所有在途预占与不变式 U + R <= L。 */
    open suspend fun updateLimits(daily: Long, monthly: Long) = mutex.withLock {
        require(daily >= 0L) { "daily limit must be non-negative" }
        require(monthly >= 0L) { "monthly limit must be non-negative" }
        activeDailyLimit = daily
        activeMonthlyLimit = monthly
        dayBuckets.forEach { (key, bucket) -> if (key.third == "GLOBAL") bucket.limit = daily }
        monthBuckets.forEach { (key, bucket) -> if (key.third == "GLOBAL") bucket.limit = monthly }
    }

    /** 将持久化用量恢复到指定日/月桶，不覆盖已有在途预占、不突破 U + R <= L，也不重复触发 80% 告警。 */
    open suspend fun restorePeriodUsage(
        scope: String,
        dayKey: String,
        dayUsed: Long,
        monthKey: String,
        monthUsed: Long
    ) = mutex.withLock {
        require(scope.isNotBlank()) { "scope must not be blank" }
        val dayB = dayBucket(dayKey, scope)
        val monthB = monthBucket(monthKey, scope)
        dayB.used = maxOf(dayB.used, dayUsed.coerceAtLeast(0L))
            .coerceAtMost((dayB.limit - dayB.reserved).coerceAtLeast(0L))
        monthB.used = maxOf(monthB.used, monthUsed.coerceAtLeast(0L))
            .coerceAtMost((monthB.limit - monthB.reserved).coerceAtLeast(0L))
        if (crossedThreshold(dayB)) dayB.warnNotified = true
        if (crossedThreshold(monthB)) monthB.warnNotified = true
    }

    suspend fun snapshot(scope: String = "GLOBAL"): BudgetLedgerSnapshot = mutex.withLock {
        val now = nowWallMs()
        val dayKey = clock.dayKey(now)
        val monthKey = clock.monthKey(now)
        trackPeriodChange(scope, dayKey, monthKey)
        val db = dayBucket(dayKey, scope)
        val mb = monthBucket(monthKey, scope)
        BudgetLedgerSnapshot(
            scope = scope,
            dayKey = dayKey,
            monthKey = monthKey,
            dayUsed = db.used,
            dayReserved = db.reserved,
            monthUsed = mb.used,
            monthReserved = mb.reserved,
            dailyLimit = db.limit,
            monthlyLimit = mb.limit,
            dayPeriodResets = dayResetsByScope[scope] ?: 0L,
            monthPeriodResets = monthResetsByScope[scope] ?: 0L,
            activeReservations = reservations.values.count { it.data.state == ReservationState.RESERVED }
        )
    }

    fun warningEventsSnapshot(): List<BudgetWarningEvent> = synchronized(warningLog) { warningLog.toList() }

    suspend fun reservationState(reservationId: String): ReservationState? = mutex.withLock {
        reservations[reservationId]?.data?.state
    }

    private fun releaseLocked(reservationId: String, targetState: ReservationState) {
        val stored = reservations[reservationId] ?: return
        if (stored.data.state != ReservationState.RESERVED) return
        val amount = stored.data.reservedTokens
        val scopes = if (stored.globalBucketKeys) listOf(stored.data.scope, "GLOBAL") else listOf(stored.data.scope)
        for (s in scopes) {
            dayBuckets[Triple(stored.data.dayKey, "DAY", s)]?.let { it.reserved = (it.reserved - amount).coerceAtLeast(0L) }
            monthBuckets[Triple(stored.data.monthKey, "MONTH", s)]?.let { it.reserved = (it.reserved - amount).coerceAtLeast(0L) }
        }
        reservations[reservationId] = stored.copy(data = stored.data.copy(state = targetState))
    }

    private fun trackPeriodChange(scope: String, dayKey: String, monthKey: String) {
        val lastDay = lastDayKeyByScope.put(scope, dayKey)
        if (lastDay != null && lastDay != dayKey) {
            dayResetsByScope[scope] = (dayResetsByScope[scope] ?: 0L) + 1L
        }
        val lastMonth = lastMonthKeyByScope.put(scope, monthKey)
        if (lastMonth != null && lastMonth != monthKey) {
            monthResetsByScope[scope] = (monthResetsByScope[scope] ?: 0L) + 1L
        }
    }

    private fun dayBucket(dayKey: String, scope: String): Bucket =
        dayBuckets.getOrPut(Triple(dayKey, "DAY", scope)) { Bucket(limitForDay(scope)) }

    private fun monthBucket(monthKey: String, scope: String): Bucket =
        monthBuckets.getOrPut(Triple(monthKey, "MONTH", scope)) { Bucket(limitForMonth(scope)) }

    private fun limitForDay(scope: String): Long = if (scope == "GLOBAL") activeDailyLimit else (roleDailyLimits[scope] ?: activeDailyLimit)
    private fun limitForMonth(scope: String): Long = if (scope == "GLOBAL") activeMonthlyLimit else (roleMonthlyLimits[scope] ?: activeMonthlyLimit)

    private fun crossedThreshold(bucket: Bucket): Boolean =
        bucket.limit > 0L && bucket.used + bucket.reserved >= (bucket.limit * warnThreshold).toLong()

    private fun maybeEmit80Warning(scope: String, periodKey: String, periodType: String, bucket: Bucket) {
        if (crossedThreshold(bucket) && !bucket.warnNotified) {
            bucket.warnNotified = true
            recordWarning(BudgetWarningEvent(scope, periodType, periodKey, bucket.used + bucket.reserved, bucket.limit, warnThreshold))
        }
    }

    private fun recordWarning(event: BudgetWarningEvent) {
        synchronized(warningLog) { warningLog.add(event) }
        _warnings.tryEmit(event)
    }

    private fun safeAdd(a: Long, b: Long): Long =
        if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
}
