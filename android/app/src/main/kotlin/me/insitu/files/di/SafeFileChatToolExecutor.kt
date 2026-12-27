package me.insitu.files.di

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.insitu.files.core.domain.ai.AiToolDefinition
import me.insitu.files.core.domain.chat.ChatToolExecutor
import me.insitu.files.core.domain.chat.ToolDispatchResult
import me.insitu.files.core.domain.exec.ActionCreator
import me.insitu.files.core.domain.exec.PendingActionCreateRequest
import me.insitu.files.core.domain.exec.PendingActionType
import me.insitu.files.core.domain.exec.PendingItemDraft
import me.insitu.files.core.domain.exec.SafeFileExecutor
import me.insitu.files.core.domain.repo.IndexRepository
import java.util.UUID

/**
 * 对话写工具适配器：只把写意图翻译为 PendingActionCreateRequest，
 * 经 [SafeFileExecutor.createPendingAction] 生成待确认预览，绝不直接物理写删文件。
 */
internal class SafeFileChatToolExecutor(
    private val safeFileExecutor: SafeFileExecutor,
    private val indexRepository: IndexRepository
) : ChatToolExecutor {

    override val registeredTools: Set<String> = WRITE_TOOLS

    override fun toolDefinitions(): List<AiToolDefinition> = listOf(
        AiToolDefinition(
            name = "move_file",
            description = "生成移动文件的待确认操作提案，不会直接移动文件",
            parametersJsonSchema = """{"type":"object","properties":{"file_ids":{"type":"array","items":{"type":"string"}},"target_dir":{"type":"string"}},"required":["file_ids","target_dir"]}"""
        ),
        AiToolDefinition(
            name = "rename_file",
            description = "生成重命名文件的待确认操作提案，不会直接重命名文件",
            parametersJsonSchema = """{"type":"object","properties":{"file_id":{"type":"string"},"new_name":{"type":"string"}},"required":["file_id","new_name"]}"""
        ),
        AiToolDefinition(
            name = "delete_files",
            description = "生成移入回收箱的待确认操作提案，不会直接删除文件",
            parametersJsonSchema = """{"type":"object","properties":{"file_ids":{"type":"array","items":{"type":"string"}}},"required":["file_ids"]}"""
        ),
        AiToolDefinition(
            name = "extract_archive",
            description = "生成解压压缩包的待确认操作提案，不会直接写入磁盘",
            parametersJsonSchema = """{"type":"object","properties":{"file_id":{"type":"string"},"target_dir":{"type":"string"}},"required":["file_id","target_dir"]}"""
        )
    )

    override fun isWriteProposalTool(toolName: String): Boolean = toolName in WRITE_TOOLS

    override suspend fun execute(
        toolName: String,
        args: JsonObject,
        conversationId: String
    ): ToolDispatchResult {
        if (toolName !in WRITE_TOOLS) {
            return failure(toolName, "未注册的写工具")
        }
        val ids = when {
            args.containsKey("file_ids") -> (args["file_ids"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .orEmpty()
            args.containsKey("file_id") -> listOfNotNull((args["file_id"] as? JsonPrimitive)?.contentOrNull)
            else -> emptyList()
        }
        val records = ids.distinct().mapNotNull { indexRepository.getFile(it) }
        if (records.isEmpty()) {
            return failure(toolName, "未找到可操作的本地索引文件，无法生成提案")
        }
        val actionType = ACTION_TYPES[toolName] ?: return failure(toolName, "不支持的写工具")
        val targetDir = (args["target_dir"] as? JsonPrimitive)?.contentOrNull?.trim()?.ifBlank { null }
        val newName = (args["new_name"] as? JsonPrimitive)?.contentOrNull?.trim()?.ifBlank { null }
        if ((toolName == "move_file" || toolName == "extract_archive") && targetDir == null) {
            return failure(toolName, "缺少目标目录")
        }
        if (toolName == "rename_file" && newName == null) {
            return failure(toolName, "缺少新文件名")
        }
        val drafts = records.map { record ->
            val targetPath = when (toolName) {
                "move_file", "extract_archive" -> "$targetDir/${record.displayName}"
                "rename_file" -> record.physicalPath.substringBeforeLast('/') + "/$newName"
                else -> null
            }
            PendingItemDraft(
                fileId = record.fileId,
                sourcePath = record.physicalPath,
                targetPath = targetPath,
                sizeBytes = record.sizeBytes,
                mtimeMs = record.mtimeMs,
                contentHash = record.contentHash,
                quickXxhash64 = record.quickXxhash64,
                protectLocked = record.protectedFlag
            )
        }
        val request = PendingActionCreateRequest(
            actionType = actionType,
            creator = ActionCreator.AI_CHAT,
            items = drafts,
            idempotencyKey = "chat-$toolName-${conversationId}-${UUID.randomUUID()}",
            note = "AI 对话生成的待确认操作提案"
        )
        val preview = safeFileExecutor.createPendingAction(request)
        return ToolDispatchResult(
            ok = true,
            toolName = toolName,
            payloadForModel = """{"pending_action_id":"${preview.actionId}","state":"${preview.state}"}""",
            returnedFileIds = records.map { it.fileId },
            pendingPreview = preview
        )
    }

    private fun failure(toolName: String, reason: String): ToolDispatchResult = ToolDispatchResult(
        ok = false,
        toolName = toolName,
        payloadForModel = """{"error":"$reason"}""",
        returnedFileIds = emptyList(),
        errorForModel = reason
    )

    companion object {
        private val WRITE_TOOLS: Set<String> = setOf("move_file", "rename_file", "delete_files", "extract_archive")
        private val ACTION_TYPES: Map<String, PendingActionType> = mapOf(
            "move_file" to PendingActionType.MOVE,
            "rename_file" to PendingActionType.RENAME,
            "delete_files" to PendingActionType.RECYCLE,
            "extract_archive" to PendingActionType.EXTRACT_ZIP
        )
    }
}
