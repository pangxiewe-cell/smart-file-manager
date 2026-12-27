package me.insitu.files.core.ai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import me.insitu.files.core.domain.ai.AiMessage
import me.insitu.files.core.domain.ai.AiRequest
import me.insitu.files.core.domain.ai.AiResult
import me.insitu.files.core.domain.ai.AiToolDefinition
import me.insitu.files.core.domain.budget.BudgetLedger
import me.insitu.files.core.domain.exec.ActionCreator
import me.insitu.files.core.domain.exec.PendingActionPreview
import me.insitu.files.core.domain.exec.PendingActionType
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

class AgentHarnessTest {

    private data class RecordedCall(
        val toolName: String,
        val argsJson: String,
        val tier: AssistantAuthorityTier,
        val conversationId: String
    )

    private class FakeExecutor(
        private val tiers: Map<String, AssistantAuthorityTier>,
        private val defs: List<AiToolDefinition>
    ) : AgentSkillExecutor {
        val calls = mutableListOf<RecordedCall>()
        var onExecute: (String, String) -> AgentToolOutcome = { name, _ ->
            AgentToolOutcome(ok = true, summaryForUser = "$name 完成", payloadForModel = "{\"ok\":true}")
        }

        override fun allToolDefinitions(): List<AiToolDefinition> = defs

        override fun requiredTierFor(toolName: String): AssistantAuthorityTier =
            tiers[toolName] ?: AssistantAuthorityTier.L3_FULL_ACCESS_AUTO_CONFIRM

        override suspend fun executeTool(
            toolName: String,
            argsJson: String,
            authorityTier: AssistantAuthorityTier,
            conversationId: String
        ): AgentToolOutcome {
            calls.add(RecordedCall(toolName, argsJson, authorityTier, conversationId))
            return onExecute(toolName, argsJson)
        }
    }

    private lateinit var server: MockWebServer

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    private fun gateway(
        previewMode: OutboundPreviewMode = OutboundPreviewMode.OFF,
        assistantAuthorityTier: AssistantAuthorityTier = AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS,
        skipOutboundPreview: Boolean = false,
        store: InMemoryAiStateStore? = null
    ): AiGatewayImpl {
        val provider = AiProviderConfig(
            id = "test-provider",
            displayName = "Test Provider",
            baseUrl = server.url("/v1").toString().trimEnd('/'),
            model = "test-model",
            purposeRole = AiRole.CHAT,
            isLocalPrivate = false,
            timeoutSeconds = 5
        )
        val cfg = AiRuntimeConfig(
            activeProvider = provider,
            providers = listOf(provider),
            previewMode = previewMode,
            paused = false,
            assistantAuthorityTier = assistantAuthorityTier,
            skipOutboundPreview = skipOutboundPreview
        )
        return AiGatewayImpl(
            privacyFirewall = PrivacyFirewall(),
            textDesensitizer = TextDesensitizer(),
            budgetLedger = BudgetLedger(),
            stateStore = store?.also { runBlocking { it.saveConfig(cfg) } } ?: InMemoryAiStateStore(cfg),
            config = cfg,
            keyProvider = { "test-placeholder-harness-key" }
        )
    }

    private fun toolDef(name: String) = AiToolDefinition(
        name = name,
        description = "$name 工具说明",
        parametersJsonSchema = """{"type":"object","properties":{}}"""
    )

    private fun fakeExecutor() = FakeExecutor(
        tiers = mapOf(
            "search_files" to AssistantAuthorityTier.L1_READ_ONLY,
            "save_user_preference" to AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS,
            "assign_files_to_category" to AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS,
            "move_file" to AssistantAuthorityTier.L3_FULL_ACCESS_AUTO_CONFIRM
        ),
        defs = listOf(
            toolDef("search_files"),
            toolDef("save_user_preference"),
            toolDef("assign_files_to_category"),
            toolDef("move_file")
        )
    )

