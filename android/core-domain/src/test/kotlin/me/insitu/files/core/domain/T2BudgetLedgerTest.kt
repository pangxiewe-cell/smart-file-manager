package me.insitu.files.core.domain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import me.insitu.files.core.domain.ai.ReservationOutcome
import me.insitu.files.core.domain.budget.BudgetLedger
import me.insitu.files.core.domain.budget.MonotonicPeriodClockImpl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

class T2BudgetLedgerTest {

    @Test
    fun `concurrent reservations never exceed daily and monthly caps`() = runBlocking {
        val ledger = BudgetLedger(dailyLimitTokens = 100_000, monthlyLimitTokens = 2_000_000)
        // 10 协程并发共申请 1,000 次预占（每次 1,500 token）
        val totalAttempts = 1_000
        val successes = (1..totalAttempts).map {
            async(Dispatchers.Default) { ledger.reserve("chat", 1_500L) }
        }.awaitAll()
        val reservedList = successes.filterIsInstance<ReservationOutcome.Reserved>().map { it.reservation }
        val totalReserved = reservedList.sumOf { it.reservedTokens }
        assertTrue(totalReserved <= 100_000L, "Total reserved $totalReserved exceeded daily 100k limit")
        val snap1 = ledger.snapshot("GLOBAL")
        assertTrue(snap1.dayUsed + snap1.dayReserved <= 100_000L)

        // 一部分结算实际消耗（小于预占），一部分失败释放
        reservedList.forEachIndexed { idx, r ->
            if (idx % 2 == 0) ledger.settle(r.reservationId, 400L, false) else ledger.release(r.reservationId)
        }
        val snap2 = ledger.snapshot("GLOBAL")
        val settledCount = reservedList.size / 2
        assertEquals((reservedList.size - settledCount) * 400L, snap2.dayUsed)
        assertEquals(0L, snap2.dayReserved)
        assertTrue(snap2.monthUsed <= 2_000_000L)

        // 结算后可继续预占但永不击穿 100k 日上限
        val more = (1..500).map {
            async(Dispatchers.Default) { ledger.reserve("chat", 3_000L) }
        }.awaitAll()
        more.filterIsInstance<ReservationOutcome.Reserved>().forEach { ledger.settle(it.reservation.reservationId, 3_000L, false) }
        val snap3 = ledger.snapshot("GLOBAL")
        assertTrue(snap3.dayUsed <= 100_000L)
        assertTrue(snap3.monthUsed <= 2_000_000L)
        assertTrue(ledger.isAiGloballyPaused() || snap3.dayUsed <= 100_000L)
    }

    @Test
    fun `80 percent warning emitted only once per period`() = runBlocking {
        val ledger = BudgetLedger(dailyLimitTokens = 100_000, monthlyLimitTokens = 2_000_000)
        val r1 = ledger.reserve("GLOBAL", 80_000L) as ReservationOutcome.Reserved
        ledger.settle(r1.reservation.reservationId, 80_000L, false)
        assertFalse(ledger.warn80TriggeredAndMark("GLOBAL"))
        assertFalse(ledger.warn80TriggeredAndMark("GLOBAL"))
        val dayWarnings = ledger.warningEventsSnapshot().filter { it.scope == "GLOBAL" && it.periodType == "DAY" }
        assertEquals(1, dayWarnings.size)
    }

    @Test
    fun `settle uses actual tokens releasing difference and release refunds full reservation`() = runBlocking {
        val ledger = BudgetLedger(dailyLimitTokens = 100_000, monthlyLimitTokens = 2_000_000)
        val r = ledger.reserve("chat", 20_000L) as ReservationOutcome.Reserved
        assertEquals(20_000L, ledger.snapshot("chat").dayReserved)
        ledger.settle(r.reservation.reservationId, 6_500L, false)
        val snap = ledger.snapshot("chat")
        assertEquals(6_500L, snap.dayUsed)
        assertEquals(0L, snap.dayReserved)
        assertEquals(6_500L, snap.monthUsed)
        // 重复结算同一 reservation 幂等不重复累计
        ledger.settle(r.reservation.reservationId, 99_999L, false)
        assertEquals(6_500L, ledger.snapshot("chat").dayUsed)

        val r2 = ledger.reserve("chat", 15_000L) as ReservationOutcome.Reserved
        ledger.release(r2.reservation.reservationId)
        val snap2 = ledger.snapshot("chat")
        assertEquals(6_500L, snap2.dayUsed)
        assertEquals(0L, snap2.dayReserved)
        assertEquals(6_500L, snap2.monthUsed)
    }

    @Test
    fun `monotonic period clock prevents duplicate reset on clock rollback`() = runBlocking {
        val zone = ZoneId.of("Asia/Shanghai")
        var wallMs = Instant.parse("2026-12-25T04:00:00Z").toEpochMilli() // 北京时间 12:00
        val clock = MonotonicPeriodClockImpl(zoneId = zone)
        val ledger = BudgetLedger(dailyLimitTokens = 100_000, nowWallMs = { wallMs }, clock = clock)

        val k0 = clock.dayKey(wallMs)
        ledger.reserve("chat", 10_000L)
        assertEquals(0L, ledger.snapshot("chat").dayPeriodResets)

        // 前调到次日 04:00 UTC（北京 12:00）触发跨天一次
        wallMs = Instant.parse("2026-12-26T04:00:00Z").toEpochMilli()
        val k1 = clock.dayKey(wallMs)
        assertNotEquals(k0, k1)
        assertEquals(1L, ledger.snapshot("chat").dayPeriodResets)

        // 回拨到 3 天前：单调周期 ID 不回退、不触发重置
        wallMs = Instant.parse("2026-12-22T04:00:00Z").toEpochMilli()
        assertEquals(k1, clock.dayKey(wallMs))
        assertEquals(1L, ledger.snapshot("chat").dayPeriodResets)

        // 时钟又前调回到 12-26 同一自然日：不重复重置
        wallMs = Instant.parse("2026-12-26T10:00:00Z").toEpochMilli()
        assertEquals(k1, clock.dayKey(wallMs))
        assertEquals(1L, ledger.snapshot("chat").dayPeriodResets)

        // 真正进入 12-27：仅重置第二次
        wallMs = Instant.parse("2026-12-27T04:00:00Z").toEpochMilli()
        assertEquals(2L, ledger.snapshot("chat").dayPeriodResets)
    }
}
