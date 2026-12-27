package me.insitu.files.core.domain.chat

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.insitu.files.core.domain.ai.AiMessage
import me.insitu.files.core.domain.ai.AiToolDefinition
import me.insitu.files.core.domain.exec.PendingActionPreview
import me.insitu.files.core.domain.model.AiRole
import me.insitu.files.core.domain.model.FileId
import me.insitu.files.core.domain.model.PrimaryCategory
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

data class LocalQueryIntent(
    val rawInput: String,
    val keywordQuery: String?,
    val category: PrimaryCategory?,
    val sourceTag: String?,
    val mtimeAfterMs: Long?,
    val mtimeBeforeMs: Long?,
    val minSizeBytes: Long?,
    val maxSizeBytes: Long?,
    val apkInstallState: String?,
    val extFilter: Set<String>,
    val sortMtimeDesc: Boolean,
    val canAnswerLocally: Boolean,
    val timeRangeExplanation: String?
)

interface LocalQueryParser {
    fun parse(input: String, nowEpochMs: Long, zoneId: String = "Asia/Shanghai"): LocalQueryIntent
}

data class LocalSearchFilter(
    val keywordQuery: String?,
    val category: PrimaryCategory?,
    val sourceTag: String?,
    val mtimeAfterMs: Long?,
    val mtimeBeforeMs: Long?,
    val minSizeBytes: Long?,
    val maxSizeBytes: Long?,
    val apkInstallState: String?,
    val extFilter: Set<String>,
    val sortMtimeDesc: Boolean,
    val limit: Int = 10,
    val offset: Int = 0
)

data class FileBrief(
    val fileId: FileId,
    val title: String,
    val path: String,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val category: PrimaryCategory,
    val sensitiveFlag: Boolean,
    val protectedFlag: Boolean,
    val snippet: String?
)

data class ToolDispatchResult(
    val ok: Boolean,
    val toolName: String,
    val payloadForModel: String,
    val returnedFileIds: List<FileId>,
    val totalCount: Long? = null,
    val truncated: Boolean = false,
    val localCards: List<FileBrief> = emptyList(),
    val pendingPreview: PendingActionPreview? = null,
    val uiActionJson: String? = null,
    val errorForModel: String? = null
)

interface ChatToolExecutor {
    val registeredTools: Set<String>
    fun toolDefinitions(): List<AiToolDefinition>
    fun isWriteProposalTool(toolName: String): Boolean
    suspend fun execute(toolName: String, args: JsonObject, conversationId: String): ToolDispatchResult
}

data class ChatTurnRequest(
    val conversationId: String,
    val userInput: String,
    val localOnly: Boolean = false,
    val boundChatModelAvailable: Boolean = true,
    val modelSupportsFunctionCalling: Boolean = true,
    val zoneId: String = "Asia/Shanghai"
)

data class ToolCallRequest(val callId: String, val toolName: String, val argumentsJson: String)

interface AgentModelPort {
    suspend fun chatOnce(messages: List<AiMessage>, toolsJson: List<AiToolDefinition>): ModelTurn
    suspend fun chatTextOnce(messages: List<AiMessage>): String
}

data class ModelTurn(
    val text: String,
    val toolCalls: List<ToolCallRequest>,
    val usedJsonPlanFallback: Boolean = false
)

sealed interface ChatStreamEvent {
    data class TextDelta(val chunk: String) : ChatStreamEvent
    data class Cards(val files: List<FileBrief>, val totalCount: Long?, val truncated: Boolean) : ChatStreamEvent
    data class PendingCard(val preview: PendingActionPreview) : ChatStreamEvent
    data class UiAction(val actionJson: String) : ChatStreamEvent
    data class ClarificationNeeded(val candidates: List<FileBrief>, val reason: String) : ChatStreamEvent
    data class Done(
        val fullText: String,
        val citedFileIds: List<FileId>,
        val llmCalls: Int,
        val toolCalls: Int,
        val inputTokensEst: Int,
        val outputTokensEst: Int,
        val durationMs: Long,
        val notice: String? = null
    ) : ChatStreamEvent
}

interface ChatAgentOrchestrator {
    fun streamTurn(request: ChatTurnRequest): Flow<ChatStreamEvent>
}

