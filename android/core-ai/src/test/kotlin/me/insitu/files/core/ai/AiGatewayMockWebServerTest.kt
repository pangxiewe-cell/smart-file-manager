package me.insitu.files.core.ai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.insitu.files.core.domain.ai.AiMessage
import me.insitu.files.core.domain.ai.AiRequest
import me.insitu.files.core.domain.ai.AiResult
import me.insitu.files.core.domain.ai.AiStreamEvent
import me.insitu.files.core.domain.ai.AiToolDefinition
import me.insitu.files.core.domain.ai.FilePrivacyContext
import me.insitu.files.core.domain.ai.RequestOrigin
import me.insitu.files.core.domain.ai.ReservationOutcome
import me.insitu.files.core.domain.budget.BudgetLedger
import me.insitu.files.core.domain.model.AiRole
import me.insitu.files.core.domain.privacy.PrivacyFirewall
import me.insitu.files.core.domain.privacy.TextDesensitizer
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.security.MessageDigest

class AiGatewayMockWebServerTest {

    private lateinit var server: MockWebServer
    private val sleeperDelays = mutableListOf<Long>()
    private val testKey = "test-placeholder-key-for-mock"

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        sleeperDelays.clear()
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    private fun provider(
        baseUrl: String = server.url("/v1").toString().trimEnd('/'),
        id: String = "test-provider"
    ) = AiProviderConfig(
        id = id,
        displayName = "Test Provider",
        baseUrl = baseUrl,
        model = "test-model",
        purposeRole = AiRole.CHAT,
        isLocalPrivate = false,
        timeoutSeconds = 10
    )

    private fun config(
        provider: AiProviderConfig = provider(),
        previewMode: OutboundPreviewMode = OutboundPreviewMode.OFF,
        paused: Boolean = false,
        confirmed: Int = 0
    ) = AiRuntimeConfig(
        activeProvider = provider,
        providers = listOf(provider),
        paused = paused,
        previewMode = previewMode,
        confirmedOutboundCount = confirmed
    )

    private fun gateway(
        cfg: AiRuntimeConfig = config(),
        budget: BudgetLedger = BudgetLedger(),
        store: AiStateStore = InMemoryAiStateStore(cfg),
        keyProvider: (suspend (AiProviderConfig) -> String?)? = { testKey }
    ): AiGatewayImpl = AiGatewayImpl(
        privacyFirewall = PrivacyFirewall(),
        textDesensitizer = TextDesensitizer(),
        budgetLedger = budget,
        stateStore = store,
        config = cfg,
        keyProvider = keyProvider,
        sleeper = { ms -> sleeperDelays.add(ms) }
    )

    private fun okJson(content: String, prompt: Int = 10, completion: Int = 5): String =
        """{"id":"chatcmpl-1","model":"test-model","choices":[{"index":0,"message":{"role":"assistant","content":"$content"},"finish_reason":"stop"}],"usage":{"prompt_tokens":$prompt,"completion_tokens":$completion,"total_tokens":${prompt + completion}}}"""

    private fun validChineseId(): String {
        val weights = intArrayOf(7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2)
        val codes = "10X98765432"
        val prefix = "11010119900307123"
        val sum = prefix.indices.sumOf { prefix[it].digitToInt() * weights[it] }
        return prefix + codes[sum % 11]
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `normal json response succeeds with openai compatible request`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(okJson("hello", 12, 6))
        )
        val store = InMemoryAiStateStore(config())
        val gw = gateway(store = store)
        val result = gw.execute(
            AiRequest(
                requestId = "req-1",
                role = AiRole.CHAT,
                messages = listOf(AiMessage("user", "hi")),
                maxOutputTokens = 32
            )
        )
        assertTrue(result is AiResult.Success)
        val ok = result as AiResult.Success
        assertEquals("hello", ok.content)
        assertEquals(12, ok.inputTokens)
        assertEquals(6, ok.outputTokens)
        assertEquals("test-model", ok.model)
        assertEquals(1, server.requestCount)

        val recorded = server.takeRequest()
        assertEquals("/v1/chat/completions", recorded.path)
        assertEquals("Bearer $testKey", recorded.getHeader("Authorization"))
        val body = recorded.body.readUtf8()
        assertTrue(body.contains("\"model\":\"test-model\""))
        assertTrue(body.contains("\"max_tokens\":32"))
        assertTrue(body.contains("\"stream\":false"))
        assertTrue(body.contains("\"role\":\"user\""))

