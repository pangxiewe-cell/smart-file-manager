package me.insitu.files.core.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.insitu.files.core.domain.ai.AiMessage
import me.insitu.files.core.domain.ai.AiToolDefinition
import me.insitu.files.core.domain.chat.AgentModelPort
import me.insitu.files.core.domain.chat.ChatAgentOrchestrator
import me.insitu.files.core.domain.chat.ChatStreamEvent
import me.insitu.files.core.domain.chat.ChatToolExecutor
import me.insitu.files.core.domain.chat.ChatTurnRequest
import me.insitu.files.core.domain.chat.CitationValidator
import me.insitu.files.core.domain.chat.DefaultWorkingSetResolver
import me.insitu.files.core.domain.chat.FileBrief
import me.insitu.files.core.domain.chat.JsonActionPlanParser
import me.insitu.files.core.domain.chat.LocalQueryIntent
import me.insitu.files.core.domain.chat.LocalQueryParser
import me.insitu.files.core.domain.chat.LocalSearchFilter
import me.insitu.files.core.domain.chat.ReferenceResolution
import me.insitu.files.core.domain.chat.RuleBasedLocalQueryParser
import me.insitu.files.core.domain.chat.WorkingSetSnapshot
import me.insitu.files.core.domain.custom.CustomCategoryNode
import me.insitu.files.core.domain.model.FileId
import me.insitu.files.core.domain.model.PrimaryCategory
import me.insitu.files.core.domain.model.VirtualCategory
import me.insitu.files.core.domain.model.WorkingSetItem
import me.insitu.files.core.domain.repo.IndexRepository
import java.util.concurrent.ConcurrentHashMap

/** 本地检索端口：TASK-08C 可在 :app 侧用 core-data 的真实 FTS5 DAO 实现并注入。 */
data class LocalSearchResult(
    val files: List<FileBrief>,
    val totalCount: Long,
    val truncated: Boolean
)

interface ChatLocalSearchPort {
    suspend fun search(filter: LocalSearchFilter): LocalSearchResult
}

/**
 * 自定义逻辑分类工具端口（由 :core-data / :app 注入实现）。
 * 所有操作只读写自定义分类、绑定与关系索引，绝不改动磁盘上的物理文件。
 */
interface CustomCategoryToolPort {
    suspend fun createCategory(categoryPath: String, memoryHint: String = ""): Boolean
    suspend fun assignFiles(fileIds: List<String>, categoryPath: String): Int
    suspend fun listCategories(): List<CustomCategoryNode>
    suspend fun findRelatedFiles(fileId: String): List<String>
}

/**
 * 基于真实 IndexRepository 的本地检索适配器（无关键词 FTS 接口时的安全降级：
 * 按分类/来源折叠查询后做本地过滤；:app 侧可替换为 FTS5 实现以启用完整全文检索）。
 */
class IndexRepositoryChatLocalSearch(
    private val indexRepository: IndexRepository
) : ChatLocalSearchPort {
    override suspend fun search(filter: LocalSearchFilter): LocalSearchResult {
        val fetchLimit = (filter.offset + filter.limit + 1).coerceIn(1, 500)
        val groups = indexRepository.listCollapsedByCategory(
            category = filter.category,
            sourceTag = filter.sourceTag,
            subCategory = null,
            limit = fetchLimit,
            offset = 0
        )
        val keyword = filter.keywordQuery?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val extSet = filter.extFilter.map { it.trimStart('.').lowercase() }.toSet()
        val mtimeAfter = filter.mtimeAfterMs
        val mtimeBefore = filter.mtimeBeforeMs
        val minSize = filter.minSizeBytes
        val maxSize = filter.maxSizeBytes
        val filtered = groups.asSequence().filter { g ->
            val ext = g.displayName.substringAfterLast('.', "").lowercase()
            (mtimeAfter == null || g.mtimeMs >= mtimeAfter) &&
                (mtimeBefore == null || g.mtimeMs < mtimeBefore) &&
                (minSize == null || g.sizeBytes >= minSize) &&
                (maxSize == null || g.sizeBytes <= maxSize) &&
                (extSet.isEmpty() || ext in extSet) &&
                (keyword == null || g.displayName.lowercase().contains(keyword) || g.representativePath.lowercase().contains(keyword))
        }.let { seq -> if (filter.sortMtimeDesc) seq.sortedByDescending { it.mtimeMs } else seq }.toList()
        val page = filtered.drop(filter.offset).take(filter.limit)
        val briefs = page.map { g ->
            FileBrief(
                fileId = g.representativeFileId,
                title = g.displayName,
                path = g.representativePath,
                sizeBytes = g.sizeBytes,
                mtimeMs = g.mtimeMs,
                category = VirtualCategory.fromWire(g.primaryCategory),
                sensitiveFlag = g.sensitiveFlag,
                protectedFlag = g.protectedFlag,
                snippet = null
            )
        }
        return LocalSearchResult(
            files = briefs,
            totalCount = filtered.size.toLong(),
            truncated = filtered.size > filter.offset + page.size
        )
    }
}