class RuleBasedLocalQueryParser : LocalQueryParser {
    private val sizeRegex = Regex("([><大于小于超过不足]+)\\s*(\\d+(?:\\.\\d+)?)\\s*(GB|MB|KB|G|M|K)", RegexOption.IGNORE_CASE)
    private val lastNDaysRegex = Regex("(?:最近)?\\s*(\\d+)\\s*天(?:内)?")
    private val pureSearchPrefixes = listOf("找", "搜索", "查一下", "查找", "有没有", "帮我找")

    override fun parse(input: String, nowEpochMs: Long, zoneId: String): LocalQueryIntent {
        val text = input.trim()
        val zone = ZoneId.of(zoneId)
        val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()

        var mtimeAfter: Long? = null
        var mtimeBefore: Long? = null
        var timeExplain: String? = null
        when {
            "前天" in text -> {
                val d = today.minusDays(2)
                mtimeAfter = d.atStartOfDay(zone).toInstant().toEpochMilli()
                mtimeBefore = d.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                timeExplain = "前天 = $d"
            }
            "昨天" in text -> {
                val d = today.minusDays(1)
                mtimeAfter = d.atStartOfDay(zone).toInstant().toEpochMilli()
                mtimeBefore = d.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                timeExplain = "昨天 = $d"
            }
            "今天" in text || "今日" in text -> {
                mtimeAfter = today.atStartOfDay(zone).toInstant().toEpochMilli()
                mtimeBefore = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                timeExplain = "今天 = $today"
            }
            "上周" in text -> {
                val thisMonday = today.with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))
                val lastMonday = thisMonday.minusWeeks(1)
                val lastSunday = thisMonday.minusDays(1)
                mtimeAfter = lastMonday.atStartOfDay(zone).toInstant().toEpochMilli()
                mtimeBefore = lastSunday.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                timeExplain = "上周 = $lastMonday 至 $lastSunday"
            }
            "本周" in text || "这周" in text -> {
                val thisMonday = today.with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))
                mtimeAfter = thisMonday.atStartOfDay(zone).toInstant().toEpochMilli()
                timeExplain = "本周 = $thisMonday 起"
            }
            "上个月" in text -> {
                val firstOfThisMonth = today.withDayOfMonth(1)
                val firstOfLast = firstOfThisMonth.minusMonths(1)
                mtimeAfter = firstOfLast.atStartOfDay(zone).toInstant().toEpochMilli()
                mtimeBefore = firstOfThisMonth.atStartOfDay(zone).toInstant().toEpochMilli()
                timeExplain = "上个月 = $firstOfLast 至 ${firstOfThisMonth.minusDays(1)}"
            }
            else -> {
                val m = lastNDaysRegex.find(text)
                if (m != null) {
                    val n = m.groupValues[1].toIntOrNull()
                    if (n != null && n in 1..3650) {
                        mtimeAfter = today.minusDays(n.toLong()).atStartOfDay(zone).toInstant().toEpochMilli()
                        timeExplain = "最近 $n 天（自 ${today.minusDays(n.toLong())} 起）"
                    }
                }
            }
        }

        val cat = when {
            "安装包" in text || "APK" in text || "apk" in text -> PrimaryCategory.APK
            "压缩包" in text || "压缩文件" in text -> PrimaryCategory.ARCHIVE
            "模组" in text || "插件" in text || "资源包" in text -> PrimaryCategory.MOD_RESOURCE
            "信息图" in text -> PrimaryCategory.IMAGE
            "截图" !in text && ("图片" in text || "照片" in text) -> PrimaryCategory.IMAGE
            "视频" in text -> PrimaryCategory.VIDEO
            "音频" in text || "录音" in text -> PrimaryCategory.AUDIO
            "文档" in text || "PDF" in text || "pdf" in text || "Word" in text || "Excel" in text -> PrimaryCategory.DOCUMENT
            else -> null
        }
        val sourceTag = when {
            "微信" in text -> "WECHAT"
            "QQ" in text -> "QQ"
            "百度网盘" in text -> "BAIDU_NETDISK"
            "夸克" in text -> "QUARK"
            "阿里云盘" in text -> "ALIYUNPAN"
            "迅雷" in text -> "THUNDER"
            "123盘" in text || "123云盘" in text -> "PAN123"
            "浏览器下载" in text -> "DOWNLOAD"
            "截图" in text -> "SCREENSHOT"
            "收件箱" in text -> "INBOX"
            "下载目录" in text -> "DOWNLOAD"
            else -> null
        }
        val apkState = when {
            "旧版" in text || "旧安装包" in text -> "OLD_VERSION"
            "已安装同版本" in text || "同版本安装包" in text -> "SAME_VERSION"
            "未安装" in text && cat == PrimaryCategory.APK -> "NOT_INSTALLED"
            else -> null
        }
        val extSet = mutableSetOf<String>()
        if ("PDF" in text || "pdf" in text) extSet.add("pdf")
        if ("Word" in text || "docx" in text.lowercase()) { extSet.add("docx"); extSet.add("doc") }
        if ("Excel" in text || "xlsx" in text.lowercase()) { extSet.add("xlsx"); extSet.add("xls") }
        if ("PPT" in text || "pptx" in text.lowercase()) { extSet.add("pptx"); extSet.add("ppt") }

        var minSize: Long? = null
        var maxSize: Long? = null
        for (m in sizeRegex.findAll(text)) {
            val op = m.groupValues[1]
            val num = m.groupValues[2].toDoubleOrNull() ?: continue
            val unit = m.groupValues[3].uppercase()
            val mult = when (unit) {
                "GB", "G" -> 1024.0 * 1024 * 1024
                "MB", "M" -> 1024.0 * 1024
                else -> 1024.0
            }
            val bytes = (num * mult).toLong()
            if (op.contains("大") || op.contains("超") || op == ">") minSize = bytes else maxSize = bytes
        }

        var kw = text
        val stripWords = listOf(
            "帮我", "请", "找一下", "找", "搜索", "查一下", "查找", "有没有", "的", "文件", "文档",
            "今天", "今日", "昨天", "前天", "上周", "本周", "这周", "上个月",
            "安装包", "压缩包", "压缩文件", "模组", "插件", "资源包", "信息图", "图片", "照片", "视频", "音频", "录音",
            "微信", "QQ", "百度网盘", "夸克", "阿里云盘", "迅雷", "123盘", "123云盘", "截图", "收件箱", "下载目录", "浏览器下载",
            "PDF", "pdf", "Word", "Excel", "PPT", "旧版", "旧安装包", "已安装同版本", "同版本安装包", "未安装", "里", "中", "发的"
        )
        for (w in stripWords) kw = kw.replace(w, " ")
        kw = lastNDaysRegex.replace(kw, " ")
        kw = sizeRegex.replace(kw, " ")
        kw = kw.replace(Regex("\\s+"), " ").trim(' ', '，', '。', '的')

        val needsLlmSemantics = listOf("总结", "为什么", "什么意思", "对比一下", "讲了什么", "核心观点", "翻译").any { it in text }
        val hasWriteVerb = listOf("移动", "挪到", "删掉", "删除", "重命名", "解压到", "改名为").any { it in text }
        val canLocal = !needsLlmSemantics && !hasWriteVerb &&
            (kw.isNotBlank() || mtimeAfter != null || cat != null || sourceTag != null || apkState != null || minSize != null || maxSize != null || extSet.isNotEmpty())

        return LocalQueryIntent(
            rawInput = text,
            keywordQuery = kw.ifBlank { null },
            category = cat,
            sourceTag = sourceTag,
            mtimeAfterMs = mtimeAfter,
            mtimeBeforeMs = mtimeBefore,
            minSizeBytes = minSize,
            maxSizeBytes = maxSize,
            apkInstallState = apkState,
            extFilter = extSet,
            sortMtimeDesc = true,
            canAnswerLocally = canLocal,
            timeRangeExplanation = timeExplain
        )
    }
}

