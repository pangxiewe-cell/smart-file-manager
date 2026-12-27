package me.insitu.files.core.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.insitu.files.core.domain.ai.AiMessage
import me.insitu.files.core.domain.ai.AiRequest
import me.insitu.files.core.domain.ai.AiResult
import me.insitu.files.core.domain.ai.AiStreamEvent
import me.insitu.files.core.domain.ai.AiToolCall
import me.insitu.files.core.domain.ai.AiToolDefinition
import me.insitu.files.core.domain.ai.FilePrivacyContext
import me.insitu.files.core.domain.ai.RequestOrigin
import me.insitu.files.core.domain.exec.PendingActionPreview
import me.insitu.files.core.domain.model.AiRole
import java.util.UUID

/** 上层技能工具执行端口（由 :app 侧注入，负责真实检索、分类与两阶段预览卡片）。 */
interface AgentSkillExecutor {
    fun allToolDefinitions(): List<AiToolDefinition>
    fun requiredTierFor(toolName: String): AssistantAuthorityTier
    suspend fun executeTool(
        toolName: String,
        argsJson: String,
        authorityTier: AssistantAuthorityTier,
        conversationId: String
    ): AgentToolOutcome
}

data class AgentToolOutcome(
    val ok: Boolean,
    val summaryForUser: String,
    val payloadForModel: String,
    val citedFileIds: List<String> = emptyList(),
    val pendingPreview: PendingActionPreview? = null,
    val blockedByTier: Boolean = false
)

sealed interface AgentHarnessEvent {
    data class StepStarted(val stepIndex: Int, val toolName: String, val label: String) : AgentHarnessEvent
    data class StepCompleted(
        val stepIndex: Int,
        val toolName: String,
        val summary: String,
        val ok: Boolean
    ) : AgentHarnessEvent
    data class TextDelta(val chunk: String) : AgentHarnessEvent
    data class PendingProposal(val preview: PendingActionPreview) : AgentHarnessEvent
    data class Completed(
        val finalText: String,
        val citedFileIds: List<String>,
        val inputTokens: Int,
        val outputTokens: Int,
        val costMicros: Long,
        val model: String?,
        val isEstimated: Boolean,
        val steps: List<String>
    ) : AgentHarnessEvent
    data class Terminated(val result: AiResult) : AgentHarnessEvent
}

/**
 * 类 Cline / Claude Code 的多步 ReAct 执行骨架：
 * - CHAT 模式：轻量系统提示 + 偏好 + save_user_preference 工具，流式直出；
 * - WORK 模式：渐进披露技能目录 + load_skill 按需激活 + 权限预检 + 多轮工具回喂与中期压缩；
 * - 所有物理写工具的具体安全兜底由上层执行器产出 PendingActionPreview 并经两阶段确认完成。
 */
