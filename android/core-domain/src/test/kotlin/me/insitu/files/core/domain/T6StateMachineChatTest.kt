package me.insitu.files.core.domain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.insitu.files.core.domain.action.PendingActionStateMachine
import me.insitu.files.core.domain.chat.CitationValidator
import me.insitu.files.core.domain.chat.DefaultWorkingSetResolver
import me.insitu.files.core.domain.chat.ReferenceResolution
import me.insitu.files.core.domain.chat.WorkingSetSnapshot
import me.insitu.files.core.domain.model.PendingActionState
import me.insitu.files.core.domain.model.WorkingSetItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class T6StateMachineChatTest {

    @Test
    fun `legal and illegal pending action transitions strictly enforced`() {
        val sm = PendingActionStateMachine()
        assertEquals(PendingActionState.PENDING, sm.initialState())

        // 完整主路径 Pending -> Confirmed -> Executing -> Done -> Undone
        var s = sm.next(sm.initialState(), PendingActionState.CONFIRMED, nowMs = 100, expiresAtMs = 10_000)
        assertEquals(PendingActionState.CONFIRMED, s)
        s = sm.next(s, PendingActionState.EXECUTING)
        s = sm.next(s, PendingActionState.DONE)
        s = sm.next(s, PendingActionState.UNDONE)
        assertEquals(PendingActionState.UNDONE, s)

        // 分支 Cancelled / Expired / PartialFailed
        assertEquals(PendingActionState.CANCELLED, sm.next(PendingActionState.PENDING, PendingActionState.CANCELLED))
        assertEquals(PendingActionState.EXPIRED, sm.next(PendingActionState.PENDING, PendingActionState.EXPIRED))
        assertEquals(PendingActionState.EXPIRED, sm.next(PendingActionState.PENDING, PendingActionState.CONFIRMED, nowMs = 10_000, expiresAtMs = 10_000))
        val partial = sm.next(sm.next(PendingActionState.PENDING, PendingActionState.CONFIRMED, 0, 1000), PendingActionState.EXECUTING)
            .let { sm.next(it, PendingActionState.PARTIAL_FAILED) }
        assertEquals(PendingActionState.UNDONE, sm.next(partial, PendingActionState.UNDONE))

        // 全部非法跃迁断言
        val illegalPairs = listOf(
            PendingActionState.PENDING to PendingActionState.DONE,
            PendingActionState.PENDING to PendingActionState.EXECUTING,
            PendingActionState.PENDING to PendingActionState.UNDONE,
            PendingActionState.CONFIRMED to PendingActionState.DONE,
            PendingActionState.EXECUTING to PendingActionState.PENDING,
            PendingActionState.DONE to PendingActionState.EXECUTING,
            PendingActionState.CANCELLED to PendingActionState.CONFIRMED,
            PendingActionState.EXPIRED to PendingActionState.PENDING,
            PendingActionState.UNDONE to PendingActionState.DONE,
            PendingActionState.FAILED to PendingActionState.EXECUTING
        )
        for ((from, to) in illegalPairs) {
            assertFalse(PendingActionStateMachine.canTransition(from, to), "$from -> $to must be illegal")
            assertThrows(IllegalStateException::class.java) { sm.next(from, to) }
        }
    }

    @Test
    fun `same idempotency key confirmed three times executes block once`() = runBlocking {
        val sm = PendingActionStateMachine()
        val counter = AtomicInteger(0)
        val results = (1..3).map {
            async(Dispatchers.Default) {
                sm.confirmAndExecuteOnce("idem-action-001") { counter.incrementAndGet() }
            }
        }.map { it.await() }
        assertEquals(listOf(1, 1, 1), results)
        assertEquals(1, counter.get())

        // 串行再来 3 次依然不执行
        repeat(3) { sm.confirmAndExecuteOnce("idem-action-001") { counter.incrementAndGet() } }
        assertEquals(1, counter.get())
        assertEquals(PendingActionState.DONE, sm.idempotencyState("idem-action-001"))
    }

    @Test
    fun `multi turn working set references resolve accurately and out-of-range asks user`() {
        val resolver = DefaultWorkingSetResolver()
        val currentItems = listOf(
            WorkingSetItem("file_a", "A.pdf", "/Download/A.pdf", 1),
            WorkingSetItem("file_b", "B.pdf", "/Download/B.pdf", 2),
            WorkingSetItem("file_c", "C.pdf", "/Download/C.pdf", 3)
        )
        val sets = listOf(
            WorkingSetSnapshot(3, currentItems, "file_c", listOf("file_c")),
            WorkingSetSnapshot(2, listOf(WorkingSetItem("prev_only", "上月发票.pdf", "/Download/上月发票.pdf", 1)), "prev_only", listOf("prev_only")),
            WorkingSetSnapshot(1, emptyList(), null, emptyList())
        )

        fun ids(input: String): List<String> {
            val r = resolver.resolve(input, sets)
            assertTrue(r is ReferenceResolution.Resolved, "Expected Resolved for '$input' got $r")
            return (r as ReferenceResolution.Resolved).fileIds
        }

        assertEquals(listOf("file_b"), ids("第二个"))
        assertEquals(listOf("file_b"), ids("第 2 个帮我移动一下"))
        assertEquals(listOf("prev_only"), ids("刚才那个"))
        assertEquals(listOf("file_a", "file_b", "file_c"), ids("全部"))
        assertEquals(listOf("file_b", "file_c"), ids("除了第一个"))

        val oob = resolver.resolve("第九个", sets)
        assertTrue(oob is ReferenceResolution.NeedsUserChoice)

        val ambiguous = resolver.resolve("它", listOf(WorkingSetSnapshot(5, currentItems, null, currentItems.map { it.fileId })))
        assertTrue(ambiguous is ReferenceResolution.NeedsUserChoice)
    }

    @Test
    fun `hallucinated citation fake_999 removed and notice produced`() {
        val validator = CitationValidator()
        val res = validator.sanitize(
            replyText = "匹配到两份资料 [file:real_1] 以及 [file:fake_999]，请核对。",
            allowedIds = setOf("real_1", "real_2"),
            anyToolResultTruncated = false,
            toolResultCount = 2
        )
        assertFalse(res.cleanedText.contains("fake_999"))
        assertTrue(res.cleanedText.contains("[file:real_1]"))
        assertEquals(listOf("fake_999"), res.removedInvalidIds)
        assertEquals(listOf("real_1"), res.validFileIds)
        assertNotNull(res.notice)
        assertFalse(res.fallbackToPureCards)

        // 引用全部被剔除且正文为空时回退纯卡片文案
        val fallback = validator.sanitize("[file:fake_999]", setOf("real_1"), false, 1)
        assertEquals(listOf("fake_999"), fallback.removedInvalidIds)
        assertFalse(fallback.cleanedText.contains("fake_999"))
        assertTrue(fallback.fallbackToPureCards)
    }
}
