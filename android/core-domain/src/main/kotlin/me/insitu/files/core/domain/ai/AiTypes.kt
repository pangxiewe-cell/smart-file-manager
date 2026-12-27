package me.insitu.files.core.domain.ai

import kotlinx.coroutines.flow.Flow
import me.insitu.files.core.domain.model.AiRole
import me.insitu.files.core.domain.model.OutboundScope

enum class TargetScope { PUBLIC, PRIVATE, LOCAL }

enum class RequestOrigin { USER_MANUAL, AUTO_LABEL_QUEUE, CHAT_AGENT, CLEANUP_SUGGESTION }

data class AiMessage(
    val role: String,
    val text: String,
    val toolCallId: String? = null,
    val imageBase64NoExif: String? = null,
    val toolCalls: List<AiToolCall> = emptyList()
)

data class AiToolDefinition(
    val name: String,
    val description: String,
    val parametersJsonSchema: String
)

data class AiToolCall(
    val callId: String,
    val toolName: String,
    val argumentsJson: String
)

data class FilePrivacyContext(
    val fileId: String,
    val physicalPath: String,
    val displayName: String,
    val extension: String,
    val userTags: List<String>,
    val preMarkedSensitive: Boolean,
    val textSample: String? = null
)

data class AiRequest(
    val requestId: String,
    val role: AiRole,
    val messages: List<AiMessage>,
    val fileContexts: List<FilePrivacyContext> = emptyList(),
    val tools: List<AiToolDefinition> = emptyList(),
    val providerId: String? = null,
    val modelOverride: String? = null,
    val maxOutputTokens: Int = 1024,
    val temperature: Double = 0.2,
    val timeoutMs: Long = 60_000L,
    val cacheKey: String? = null,
    val origin: RequestOrigin = RequestOrigin.USER_MANUAL,
    val purpose: String = "chat"
)

enum class PrivacyBlockReason { HIT_LOCAL_ONLY_RULE, USER_GLOBAL_LOCAL_ONLY, RULE_ENGINE_ERROR, SENSITIVE_FOR_PUBLIC }

data class PrivacyEvaluation(
    val decisionCode: String,
    val targetScopeAllowed: TargetScope,
    val matchedRuleIds: List<String>,
    val scanTruncated: Boolean,
    val blockReason: PrivacyBlockReason? = null,
    val reasonMessage: String? = null,
    val outboundScope: OutboundScope = if (decisionCode == "ALLOW") OutboundScope.PUBLIC else OutboundScope.LOCAL_ONLY
)

data class DesensitizeResult(
    val sanitizedMessages: List<AiMessage>,
    val countsByType: Map<String, Int>,
    val totalReplacements: Int,
    val truncatedChars: Int
)

typealias TextDesensitizerContract = PrivacyTextDesensitizer
typealias PrivacyTextDesensitizer = me.insitu.files.core.domain.privacy.TextDesensitizer

typealias PrivacyFirewallContract = me.insitu.files.core.domain.privacy.PrivacyFirewall
typealias BudgetLedgerContract = me.insitu.files.core.domain.budget.BudgetLedger
typealias OutboundScopePolicy = OutboundScope

enum class ReservationState { RESERVED, SETTLED, RELEASED, EXPIRED }

data class BudgetReservation(
    val reservationId: String,
    val scope: String,
    val dayKey: String,
    val monthKey: String,
    val reservedTokens: Long,
    val state: ReservationState,
    val auditId: String? = null,
    val createdAtMs: Long,
    val expiresAtMs: Long
)

sealed interface ReservationOutcome {
    data class Reserved(val reservation: BudgetReservation) : ReservationOutcome
    data class Blocked(
        val scope: String,
        val periodType: String,
        val limitTokens: Long,
        val usedTokens: Long,
        val inFlightReservedTokens: Long
    ) : ReservationOutcome
}

interface MonotonicPeriodClock {
    fun dayKey(nowWallMs: Long): String
    fun monthKey(nowWallMs: Long): String
}

data class AuditRecord(
    val auditId: String,
    val createdAtMs: Long,
    val targetKind: String,
    val host: String?,
    val providerId: String?,
    val providerName: String?,
    val model: String,
    val role: String,
    val purpose: String,
    val relatedFileId: String?,
    val convId: String?,
    val payloadChars: Int,
    val estTokens: Int,
    val actualTokens: Int?,
    val isEstimated: Boolean,
    val desensitizeCountsJson: String,
    val privacyDecision: String,
    val matchedRuleIdsJson: String,
    val httpStatus: Int?,
    val errorType: String?,
    val latencyMs: Long,
    val cacheHit: Boolean,
    val result: String,
    val retryCount: Int
)

interface OutboundAuditRepository {
    suspend fun insert(record: AuditRecord)
}

data class TokenUsage(
    val promptTokens: Int,
    val completionTokens: Int,
    val totalTokens: Int,
    val isEstimated: Boolean
)

sealed interface RawModelOutcome {
    data class Completed(
        val content: String,
        val toolCalls: List<AiToolCall>,
        val model: String,
        val usage: TokenUsage?,
        val httpStatus: Int
    ) : RawModelOutcome

    data class HttpFailure(
        val httpStatus: Int?,
        val errorKind: String,
        val retryAfterMs: Long?,
        val message: String,
        val partialContent: String? = null
    ) : RawModelOutcome
}

sealed interface AiResult {
    data class Success(
        val content: String,
        val toolCalls: List<AiToolCall>,
        val model: String,
        val inputTokens: Int,
        val outputTokens: Int,
        val isEstimatedUsage: Boolean,
        val costEstMicros: Long?,
        val cacheHit: Boolean,
        val latencyMs: Long,
        val auditId: String
    ) : AiResult

    data class PreviewRequired(
        val previewToken: String,
        val targetHost: String,
        val providerName: String,
        val model: String,
        val redactedMessages: List<String>,
        val estimatedTokens: Int,
        val estimatedCostMicros: Long?,
        val desensitizeCounts: Map<String, Int>,
        val expiresAtMs: Long
    ) : AiResult

    data class BlockedLocalOnly(
        val matchedRuleIds: List<String>,
        val reason: String,
        val auditId: String
    ) : AiResult

    data class BudgetBlocked(
        val scope: String,
        val periodType: String,
        val limitTokens: Long,
        val usedTokens: Long,
        val inFlightReservedTokens: Long,
        val auditId: String
    ) : AiResult

    data class Failed(
        val errorCode: String,
        val httpStatus: Int?,
        val retryable: Boolean,
        val retryAfterMs: Long?,
        val userMessage: String,
        val auditId: String,
        val partialContent: String? = null
    ) : AiResult
}

sealed interface AiStreamEvent {
    data class Delta(val textChunk: String) : AiStreamEvent
    data class ToolCallReady(val toolCall: AiToolCall) : AiStreamEvent
    data class Completed(val finalResult: AiResult.Success) : AiStreamEvent
    data class Terminated(val failureOrBlock: AiResult) : AiStreamEvent
}

interface AiGateway {
    suspend fun execute(request: AiRequest): AiResult
    fun stream(request: AiRequest): Flow<AiStreamEvent>
    suspend fun confirmPreview(previewToken: String): AiResult
    suspend fun cancelPreview(previewToken: String): AiResult
}

typealias BudgetLedger = me.insitu.files.core.domain.budget.BudgetLedger
typealias PrivacyFirewall = me.insitu.files.core.domain.privacy.PrivacyFirewall
typealias TextDesensitizer = me.insitu.files.core.domain.privacy.TextDesensitizer