class AgentHarness(
    private val aiGateway: AiGatewayImpl,
    private val skillCatalog: AgentSkillCatalog
) {

    fun runTurn(
        conversationId: String,
        userInput: String,
        history: List<AiMessage>,
        mode: AssistantWorkMode,
        authorityTier: AssistantAuthorityTier,
        userPreferences: List<String>,
        existingCategoriesSummary: String,
        workingSetContext: String,
        fileContexts: List<FilePrivacyContext>,
        executor: AgentSkillExecutor,
        maxSteps: Int = 6
    ): Flow<AgentHarnessEvent> = flow {
        val allDefsByName = LinkedHashMap<String, AiToolDefinition>()
        for (def in executor.allToolDefinitions()) {
            allDefsByName.putIfAbsent(def.name, def)
        }

        val activeSkills = LinkedHashMap<String, AgentSkillSpec>()
        val activeToolNames = LinkedHashSet<String>()
        if (mode == AssistantWorkMode.CHAT) {
            activeToolNames.addAll(CHAT_READ_ONLY_TOOLS)
            activeToolNames.add(SAVE_PREFERENCE_TOOL)
        } else {
            activeToolNames.addAll(WORK_CORE_READ_TOOLS)
            for (skill in skillCatalog.matchRelevantSkills(userInput, maxSkills = 2)) {
                activeSkills[skill.name] = skill
                activeToolNames.addAll(skill.toolNames)
            }
            activeToolNames.add(LOAD_SKILL_TOOL)
        }

        val messages = ArrayList<AiMessage>()
        messages.add(
            AiMessage(
                "system",
                buildSystemPrompt(
                    mode, authorityTier, userPreferences, existingCategoriesSummary,
                    workingSetContext, activeSkills.values.toList()
                )
            )
        )
        messages.addAll(history.filter { it.role == "user" || it.role == "assistant" }.takeLast(MAX_HISTORY_MESSAGES))
        messages.add(AiMessage("user", userInput))

        var inputTokens = 0
        var outputTokens = 0
        var costMicros = 0L
        var lastModel: String? = null
        var isEstimated = false
        val citedFileIds = LinkedHashSet<String>()
        val stepSummaries = ArrayList<String>()
        var stepCounter = 0
        var lastModelText = ""

        val maxRounds = maxSteps.coerceAtLeast(1)
        for (_round in 0 until maxRounds) {
            messages[0] = AiMessage(
                "system",
                buildSystemPrompt(
                    mode, authorityTier, userPreferences, existingCategoriesSummary,
                    workingSetContext, activeSkills.values.toList()
                )
            )
            compactOlderToolOutputs(messages)

            val request = AiRequest(
                requestId = "harness-${UUID.randomUUID()}",
                role = AiRole.CHAT,
                messages = messages.toList(),
                fileContexts = fileContexts,
                tools = resolveActiveTools(mode, allDefsByName, activeToolNames),
                maxOutputTokens = if (mode == AssistantWorkMode.CHAT) 1024 else 1600,
                temperature = 0.2,
                origin = RequestOrigin.CHAT_AGENT,
                purpose = if (mode == AssistantWorkMode.CHAT) "assistant_chat" else "assistant_work"
            )

            val deltas = ArrayList<String>()
            val streamToolCalls = ArrayList<AiToolCall>()
            var successResult: AiResult.Success? = null
            var terminatedResult: AiResult? = null

            aiGateway.stream(request).collect { event ->
                when (event) {
                    is AiStreamEvent.Delta -> deltas.add(event.textChunk)
                    is AiStreamEvent.ToolCallReady -> streamToolCalls.add(event.toolCall)
                    is AiStreamEvent.Completed -> successResult = event.finalResult
                    is AiStreamEvent.Terminated -> terminatedResult = event.failureOrBlock
                }
            }

            val terminated = terminatedResult
            if (terminated != null) {
                emit(AgentHarnessEvent.Terminated(terminated))
                return@flow
            }
            val result = successResult
            if (result == null) {
                emit(
                    AgentHarnessEvent.Terminated(
                        AiResult.Failed(
                            errorCode = "INVALID_RESPONSE",
                            httpStatus = null,
                            retryable = false,
                            retryAfterMs = null,
                            userMessage = "模型响应未正常结束，请稍后重试。",
                            auditId = ""
                        )
                    )
                )
                return@flow
            }

            inputTokens += result.inputTokens
            outputTokens += result.outputTokens
            costMicros += result.costEstMicros ?: 0L
            if (result.model.isNotBlank()) lastModel = result.model
            isEstimated = isEstimated || result.isEstimatedUsage

            val toolCalls = if (result.toolCalls.isNotEmpty()) {
                result.toolCalls
            } else {
                streamToolCalls.distinctBy { it.callId }
            }

            if (toolCalls.isEmpty()) {
                val finalText = result.content.ifBlank { deltas.joinToString("") }
                if (deltas.isNotEmpty()) {
                    for (chunk in deltas) emit(AgentHarnessEvent.TextDelta(chunk))
                } else if (finalText.isNotBlank()) {
                    emit(AgentHarnessEvent.TextDelta(finalText))
                }
                emit(
                    AgentHarnessEvent.Completed(
                        finalText = finalText,
                        citedFileIds = citedFileIds.toList(),
                        inputTokens = inputTokens,
                        outputTokens = outputTokens,
                        costMicros = costMicros,
                        model = lastModel,
                        isEstimated = isEstimated,
                        steps = stepSummaries.toList()
                    )
                )
                return@flow
            }

            if (result.content.isNotBlank()) {
                lastModelText = result.content
            }
            val executedBatch = toolCalls.take(MAX_TOOL_CALLS_PER_ROUND)
            // OpenAI/DeepSeek/Qwen 协议要求 role=tool 前必须存在携带对应 tool_calls 的 assistant 消息（content 允许为空）。
            messages.add(
                AiMessage(
                    role = "assistant",
                    text = result.content,
                    toolCalls = executedBatch
                )
            )

            for (toolCall in executedBatch) {
                stepCounter++
                val stepIndex = stepCounter
                val label = toolLabel(toolCall.toolName, allDefsByName[toolCall.toolName])
                emit(AgentHarnessEvent.StepStarted(stepIndex, toolCall.toolName, label))

                val outcome = if (toolCall.toolName == LOAD_SKILL_TOOL && mode == AssistantWorkMode.WORK) {
                    handleLoadSkill(toolCall.argumentsJson, activeSkills, activeToolNames)
                } else {
                    executeGuardedTool(
                        toolCall = toolCall,
                        authorityTier = authorityTier,
                        conversationId = conversationId,
                        executor = executor,
                        allDefsByName = allDefsByName
                    )
                }

                outcome.pendingPreview?.let { emit(AgentHarnessEvent.PendingProposal(it)) }
                citedFileIds.addAll(outcome.citedFileIds)
                emit(
                    AgentHarnessEvent.StepCompleted(
                        stepIndex = stepIndex,
                        toolName = toolCall.toolName,
                        summary = outcome.summaryForUser,
                        ok = outcome.ok
                    )
                )
                stepSummaries.add("${toolCall.toolName}: ${outcome.summaryForUser.take(80)}")
                messages.add(
                    AiMessage(
                        role = "tool",
                        text = buildToolResultPayload(outcome),
                        toolCallId = toolCall.callId
                    )
                )
            }
        }

        val fallbackText = lastModelText.ifBlank {
            "已完成本轮 ${stepSummaries.size} 个工具步骤，如需继续深入可再告诉我。"
        }
        emit(AgentHarnessEvent.TextDelta(fallbackText))
        emit(
            AgentHarnessEvent.Completed(
                finalText = fallbackText,
                citedFileIds = citedFileIds.toList(),
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                costMicros = costMicros,
                model = lastModel,
                isEstimated = isEstimated,
                steps = stepSummaries.toList()
            )
        )
    }

    private fun handleLoadSkill(
        argsJson: String,
        activeSkills: MutableMap<String, AgentSkillSpec>,
        activeToolNames: MutableSet<String>
    ): AgentToolOutcome {
        val skillName = runCatching {
            val obj = Json.parseToJsonElement(argsJson) as? JsonObject
            (obj?.get("name") as? JsonPrimitive)?.contentOrNull
                ?: (obj?.get("skill_name") as? JsonPrimitive)?.contentOrNull
        }.getOrNull().orEmpty().trim()

        val skill = skillCatalog.getSkill(skillName)
            ?: return AgentToolOutcome(
                ok = false,
                summaryForUser = "未找到名为「$skillName」的技能",
                payloadForModel = buildJsonObject {
                    put("ok", false)
                    put("error", "SKILL_NOT_FOUND")
                    put("name", skillName)
                }.toString()
            )

        activeSkills[skill.name] = skill
        activeToolNames.addAll(skill.toolNames)
        return AgentToolOutcome(
            ok = true,
            summaryForUser = "已加载技能「${skill.name}」说明，可用工具 ${skill.toolNames.size} 个",
            payloadForModel = buildJsonObject {
                put("ok", true)
                put("name", skill.name)
                put("description", skill.description)
                put("tools", buildJsonArray { skill.toolNames.forEach { add(it) } })
                put("instructions", skill.bodyMarkdown)
            }.toString()
        )
    }

    private suspend fun executeGuardedTool(
        toolCall: AiToolCall,
        authorityTier: AssistantAuthorityTier,
        conversationId: String,
        executor: AgentSkillExecutor,
        allDefsByName: Map<String, AiToolDefinition>
    ): AgentToolOutcome {
        val toolName = toolCall.toolName
        if (toolName !in allDefsByName && toolName != SAVE_PREFERENCE_TOOL) {
            return AgentToolOutcome(
                ok = false,
                summaryForUser = "工具 $toolName 当前不可用（可能尚未通过 load_skill 激活或已下线）",
                payloadForModel = buildJsonObject {
                    put("ok", false)
                    put("error", "TOOL_NOT_AVAILABLE")
                    put("tool", toolName)
                }.toString()
            )
        }

        val requiredTier = try {
            executor.requiredTierFor(toolName)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            AssistantAuthorityTier.L3_FULL_ACCESS_AUTO_CONFIRM
        }
        if (requiredTier.ordinal > authorityTier.ordinal) {
            val summary = "当前档位 ${authorityTier.name} 无权执行 $toolName（需要 ${requiredTier.name}），未执行任何操作。"
            return AgentToolOutcome(
                ok = false,
                summaryForUser = summary,
                payloadForModel = buildJsonObject {
                    put("ok", false)
                    put("blockedByTier", true)
                    put("tool", toolName)
                    put("currentTier", authorityTier.name)
                    put("requiredTier", requiredTier.name)
                    put("message", summary)
                }.toString(),
                blockedByTier = true
            )
        }

        return try {
            executor.executeTool(
                toolName = toolName,
                argsJson = toolCall.argumentsJson.ifBlank { "{}" },
                authorityTier = authorityTier,
                conversationId = conversationId
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AgentToolOutcome(
                ok = false,
                summaryForUser = "工具 $toolName 执行异常：${e.message.orEmpty().take(120)}",
                payloadForModel = buildJsonObject {
                    put("ok", false)
                    put("error", "TOOL_EXECUTION_EXCEPTION")
                    put("message", e.message.orEmpty().take(200))
                }.toString()
            )
        }
    }

    private fun buildToolResultPayload(outcome: AgentToolOutcome): String {
        val parsedResult = runCatching { Json.parseToJsonElement(outcome.payloadForModel) }.getOrNull()
        return buildJsonObject {
            put("ok", outcome.ok)
            put("summary", outcome.summaryForUser)
            put("blockedByTier", outcome.blockedByTier)
            put("pendingConfirmation", outcome.pendingPreview != null)
            if (parsedResult != null) put("result", parsedResult) else put("result", outcome.payloadForModel)
        }.toString()
    }

    private fun resolveActiveTools(
        mode: AssistantWorkMode,
        allDefsByName: Map<String, AiToolDefinition>,
        activeToolNames: Set<String>
    ): List<AiToolDefinition> {
        val tools = ArrayList<AiToolDefinition>()
        if (mode == AssistantWorkMode.CHAT) {
            for ((name, def) in allDefsByName) {
                if (name in activeToolNames) tools.add(def)
            }
            if (tools.none { it.name == SAVE_PREFERENCE_TOOL }) {
                tools.add(DEFAULT_SAVE_PREFERENCE_TOOL_DEF)
            }
            return tools
        }
        if (LOAD_SKILL_TOOL in activeToolNames) tools.add(LOAD_SKILL_TOOL_DEF)
        for ((name, def) in allDefsByName) {
            if (name in activeToolNames && name != LOAD_SKILL_TOOL) tools.add(def)
        }
        return tools
    }

    private fun compactOlderToolOutputs(messages: MutableList<AiMessage>) {
        val toolIndices = messages.indices.filter { messages[it].role == "tool" }
        if (toolIndices.size <= KEEP_RECENT_TOOL_MESSAGES) return
        for (idx in toolIndices.dropLast(KEEP_RECENT_TOOL_MESSAGES)) {
            val msg = messages[idx]
            if (msg.text.length > MAX_OLD_TOOL_OUTPUT_CHARS) {
                messages[idx] = msg.copy(
                    text = msg.text.take(MAX_OLD_TOOL_OUTPUT_CHARS) + "\n...[历史工具输出已压缩]"
                )
            }
        }
    }

    private fun toolLabel(toolName: String, def: AiToolDefinition?): String {
        if (toolName == LOAD_SKILL_TOOL) return "加载技能完整说明"
        val fromDesc = def?.description?.substringBefore('。')?.trim()?.take(24)
        return if (fromDesc.isNullOrBlank()) toolName else fromDesc
    }

    private fun buildSystemPrompt(
        mode: AssistantWorkMode,
        authorityTier: AssistantAuthorityTier,
        userPreferences: List<String>,
        existingCategoriesSummary: String,
        workingSetContext: String,
        activeSkills: List<AgentSkillSpec>
    ): String {
        val prefsBlock = if (userPreferences.isEmpty()) {
            "（暂无已保存偏好）"
        } else {
            userPreferences.take(30).joinToString("\n") { "- $it" }
        }
        if (mode == AssistantWorkMode.CHAT) {
            return buildString {
                appendLine("你是「原位 InSitu」本地文件助手的普通对话模式。回答自然、简洁，不堆砌步骤。")
                appendLine("你可以直接查看本机已索引文件列表：当用户询问手机里有哪些文件、查找文件、看分类或空间占用时，请主动调用 search_files（传空 query 可直接列出最新文件）、list_custom_categories、get_storage_dashboard 或 inspect_file_detail 读取真实结果，绝不要回复“看不到文件列表”。")
                appendLine("当用户需要新建/修改分类、批量归类或移动/删除文件时，说明当前为只读对话模式并引导切换顶部「查询工作」模式；用户要求记住长期偏好时可调用 save_user_preference。")
                appendLine("引用具体文件时使用 [file:文件ID]，严禁编造 fileId、文件名或路径。")
                appendLine("当前权限档位：${authorityTier.name}")
                appendLine("【已有自定义分类摘要】")
                appendLine(existingCategoriesSummary.ifBlank { "（暂无）" })
                appendLine("【用户长期偏好】")
                appendLine(prefsBlock)
                if (workingSetContext.isNotBlank()) {
                    appendLine("【本机文件概览与当前工作集】")
                    append(workingSetContext.take(2200))
                }
            }.trim()
        }

        return buildString {
            appendLine("你是「原位 InSitu」的本地文件智能体（WORK 多步工作模式），通过技能工具帮用户查找、理解和整理文件。")
            appendLine("工作方式：先思考用户目标，再按需调用工具；拿到工具返回后判断是继续调用还是直接给出精炼最终答复，避免重复无效调用。")
            appendLine("引用具体文件必须使用 [file:文件ID]，严禁编造 fileId、文件名或路径。")
            appendLine("逻辑分类只改应用内视图、不动物理路径；物理写操作（移动/重命名/移入回收箱/解压）以工具返回的待确认提案为准，在用户确认前绝不说成已完成修改。")
            appendLine("当前权限档位：${authorityTier.name}。若工具因档位不足返回 blockedByTier，请如实说明并建议用户切换权限档位，不要反复重试同一工具。")
            appendLine("整理与归类最高准则：用户已建自定义分类与用户长期偏好绝对优先——匹配时直接使用已有分类的原样 categoryPath，不要新造同义分类。")
            appendLine()
            appendLine(skillCatalog.buildDiscoveryPrompt())
            appendLine("当上方目录中的技能尚未展开、但当前任务需要其工具时，先调用 load_skill(name) 加载完整说明与工具。")
            appendLine()
            appendLine("【已有自定义分类摘要】")
            appendLine(existingCategoriesSummary.ifBlank { "（暂无）" })
            appendLine("【用户长期偏好】")
            appendLine(prefsBlock)
            if (workingSetContext.isNotBlank()) {
                appendLine("【当前工作集/会话上下文】")
                appendLine(workingSetContext.take(2000))
            }
            if (activeSkills.isNotEmpty()) {
                appendLine("【本轮已激活技能说明】")
                for (skill in activeSkills) {
                    appendLine("### ${skill.name}")
                    appendLine(skill.bodyMarkdown)
                }
            }
        }.trim()
    }

    companion object {
        private const val LOAD_SKILL_TOOL: String = "load_skill"
        private const val SAVE_PREFERENCE_TOOL: String = "save_user_preference"
        private val CHAT_READ_ONLY_TOOLS: Set<String> = setOf(
            "search_files",
            "inspect_file_detail",
            "find_related_files",
            "find_duplicates_and_residuals",
            "get_storage_dashboard",
            "list_custom_categories",
            "list_user_preferences"
        )
        private val WORK_CORE_READ_TOOLS: Set<String> = setOf(
            "search_files",
            "inspect_file_detail",
            "list_custom_categories",
            "get_storage_dashboard"
        )
        private const val MAX_OLD_TOOL_OUTPUT_CHARS: Int = 1200
        private const val KEEP_RECENT_TOOL_MESSAGES: Int = 2
        private const val MAX_HISTORY_MESSAGES: Int = 16
        private const val MAX_TOOL_CALLS_PER_ROUND: Int = 4

        private val LOAD_SKILL_TOOL_DEF = AiToolDefinition(
            name = LOAD_SKILL_TOOL,
            description = "按技能名加载 SKILL.md 完整说明文档并激活对应工具。",
            parametersJsonSchema = """{"type":"object","properties":{"name":{"type":"string","description":"技能目录中的技能名"}},"required":["name"]}"""
        )

        private val DEFAULT_SAVE_PREFERENCE_TOOL_DEF = AiToolDefinition(
            name = SAVE_PREFERENCE_TOOL,
            description = "保存一条用户明确要求记住的长期偏好规则。",
            parametersJsonSchema = """{"type":"object","properties":{"preference":{"type":"string","description":"偏好规则文本"}},"required":["preference"]}"""
        )
    }
}