object JsonActionPlanParser {

    data class ParsedPlan(
        val toolCalls: List<ToolCallRequest>,
        val directAnswerText: String?,
        val formatError: String?
    )

    fun parse(rawModelOutput: String, allowedTools: Set<String>, maxSteps: Int = 5): ParsedPlan {
        val cleaned = stripCodeFence(rawModelOutput.trim())
        val candidates = extractBalancedObjects(cleaned)
        for (candidate in candidates) {
            val obj = runCatching { Json.parseToJsonElement(candidate) as? JsonObject }.getOrNull()
                ?: continue
            val singleTool = (obj["tool"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["name"] as? JsonPrimitive)?.contentOrNull
            if (singleTool != null) {
                val args = obj["args"] as? JsonObject ?: obj["arguments"] as? JsonObject ?: JsonObject(emptyMap())
                val err = validateToolCall(singleTool, args, allowedTools)
                return if (err != null) ParsedPlan(emptyList(), null, err)
                else ParsedPlan(listOf(ToolCallRequest("json_plan_0", singleTool, args.toString())), null, null)
            }
            val arr = obj["tool_calls"] as? JsonArray ?: obj["actions"] as? JsonArray
            if (arr != null) {
                val result = mutableListOf<ToolCallRequest>()
                arr.take(maxSteps).forEachIndexed { idx, element ->
                    val stepObj = element as? JsonObject
                        ?: return ParsedPlan(emptyList(), null, "第 ${idx + 1} 步不是 JSON 对象")
                    val name = (stepObj["tool"] as? JsonPrimitive)?.contentOrNull
                        ?: (stepObj["name"] as? JsonPrimitive)?.contentOrNull
                        ?: return ParsedPlan(emptyList(), null, "第 ${idx + 1} 步缺少 tool 字段")
                    val args = stepObj["args"] as? JsonObject ?: stepObj["arguments"] as? JsonObject ?: JsonObject(emptyMap())
                    val err = validateToolCall(name, args, allowedTools)
                    if (err != null) return ParsedPlan(emptyList(), null, "第 ${idx + 1} 步: $err")
                    result.add(ToolCallRequest("json_plan_$idx", name, args.toString()))
                }
                if (result.size < arr.size) return ParsedPlan(result, null, "动作计划超过单轮 $maxSteps 步上限，已截断为 $maxSteps 步")
                return ParsedPlan(result, null, null)
            }
            val answer = (obj["answer"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["final_answer"] as? JsonPrimitive)?.contentOrNull
            if (answer != null) return ParsedPlan(emptyList(), answer, null)
        }
        if (cleaned.isNotBlank() && !cleaned.trimStart().startsWith("{")) {
            return ParsedPlan(emptyList(), cleaned, null)
        }
        return ParsedPlan(emptyList(), null, "模型未输出合法的 JSON 动作计划或 answer 字段")
    }

    private fun validateToolCall(toolName: String, args: JsonObject, allowedTools: Set<String>): String? {
        if (toolName !in allowedTools) return "未注册或禁止的工具名: $toolName"
        val required = REQUIRED_ARGS[toolName].orEmpty()
        for (key in required) {
            val v = args[key] ?: return "工具 $toolName 缺少必填参数 $key"
            if (v is JsonPrimitive && v.contentOrNull.isNullOrBlank()) return "工具 $toolName 参数 $key 不能为空字符串"
        }
        if (args.containsKey("skip_confirm") || args.containsKey("force") || args.containsKey("bypass_pending")) {
            return "工具 $toolName 禁止传入跳过确认参数"
        }
        return null
    }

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
        "scan_uninstall_residue" to emptyList()
    )

    private fun stripCodeFence(text: String): String {
        var t = text.trim()
        if (t.startsWith("```")) {
            val firstNewline = t.indexOf('\n')
            val lastFence = t.lastIndexOf("```")
            if (firstNewline > 0 && lastFence > firstNewline) {
                t = t.substring(firstNewline + 1, lastFence).trim()
            }
        }
        return t
    }

    fun extractBalancedObjects(text: String): List<String> {
        val result = mutableListOf<String>()
        var depth = 0
        var start = -1
        var inString = false
        var escaped = false
        for (i in text.indices) {
            val ch = text[i]
            if (inString) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') inString = false
                continue
            }
            when (ch) {
                '"' -> if (depth > 0) inString = true
                '{' -> {
                    if (depth == 0) start = i
                    depth++
                }
                '}' -> if (depth > 0) {
                    depth--
                    if (depth == 0 && start >= 0) {
                        result.add(text.substring(start, i + 1))
                        start = -1
                    }
                }
            }
        }
        return result
    }
}