        val audits = store.recentAudits(50)
        assertEquals(1, audits.size)
        assertEquals("SUCCESS", audits.first().result)
        assertEquals("ALLOW", audits.first().privacyDecision)
    }

    @Test
    fun `sse stream emits deltas and completes with usage`() = runBlocking {
        val sse = listOf(
            """data: {"id":"c1","model":"test-model","choices":[{"index":0,"delta":{"content":"你"}}]}""",
            """data: {"id":"c1","model":"test-model","choices":[{"index":0,"delta":{"content":"好"}}]}""",
            """data: {"id":"c1","model":"test-model","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":2,"total_tokens":12}}""",
            "data: [DONE]"
        ).joinToString("\n\n") + "\n\n"
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse)
        )
        val gw = gateway(store = InMemoryAiStateStore(config()))
        val events = gw.stream(
            AiRequest(
                requestId = "req-sse",
                role = AiRole.CHAT,
                messages = listOf(AiMessage("user", "hi")),
                maxOutputTokens = 16
            )
        ).toList()
        val deltas = events.filterIsInstance<AiStreamEvent.Delta>().map { it.textChunk }
        assertEquals(listOf("你", "好"), deltas)
        val completed = events.filterIsInstance<AiStreamEvent.Completed>().single().finalResult
        assertEquals("你好", completed.content)
        assertEquals(10, completed.inputTokens)
        assertEquals(2, completed.outputTokens)
        assertEquals(1, server.requestCount)
        val body = server.takeRequest().body.readUtf8()
        assertTrue(body.contains("\"stream\":true"))
    }

    @Test
    fun `tool calling response parses tool calls and sends tools schema`() = runBlocking {
        val toolResponse = """{"id":"c1","model":"test-model","choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[{"id":"call_1","type":"function","function":{"name":"search_files","arguments":"{\"query\":\"发票\"}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":20,"completion_tokens":8,"total_tokens":28}}"""
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(toolResponse)
        )
        val gw = gateway(store = InMemoryAiStateStore(config()))
        val result = gw.execute(
            AiRequest(
                requestId = "req-tool",
                role = AiRole.CHAT,
                messages = listOf(AiMessage("user", "找发票")),
                tools = listOf(
                    AiToolDefinition(
                        name = "search_files",
                        description = "search local files",
                        parametersJsonSchema = """{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}"""
                    )
                ),
                maxOutputTokens = 64
            )
        )
        assertTrue(result is AiResult.Success)
        val ok = result as AiResult.Success
        assertEquals(1, ok.toolCalls.size)
        assertEquals("search_files", ok.toolCalls.first().toolName)
        assertTrue(ok.toolCalls.first().argumentsJson.contains("发票"))
        val body = server.takeRequest().body.readUtf8()
        assertTrue(body.contains("\"tools\""))
        assertTrue(body.contains("\"search_files\""))
    }

    @Test
    fun `401 auth failure does not retry and pauses auto queue without leaking key`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("""{"error":{"message":"bad key $testKey"}}""")
        )
        val store = InMemoryAiStateStore(config())
        val gw = gateway(store = store)
        val first = gw.execute(
            AiRequest(
                requestId = "req-401",
                role = AiRole.CHAT,
                messages = listOf(AiMessage("user", "hi")),
                origin = RequestOrigin.USER_MANUAL,
                maxOutputTokens = 16
            )
        )
        assertTrue(first is AiResult.Failed)
        val failed = first as AiResult.Failed
        assertEquals("AUTH", failed.errorCode)
        assertEquals(401, failed.httpStatus)
        assertFalse(failed.retryable)
        assertFalse(failed.userMessage.contains(testKey))
        assertEquals(1, server.requestCount)

        val second = gw.execute(
            AiRequest(
                requestId = "req-401-auto",
                role = AiRole.LABELING,
                messages = listOf(AiMessage("user", "hi")),
                origin = RequestOrigin.AUTO_LABEL_QUEUE,
                maxOutputTokens = 16
            )
        )
        assertTrue(second is AiResult.Failed)
        assertEquals("PROVIDER_PAUSED", (second as AiResult.Failed).errorCode)
        assertEquals(1, server.requestCount)

        val audits = store.recentAudits(50)
        assertFalse(audits.toString().contains(testKey))
        assertEquals("PROVIDER_PAUSED", audits.first().privacyDecision)
        assertEquals("BLOCKED", audits.first().result)
    }

    @Test
    fun `429 retries at most twice and respects retry after`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "5").setBody("rate"))
        server.enqueue(MockResponse().setResponseCode(429).setBody("rate"))
        server.enqueue(MockResponse().setResponseCode(429).setBody("rate"))
        val gw = gateway(store = InMemoryAiStateStore(config()))
        val result = gw.execute(
            AiRequest(
                requestId = "req-429",
                role = AiRole.CHAT,
                messages = listOf(AiMessage("user", "hi")),
                maxOutputTokens = 16
            )
        )
        assertTrue(result is AiResult.Failed)
        val failed = result as AiResult.Failed
        assertEquals("RATE_LIMITED", failed.errorCode)
        assertFalse(failed.retryable)
        assertEquals(3, server.requestCount)
        assertEquals(listOf(5000L, 2000L), sleeperDelays)
    }

    @Test
    fun `5xx retries are bounded to two retries`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("err"))
        server.enqueue(MockResponse().setResponseCode(503).setBody("err"))
        server.enqueue(MockResponse().setResponseCode(502).setBody("err"))
        val gw = gateway(store = InMemoryAiStateStore(config()))
        val result = gw.execute(
            AiRequest(
                requestId = "req-5xx",
                role = AiRole.CHAT,
                messages = listOf(AiMessage("user", "hi")),
                maxOutputTokens = 16
            )
        )
        assertTrue(result is AiResult.Failed)
        assertEquals("SERVER_ERROR", (result as AiResult.Failed).errorCode)
        assertEquals(3, server.requestCount)
        assertEquals(listOf(1000L, 2000L), sleeperDelays)
    }

    @Test
    fun `local only sensitive file blocks with zero bytes outbound`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(okJson("should-not-be-called"))
        )
        val store = InMemoryAiStateStore(config())
        val gw = gateway(store = store)
        val sensitiveFile = FilePrivacyContext(
            fileId = "f-secret",
            physicalPath = "/storage/emulated/0/Documents/私人/账单.txt",
            displayName = "账单.txt",
            extension = "txt",
            userTags = emptyList(),
            preMarkedSensitive = true
        )
        val result = gw.execute(
            AiRequest(
                requestId = "req-privacy",
                role = AiRole.LABELING,
                messages = listOf(AiMessage("user", "总结这个文件")),
                fileContexts = listOf(sensitiveFile),
                maxOutputTokens = 16
            )
        )
        assertTrue(result is AiResult.BlockedLocalOnly)
        val blocked = result as AiResult.BlockedLocalOnly
        assertTrue(blocked.matchedRuleIds.isNotEmpty())
        assertEquals(0, server.requestCount)
        val audit = store.recentAudits(50).first()
        assertEquals("BLOCK_LOCAL_ONLY", audit.privacyDecision)
        assertEquals("BLOCKED", audit.result)
        assertTrue(audit.matchedRuleIds.isNotEmpty())
    }

    @Test
    fun `pii is desensitized before actual http request body`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(okJson("done"))
        )
        val id = validChineseId()
        val phone = "13800138000"
        val email = "user@example.com"
        val gw = gateway(store = InMemoryAiStateStore(config()))
        val prompt = "请整理：身份证 $id，手机 $phone，邮箱 $email"
        val result = gw.execute(
            AiRequest(
                requestId = "req-pii",
                role = AiRole.CHAT,
                messages = listOf(AiMessage("user", prompt)),
                maxOutputTokens = 32
            )
        )
        assertTrue(result is AiResult.Success, "expected Success but got $result")
        assertEquals(1, server.requestCount)
        val body = server.takeRequest().body.readUtf8()
        assertFalse(body.contains(id))
        assertFalse(body.contains(phone))
        assertFalse(body.contains(email))
        assertTrue(body.contains("[ID_1]"))
        assertTrue(body.contains("[PHONE_1]"))
        assertTrue(body.contains("[EMAIL_1]"))
    }

    @Test
    fun `budget 100 percent fuse blocks with zero bytes outbound`() = runBlocking {
        val budget = BudgetLedger(dailyLimitTokens = 100L, monthlyLimitTokens = 100L)
        val reserved = budget.reserve("chat", 100L) as ReservationOutcome.Reserved
        budget.settle(reserved.reservation.reservationId, 100L, isEstimated = false)
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(okJson("should-not-be-called"))
        )
        val store = InMemoryAiStateStore(config())
        val gw = gateway(budget = budget, store = store)
        val result = gw.execute(
            AiRequest(
                requestId = "req-budget",
                role = AiRole.CHAT,
                messages = listOf(AiMessage("user", "hi")),
                maxOutputTokens = 16
            )
        )
        assertTrue(result is AiResult.BudgetBlocked)
        assertEquals(0, server.requestCount)
        val audit = store.recentAudits(50).first()
        assertEquals("BUDGET_BLOCKED", audit.privacyDecision)
        assertEquals("BUDGET_BLOCKED", audit.result)
        assertEquals(0, audit.estTokens)
    }

    @Test
    fun `d5 preview cancel sends zero bytes and records cancelled audit`() = runBlocking {
        val cfg = config(previewMode = OutboundPreviewMode.FIRST_THREE)
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(okJson("should-not-be-called"))
        )
        val store = InMemoryAiStateStore(cfg)
        val gw = gateway(cfg = cfg, store = store)
        val result = gw.execute(
            AiRequest(
                requestId = "req-preview-cancel",
                role = AiRole.CHAT,
                messages = listOf(AiMessage("user", "帮我看看这个文件")),
                maxOutputTokens = 16
            )
        )
        assertTrue(result is AiResult.PreviewRequired)
        val preview = result as AiResult.PreviewRequired
        assertEquals("test-model", preview.model)
        assertEquals(0, server.requestCount)
        val payload = gw.getPreviewPayload(preview.previewToken)!!
        assertEquals(1, payload.previewIndex)
        assertEquals(3, payload.previewQuota)
        assertTrue(payload.actualRequestBodyJson.contains("\"stream\":false"))
        assertEquals(
            sha256Hex(payload.actualRequestBodyJson.toByteArray(Charsets.UTF_8)),
            payload.requestBodySha256
        )
        val cancelled = gw.cancelPreview(preview.previewToken)
        assertTrue(cancelled is AiResult.Failed)
        assertEquals("CANCELLED", (cancelled as AiResult.Failed).errorCode)
        assertEquals(0, server.requestCount)
        val audit = store.recentAudits(50).first()
        assertEquals("USER_CANCELLED", audit.privacyDecision)
        assertEquals("CANCELLED", audit.result)
    }

    @Test
    fun `d5 preview confirm sends byte identical body and is one time`() = runBlocking {
        val cfg = config(previewMode = OutboundPreviewMode.FIRST_THREE)
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(okJson("confirmed", 8, 4))
        )
        val store = InMemoryAiStateStore(cfg)
        val gw = gateway(cfg = cfg, store = store)
        val result = gw.execute(
            AiRequest(
                requestId = "req-preview-confirm",
                role = AiRole.CHAT,
                messages = listOf(AiMessage("user", "请帮我分析")),
                maxOutputTokens = 16
            )
        )
        assertTrue(result is AiResult.PreviewRequired)
        val preview = result as AiResult.PreviewRequired
        val payload = gw.getPreviewPayload(preview.previewToken)!!
        val confirmed = gw.confirmPreview(preview.previewToken)
        assertTrue(confirmed is AiResult.Success, "expected Success but got $confirmed")
        assertEquals(1, server.requestCount)
        val recorded = server.takeRequest()
        val sentBody = recorded.body.readUtf8()
        assertEquals(payload.actualRequestBodyJson, sentBody)
        assertEquals(payload.requestBodySha256, sha256Hex(sentBody.toByteArray(Charsets.UTF_8)))
        assertEquals(1, store.confirmedOutboundCount(cfg.activeProvider!!.id))

        val again = gw.confirmPreview(preview.previewToken)
        assertTrue(again is AiResult.Failed)
        assertEquals("PREVIEW_NOT_FOUND", (again as AiResult.Failed).errorCode)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `stream endpoint returning non sse json body still answers and omits stream options`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("\n\n" + okJson("plain-json-answer", 9, 4))
        )
        val gw = gateway(store = InMemoryAiStateStore(config()))
        val events = gw.stream(
            AiRequest(
                requestId = "req-non-sse-json",
                role = AiRole.CHAT,
                messages = listOf(AiMessage("user", "hi")),
                maxOutputTokens = 16
            )
        ).toList()
        val completed = events.filterIsInstance<AiStreamEvent.Completed>().single().finalResult
        assertEquals("plain-json-answer", completed.content)
        assertEquals(9, completed.inputTokens)
        assertEquals(4, completed.outputTokens)
        assertTrue(events.none { it is AiStreamEvent.Terminated })
        assertEquals(1, server.requestCount)
        val body = server.takeRequest().body.readUtf8()
        assertTrue(body.contains("\"stream\":true"))
        assertFalse(body.contains("stream_options"))
    }

    @Test
    fun `reasoning content fallback works and persistent empty response surfaces error`() = runBlocking {
        val reasoningSse = listOf(
            """data: {"id":"c1","model":"test-model","choices":[{"index":0,"delta":{"reasoning_content":"推理答案："}}]}""",
            """data: {"id":"c1","model":"test-model","choices":[{"index":0,"delta":{"reasoning_content":"42","content":""}}]}""",
            "data: [DONE]"
        ).joinToString("\n\n") + "\n\n"
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(reasoningSse)
        )
        val gw = gateway(store = InMemoryAiStateStore(config()))
        val reasoningEvents = gw.stream(
            AiRequest(
                requestId = "req-reasoning-fallback",
                role = AiRole.CHAT,
                messages = listOf(AiMessage("user", "hi")),
                maxOutputTokens = 16
            )
        ).toList()
        val reasoningDone = reasoningEvents.filterIsInstance<AiStreamEvent.Completed>().single().finalResult
        assertEquals("推理答案：42", reasoningDone.content)
        assertEquals(1, server.requestCount, "reasoning fallback should not trigger non-stream retry")

        // 流式返回空内容 -> 自动尝试一次非流式 -> 非流式仍为空 -> EMPTY_RESPONSE 失败而非静默空成功
        val emptySse = "data: {\"id\":\"c2\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\"}}]}\n\ndata: [DONE]\n\n"
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(emptySse)
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(okJson("", 5, 0))
        )
        val emptyEvents = gw.stream(
            AiRequest(
                requestId = "req-empty-guard",
                role = AiRole.CHAT,
                messages = listOf(AiMessage("user", "hi")),
                maxOutputTokens = 16
            )
        ).toList()
        val terminated = emptyEvents.filterIsInstance<AiStreamEvent.Terminated>().single().failureOrBlock
        assertTrue(terminated is AiResult.Failed, "expected Failed but got $terminated")
        val failed = terminated as AiResult.Failed
        assertEquals("EMPTY_RESPONSE", failed.errorCode)
        assertEquals(200, failed.httpStatus)
        assertTrue(failed.userMessage.contains("模型返回空内容"))
        assertEquals(3, server.requestCount)
        val bodies = listOf(
            server.takeRequest().body.readUtf8(),
            server.takeRequest().body.readUtf8(),
            server.takeRequest().body.readUtf8()
        )
        assertTrue(bodies[0].contains("\"stream\":true"))
        assertTrue(bodies[1].contains("\"stream\":true"))
        assertTrue(bodies[2].contains("\"stream\":false"))
    }

    @Test
    fun `connectivity check uses max tokens 5 and sends no files`() = runBlocking {
        val cfg = config(previewMode = OutboundPreviewMode.FIRST_THREE)
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(okJson("pong", 3, 1))
        )
        val gw = gateway(cfg = cfg, store = InMemoryAiStateStore(cfg))
        val result = gw.testConnectivity(provider(), testKey.toCharArray())
        assertTrue(result is AiResult.Success, "expected Success but got $result")
        assertEquals(1, server.requestCount)
        val body = server.takeRequest().body.readUtf8()
        assertTrue(body.contains("\"max_tokens\":5"))
        assertFalse(body.contains("\"tools\""))
        assertFalse(body.contains("\"file_contexts\""))
    }

    @Test
    fun `paused switch blocks with zero bytes outbound`() = runBlocking {
        val cfg = config(paused = true)
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(okJson("should-not-be-called"))
        )
        val store = InMemoryAiStateStore(cfg)
        val gw = gateway(cfg = cfg, store = store)
        val result = gw.execute(
            AiRequest(
                requestId = "req-paused",
                role = AiRole.CHAT,
                messages = listOf(AiMessage("user", "hi")),
                maxOutputTokens = 16
            )
        )
        assertTrue(result is AiResult.Failed)
        assertEquals("PAUSED", (result as AiResult.Failed).errorCode)
        assertEquals(0, server.requestCount)
        val audit = store.recentAudits(50).first()
        assertEquals("PAUSED", audit.privacyDecision)
        assertEquals("BLOCKED", audit.result)
    }
}
