package me.insitu.files.core.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.insitu.files.core.domain.ai.AiGateway
import me.insitu.files.core.domain.ai.AiMessage
import me.insitu.files.core.domain.ai.AiRequest
import me.insitu.files.core.domain.ai.AiResult
import me.insitu.files.core.domain.ai.AiStreamEvent
import me.insitu.files.core.domain.ai.AiToolDefinition
import me.insitu.files.core.domain.chat.AgentModelPort
import me.insitu.files.core.domain.chat.ChatStreamEvent
import me.insitu.files.core.domain.chat.ChatToolExecutor
import me.insitu.files.core.domain.chat.ChatTurnRequest
import me.insitu.files.core.domain.chat.FileBrief
import me.insitu.files.core.domain.chat.LocalSearchFilter
import me.insitu.files.core.domain.chat.ModelTurn
import me.insitu.files.core.domain.chat.ToolCallRequest
import me.insitu.files.core.domain.chat.ToolDispatchResult
import me.insitu.files.core.domain.chat.WorkingSetSnapshot
import me.insitu.files.core.domain.classify.ClassificationInput
import me.insitu.files.core.domain.classify.ClassificationResult
import me.insitu.files.core.domain.classify.DefaultVirtualClassifierEngine
import me.insitu.files.core.domain.classify.ManualOverrideSnapshot
import me.insitu.files.core.domain.exec.ActionCreator
import me.insitu.files.core.domain.exec.ExecutionOutcome
import me.insitu.files.core.domain.exec.PendingActionCreateRequest
import me.insitu.files.core.domain.exec.PendingActionPreview
import me.insitu.files.core.domain.exec.PendingActionType
import me.insitu.files.core.domain.exec.PendingItemDraft
import me.insitu.files.core.domain.exec.PendingPreviewItem
import me.insitu.files.core.domain.exec.SafeFileExecutor
import me.insitu.files.core.domain.exec.SnapshotCheck
import me.insitu.files.core.domain.model.ActionId
import me.insitu.files.core.domain.model.AiRole
import me.insitu.files.core.domain.model.ArchiveEntryData
import me.insitu.files.core.domain.model.PrimaryCategory
import me.insitu.files.core.domain.model.RecycleId
import me.insitu.files.core.domain.model.ResourceType
import me.insitu.files.core.domain.model.WorkingSetItem
import me.insitu.files.core.domain.parser.ProbeResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ChatOrchestratorUnitTest {

    private fun fileBrief(
        id: String,
        title: String,
        category: PrimaryCategory = PrimaryCategory.DOCUMENT,
        mtime: Long = 1_700_000_000_000L
    ) = FileBrief(
        fileId = id,
        title = title,
        path = "/storage/emulated/0/Download/$title",
        sizeBytes = 1024L,
        mtimeMs = mtime,
        category = category,
        sensitiveFlag = false,
        protectedFlag = false,
        snippet = null
    )

    @Test
    fun `local fast path answers with zero tokens and real citations`() = runBlocking {
        val files = listOf(
            fileBrief("f1", "发票.png", category = PrimaryCategory.IMAGE),
            fileBrief("f2", "合同.pdf")
        )
        val search = FakeLocalSearchPort(files)
        val model = FakeModelPort(emptyList())
        val orchestrator = InSituChatOrchestrator(localSearch = search, modelPort = model)
        val events = orchestrator.streamTurn(ChatTurnRequest("c1", "找昨天的截图")).toList()
        val cards = events.filterIsInstance<ChatStreamEvent.Cards>().single()
        assertEquals(2, cards.files.size)
        val done = events.filterIsInstance<ChatStreamEvent.Done>().single()
        assertEquals(0, done.llmCalls)
        assertEquals(0, done.inputTokensEst + done.outputTokensEst)
        assertTrue(done.fullText.contains("本地命中 · 0 Token"))
        assertTrue(done.fullText.contains("[file:f1]"))
        assertTrue(done.citedFileIds.contains("f1"))
        assertEquals(0, model.chatOnceCalls)
        assertEquals(1, search.filters.size)
        assertEquals("SCREENSHOT", search.filters.first().sourceTag)
        assertNotNull(search.filters.first().mtimeAfterMs)
    }

    @Test
    fun `working set ordinal second resolves locally without llm`() = runBlocking {
        val orchestrator = InSituChatOrchestrator(localSearch = FakeLocalSearchPort(emptyList()))
        orchestrator.seedWorkingSets(
            "c1",
            listOf(
                WorkingSetSnapshot(
                    turnIndex = 1,
                    items = listOf(
                        WorkingSetItem("f1", "一.txt", "/sdcard/一.txt", 1),
                        WorkingSetItem("f2", "二.txt", "/sdcard/二.txt", 2)
                    ),
                    lastSingleFileId = null,
                    lastMentionedIdsInAssistantReply = listOf("f1", "f2")
                )
            )
        )
        val events = orchestrator.streamTurn(ChatTurnRequest("c1", "打开第二个")).toList()
        val cards = events.filterIsInstance<ChatStreamEvent.Cards>().single()
        assertEquals(listOf("f2"), cards.files.map { it.fileId })
        val done = events.filterIsInstance<ChatStreamEvent.Done>().single()
        assertTrue(done.fullText.contains("工作集第 2 项"))
        assertTrue(done.fullText.contains("[file:f2]"))
        assertEquals(0, done.llmCalls)
    }

    @Test
    fun `invalid file citation is stripped with transparent notice`() = runBlocking {
        val model = FakeModelPort(
            listOf(
                ModelTurn(
                    text = "根据本地结果 [file:f1]，另外 [file:fake_999] 不存在。",
                    toolCalls = emptyList()
                )
            )
        )
        val orchestrator = InSituChatOrchestrator(
            localSearch = FakeLocalSearchPort(emptyList()),
            modelPort = model
        )
        orchestrator.seedWorkingSets(
            "c1",
            listOf(
                WorkingSetSnapshot(
                    turnIndex = 1,
                    items = listOf(WorkingSetItem("f1", "报告.pdf", "/sdcard/报告.pdf", 1)),
                    lastSingleFileId = "f1",
                    lastMentionedIdsInAssistantReply = listOf("f1")
                )
            )
        )
        val events = orchestrator.streamTurn(ChatTurnRequest("c1", "总结一下这份报告的核心观点")).toList()
        val done = events.filterIsInstance<ChatStreamEvent.Done>().single()
        assertFalse(done.fullText.contains("[file:fake_999]"))
        assertTrue(done.fullText.contains("[file:f1]"))
        assertEquals(listOf("f1"), done.citedFileIds)
        assertNotNull(done.notice)
        assertTrue(done.notice!!.contains("已剔除 1 个"))
        assertEquals(1, done.llmCalls)
    }

    @Test
    fun `write intent only creates pending action proposal and never confirms`() = runBlocking {
        val f1 = fileBrief("f1", "a.pdf")
        val f2 = fileBrief("f2", "b.pdf")
        val safeExecutor = RecordingSafeFileExecutor()
        val toolExecutor = FakeToolExecutor(safeExecutor, mapOf("f1" to f1, "f2" to f2))
        val orchestrator = InSituChatOrchestrator(
            localSearch = FakeLocalSearchPort(emptyList()),
            modelPort = FakeModelPort(emptyList()),
            toolExecutor = toolExecutor
        )
        orchestrator.seedWorkingSets(
            "c1",
            listOf(
                WorkingSetSnapshot(
                    turnIndex = 1,
                    items = listOf(
                        WorkingSetItem("f1", "a.pdf", "/sdcard/a.pdf", 1),
                        WorkingSetItem("f2", "b.pdf", "/sdcard/b.pdf", 2)
                    ),
                    lastSingleFileId = null,
                    lastMentionedIdsInAssistantReply = listOf("f1", "f2")
                )
            )
        )
        val events = orchestrator.streamTurn(ChatTurnRequest("c1", "把第二个移动到 Download")).toList()
        val pending = events.filterIsInstance<ChatStreamEvent.PendingCard>().single()
        assertEquals(PendingActionType.MOVE, pending.preview.actionType)
        assertEquals(ActionCreator.AI_CHAT, pending.preview.creator)
        assertEquals(1, safeExecutor.created.size)
        assertEquals(PendingActionType.MOVE, safeExecutor.created.first().actionType)
        assertEquals(listOf("f2"), safeExecutor.created.first().items.map { it.fileId })
        assertTrue(safeExecutor.created.first().items.first().targetPath!!.contains("Download"))
        assertTrue(safeExecutor.confirmed.isEmpty())
        assertEquals(1, toolExecutor.executed.size)
        assertEquals("move_file", toolExecutor.executed.first().first)
        val done = events.filterIsInstance<ChatStreamEvent.Done>().single()
        assertNotNull(done.notice)
        assertTrue(done.notice!!.contains("尚未修改"))
    }

    @Test
    fun `tool calling loop is capped at five rounds`() = runBlocking {
        val f1 = fileBrief("f1", "a.pdf")
        val toolExecutor = FakeToolExecutor(RecordingSafeFileExecutor(), mapOf("f1" to f1))
        val turns = (1..10).map {
            ModelTurn(
                text = "",
                toolCalls = listOf(ToolCallRequest("call-$it", "search_files", """{"query":"a"}"""))
            )
        }
        val model = FakeModelPort(turns)
        val orchestrator = InSituChatOrchestrator(
            localSearch = FakeLocalSearchPort(emptyList()),
            modelPort = model,
            toolExecutor = toolExecutor
        )
        val events = orchestrator.streamTurn(ChatTurnRequest("c1", "总结一下这份文档讲了什么")).toList()
        val done = events.filterIsInstance<ChatStreamEvent.Done>().single()
        assertEquals(5, done.toolCalls)
        assertEquals(5, done.llmCalls)
        assertEquals(5, toolExecutor.executed.size)
    }

    @Test
    fun `local only switch never calls model`() = runBlocking {
        val model = FakeModelPort(listOf(ModelTurn("should not be used", emptyList())))
        val search = FakeLocalSearchPort(listOf(fileBrief("f1", "a.pdf")))
        val orchestrator = InSituChatOrchestrator(localSearch = search, modelPort = model)
        val events = orchestrator.streamTurn(
            ChatTurnRequest("c1", "总结一下这份文档讲了什么", localOnly = true)
        ).toList()
        val done = events.filterIsInstance<ChatStreamEvent.Done>().single()
        assertEquals(0, done.llmCalls)
        assertEquals(0, model.chatOnceCalls)
        assertTrue(done.fullText.contains("本地命中 · 0 Token"))
    }

    @Test
    fun `llm assisted classifier respects manual override and sensitive flag`() = runBlocking {
        val engine = DefaultVirtualClassifierEngine()
        val override = ManualOverrideSnapshot(
            primaryCategory = PrimaryCategory.DOCUMENT,
            subCategory = "PDF",
            resourceType = ResourceType.UNKNOWN,
            protectionUnlockedByUser = false
        )
        val manualInput = zipInput(override)
        val manualLocal = engine.classifyLocal(manualInput, emptyList())
        assertTrue(manualLocal.manualOverride)

        val manualGateway = FakeGateway(okHintResult("OTHER", 0.95))
        val manualClassifier = LlmAssistedClassifier(
            gateway = manualGateway,
            engine = engine,
            configProvider = {
                AiRuntimeConfig(
                    activeProvider = providerConfig(),
                    autoTier = AiAutoTier.CONSERVATIVE_AUTO,
                    previewMode = OutboundPreviewMode.OFF
                )
            }
        )
        val manualOutcome = manualClassifier.assist(manualInput, manualLocal, sensitiveFlag = false)
        assertEquals(0, manualGateway.requests.size)
        assertFalse(manualOutcome.aiAttempted)
        assertTrue(manualOutcome.result.manualOverride)
        assertEquals(PrimaryCategory.DOCUMENT, manualOutcome.result.primaryCategory)

        val sensitiveGateway = FakeGateway(okHintResult("DOCUMENT", 0.95))
        val sensitiveClassifier = LlmAssistedClassifier(
            gateway = sensitiveGateway,
            engine = engine,
            configProvider = {
                AiRuntimeConfig(
                    activeProvider = providerConfig(),
                    autoTier = AiAutoTier.CONSERVATIVE_AUTO,
                    previewMode = OutboundPreviewMode.OFF
                )
            }
        )
        val sensitiveOutcome = sensitiveClassifier.assist(zipInput(), otherLocal(), sensitiveFlag = true)
        assertEquals(0, sensitiveGateway.requests.size)
        assertFalse(sensitiveOutcome.aiAttempted)
        assertFalse(sensitiveOutcome.aiHintApplied)
        assertEquals(PrimaryCategory.OTHER, sensitiveOutcome.result.primaryCategory)
    }

    @Test
    fun `llm assisted classifier merges eligible conservative hint with ai label`() = runBlocking {
        val engine = DefaultVirtualClassifierEngine()
        val gateway = FakeGateway(okHintResult("DOCUMENT", 0.9))
        val classifier = LlmAssistedClassifier(
            gateway = gateway,
            engine = engine,
            configProvider = {
                AiRuntimeConfig(
                    activeProvider = providerConfig(),
                    autoTier = AiAutoTier.CONSERVATIVE_AUTO,
                    previewMode = OutboundPreviewMode.OFF
                )
            }
        )
        val outcome = classifier.assist(zipInput(), otherLocal(), sensitiveFlag = false)
        assertEquals(1, gateway.requests.size)
        assertTrue(outcome.aiAttempted)
        assertTrue(outcome.aiHintApplied)
        assertEquals(PrimaryCategory.DOCUMENT, outcome.result.primaryCategory)
        assertEquals("ai", outcome.result.recognitionSource)
        assertTrue(outcome.result.matchedRuleIds.contains("ai.suggestion"))
        assertTrue(outcome.result.auxTags.contains("AI 建议"))
    }

    @Test
    fun `llm assisted classifier skips manual only tier and paused state`() = runBlocking {
        val engine = DefaultVirtualClassifierEngine()
        val manualOnlyGateway = FakeGateway(okHintResult("DOCUMENT", 0.95))
        val manualOnlyClassifier = LlmAssistedClassifier(
            gateway = manualOnlyGateway,
            engine = engine,
            configProvider = {
                AiRuntimeConfig(
                    activeProvider = providerConfig(),
                    autoTier = AiAutoTier.MANUAL_ONLY,
                    previewMode = OutboundPreviewMode.OFF
                )
            }
        )
        val manualOnlyOutcome = manualOnlyClassifier.assist(zipInput(), otherLocal(), sensitiveFlag = false)
        assertEquals(0, manualOnlyGateway.requests.size)
        assertFalse(manualOnlyOutcome.aiHintApplied)

        val pausedGateway = FakeGateway(okHintResult("DOCUMENT", 0.95))
        val pausedClassifier = LlmAssistedClassifier(
            gateway = pausedGateway,
            engine = engine,
            configProvider = {
                AiRuntimeConfig(
                    activeProvider = providerConfig(),
                    paused = true,
                    autoTier = AiAutoTier.CONSERVATIVE_AUTO,
                    previewMode = OutboundPreviewMode.OFF
                )
            }
        )
        val pausedOutcome = pausedClassifier.assist(zipInput(), otherLocal(), sensitiveFlag = false)
        assertEquals(0, pausedGateway.requests.size)
        assertFalse(pausedOutcome.aiHintApplied)
    }

    private fun zipInput(override: ManualOverrideSnapshot? = null) = ClassificationInput(
        fileId = "f-zip",
        displayName = "mystery_pack.zip",
        extension = "zip",
        relativeParentDir = "Download",
        sourceTag = "DOWNLOAD",
        templateId = null,
        probe = ProbeResult(
            detectedFormat = "ZIP",
            mimeType = "application/zip",
            magicHex = "504b0304",
            extensionMismatch = false,
            isEncrypted = false,
            primaryCategory = PrimaryCategory.ARCHIVE,
            isArchiveContainer = true,
            isApkFamily = false
        ),
        archiveEntries = listOf(
            ArchiveEntryData(
                entryKind = "FILE",
                innerPath = "data/level1.dat",
                innerName = "level1.dat",
                uncompressedSize = 2048L,
                compressedSize = 1024L,
                crc32 = null,
                isDir = false,
                featureHit = null
            )
        ),
        existingManualOverride = override
    )

    private fun otherLocal() = ClassificationResult(
        primaryCategory = PrimaryCategory.OTHER,
        subCategory = null,
        auxTags = emptyList(),
        resourceType = ResourceType.UNKNOWN,
        hostAppDesc = null,
        recognitionSource = "rule",
        confidence = 0.3,
        matchedRuleIds = listOf("builtin.fallback.other"),
        evidence = listOf("未命中明确特征"),
        protectedFlag = false,
        protectReason = null,
        manualOverride = false,
        protectionUnlockedByUser = false,
        needsUserConfirmation = false
    )

    private fun providerConfig() = AiProviderConfig(
        id = "test-provider",
        displayName = "Test Provider",
        baseUrl = "http://127.0.0.1:1/v1",
        model = "test-model",
        purposeRole = AiRole.LABELING,
        isLocalPrivate = false,
        timeoutSeconds = 10
    )

    private fun okHintResult(category: String, confidence: Double): AiResult.Success = AiResult.Success(
        content = """{"category":"$category","resource_type":"unknown","confidence":$confidence,"reason":"ZIP 目录树包含文档资料"}""",
        toolCalls = emptyList(),
        model = "test-model",
        inputTokens = 10,
        outputTokens = 10,
        isEstimatedUsage = false,
        costEstMicros = null,
        cacheHit = false,
        latencyMs = 5,
        auditId = "audit-test"
    )

    private class FakeLocalSearchPort(private val files: List<FileBrief>) : ChatLocalSearchPort {
        val filters = mutableListOf<LocalSearchFilter>()
        override suspend fun search(filter: LocalSearchFilter): LocalSearchResult {
            filters.add(filter)
            return LocalSearchResult(files, files.size.toLong(), false)
        }
    }

    private class FakeModelPort(turns: List<ModelTurn>) : AgentModelPort {
        private val queue = turns.toMutableList()
        private var index = 0
        var chatOnceCalls = 0
        var chatTextCalls = 0
        override suspend fun chatOnce(messages: List<AiMessage>, toolsJson: List<AiToolDefinition>): ModelTurn {
            chatOnceCalls++
            return if (index < queue.size) queue[index++] else ModelTurn("", emptyList())
        }

        override suspend fun chatTextOnce(messages: List<AiMessage>): String {
            chatTextCalls++
            return "{}"
        }
    }

    private class FakeGateway(private val result: AiResult) : AiGateway {
        val requests = mutableListOf<AiRequest>()
        override suspend fun execute(request: AiRequest): AiResult {
            requests.add(request)
            return result
        }

        override fun stream(request: AiRequest): Flow<AiStreamEvent> = flowOf<AiStreamEvent>()
        override suspend fun confirmPreview(previewToken: String): AiResult = error("not used")
        override suspend fun cancelPreview(previewToken: String): AiResult = error("not used")
    }

    private class RecordingSafeFileExecutor : SafeFileExecutor {
        val created = mutableListOf<PendingActionCreateRequest>()
        val confirmed = mutableListOf<String>()
        override suspend fun createPendingAction(request: PendingActionCreateRequest): PendingActionPreview {
            created.add(request)
            val now = 1_700_000_000_000L
            return PendingActionPreview(
                actionId = "act-${created.size}",
                actionType = request.actionType,
                creator = request.creator,
                state = "PENDING",
                title = "待确认操作",
                canExecute = true,
                disableReason = null,
                totalCount = request.items.size,
                totalBytes = request.items.sumOf { it.sizeBytes },
                estimatedReleasableBytes = 0L,
                createdAtMs = now,
                expiresAtMs = now + request.ttlMs,
                reversibilityNote = "确认前不会修改任何文件",
                crossVolumeWarning = null,
                items = request.items.mapIndexed { i, item ->
                    PendingPreviewItem(
                        itemId = "item-$i",
                        fileId = item.fileId,
                        displayName = item.sourcePath.substringAfterLast('/'),
                        sourcePath = item.sourcePath,
                        targetPath = item.targetPath,
                        sizeBytes = item.sizeBytes,
                        conflictStrategy = item.conflictStrategy,
                        selectable = true,
                        lockedReason = null,
                        sensitiveFlag = false
                    )
                }
            )
        }

        override suspend fun confirmAndExecute(actionId: ActionId, snapshotCheck: SnapshotCheck): ExecutionOutcome {
            confirmed.add(actionId)
            error("confirmAndExecute must not be called by orchestrator")
        }

        override suspend fun undo(actionId: ActionId): ExecutionOutcome = error("not used")
        override suspend fun restoreFromRecycleBin(recycleId: RecycleId): ExecutionOutcome = error("not used")
        override suspend fun cancelPendingAction(actionId: ActionId): Boolean = true
        override suspend fun reconcileInterruptedActions(): Int = 0
    }

    private class FakeToolExecutor(
        private val safeFileExecutor: SafeFileExecutor,
        private val filesById: Map<String, FileBrief>
    ) : ChatToolExecutor {
        val executed = mutableListOf<Pair<String, JsonObject>>()
        override val registeredTools: Set<String> = setOf(
            "search_files", "move_file", "rename_file", "delete_files", "extract_archive", "get_file_details"
        )

        override fun toolDefinitions(): List<AiToolDefinition> = listOf(
            AiToolDefinition(
                name = "search_files",
                description = "搜索本地文件",
                parametersJsonSchema = """{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}"""
            ),
            AiToolDefinition(
                name = "move_file",
                description = "生成移动提案",
                parametersJsonSchema = """{"type":"object","properties":{"file_ids":{"type":"array"},"target_dir":{"type":"string"}},"required":["file_ids","target_dir"]}"""
            )
        )

        override fun isWriteProposalTool(toolName: String): Boolean =
            toolName in setOf("move_file", "rename_file", "delete_files", "extract_archive")

        override suspend fun execute(toolName: String, args: JsonObject, conversationId: String): ToolDispatchResult {
            executed.add(toolName to args)
            return when (toolName) {
                "search_files" -> {
                    val query = (args["query"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val cards = filesById.values.filter { it.title.contains(query, ignoreCase = true) || query.isBlank() }
                    ToolDispatchResult(
                        ok = true,
                        toolName = toolName,
                        payloadForModel = """{"total":${cards.size}}""",
                        returnedFileIds = cards.map { it.fileId },
                        totalCount = cards.size.toLong(),
                        localCards = cards
                    )
                }
                "move_file" -> {
                    val ids = (args["file_ids"] as? JsonArray)
                        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        .orEmpty()
                    val targetDir = (args["target_dir"] as? JsonPrimitive)?.contentOrNull ?: "Download"
                    val items = ids.mapNotNull { id -> filesById[id] }.map { file ->
                        PendingItemDraft(
                            fileId = file.fileId,
                            sourcePath = file.path,
                            targetPath = "/storage/emulated/0/$targetDir/${file.title}",
                            sizeBytes = file.sizeBytes,
                            mtimeMs = file.mtimeMs
                        )
                    }
                    val request = PendingActionCreateRequest(
                        actionType = PendingActionType.MOVE,
                        creator = ActionCreator.AI_CHAT,
                        items = items,
                        idempotencyKey = "chat-move-${ids.joinToString("-")}",
                        note = "AI 对话生成的移动提案"
                    )
                    val preview = safeFileExecutor.createPendingAction(request)
                    ToolDispatchResult(
                        ok = true,
                        toolName = toolName,
                        payloadForModel = """{"pending_action_id":"${preview.actionId}"}""",
                        returnedFileIds = ids,
                        pendingPreview = preview
                    )
                }
                else -> ToolDispatchResult(
                    ok = true,
                    toolName = toolName,
                    payloadForModel = """{"ok":true}""",
                    returnedFileIds = emptyList()
                )
            }
        }
    }
}