/**
 * 本地优先对话引擎：
 * - 0-Token 本地快路径（时间/类型/来源/关键词）直接走 ChatLocalSearchPort（真实 FTS5 + 过滤）
 * - 工作集 3 轮指代解析复用 DefaultWorkingSetResolver
 * - 单轮最多 5 次 Tool Calling；所有 [file:ID] 引用经 CitationValidator 严格核验
 * - 写意图只通过 ChatToolExecutor -> SafeFileExecutor.createPendingAction 产出待确认提案，绝不直写磁盘
 */
class InSituChatOrchestrator(
    private val localSearch: ChatLocalSearchPort,
    private val modelPort: AgentModelPort? = null,
    private val toolExecutor: ChatToolExecutor? = null,
    private val queryParser: LocalQueryParser = RuleBasedLocalQueryParser(),
    private val workingSetResolver: DefaultWorkingSetResolver = DefaultWorkingSetResolver(),
    private val citationValidator: CitationValidator = CitationValidator(),
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val customCategoryPort: CustomCategoryToolPort? = null
) : ChatAgentOrchestrator {

    /**
     * 暴露给在线对话 Agent 的自定义逻辑分类工具定义。
     * 仅操作应用内逻辑分类与关联关系，不触发移动/重命名等物理磁盘写操作。
     */
    fun logicalCustomCategoryTools(): List<AiToolDefinition> = listOf(
        AiToolDefinition(
            name = "create_custom_category",
            description = "创建自定义多级逻辑分类（如 学习/毕设），不移动任何物理文件。",
            parametersJsonSchema = """{"type":"object","properties":{"category_path":{"type":"string","description":"多级分类路径，用 / 分隔"},"memory_hint":{"type":"string","description":"可选的记忆提示"}},"required":["category_path"]}"""
        ),
        AiToolDefinition(
            name = "assign_files_to_category",
            description = "把指定文件逻辑归入自定义多级分类，不修改文件磁盘路径。",
            parametersJsonSchema = """{"type":"object","properties":{"file_ids":{"type":"array","items":{"type":"string"},"description":"目标文件 ID 列表"},"category_path":{"type":"string","description":"多级分类路径，用 / 分隔"}},"required":["file_ids","category_path"]}"""
        ),
        AiToolDefinition(
            name = "find_related_files",
            description = "查询与指定文件存在语义/同来源/同主题关联的其他文件。",
            parametersJsonSchema = """{"type":"object","properties":{"file_id":{"type":"string","description":"源文件 ID"}},"required":["file_id"]}"""
        )
    )

    private val stateLock = Any()
    private val workingSetsByConversation = ConcurrentHashMap<String, MutableList<WorkingSetSnapshot>>()
    private val turnCounters = ConcurrentHashMap<String, Int>()

    fun seedWorkingSets(conversationId: String, snapshots: List<WorkingSetSnapshot>) {
        synchronized(stateLock) {
            workingSetsByConversation[conversationId] = snapshots
                .sortedByDescending { it.turnIndex }
                .take(3)
                .toMutableList()
            turnCounters[conversationId] = snapshots.maxOfOrNull { it.turnIndex } ?: 0
        }
    }

    fun recentWorkingSets(conversationId: String): List<WorkingSetSnapshot> = synchronized(stateLock) {
        workingSetsByConversation[conversationId].orEmpty().sortedByDescending { it.turnIndex }
    }

    private fun recordWorkingSet(conversationId: String, files: List<FileBrief>) {
        val distinctFiles = files.distinctBy { it.fileId }
        if (distinctFiles.isEmpty()) return
        synchronized(stateLock) {
            val nextTurn = (turnCounters[conversationId] ?: 0) + 1
            turnCounters[conversationId] = nextTurn
            val items = distinctFiles.mapIndexed { idx, f ->
                WorkingSetItem(fileId = f.fileId, title = f.title, path = f.path, ordinal = idx + 1)
            }
            val snapshot = WorkingSetSnapshot(
                turnIndex = nextTurn,
                items = items,
                lastSingleFileId = distinctFiles.singleOrNull()?.fileId,
                lastMentionedIdsInAssistantReply = distinctFiles.map { it.fileId },
                userMentionedFileIds = emptyList()
            )
            val list = workingSetsByConversation.getOrPut(conversationId) { mutableListOf() }
            list.add(0, snapshot)
            while (list.size > 3) list.removeAt(list.size - 1)
        }
    }

    override fun streamTurn(request: ChatTurnRequest): Flow<ChatStreamEvent> = flow {
        val startedAt = nowMs()
        val recentSets = recentWorkingSets(request.conversationId)
        val resolution = runCatching { workingSetResolver.resolve(request.userInput, recentSets) }.getOrNull()

        when (resolution) {
            is ReferenceResolution.NeedsUserChoice -> {
                emit(ChatStreamEvent.ClarificationNeeded(resolution.candidates, resolution.reason))
                emit(
                    ChatStreamEvent.Done(
                        fullText = resolution.reason,
                        citedFileIds = emptyList(),
                        llmCalls = 0,
                        toolCalls = 0,
                        inputTokensEst = 0,
                        outputTokensEst = 0,
                        durationMs = nowMs() - startedAt,
                        notice = resolution.reason
                    )
                )
                return@flow
            }
            is ReferenceResolution.Resolved -> {
                val resolvedIds = resolution.fileIds
                val writeTool = detectWriteTool(request.userInput)
                if (writeTool != null) {
                    emit(ChatStreamEvent.TextDelta("已按工作集解析：${resolution.explanation}。写操作仅生成待确认提案，尚未修改任何文件。"))
                    emitWriteProposal(request, writeTool, resolvedIds, startedAt)
                    return@flow
                }
                val briefs = filesForIds(recentSets, resolvedIds)
                if (briefs.isNotEmpty()) {
                    emit(ChatStreamEvent.Cards(briefs, briefs.size.toLong(), false))
                }
                val draft = buildString {
                    append("已按工作集解析：${resolution.explanation}。")
                    resolvedIds.forEach { append(" [file:$it]") }
                }
                val validated = citationValidator.sanitize(draft, resolvedIds.toSet(), false, resolvedIds.size.toLong())
                emit(ChatStreamEvent.TextDelta(validated.cleanedText))
                emit(
                    ChatStreamEvent.Done(
                        fullText = validated.cleanedText,
                        citedFileIds = validated.validFileIds,
                        llmCalls = 0,
                        toolCalls = 0,
                        inputTokensEst = 0,
                        outputTokensEst = 0,
                        durationMs = nowMs() - startedAt,
                        notice = validated.notice ?: "工作集本地解析 · 0 Token"
                    )
                )
                return@flow
            }
            null -> Unit
        }

        val intent = queryParser.parse(request.userInput, nowMs(), request.zoneId)
        val writeTool = detectWriteTool(request.userInput)
        if (writeTool != null) {
            emit(ChatStreamEvent.TextDelta("请先检索并点选要操作的文件，或使用「第 N 个 / 全部」指代工作集；写操作只会生成待确认提案，不会直接修改文件。"))
            emit(
                ChatStreamEvent.Done(
                    fullText = "请先检索并点选要操作的文件，或使用「第 N 个 / 全部」指代工作集；写操作只会生成待确认提案，不会直接修改文件。",
                    citedFileIds = emptyList(),
                    llmCalls = 0,
                    toolCalls = 0,
                    inputTokensEst = 0,
                    outputTokensEst = 0,
                    durationMs = nowMs() - startedAt,
                    notice = "写操作需要明确目标文件，尚未生成提案"
                )
            )
            return@flow
        }

        val canAnswerLocally = request.localOnly || intent.canAnswerLocally
        if (canAnswerLocally) {
            emitLocalSearch(request, intent, startedAt)
            return@flow
        }

        if (request.localOnly || !request.boundChatModelAvailable || modelPort == null) {
            emitLocalSearch(
                request = request,
                intent = intent,
                startedAt = startedAt,
                noticeOverride = if (request.localOnly) "本地命中 · 0 Token" else "未绑定对话模型，已执行本地检索 · 0 Token"
            )
            return@flow
        }

        runLlmAgent(request, startedAt, emptyList())
    }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<ChatStreamEvent>.emitLocalSearch(
        request: ChatTurnRequest,
        intent: LocalQueryIntent,
        startedAt: Long,
        noticeOverride: String? = null
    ) {
        val filter = buildSearchFilter(intent, request.localOnly)
        val result = localSearch.search(filter)
        val draft = buildString {
            append("本地命中 · 0 Token：共找到 ${result.totalCount} 个匹配文件。")
            if (result.truncated) append("（结果较多，仅展示前 ${result.files.size} 个）")
            result.files.forEachIndexed { idx, file ->
                append("\n${idx + 1}. ${file.title} [file:${file.fileId}]")
            }
            if (result.files.isEmpty()) append("未找到匹配文件，可调整时间、类型或关键词后重试。")
        }
        val allowedIds = result.files.map { it.fileId }.toSet()
        val validated = citationValidator.sanitize(draft, allowedIds, result.truncated, result.totalCount)
        emit(ChatStreamEvent.TextDelta(validated.cleanedText))
        emit(ChatStreamEvent.Cards(result.files, result.totalCount, result.truncated))
        recordWorkingSet(request.conversationId, result.files)
        emit(
            ChatStreamEvent.Done(
                fullText = validated.cleanedText,
                citedFileIds = validated.validFileIds,
                llmCalls = 0,
                toolCalls = 0,
                inputTokensEst = 0,
                outputTokensEst = 0,
                durationMs = nowMs() - startedAt,
                notice = validated.notice ?: (noticeOverride ?: "本地命中 · 0 Token")
            )
        )
    }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<ChatStreamEvent>.emitWriteProposal(
        request: ChatTurnRequest,
        toolName: String,
        resolvedIds: List<FileId>,
        startedAt: Long
    ) {
        val executor = toolExecutor
        if (executor == null || toolName !in executor.registeredTools || !executor.isWriteProposalTool(toolName)) {
            val msg = "写操作需由确认面板处理，当前未执行任何磁盘修改。"
            emit(ChatStreamEvent.TextDelta(msg))
            emit(
                ChatStreamEvent.Done(
                    fullText = msg,
                    citedFileIds = emptyList(),
                    llmCalls = 0,
                    toolCalls = 0,
                    inputTokensEst = 0,
                    outputTokensEst = 0,
                    durationMs = nowMs() - startedAt,
                    notice = "写工具未注册，未生成提案"
                )
            )
            return
        }
        if (resolvedIds.isEmpty()) {
            val msg = "当前没有可操作的文件，请先检索或点选文件。"
            emit(ChatStreamEvent.TextDelta(msg))
            emit(
                ChatStreamEvent.Done(
                    fullText = msg,
                    citedFileIds = emptyList(),
                    llmCalls = 0,
                    toolCalls = 0,
                    inputTokensEst = 0,
                    outputTokensEst = 0,
                    durationMs = nowMs() - startedAt,
                    notice = msg
                )
            )
            return
        }
        val args = buildWriteArgs(toolName, request.userInput, resolvedIds)
        val dispatch = executor.execute(toolName, args, request.conversationId)
        dispatch.pendingPreview?.let { emit(ChatStreamEvent.PendingCard(it)) }
        if (dispatch.localCards.isNotEmpty()) {
            emit(ChatStreamEvent.Cards(dispatch.localCards, dispatch.totalCount, dispatch.truncated))
        }
        dispatch.uiActionJson?.let { emit(ChatStreamEvent.UiAction(it)) }
        val fullText = if (dispatch.ok && dispatch.pendingPreview != null) {
            "已生成待确认操作提案，请在预览卡片中确认后才会执行（当前尚未修改任何文件）。"
        } else {
            "无法生成操作提案：${dispatch.errorForModel ?: "参数不完整或未通过校验"}"
        }
        emit(ChatStreamEvent.TextDelta(fullText))
        emit(
            ChatStreamEvent.Done(
                fullText = fullText,
                citedFileIds = dispatch.returnedFileIds,
                llmCalls = 0,
                toolCalls = 1,
                inputTokensEst = 0,
                outputTokensEst = 0,
                durationMs = nowMs() - startedAt,
                notice = if (dispatch.pendingPreview != null) "待确认提案 · 尚未修改文件" else dispatch.errorForModel
            )
        )
    }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<ChatStreamEvent>.runLlmAgent(
        request: ChatTurnRequest,
        startedAt: Long,
        resolvedIds: List<FileId>
    ) {
        val port = modelPort ?: return
        val executor = toolExecutor
        val customTools: List<AiToolDefinition> = if (customCategoryPort != null) logicalCustomCategoryTools() else emptyList()
        val tools: List<AiToolDefinition> = executor?.toolDefinitions().orEmpty() + customTools
        val registered: Set<String> = (executor?.registeredTools ?: emptySet()) + customTools.map { it.name }
        val recentSets = recentWorkingSets(request.conversationId)
        val allowedIds = LinkedHashSet<FileId>()
        allowedIds.addAll(resolvedIds)
        recentSets.flatMapTo(allowedIds) { snapshot -> snapshot.items.map { it.fileId } }

        val messages = mutableListOf<AiMessage>()
        messages.add(AiMessage("system", SYSTEM_PROMPT))
        val contextNote = buildString {
            val items = recentSets.firstOrNull()?.items.orEmpty()
            if (items.isNotEmpty()) {
                append("\n当前工作集（最多最近 3 轮）：")
                items.forEach { append("\n${it.ordinal}. ${it.title} [file:${it.fileId}]") }
            }
            if (resolvedIds.isNotEmpty()) {
                append("\n本轮指代已绑定文件：${resolvedIds.joinToString(",") { "[file:$it]" }}")
            }
        }
        messages.add(AiMessage("user", request.userInput + contextNote))

        var llmCalls = 0
        var toolCalls = 0
        var finalText = ""
        var anyTruncated = false
        var lastTotalCount: Long? = null
        var invalidToolCorrections = 0
        val collectedCards = mutableListOf<FileBrief>()
        val maxToolRounds = 5
        var rounds = 0

        while (rounds < maxToolRounds && toolCalls < maxToolRounds) {
            if (!request.modelSupportsFunctionCalling) {
                val planPrompt = buildString {
                    append(SYSTEM_PROMPT)
                    append("\n可用工具：")
                    append(registered.joinToString(","))
                    append("\n只输出 JSON：{\"tool\":\"工具名\",\"args\":{...}} 或 {\"answer\":\"回答\"}。")
                }
                val raw = port.chatTextOnce(messages + AiMessage("system", planPrompt))
                llmCalls++
                val plan = JsonActionPlanParser.parse(raw, registered, maxToolRounds)
                if (plan.toolCalls.isEmpty()) {
                    finalText = plan.directAnswerText ?: raw
                    break
                }
                for (toolCall in plan.toolCalls.take(maxToolRounds - toolCalls)) {
                    val parsedArgs = runCatching { Json.parseToJsonElement(toolCall.argumentsJson) as? JsonObject }.getOrNull()
                    if (validateToolCall(toolCall.toolName, parsedArgs, registered) != null) continue
                    val safeArgs = filterWriteArgs(toolCall.toolName, parsedArgs!!, allowedIds) ?: continue
                    val dispatch = dispatchToolCall(executor, toolCall.toolName, safeArgs, request.conversationId) ?: continue
                    toolCalls++
                    allowedIds.addAll(dispatch.returnedFileIds)
                    collectDispatch(dispatch, collectedCards) { event -> emit(event) }
                    if (dispatch.truncated) anyTruncated = true
                    if (dispatch.totalCount != null) lastTotalCount = dispatch.totalCount
                    messages.add(AiMessage("tool", dispatch.payloadForModel, toolCallId = toolCall.callId))
                }
                finalText = plan.directAnswerText ?: if (collectedCards.isNotEmpty()) {
                    "已检索到 ${collectedCards.distinctBy { it.fileId }.size} 个相关文件。"
                } else {
                    "已执行模型动作计划。"
                }
                break
            }

            val turn = port.chatOnce(messages, tools)
            llmCalls++
            if (turn.toolCalls.isEmpty()) {
                finalText = turn.text
                break
            }
            rounds++
            if (turn.text.isNotBlank()) {
                messages.add(AiMessage("assistant", turn.text))
            }
            val remaining = (maxToolRounds - toolCalls).coerceAtLeast(0)
            val batch = turn.toolCalls.take(minOf(4, remaining))
            for (toolCall in batch) {
                val parsedArgs = runCatching { Json.parseToJsonElement(toolCall.argumentsJson) as? JsonObject }.getOrNull()
                val validationError = validateToolCall(toolCall.toolName, parsedArgs, registered)
                if (validationError != null) {
                    invalidToolCorrections++
                    messages.add(
                        AiMessage(
                            role = "tool",
                            text = "{\"error\":\"INVALID_TOOL_ARGS\",\"detail\":\"${escapeJson(validationError)}\"}",
                            toolCallId = toolCall.callId
                        )
                    )
                    continue
                }
                val safeArgs = filterWriteArgs(toolCall.toolName, parsedArgs!!, allowedIds)
                if (safeArgs == null) {
                    messages.add(
                        AiMessage(
                            role = "tool",
                            text = "{\"error\":\"file_id_not_in_context\"}",
                            toolCallId = toolCall.callId
                        )
                    )
                    continue
                }
                val dispatch = dispatchToolCall(executor, toolCall.toolName, safeArgs, request.conversationId)
                if (dispatch == null) {
                    messages.add(
                        AiMessage(
                            role = "tool",
                            text = "{\"error\":\"TOOL_EXECUTOR_UNAVAILABLE\"}",
                            toolCallId = toolCall.callId
                        )
                    )
                    continue
                }
                toolCalls++
                allowedIds.addAll(dispatch.returnedFileIds)
                collectDispatch(dispatch, collectedCards) { event -> emit(event) }
                if (dispatch.truncated) anyTruncated = true
                if (dispatch.totalCount != null) lastTotalCount = dispatch.totalCount
                messages.add(AiMessage("tool", dispatch.payloadForModel, toolCallId = toolCall.callId))
            }
            if (invalidToolCorrections > 1) break
        }

        if (finalText.isBlank()) {
            val distinctCount = collectedCards.distinctBy { it.fileId }.size
            finalText = if (distinctCount > 0) {
                "已检索到 $distinctCount 个相关文件。"
            } else {
                "已完成本轮检索。"
            }
        }
        val validated = citationValidator.sanitize(finalText, allowedIds, anyTruncated, lastTotalCount)
        if (validated.cleanedText.isNotBlank()) {
            emit(ChatStreamEvent.TextDelta(validated.cleanedText))
        }
        if (collectedCards.isNotEmpty()) {
            recordWorkingSet(request.conversationId, collectedCards)
        }
        emit(
            ChatStreamEvent.Done(
                fullText = validated.cleanedText,
                citedFileIds = validated.validFileIds,
                llmCalls = llmCalls,
                toolCalls = toolCalls,
                inputTokensEst = 0,
                outputTokensEst = LocalTokenEstimator.estimateText(validated.cleanedText),
                durationMs = nowMs() - startedAt,
                notice = validated.notice ?: if (llmCalls > 0) "模型回答 · 引用已校验" else null
            )
        )
    }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<ChatStreamEvent>.collectDispatch(
        dispatch: me.insitu.files.core.domain.chat.ToolDispatchResult,
        collectedCards: MutableList<FileBrief>,
        sink: suspend (ChatStreamEvent) -> Unit
    ) {
        if (dispatch.localCards.isNotEmpty()) {
            collectedCards.addAll(dispatch.localCards)
            sink(ChatStreamEvent.Cards(dispatch.localCards, dispatch.totalCount, dispatch.truncated))
        }
        dispatch.pendingPreview?.let { sink(ChatStreamEvent.PendingCard(it)) }
        dispatch.uiActionJson?.let { sink(ChatStreamEvent.UiAction(it)) }
    }

    private fun buildSearchFilter(intent: LocalQueryIntent, localOnly: Boolean): LocalSearchFilter {
        val hasStructuredFilter = intent.category != null || intent.sourceTag != null ||
            intent.mtimeAfterMs != null || intent.mtimeBeforeMs != null ||
            intent.minSizeBytes != null || intent.maxSizeBytes != null ||
            intent.apkInstallState != null || intent.extFilter.isNotEmpty()
        val keyword = intent.keywordQuery ?: if (localOnly && !hasStructuredFilter) {
            intent.rawInput.trim().ifBlank { null }
        } else null
        return LocalSearchFilter(
            keywordQuery = keyword,
            category = intent.category,
            sourceTag = intent.sourceTag,
            mtimeAfterMs = intent.mtimeAfterMs,
            mtimeBeforeMs = intent.mtimeBeforeMs,
            minSizeBytes = intent.minSizeBytes,
            maxSizeBytes = intent.maxSizeBytes,
            apkInstallState = intent.apkInstallState,
            extFilter = intent.extFilter,
            sortMtimeDesc = intent.sortMtimeDesc,
            limit = 10,
            offset = 0
        )
    }

    private fun detectWriteTool(input: String): String? = when {
        listOf("重命名", "改名为", "改成").any { it in input } -> "rename_file"
        listOf("移动到", "移到", "挪到", "移动").any { it in input } -> "move_file"
        listOf("移入回收", "回收箱", "删除", "删掉").any { it in input } -> "delete_files"
        "解压" in input -> "extract_archive"
        "去重" in input -> "delete_files"
        else -> null
    }

    private fun buildWriteArgs(toolName: String, input: String, resolvedIds: List<FileId>): JsonObject {
        val targetDir = Regex("(?:移动到|移到|挪到|解压到)\\s*([^，。,.]+)").find(input)
            ?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() } ?: "Download"
        val newName = Regex("(?:重命名为|改名为|改成)\\s*([^，。,.]+)").find(input)
            ?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() } ?: "renamed_file"
        return when (toolName) {
            "move_file" -> buildJsonObject {
                put("file_ids", buildJsonArray { resolvedIds.forEach { add(JsonPrimitive(it)) } })
                put("target_dir", targetDir)
            }
            "rename_file" -> buildJsonObject {
                put("file_id", resolvedIds.first())
                put("new_name", newName)
            }
            "delete_files" -> buildJsonObject {
                put("file_ids", buildJsonArray { resolvedIds.forEach { add(JsonPrimitive(it)) } })
            }
            "extract_archive" -> buildJsonObject {
                put("file_id", resolvedIds.first())
                put("target_dir", targetDir)
            }
            else -> buildJsonObject {
                put("file_ids", buildJsonArray { resolvedIds.forEach { add(JsonPrimitive(it)) } })
            }
        }
    }

    private suspend fun dispatchToolCall(
        executor: ChatToolExecutor?,
        toolName: String,
        args: JsonObject,
        conversationId: String
    ): me.insitu.files.core.domain.chat.ToolDispatchResult? {
        val port = customCategoryPort
        if (port != null && toolName in CUSTOM_CATEGORY_TOOL_NAMES) {
            return executeCustomCategoryTool(port, toolName, args)
        }
        return executor?.execute(toolName, args, conversationId)
    }

    private suspend fun executeCustomCategoryTool(
        port: CustomCategoryToolPort,
        toolName: String,
        args: JsonObject
    ): me.insitu.files.core.domain.chat.ToolDispatchResult {
        fun okPayload(payload: String, returnedIds: List<String> = emptyList()) =
            me.insitu.files.core.domain.chat.ToolDispatchResult(
                ok = true,
                toolName = toolName,
                payloadForModel = payload,
                returnedFileIds = returnedIds
            )
        fun errorPayload(message: String) =
            me.insitu.files.core.domain.chat.ToolDispatchResult(
                ok = false,
                toolName = toolName,
                payloadForModel = "{\"error\":\"${escapeJson(message)}\"}",
                returnedFileIds = emptyList(),
                errorForModel = message
            )

        return try {
            when (toolName) {
                "create_custom_category" -> {
                    val path = CustomCategoryNode.normalizePath(
                        (args["category_path"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    )
                    if (path.isEmpty()) return errorPayload("分类路径不能为空")
                    val hint = (args["memory_hint"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val created = port.createCategory(path, hint)
                    if (created) okPayload("{\"ok\":true,\"category_path\":\"${escapeJson(path)}\"}")
                    else errorPayload("创建分类失败：$path")
                }
                "assign_files_to_category" -> {
                    val path = CustomCategoryNode.normalizePath(
                        (args["category_path"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    )
                    val ids = (args["file_ids"] as? JsonArray).orEmpty()
                        .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        .filter { it.isNotBlank() }
                        .distinct()
                    if (path.isEmpty() || ids.isEmpty()) return errorPayload("file_ids 与 category_path 不能为空")
                    port.createCategory(path)
                    val count = port.assignFiles(ids, path)
                    okPayload("{\"ok\":true,\"category_path\":\"${escapeJson(path)}\",\"assigned\":$count}", ids)
                }
                "find_related_files" -> {
                    val fileId = (args["file_id"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
                    if (fileId.isEmpty()) return errorPayload("file_id 不能为空")
                    val related = port.findRelatedFiles(fileId)
                    val relatedJson = related.joinToString(",") { "\"${escapeJson(it)}\"" }
                    okPayload("{\"related_file_ids\":[$relatedJson]}", related)
                }
                else -> errorPayload("未支持的自定义分类工具：$toolName")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            errorPayload("自定义分类工具执行异常：${e.message.orEmpty().take(120)}")
        }
    }

    private fun validateToolCall(toolName: String, args: JsonObject?, allowedTools: Set<String>): String? {
        if (toolName !in allowedTools) return "未注册或禁止的工具名: $toolName"
        if (args == null) return "工具 $toolName 参数不是合法 JSON 对象"
        if (args.containsKey("skip_confirm") || args.containsKey("force") || args.containsKey("bypass_pending")) {
            return "工具 $toolName 禁止传入跳过确认参数"
        }
        val required = REQUIRED_ARGS[toolName].orEmpty()
        for (key in required) {
            val value = args[key] ?: return "工具 $toolName 缺少必填参数 $key"
            if (value is JsonPrimitive && value.contentOrNull.isNullOrBlank()) {
                return "工具 $toolName 参数 $key 不能为空字符串"
            }
        }
        return null
    }

    private fun filterWriteArgs(toolName: String, args: JsonObject, allowedIds: Set<FileId>): JsonObject? {
        if (toolName !in WRITE_TOOLS) return args
        val mutable = LinkedHashMap(args)
        if (args.containsKey("file_ids")) {
            val array = args["file_ids"] as? JsonArray ?: return null
            val ids = array.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.filter { it in allowedIds }
            if (ids.isEmpty()) return null
            mutable["file_ids"] = buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } }
        }
        if (args.containsKey("file_id")) {
            val id = (args["file_id"] as? JsonPrimitive)?.contentOrNull
            if (id.isNullOrBlank() || id !in allowedIds) return null
        }
        return JsonObject(mutable)
    }

    private fun filesForIds(recentSets: List<WorkingSetSnapshot>, ids: List<FileId>): List<FileBrief> {
        val wanted = ids.toSet()
        val found = LinkedHashMap<FileId, FileBrief>()
        for (snapshot in recentSets) {
            for (item in snapshot.items) {
                if (item.fileId in wanted && item.fileId !in found) {
                    found[item.fileId] = FileBrief(
                        fileId = item.fileId,
                        title = item.title,
                        path = item.path,
                        sizeBytes = 0L,
                        mtimeMs = 0L,
                        category = PrimaryCategory.OTHER,
                        sensitiveFlag = false,
                        protectedFlag = false,
                        snippet = null
                    )
                }
            }
        }
        return ids.mapNotNull { found[it] }
    }

    private fun escapeJson(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", " ")
        .take(160)

    companion object {
        private val WRITE_TOOLS: Set<String> = setOf("move_file", "rename_file", "delete_files", "extract_archive")
        private val CUSTOM_CATEGORY_TOOL_NAMES: Set<String> =
            setOf("create_custom_category", "assign_files_to_category", "find_related_files")
        private const val SYSTEM_PROMPT: String =
            "你是原位 InSitu 的本地文件助手。只根据工具返回的本地检索结果回答，" +
                "引用文件必须使用 [file:文件ID]，禁止编造不存在的文件或路径。" +
                "涉及移动、重命名、移入回收箱、解压、去重等写操作时，只调用工具生成待确认提案，" +
                "绝不能声称已经修改、移动或删除任何文件。"
        private val REQUIRED_ARGS: Map<String, List<String>> = mapOf(
            "search_files" to listOf("query"),
            "get_file_details" to listOf("file_id"),
            "list_virtual_category" to listOf("category"),
            "get_archive_contents" to listOf("file_id"),
            "inspect_package" to listOf("file_id"),
            "open_file" to listOf("file_id"),
            "share_file" to listOf("file_id"),
            "list_folders" to emptyList(),
            "move_file" to listOf("file_ids", "target_dir"),
            "rename_file" to listOf("file_id", "new_name"),
            "delete_files" to listOf("file_ids"),
            "extract_archive" to listOf("file_id", "target_dir"),
            "suggest_cleanup" to listOf("rule_id"),
            "scan_uninstall_residue" to emptyList(),
            "create_custom_category" to listOf("category_path"),
            "assign_files_to_category" to listOf("file_ids", "category_path"),
            "find_related_files" to listOf("file_id")
        )
    }
}