    private fun enqueueSseText(text: String, promptTokens: Int = 10, completionTokens: Int = 4) {
        val first = buildJsonObject {
            put("id", "c1")
            put("model", "test-model")
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("delta", buildJsonObject { put("content", text) })
                })
            })
        }.toString()
        val body = "data: $first\n\n" +
            "data: {\"id\":\"c1\",\"model\":\"test-model\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":$promptTokens,\"completion_tokens\":$completionTokens,\"total_tokens\":${promptTokens + completionTokens}}}\n\n" +
            "data: [DONE]\n\n"
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(body)
        )
    }

    private fun enqueueSseToolCall(
        toolName: String,
        argsJson: String,
        callId: String,
        promptTokens: Int = 12,
        completionTokens: Int = 6
    ) {
        val first = buildJsonObject {
            put("id", "c-tool")
            put("model", "test-model")
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("delta", buildJsonObject {
                        put("tool_calls", buildJsonArray {
                            add(buildJsonObject {
                                put("index", 0)
                                put("id", callId)
                                put("type", "function")
                                put("function", buildJsonObject {
                                    put("name", toolName)
                                    put("arguments", argsJson)
                                })
                            })
                        })
                    })
                })
            })
        }.toString()
        val body = "data: $first\n\n" +
            "data: {\"id\":\"c-tool\",\"model\":\"test-model\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":$promptTokens,\"completion_tokens\":$completionTokens,\"total_tokens\":${promptTokens + completionTokens}}}\n\n" +
            "data: [DONE]\n\n"
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(body)
        )
    }

    private fun sampleSkillCatalog(): AgentSkillCatalog {
        val searchSpec = AgentSkillParser.parse(
            """
            ---
            name: file-search-and-inspect
            description: 检索文件与详情
            min_tier: L1_READ_ONLY
            tools: search_files
            ---
            检索时请先用 search_files 获取候选 fileId。
            """.trimIndent()
        )!!
        return AgentSkillCatalog(listOf(searchSpec))
    }

    @Test
    fun `preview bypass works for skip flag and L3 tier while defaults keep preview`() = runBlocking {
        val req = AiRequest(
            requestId = "req-gate",
            role = AiRole.CHAT,
            messages = listOf(AiMessage("user", "hello preview test")),
            maxOutputTokens = 16
        )

        val defaultGw = gateway(previewMode = OutboundPreviewMode.ALWAYS)
        assertTrue(defaultGw.execute(req) is AiResult.PreviewRequired)
        assertEquals(0, server.requestCount)

        val store = InMemoryAiStateStore()
        val skipGw = gateway(previewMode = OutboundPreviewMode.ALWAYS, skipOutboundPreview = true, store = store)
        enqueueNonStreamOk("direct-ok")
        assertTrue(skipGw.execute(req) is AiResult.Success)
        assertEquals(1, server.requestCount)
        assertTrue(store.recentAudits(10).any { it.result == "SUCCESS" })

        val l3Store = InMemoryAiStateStore()
        val l3Gw = gateway(
            previewMode = OutboundPreviewMode.ALWAYS,
            assistantAuthorityTier = AssistantAuthorityTier.L3_FULL_ACCESS_AUTO_CONFIRM,
            store = l3Store
        )
        enqueueNonStreamOk("l3-ok")
        assertTrue(l3Gw.execute(req) is AiResult.Success)
        assertEquals(2, server.requestCount)
        assertTrue(l3Store.recentAudits(10).any { it.result == "SUCCESS" })
    }

    private fun enqueueNonStreamOk(content: String) {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"id":"c","model":"test-model","choices":[{"index":0,"message":{"role":"assistant","content":${JsonPrimitive(content)}},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}"""
                )
        )
    }

    @Test
    fun `L1 read-only tier blocks L2 and L3 tools via permission guard`() = runBlocking {
        val executor = fakeExecutor()
        enqueueSseToolCall("move_file", "{\"file_ids\":[\"f1\"],\"target_dir\":\"/Download\"}", "call_l3")
        enqueueSseText("当前为只读权限，未执行移动操作。")

        val events = AgentHarness(gateway(), sampleSkillCatalog()).runTurn(
            conversationId = "conv-l1",
            userInput = "帮我把文件移走",
            history = emptyList(),
            mode = AssistantWorkMode.WORK,
            authorityTier = AssistantAuthorityTier.L1_READ_ONLY,
            userPreferences = emptyList(),
            existingCategoriesSummary = "",
            workingSetContext = "",
            fileContexts = emptyList(),
            executor = executor
        ).toList()

        assertTrue(executor.calls.isEmpty(), "L1 must not execute L3 tool")
        val completedSteps = events.filterIsInstance<AgentHarnessEvent.StepCompleted>()
        assertEquals(1, completedSteps.size)
        assertFalse(completedSteps.single().ok)
        val completed = events.filterIsInstance<AgentHarnessEvent.Completed>().single()
        assertEquals("当前为只读权限，未执行移动操作。", completed.finalText)
        assertEquals(1, completed.steps.size)

        assertEquals(2, server.requestCount)
        server.takeRequest().body.readUtf8()
        val secondBody = server.takeRequest().body.readUtf8()
        assertTrue(secondBody.contains("\"role\":\"tool\""), "tool feedback role missing: $secondBody")
        assertTrue(secondBody.contains("blockedByTier"), "blockedByTier missing in feedback: $secondBody")
        assertTrue(secondBody.contains("call_l3"), "tool_call_id missing in feedback")
    }

    @Test
    fun `L2 tier executes logical tools but blocks L3 physical tools`() = runBlocking {
        val executor = fakeExecutor()
        enqueueSseToolCall("assign_files_to_category", "{\"file_ids\":[\"f1\"],\"category_path\":\"学习\"}", "call_l2")
        enqueueSseToolCall("move_file", "{\"file_ids\":[\"f1\"],\"target_dir\":\"/Download\"}", "call_l2_l3")
        enqueueSseText("已完成逻辑归类，移动需切换更高权限档位。")

        val events = AgentHarness(gateway(), sampleSkillCatalog()).runTurn(
            conversationId = "conv-l2",
            userInput = "归类并移动文件",
            history = emptyList(),
            mode = AssistantWorkMode.WORK,
            authorityTier = AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS,
            userPreferences = emptyList(),
            existingCategoriesSummary = "",
            workingSetContext = "",
            fileContexts = emptyList(),
            executor = executor
        ).toList()

        assertEquals(listOf("assign_files_to_category"), executor.calls.map { it.toolName })
        val steps = events.filterIsInstance<AgentHarnessEvent.StepCompleted>()
        assertEquals(2, steps.size)
        assertTrue(steps[0].ok)
        assertFalse(steps[1].ok)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `multi-step WORK loop feeds tool result and aggregates tokens and citations`() = runBlocking {
        val executor = fakeExecutor()
        executor.onExecute = { name, _ ->
            AgentToolOutcome(
                ok = true,
                summaryForUser = "找到 1 个相关文件",
                payloadForModel = "{\"files\":[{\"file_id\":\"file-42\"}]}",
                citedFileIds = listOf("file-42")
            )
        }
        enqueueSseToolCall("search_files", "{\"query\":\"发票\"}", "call_search_1", promptTokens = 20, completionTokens = 5)
        enqueueSseText("找到 1 张发票 [file:file-42]", promptTokens = 30, completionTokens = 8)

        val events = AgentHarness(gateway(), sampleSkillCatalog()).runTurn(
            conversationId = "conv-work",
            userInput = "帮我搜索发票",
            history = listOf(AiMessage("user", "之前的上下文")),
            mode = AssistantWorkMode.WORK,
            authorityTier = AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS,
            userPreferences = listOf("发票优先看报销目录"),
            existingCategoriesSummary = "- 办公票据/发票报销",
            workingSetContext = "当前聚焦票据",
            fileContexts = emptyList(),
            executor = executor
        ).toList()

        assertEquals(1, executor.calls.size)
        val call = executor.calls.single()
        assertEquals("search_files", call.toolName)
        assertEquals(AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS, call.tier)
        assertEquals("conv-work", call.conversationId)

        val completed = events.filterIsInstance<AgentHarnessEvent.Completed>().single()
        assertEquals("找到 1 张发票 [file:file-42]", completed.finalText)
        assertEquals(listOf("file-42"), completed.citedFileIds)
        assertEquals(50, completed.inputTokens)
        assertEquals(13, completed.outputTokens)
        assertEquals("test-model", completed.model)
        assertTrue(completed.steps.isNotEmpty())

        val started = events.filterIsInstance<AgentHarnessEvent.StepStarted>()
        assertEquals(listOf("search_files"), started.map { it.toolName })
        assertEquals(2, server.requestCount)
        val firstRequestBody = server.takeRequest().body.readUtf8()
        val secondRequest = server.takeRequest().body.readUtf8()
        assertTrue(secondRequest.contains("\"tool_call_id\":\"call_search_1\""))
        assertTrue(secondRequest.contains("file-42"))
        assertTrue(firstRequestBody.contains("检索时请先用"), "auto-matched SKILL.md body missing in system prompt")
    }

    @Test
    fun `L3 tier executes high-authority tool and emits PendingProposal when preview returned`() = runBlocking {
        val preview = PendingActionPreview(
            actionId = "act-1",
            actionType = PendingActionType.MOVE,
            creator = ActionCreator.AI_CHAT,
            state = "PENDING",
            title = "移动文件预览",
            canExecute = true,
            disableReason = null,
            totalCount = 1,
            totalBytes = 128L,
            estimatedReleasableBytes = 0L,
            createdAtMs = 1L,
            expiresAtMs = 2L,
            reversibilityNote = "支持撤销",
            crossVolumeWarning = null,
            items = emptyList()
        )
        val executor = fakeExecutor()
        executor.onExecute = { _, _ ->
            AgentToolOutcome(
                ok = true,
                summaryForUser = "已生成移动待确认提案",
                payloadForModel = "{\"pending\":true}",
                pendingPreview = preview
            )
        }
        enqueueSseToolCall("move_file", "{\"file_ids\":[\"f1\"]}", "call_move_l3")
        enqueueSseText("已生成待确认预览卡片，请在卡片中确认后执行。")

        val events = AgentHarness(gateway(), sampleSkillCatalog()).runTurn(
            conversationId = "conv-l3",
            userInput = "帮我移动文件",
            history = emptyList(),
            mode = AssistantWorkMode.WORK,
            authorityTier = AssistantAuthorityTier.L3_FULL_ACCESS_AUTO_CONFIRM,
            userPreferences = emptyList(),
            existingCategoriesSummary = "",
            workingSetContext = "",
            fileContexts = emptyList(),
            executor = executor
        ).toList()

        assertEquals(1, executor.calls.size)
        assertEquals(preview, events.filterIsInstance<AgentHarnessEvent.PendingProposal>().single().preview)
        assertEquals("已生成待确认预览卡片，请在卡片中确认后执行。", events.filterIsInstance<AgentHarnessEvent.Completed>().single().finalText)
    }

    @Test
    fun `CHAT mode exposes read-only file visibility and save preference while blocking write tools`() = runBlocking {
        val executor = fakeExecutor()
        enqueueSseText("你好，我可以看到你的文件列表并帮你查询。")

        val events = AgentHarness(gateway(), sampleSkillCatalog()).runTurn(
            conversationId = "conv-chat",
            userInput = "看看我的文件列表",
            history = emptyList(),
            mode = AssistantWorkMode.CHAT,
            authorityTier = AssistantAuthorityTier.L1_READ_ONLY,
            userPreferences = listOf("简洁回答"),
            existingCategoriesSummary = "- 学习资料（12 项）",
            workingSetContext = "本机已索引可见文件总数：14439 项",
            fileContexts = emptyList(),
            executor = executor
        ).toList()

        assertEquals("你好，我可以看到你的文件列表并帮你查询。", events.filterIsInstance<AgentHarnessEvent.Completed>().single().finalText)
        assertTrue(events.filterIsInstance<AgentHarnessEvent.TextDelta>().isNotEmpty())
        val body = server.takeRequest().body.readUtf8()
        assertTrue(body.contains("save_user_preference"))
        assertTrue(body.contains("\"name\":\"search_files\""))
        assertFalse(body.contains("\"name\":\"assign_files_to_category\""))
        assertFalse(body.contains("\"name\":\"move_file\""))
        assertFalse(body.contains("\"name\":\"load_skill\""))
        assertTrue(body.contains("简洁回答"))
        assertTrue(body.contains("学习资料"))
        assertTrue(body.contains("14439"))
    }

    @Test
    fun `gateway BudgetBlocked and PreviewRequired terminate harness cleanly`() = runBlocking {
        val harness = AgentHarness(
            gateway(previewMode = OutboundPreviewMode.ALWAYS),
            sampleSkillCatalog()
        )
        val events = harness.runTurn(
            conversationId = "conv-term",
            userInput = "搜索一下",
            history = emptyList(),
            mode = AssistantWorkMode.CHAT,
            authorityTier = AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS,
            userPreferences = emptyList(),
            existingCategoriesSummary = "",
            workingSetContext = "",
            fileContexts = emptyList(),
            executor = fakeExecutor()
        ).toList()
        val term = events.filterIsInstance<AgentHarnessEvent.Terminated>().single()
        assertTrue(term.result is AiResult.PreviewRequired)
        assertTrue(events.filterIsInstance<AgentHarnessEvent.Completed>().isEmpty())
    }
}
