package me.insitu.files.core.ai

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.insitu.files.core.domain.ai.AiGateway
import me.insitu.files.core.domain.ai.AiMessage
import me.insitu.files.core.domain.ai.AiRequest
import me.insitu.files.core.domain.ai.AiResult
import me.insitu.files.core.domain.ai.AiStreamEvent
import me.insitu.files.core.domain.ai.AiToolCall
import me.insitu.files.core.domain.ai.AiToolDefinition
import me.insitu.files.core.domain.ai.AuditRecord
import me.insitu.files.core.domain.ai.OutboundAuditRepository
import me.insitu.files.core.domain.ai.RawModelOutcome
import me.insitu.files.core.domain.ai.ReservationOutcome
import me.insitu.files.core.domain.ai.TargetScope
import me.insitu.files.core.domain.ai.TokenUsage
import me.insitu.files.core.domain.budget.BudgetLedger
import me.insitu.files.core.domain.model.AiRole
import me.insitu.files.core.domain.privacy.PrivacyFirewall
import me.insitu.files.core.domain.privacy.TextDesensitizer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/**
 * 全项目唯一 OkHttpClient 联网出口。
 *
 * 发送前强制四重门禁：
 * 1) paused 暂停开关（0 字节外发）
 * 2) TextDesensitizer 强制脱敏 + PrivacyFirewall 硬拦截 LOCAL_ONLY 敏感文件（0 字节外发）
 * 3) BudgetLedger 日 100k / 月 2M 预占与 100% 硬熔断（0 字节外发）
 * 4) D5 首次 3 次外发预演 / ALWAYS 模式：预演体与实际 HTTP Body 使用同一 ByteArray（逐字节一致）
 *
 * 错误分级：401/403/404 永久失败零重试（401/403 暂停该 Provider 自动队列）；429/5xx 有界重试最多 2 次；
 * 离线/超时即时降级本地。任何日志、审计与异常文本均不写入原始 API Key 或 Authorization 头。
 */
class AiGatewayImpl(
    private val httpClient: OkHttpClient = createDefaultClient(),
    private val privacyFirewall: PrivacyFirewall = PrivacyFirewall(),
    private val textDesensitizer: TextDesensitizer = TextDesensitizer(),
    private val budgetLedger: BudgetLedger = BudgetLedger(),
    private val auditRepository: OutboundAuditRepository? = null,
    private val stateStore: AiStateStore? = null,
    config: AiRuntimeConfig = AiRuntimeConfig(),
    private val keyProvider: (suspend (AiProviderConfig) -> String?)? = null,
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val maxRetries: Int = 2,
    private val previewTtlMs: Long = PREVIEW_TTL_MS
) : AiGateway {

    @Volatile
    private var currentConfig: AiRuntimeConfig = config

    @Volatile
    private var configLoaded: Boolean = false

    private val pendingPreviews = ConcurrentHashMap<String, PendingPreview>()
    private val confirmedCounts = ConcurrentHashMap<String, Int>()

    fun currentConfig(): AiRuntimeConfig = currentConfig

    suspend fun updateConfig(newConfig: AiRuntimeConfig) {
        currentConfig = newConfig
        configLoaded = true
        stateStore?.saveConfig(newConfig)
    }

    suspend fun setPaused(paused: Boolean) {
        updateConfig(effectiveConfig().copy(paused = paused))
    }

    suspend fun setAutoTier(tier: AiAutoTier) {
        updateConfig(effectiveConfig().copy(autoTier = tier))
    }

    suspend fun setPreviewMode(mode: OutboundPreviewMode) {
        updateConfig(effectiveConfig().copy(previewMode = mode))
    }

    suspend fun setGlobalLocalOnly(enabled: Boolean) {
        updateConfig(effectiveConfig().copy(userGlobalLocalOnly = enabled))
    }

    suspend fun configureProvider(provider: AiProviderConfig, apiKey: CharArray? = null) {
        val cfg = effectiveConfig()
        val providers = cfg.providers.filterNot { it.id == provider.id } + provider
        updateConfig(cfg.copy(activeProvider = provider, providers = providers))
        if (apiKey != null) {
            stateStore?.saveApiKey(provider.id, apiKey)
            apiKey.fill('\u0000')
        }
    }

    suspend fun getPreviewPayload(previewToken: String): OutboundPreviewPayload? =
        pendingPreviews[previewToken]?.payload

    /**
     * 连通性极小自检：固定 "ping" + max_tokens=5，不携带任何文件上下文或工具。
     * 仍然经过暂停、隐私、预算与审计门禁；固定探针不含用户内容，跳过 D5 预演。
     */
    suspend fun testConnectivity(
        providerOverride: AiProviderConfig? = null,
        apiKeyOverride: CharArray? = null
    ): AiResult {
        val cfg = effectiveConfig()
        val provider = providerOverride ?: cfg.resolveProvider(null)
        val auditId = UUID.randomUUID().toString()
        val startedAt = clock()
        if (provider == null || provider.baseUrl.isBlank()) {
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = TargetScope.LOCAL.name, host = null,
                provider = null, model = "", role = AiRole.CHAT.wire, purpose = "connectivity_check",
                relatedFileId = null, payloadChars = 0, estTokens = 0, actualTokens = 0, isEstimated = false,
                desensitizeCounts = emptyMap(), privacyDecision = "FAILED", matchedRuleIds = emptyList(),
                httpStatus = null, errorType = "PROVIDER_NOT_CONFIGURED", latencyMs = clock() - startedAt,
                cacheHit = false, result = "FAILED", retryCount = 0
            )
            return AiResult.Failed(
                errorCode = "PROVIDER_NOT_CONFIGURED", httpStatus = null, retryable = false, retryAfterMs = null,
                userMessage = "未配置 BYOK Provider，本地检索仍可用。", auditId = auditId
            )
        }
        val key = apiKeyOverride?.let { String(it) }
        val request = AiRequest(
            requestId = "connectivity-${UUID.randomUUID()}",
            role = AiRole.CHAT,
            messages = listOf(AiMessage("user", "ping")),
            fileContexts = emptyList(),
            tools = emptyList(),
            providerId = provider.id,
            modelOverride = null,
            maxOutputTokens = 5,
            temperature = 0.0,
            timeoutMs = provider.timeoutSeconds.coerceAtLeast(5) * 1000L,
            origin = me.insitu.files.core.domain.ai.RequestOrigin.USER_MANUAL,
            purpose = "connectivity_check"
        )
        return when (val outcome = prepare(request, stream = false, skipPreview = true, providerOverride = provider, keyOverride = key)) {
            is GateOutcome.Ready -> sendWithRetries(outcome.call)
            is GateOutcome.Preview -> outcome.preview.payload.toPreviewRequired()
            is GateOutcome.Terminated -> outcome.result
        }
    }

    override suspend fun execute(request: AiRequest): AiResult {
        return when (val outcome = prepare(request, stream = false, skipPreview = false, providerOverride = null, keyOverride = null)) {
            is GateOutcome.Ready -> sendWithRetries(outcome.call)
            is GateOutcome.Preview -> outcome.preview.payload.toPreviewRequired()
            is GateOutcome.Terminated -> outcome.result
        }
    }

    suspend fun executeUserInitiated(request: AiRequest, skipPreview: Boolean = true): AiResult {
        return when (val outcome = prepare(request, stream = false, skipPreview = skipPreview, providerOverride = null, keyOverride = null)) {
            is GateOutcome.Ready -> sendWithRetries(outcome.call)
            is GateOutcome.Preview -> outcome.preview.payload.toPreviewRequired()
            is GateOutcome.Terminated -> outcome.result
        }
    }

    override fun stream(request: AiRequest): Flow<AiStreamEvent> = flow {
        when (val outcome = prepare(request, stream = true, skipPreview = false, providerOverride = null, keyOverride = null)) {
            is GateOutcome.Preview -> emit(AiStreamEvent.Terminated(outcome.preview.payload.toPreviewRequired()))
            is GateOutcome.Terminated -> emit(AiStreamEvent.Terminated(outcome.result))
            is GateOutcome.Ready -> collectStream(outcome.call, sink = { event -> emit(event) })
        }
    }

    override suspend fun confirmPreview(previewToken: String): AiResult {
        val startedAt = clock()
        val auditId = UUID.randomUUID().toString()
        val pending = pendingPreviews.remove(previewToken)
        if (pending == null) {
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = TargetScope.PUBLIC.name, host = null,
                provider = null, model = "", role = AiRole.CHAT.wire, purpose = "preview_confirm",
                relatedFileId = null, payloadChars = 0, estTokens = 0, actualTokens = 0, isEstimated = false,
                desensitizeCounts = emptyMap(), privacyDecision = "PREVIEW_INVALID", matchedRuleIds = emptyList(),
                httpStatus = null, errorType = "PREVIEW_NOT_FOUND", latencyMs = clock() - startedAt,
                cacheHit = false, result = "FAILED", retryCount = 0
            )
            return AiResult.Failed(
                errorCode = "PREVIEW_NOT_FOUND", httpStatus = null, retryable = false, retryAfterMs = null,
                userMessage = "外发预演已失效或已处理，请重新发起。", auditId = auditId
            )
        }
        if (clock() > pending.payload.expiresAtMs) {
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = pending.endpointScope.name, host = pending.host,
                provider = pending.provider, model = pending.payload.model, role = pending.request.role.wire,
                purpose = pending.request.purpose, relatedFileId = pending.request.fileContexts.firstOrNull()?.fileId,
                payloadChars = 0, estTokens = 0, actualTokens = 0, isEstimated = false,
                desensitizeCounts = pending.desensitizeCounts, privacyDecision = "PREVIEW_EXPIRED",
                matchedRuleIds = emptyList(), httpStatus = null, errorType = "PREVIEW_EXPIRED",
                latencyMs = clock() - startedAt, cacheHit = false, result = "FAILED", retryCount = 0
            )
            return AiResult.Failed(
                errorCode = "PREVIEW_EXPIRED", httpStatus = null, retryable = false, retryAfterMs = null,
                userMessage = "外发预演已过期，请重新发起。", auditId = auditId
            )
        }
        val cfg = effectiveConfig()
        if (cfg.paused) {
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = pending.endpointScope.name, host = pending.host,
                provider = pending.provider, model = pending.payload.model, role = pending.request.role.wire,
                purpose = pending.request.purpose, relatedFileId = pending.request.fileContexts.firstOrNull()?.fileId,
                payloadChars = 0, estTokens = 0, actualTokens = 0, isEstimated = false,
                desensitizeCounts = pending.desensitizeCounts, privacyDecision = "PAUSED", matchedRuleIds = emptyList(),
                httpStatus = null, errorType = "PAUSED", latencyMs = clock() - startedAt, cacheHit = false,
                result = "BLOCKED", retryCount = 0
            )
            return AiResult.Failed(
                errorCode = "PAUSED", httpStatus = null, retryable = false, retryAfterMs = null,
                userMessage = "AI 外发已暂停，未发送任何数据。", auditId = auditId
            )
        }
        // 预演确认前重新核验当前隐私开关与原始文件/文本元数据（0 字节外发兜底）
        val reEvaluation = privacyFirewall.evaluate(
            role = pending.request.role,
            messages = pending.request.messages,
            files = pending.request.fileContexts,
            endpointScope = pending.endpointScope,
            userGlobalLocalOnly = cfg.userGlobalLocalOnly
        )
        if (reEvaluation.decisionCode != "ALLOW") {
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = pending.endpointScope.name, host = pending.host,
                provider = pending.provider, model = pending.payload.model, role = pending.request.role.wire,
                purpose = pending.request.purpose, relatedFileId = pending.request.fileContexts.firstOrNull()?.fileId,
                payloadChars = 0, estTokens = 0, actualTokens = 0, isEstimated = false,
                desensitizeCounts = pending.desensitizeCounts, privacyDecision = reEvaluation.decisionCode,
                matchedRuleIds = reEvaluation.matchedRuleIds, httpStatus = null,
                errorType = reEvaluation.blockReason?.name ?: "PRIVACY_BLOCKED",
                latencyMs = clock() - startedAt, cacheHit = false, result = "BLOCKED", retryCount = 0
            )
            return AiResult.BlockedLocalOnly(
                matchedRuleIds = reEvaluation.matchedRuleIds,
                reason = reEvaluation.reasonMessage ?: "Blocked by privacy firewall.",
                auditId = auditId
            )
        }
        val apiKey = resolveApiKey(pending.provider, null)
        if (apiKey.isBlank() && !pending.provider.isLocalPrivate) {
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = pending.endpointScope.name, host = pending.host,
                provider = pending.provider, model = pending.payload.model, role = pending.request.role.wire,
                purpose = pending.request.purpose, relatedFileId = pending.request.fileContexts.firstOrNull()?.fileId,
                payloadChars = 0, estTokens = 0, actualTokens = 0, isEstimated = false,
                desensitizeCounts = pending.desensitizeCounts, privacyDecision = "FAILED", matchedRuleIds = emptyList(),
                httpStatus = null, errorType = "PROVIDER_NOT_CONFIGURED", latencyMs = clock() - startedAt,
                cacheHit = false, result = "FAILED", retryCount = 0
            )
            return AiResult.Failed(
                errorCode = "PROVIDER_NOT_CONFIGURED", httpStatus = null, retryable = false, retryAfterMs = null,
                userMessage = "未配置 API Key 或 Provider，无法外发。", auditId = auditId
            )
        }
        val reservation = budgetLedger.reserve(pending.request.role.wire, pending.estimatedMaxTokens.toLong(), PREVIEW_RESERVATION_TTL_MS)
        if (reservation is ReservationOutcome.Blocked) {
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = pending.endpointScope.name, host = pending.host,
                provider = pending.provider, model = pending.payload.model, role = pending.request.role.wire,
                purpose = pending.request.purpose, relatedFileId = pending.request.fileContexts.firstOrNull()?.fileId,
                payloadChars = 0, estTokens = 0, actualTokens = 0, isEstimated = false,
                desensitizeCounts = pending.desensitizeCounts, privacyDecision = "BUDGET_BLOCKED",
                matchedRuleIds = emptyList(), httpStatus = null, errorType = "BUDGET_BLOCKED",
                latencyMs = clock() - startedAt, cacheHit = false, result = "BUDGET_BLOCKED", retryCount = 0
            )
            return AiResult.BudgetBlocked(
                scope = reservation.scope, periodType = reservation.periodType, limitTokens = reservation.limitTokens,
                usedTokens = reservation.usedTokens, inFlightReservedTokens = reservation.inFlightReservedTokens,
                auditId = auditId
            )
        }
        val reserved = reservation as ReservationOutcome.Reserved
        val call = PreparedCall(
            auditId = auditId,
            startedAtMs = startedAt,
            request = pending.request,
            provider = pending.provider,
            model = pending.payload.model,
            endpointScope = pending.endpointScope,
            host = pending.host,
            sanitizedMessages = pending.sanitizedMessages,
            originalMessages = pending.payload.originalMessagesLocalOnly,
            desensitizeCounts = pending.desensitizeCounts,
            bodyBytes = pending.bodyBytes,
            bodyJson = pending.payload.actualRequestBodyJson,
            estimatedInputTokens = pending.payload.estimatedInputTokens,
            estimatedMaxTokens = pending.estimatedMaxTokens,
            estimatedCostMicros = pending.payload.estimatedCostMicros,
            apiKey = apiKey,
            stream = pending.stream,
            skipStreamOptions = false,
            fromPreview = true,
            reservationId = reserved.reservation.reservationId
        )
        return if (pending.stream) {
            val collector = ArrayList<AiStreamEvent>()
            collectStream(call, sink = { _ -> }, collected = collector)
            val completed = collector.filterIsInstance<AiStreamEvent.Completed>().lastOrNull()?.finalResult
            val terminated = collector.filterIsInstance<AiStreamEvent.Terminated>().lastOrNull()?.failureOrBlock
            when {
                completed != null -> completed
                terminated != null -> terminated
                else -> AiResult.Failed(
                    errorCode = "INVALID_RESPONSE", httpStatus = null, retryable = false, retryAfterMs = null,
                    userMessage = "模型返回内容无法解析，已降级本地功能。", auditId = auditId
                )
            }
        } else {
            sendWithRetries(call)
        }
    }

    override suspend fun cancelPreview(previewToken: String): AiResult {
        val startedAt = clock()
        val auditId = UUID.randomUUID().toString()
        val pending = pendingPreviews.remove(previewToken)
        if (pending == null) {
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = TargetScope.PUBLIC.name, host = null,
                provider = null, model = "", role = AiRole.CHAT.wire, purpose = "preview_cancel",
                relatedFileId = null, payloadChars = 0, estTokens = 0, actualTokens = 0, isEstimated = false,
                desensitizeCounts = emptyMap(), privacyDecision = "PREVIEW_INVALID", matchedRuleIds = emptyList(),
                httpStatus = null, errorType = "PREVIEW_NOT_FOUND", latencyMs = clock() - startedAt,
                cacheHit = false, result = "FAILED", retryCount = 0
            )
            return AiResult.Failed(
                errorCode = "PREVIEW_NOT_FOUND", httpStatus = null, retryable = false, retryAfterMs = null,
                userMessage = "外发预演已失效或已处理。", auditId = auditId
            )
        }
        recordAudit(
            auditId = auditId, createdAtMs = startedAt, targetKind = pending.endpointScope.name, host = pending.host,
            provider = pending.provider, model = pending.payload.model, role = pending.request.role.wire,
            purpose = pending.request.purpose, relatedFileId = pending.request.fileContexts.firstOrNull()?.fileId,
            payloadChars = 0, estTokens = 0, actualTokens = 0, isEstimated = false,
            desensitizeCounts = pending.desensitizeCounts, privacyDecision = "USER_CANCELLED",
            matchedRuleIds = emptyList(), httpStatus = null, errorType = "CANCELLED",
            latencyMs = clock() - startedAt, cacheHit = false, result = "CANCELLED", retryCount = 0
        )
        return AiResult.Failed(
            errorCode = "CANCELLED", httpStatus = null, retryable = false, retryAfterMs = null,
            userMessage = "已取消外发，未发送任何数据。", auditId = auditId
        )
    }

    // ------------------------------------------------------------------
    // 四重门禁准备阶段
    // ------------------------------------------------------------------

    private suspend fun prepare(
        request: AiRequest,
        stream: Boolean,
        skipPreview: Boolean,
        providerOverride: AiProviderConfig?,
        keyOverride: String?
    ): GateOutcome {
        val cfg = effectiveConfig()
        val auditId = UUID.randomUUID().toString()
        val startedAt = clock()
        val provider = providerOverride ?: cfg.resolveProvider(request.providerId)
        val role = request.role.wire
        val relatedFileId = request.fileContexts.firstOrNull()?.fileId

        if (provider == null || provider.baseUrl.isBlank()) {
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = TargetScope.LOCAL.name, host = null,
                provider = provider, model = request.modelOverride ?: provider?.model.orEmpty(), role = role,
                purpose = request.purpose, relatedFileId = relatedFileId, payloadChars = 0, estTokens = 0,
                actualTokens = 0, isEstimated = false, desensitizeCounts = emptyMap(), privacyDecision = "FAILED",
                matchedRuleIds = emptyList(), httpStatus = null, errorType = "PROVIDER_NOT_CONFIGURED",
                latencyMs = clock() - startedAt, cacheHit = false, result = "FAILED", retryCount = 0
            )
            return GateOutcome.Terminated(
                AiResult.Failed(
                    errorCode = "PROVIDER_NOT_CONFIGURED", httpStatus = null, retryable = false, retryAfterMs = null,
                    userMessage = "未配置 BYOK Provider，本地检索仍可用。", auditId = auditId
                )
            )
        }

        val model = request.modelOverride?.takeIf { it.isNotBlank() } ?: provider.model
        val endpointScope = if (provider.isLocalPrivate) TargetScope.PRIVATE else TargetScope.PUBLIC
        val host = extractHost(provider.baseUrl)

        // Gate 1: paused switch (0 bytes outbound)
        if (cfg.paused) {
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = endpointScope.name, host = host,
                provider = provider, model = model, role = role, purpose = request.purpose, relatedFileId = relatedFileId,
                payloadChars = 0, estTokens = 0, actualTokens = 0, isEstimated = false, desensitizeCounts = emptyMap(),
                privacyDecision = "PAUSED", matchedRuleIds = emptyList(), httpStatus = null, errorType = "PAUSED",
                latencyMs = clock() - startedAt, cacheHit = false, result = "BLOCKED", retryCount = 0
            )
            return GateOutcome.Terminated(
                AiResult.Failed(
                    errorCode = "PAUSED", httpStatus = null, retryable = false, retryAfterMs = null,
                    userMessage = "AI 外发已暂停，未发送任何数据。", auditId = auditId
                )
            )
        }
        if (request.origin == me.insitu.files.core.domain.ai.RequestOrigin.AUTO_LABEL_QUEUE &&
            provider.id in cfg.pausedProviderIds
        ) {
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = endpointScope.name, host = host,
                provider = provider, model = model, role = role, purpose = request.purpose, relatedFileId = relatedFileId,
                payloadChars = 0, estTokens = 0, actualTokens = 0, isEstimated = false, desensitizeCounts = emptyMap(),
                privacyDecision = "PROVIDER_PAUSED", matchedRuleIds = emptyList(), httpStatus = null,
                errorType = "PROVIDER_PAUSED", latencyMs = clock() - startedAt, cacheHit = false,
                result = "BLOCKED", retryCount = 0
            )
            return GateOutcome.Terminated(
                AiResult.Failed(
                    errorCode = "PROVIDER_PAUSED", httpStatus = null, retryable = false, retryAfterMs = null,
                    userMessage = "该 Provider 自动队列已暂停，请修复配置后恢复。", auditId = auditId
                )
            )
        }
        if (model.isBlank()) {
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = endpointScope.name, host = host,
                provider = provider, model = "", role = role, purpose = request.purpose, relatedFileId = relatedFileId,
                payloadChars = 0, estTokens = 0, actualTokens = 0, isEstimated = false, desensitizeCounts = emptyMap(),
                privacyDecision = "FAILED", matchedRuleIds = emptyList(), httpStatus = null,
                errorType = "MODEL_NOT_CONFIGURED", latencyMs = clock() - startedAt, cacheHit = false,
                result = "FAILED", retryCount = 0
            )
            return GateOutcome.Terminated(
                AiResult.Failed(
                    errorCode = "MODEL_NOT_CONFIGURED", httpStatus = null, retryable = false, retryAfterMs = null,
                    userMessage = "未配置模型 ID，请到治理中心完善 Provider 配置。", auditId = auditId
                )
            )
        }

        // Gate 2: TextDesensitizer + PrivacyFirewall
        val desensitizeResult = try {
            textDesensitizer.desensitize(request.messages)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = endpointScope.name, host = host,
                provider = provider, model = model, role = role, purpose = request.purpose, relatedFileId = relatedFileId,
                payloadChars = 0, estTokens = 0, actualTokens = 0, isEstimated = false, desensitizeCounts = emptyMap(),
                privacyDecision = "FAIL_CLOSED", matchedRuleIds = emptyList(), httpStatus = null,
                errorType = "FAIL_CLOSED", latencyMs = clock() - startedAt, cacheHit = false,
                result = "BLOCKED", retryCount = 0
            )
            return GateOutcome.Terminated(
                AiResult.BlockedLocalOnly(
                    matchedRuleIds = emptyList(),
                    reason = "Text desensitization failed; outbound blocked.",
                    auditId = auditId
                )
            )
        }
        val sanitizedMessages = desensitizeResult.sanitizedMessages
        val evaluation = try {
            privacyFirewall.evaluate(
                role = request.role,
                messages = sanitizedMessages,
                files = request.fileContexts,
                endpointScope = endpointScope,
                userGlobalLocalOnly = cfg.userGlobalLocalOnly
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = endpointScope.name, host = host,
                provider = provider, model = model, role = role, purpose = request.purpose, relatedFileId = relatedFileId,
                payloadChars = 0, estTokens = 0, actualTokens = 0, isEstimated = false,
                desensitizeCounts = desensitizeResult.countsByType, privacyDecision = "FAIL_CLOSED",
                matchedRuleIds = emptyList(), httpStatus = null, errorType = "FAIL_CLOSED",
                latencyMs = clock() - startedAt, cacheHit = false, result = "BLOCKED", retryCount = 0
            )
            return GateOutcome.Terminated(
                AiResult.BlockedLocalOnly(
                    matchedRuleIds = emptyList(),
                    reason = "Privacy rule evaluation failed; outbound blocked.",
                    auditId = auditId
                )
            )
        }
        if (evaluation.decisionCode != "ALLOW") {
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = endpointScope.name, host = host,
                provider = provider, model = model, role = role, purpose = request.purpose, relatedFileId = relatedFileId,
                payloadChars = 0, estTokens = 0, actualTokens = 0, isEstimated = false,
                desensitizeCounts = desensitizeResult.countsByType, privacyDecision = evaluation.decisionCode,
                matchedRuleIds = evaluation.matchedRuleIds, httpStatus = null,
                errorType = evaluation.blockReason?.name ?: "PRIVACY_BLOCKED",
                latencyMs = clock() - startedAt, cacheHit = false, result = "BLOCKED", retryCount = 0
            )
            return GateOutcome.Terminated(
                AiResult.BlockedLocalOnly(
                    matchedRuleIds = evaluation.matchedRuleIds,
                    reason = evaluation.reasonMessage ?: "Blocked by privacy firewall.",
                    auditId = auditId
                )
            )
        }

        val bodyJson = buildRequestBodyJson(request, model, sanitizedMessages, stream = stream, includeStreamOptions = false)
        val bodyBytes = bodyJson.toByteArray(Charsets.UTF_8)
        val estimatedInputTokens = LocalTokenEstimator.estimateMessages(sanitizedMessages, request.tools)
        val estimatedMaxTokens = estimatedInputTokens + request.maxOutputTokens.coerceAtLeast(1)
        val estimatedCostMicros = estimateCost(provider, estimatedInputTokens, request.maxOutputTokens.coerceAtLeast(1))

        // Gate 3: BudgetLedger hard fuse (reserve; release on failure/preview)
        val reservation = budgetLedger.reserve(role, estimatedMaxTokens.toLong(), PREVIEW_RESERVATION_TTL_MS)
        if (reservation is ReservationOutcome.Blocked) {
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = endpointScope.name, host = host,
                provider = provider, model = model, role = role, purpose = request.purpose, relatedFileId = relatedFileId,
                payloadChars = 0, estTokens = 0, actualTokens = 0, isEstimated = false,
                desensitizeCounts = desensitizeResult.countsByType, privacyDecision = "BUDGET_BLOCKED",
                matchedRuleIds = emptyList(), httpStatus = null, errorType = "BUDGET_BLOCKED",
                latencyMs = clock() - startedAt, cacheHit = false, result = "BUDGET_BLOCKED", retryCount = 0
            )
            return GateOutcome.Terminated(
                AiResult.BudgetBlocked(
                    scope = reservation.scope, periodType = reservation.periodType,
                    limitTokens = reservation.limitTokens, usedTokens = reservation.usedTokens,
                    inFlightReservedTokens = reservation.inFlightReservedTokens, auditId = auditId
                )
            )
        }
        val reservationId = (reservation as ReservationOutcome.Reserved).reservation.reservationId

        val apiKey = resolveApiKey(provider, keyOverride)
        if (apiKey.isBlank() && !provider.isLocalPrivate) {
            budgetLedger.release(reservationId)
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = endpointScope.name, host = host,
                provider = provider, model = model, role = role, purpose = request.purpose, relatedFileId = relatedFileId,
                payloadChars = 0, estTokens = 0, actualTokens = 0, isEstimated = false,
                desensitizeCounts = desensitizeResult.countsByType, privacyDecision = "FAILED",
                matchedRuleIds = emptyList(), httpStatus = null, errorType = "PROVIDER_NOT_CONFIGURED",
                latencyMs = clock() - startedAt, cacheHit = false, result = "FAILED", retryCount = 0
            )
            return GateOutcome.Terminated(
                AiResult.Failed(
                    errorCode = "PROVIDER_NOT_CONFIGURED", httpStatus = null, retryable = false, retryAfterMs = null,
                    userMessage = "未配置 API Key 或 Provider，无法外发。", auditId = auditId
                )
            )
        }

        // Gate 4: D5 outbound preview (payload body bytes are exactly what will be sent)
        val bypassOutboundPreview = cfg.skipOutboundPreview ||
            cfg.assistantAuthorityTier == AssistantAuthorityTier.L3_FULL_ACCESS_AUTO_CONFIRM
        if (!skipPreview && !bypassOutboundPreview && shouldPreview(cfg, provider.id)) {
            budgetLedger.release(reservationId)
            val token = UUID.randomUUID().toString()
            val now = clock()
            val expiresAt = now + previewTtlMs
            val mode = cfg.previewMode
            val quota = if (mode == OutboundPreviewMode.ALWAYS) 0 else cfg.previewQuota.coerceAtLeast(1)
            val sequence = confirmedCount(provider.id) + 1
            val payload = OutboundPreviewPayload(
                previewToken = token,
                previewIndex = sequence,
                previewQuota = quota,
                mode = mode,
                providerId = provider.id,
                providerName = provider.displayName,
                model = model,
                targetHost = host ?: "unknown",
                redactedMessages = sanitizedMessages.map { it.text },
                originalMessagesLocalOnly = request.messages.map { it.text },
                actualRequestBodyJson = bodyJson,
                requestBodySha256 = sha256Hex(bodyBytes),
                desensitizeCounts = desensitizeResult.countsByType,
                estimatedInputTokens = estimatedInputTokens,
                estimatedMaxTokens = estimatedMaxTokens,
                estimatedCostMicros = estimatedCostMicros,
                createdAtMs = now,
                expiresAtMs = expiresAt
            )
            val pending = PendingPreview(
                payload = payload,
                bodyBytes = bodyBytes,
                request = request,
                provider = provider,
                stream = stream,
                estimatedMaxTokens = estimatedMaxTokens,
                desensitizeCounts = desensitizeResult.countsByType,
                endpointScope = endpointScope,
                host = host,
                sanitizedMessages = sanitizedMessages
            )
            pendingPreviews[token] = pending
            recordAudit(
                auditId = auditId, createdAtMs = startedAt, targetKind = endpointScope.name, host = host,
                provider = provider, model = model, role = role, purpose = request.purpose, relatedFileId = relatedFileId,
                payloadChars = bodyJson.length, estTokens = estimatedInputTokens, actualTokens = 0, isEstimated = true,
                desensitizeCounts = desensitizeResult.countsByType, privacyDecision = "PREVIEW_REQUIRED",
                matchedRuleIds = emptyList(), httpStatus = null, errorType = null,
                latencyMs = clock() - startedAt, cacheHit = false, result = "BLOCKED", retryCount = 0
            )
            return GateOutcome.Preview(pending)
        }

        val call = PreparedCall(
            auditId = auditId,
            startedAtMs = startedAt,
            request = request,
            provider = provider,
            model = model,
            endpointScope = endpointScope,
            host = host,
            sanitizedMessages = sanitizedMessages,
            originalMessages = request.messages.map { it.text },
            desensitizeCounts = desensitizeResult.countsByType,
            bodyBytes = bodyBytes,
            bodyJson = bodyJson,
            estimatedInputTokens = estimatedInputTokens,
            estimatedMaxTokens = estimatedMaxTokens,
            estimatedCostMicros = estimatedCostMicros,
            apiKey = apiKey,
            stream = stream,
            skipStreamOptions = false,
            reservationId = reservationId
        )
        return GateOutcome.Ready(call)
    }

    // ------------------------------------------------------------------
    // 发送与重试
    // ------------------------------------------------------------------

    private suspend fun sendWithRetries(call: PreparedCall): AiResult {
        val reservationId = call.reservationId
        var retryCount = 0
        try {
            while (true) {
                var raw = executeOnceNonStream(call, call.bodyBytes)
                if (raw is RawModelOutcome.Completed && raw.httpStatus == 200 &&
                    raw.content.isBlank() && raw.toolCalls.isEmpty()
                ) {
                    raw = emptyResponseFailure()
                }
                when (raw) {
                    is RawModelOutcome.Completed -> {
                        val usage = raw.usage
                        val inputTokens = usage?.promptTokens ?: call.estimatedInputTokens
                        val outputTokens = usage?.completionTokens ?: LocalTokenEstimator.estimateText(raw.content)
                        val isEstimated = usage == null || usage.isEstimated
                        val actualTotal = (usage?.totalTokens ?: (inputTokens + outputTokens)).coerceAtLeast(0)
                        if (reservationId != null) {
                            budgetLedger.settle(reservationId, actualTotal.toLong(), isEstimated)
                        }
                        if (call.request.purpose != "connectivity_check") {
                            incrementConfirmed(call.provider.id)
                        }
                        val latency = clock() - call.startedAtMs
                        val cost = estimateCost(call.provider, inputTokens, outputTokens) ?: call.estimatedCostMicros
                        recordAudit(
                            auditId = call.auditId, createdAtMs = call.startedAtMs, targetKind = call.endpointScope.name,
                            host = call.host, provider = call.provider, model = raw.model, role = call.request.role.wire,
                            purpose = call.request.purpose, relatedFileId = call.request.fileContexts.firstOrNull()?.fileId,
                            payloadChars = call.bodyJson.length, estTokens = call.estimatedInputTokens,
                            actualTokens = actualTotal, isEstimated = isEstimated,
                            desensitizeCounts = call.desensitizeCounts, privacyDecision = "ALLOW",
                            matchedRuleIds = emptyList(), httpStatus = raw.httpStatus, errorType = null,
                            latencyMs = latency, cacheHit = false, result = "SUCCESS", retryCount = retryCount
                        )
                        return AiResult.Success(
                            content = raw.content,
                            toolCalls = raw.toolCalls,
                            model = raw.model,
                            inputTokens = inputTokens,
                            outputTokens = outputTokens,
                            isEstimatedUsage = isEstimated,
                            costEstMicros = cost,
                            cacheHit = false,
                            latencyMs = latency,
                            auditId = call.auditId
                        )
                    }
                    is RawModelOutcome.HttpFailure -> {
                        if (shouldRetry(raw) && retryCount < maxRetries) {
                            val waitMs = retryWaitMs(raw, retryCount)
                            retryCount++
                            sleeper(waitMs)
                            continue
                        }
                        if (reservationId != null) budgetLedger.release(reservationId)
                        if (raw.httpStatus == 401 || raw.httpStatus == 403) {
                            pauseProviderForAutoQueue(call.provider.id)
                        }
                        val latency = clock() - call.startedAtMs
                        recordAudit(
                            auditId = call.auditId, createdAtMs = call.startedAtMs, targetKind = call.endpointScope.name,
                            host = call.host, provider = call.provider, model = call.model, role = call.request.role.wire,
                            purpose = call.request.purpose, relatedFileId = call.request.fileContexts.firstOrNull()?.fileId,
                            payloadChars = call.bodyJson.length, estTokens = call.estimatedInputTokens,
                            actualTokens = null, isEstimated = false, desensitizeCounts = call.desensitizeCounts,
                            privacyDecision = "ALLOW", matchedRuleIds = emptyList(), httpStatus = raw.httpStatus,
                            errorType = raw.errorKind, latencyMs = latency, cacheHit = false, result = "FAILED",
                            retryCount = retryCount
                        )
                        return AiResult.Failed(
                            errorCode = raw.errorKind,
                            httpStatus = raw.httpStatus,
                            retryable = false,
                            retryAfterMs = raw.retryAfterMs,
                            userMessage = userMessageFor(raw),
                            auditId = call.auditId,
                            partialContent = raw.partialContent
                        )
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (reservationId != null) {
                withContext(NonCancellable) { budgetLedger.release(reservationId) }
            }
            throw e
        }
    }

    private suspend fun collectStream(
        initialCall: PreparedCall,
        sink: suspend (AiStreamEvent) -> Unit,
        collected: MutableList<AiStreamEvent>? = null
    ) {
        val reservationId = initialCall.reservationId
        var retryCount = 0
        var call = initialCall
        var emittedDelta = false
        val contentBuffer = StringBuilder()

        suspend fun sendEvent(event: AiStreamEvent) {
            collected?.add(event)
            sink(event)
        }

        try {
            var nonStreamFallbackTried = false
            while (true) {
                var raw = executeStreamOnce(call, call.bodyBytes) { chunk ->
                    emittedDelta = true
                    contentBuffer.append(chunk)
                    sendEvent(AiStreamEvent.Delta(chunk))
                }
                if (raw is RawModelOutcome.Completed && raw.httpStatus == 200 &&
                    raw.content.isBlank() && raw.toolCalls.isEmpty()
                ) {
                    if (!call.fromPreview && !nonStreamFallbackTried) {
                        nonStreamFallbackTried = true
                        val nonStreamJson = buildRequestBodyJson(
                            call.request, call.model, call.sanitizedMessages,
                            stream = false, includeStreamOptions = false
                        )
                        val fallback = executeOnceNonStream(call, nonStreamJson.toByteArray(Charsets.UTF_8))
                        raw = if (fallback is RawModelOutcome.Completed &&
                            fallback.content.isBlank() && fallback.toolCalls.isEmpty()
                        ) {
                            emptyResponseFailure()
                        } else {
                            fallback
                        }
                        if (raw is RawModelOutcome.Completed && raw.content.isNotEmpty() && contentBuffer.isEmpty()) {
                            contentBuffer.append(raw.content)
                            emittedDelta = true
                            sendEvent(AiStreamEvent.Delta(raw.content))
                        }
                    } else {
                        raw = emptyResponseFailure()
                    }
                }
                when (raw) {
                    is RawModelOutcome.Completed -> {
                        val usage = raw.usage
                        val inputTokens = usage?.promptTokens ?: call.estimatedInputTokens
                        val outputTokens = usage?.completionTokens ?: LocalTokenEstimator.estimateText(raw.content)
                        val isEstimated = usage == null || usage.isEstimated
                        val actualTotal = (usage?.totalTokens ?: (inputTokens + outputTokens)).coerceAtLeast(0)
                        if (reservationId != null) {
                            budgetLedger.settle(reservationId, actualTotal.toLong(), isEstimated)
                        }
                        if (call.request.purpose != "connectivity_check") {
                            incrementConfirmed(call.provider.id)
                        }
                        val latency = clock() - call.startedAtMs
                        val cost = estimateCost(call.provider, inputTokens, outputTokens) ?: call.estimatedCostMicros
                        recordAudit(
                            auditId = call.auditId, createdAtMs = call.startedAtMs, targetKind = call.endpointScope.name,
                            host = call.host, provider = call.provider, model = raw.model, role = call.request.role.wire,
                            purpose = call.request.purpose, relatedFileId = call.request.fileContexts.firstOrNull()?.fileId,
                            payloadChars = call.bodyJson.length, estTokens = call.estimatedInputTokens,
                            actualTokens = actualTotal, isEstimated = isEstimated,
                            desensitizeCounts = call.desensitizeCounts, privacyDecision = "ALLOW",
                            matchedRuleIds = emptyList(), httpStatus = raw.httpStatus, errorType = null,
                            latencyMs = latency, cacheHit = false, result = "SUCCESS", retryCount = retryCount
                        )
                        val success = AiResult.Success(
                            content = raw.content,
                            toolCalls = raw.toolCalls,
                            model = raw.model,
                            inputTokens = inputTokens,
                            outputTokens = outputTokens,
                            isEstimatedUsage = isEstimated,
                            costEstMicros = cost,
                            cacheHit = false,
                            latencyMs = latency,
                            auditId = call.auditId
                        )
                        raw.toolCalls.forEach { sendEvent(AiStreamEvent.ToolCallReady(it)) }
                        sendEvent(AiStreamEvent.Completed(success))
                        return
                    }
                    is RawModelOutcome.HttpFailure -> {
                        if (raw.httpStatus == 400 && !call.fromPreview && !call.skipStreamOptions &&
                            isStreamOptionsUnsupported400(raw.message)
                        ) {
                            val newJson = buildRequestBodyJson(
                                call.request, call.model, call.sanitizedMessages,
                                stream = true, includeStreamOptions = false
                            )
                            call = call.copy(
                                bodyBytes = newJson.toByteArray(Charsets.UTF_8),
                                bodyJson = newJson,
                                skipStreamOptions = true
                            )
                            retryCount++
                            continue
                        }
                        if (shouldRetry(raw) && retryCount < maxRetries && !emittedDelta) {
                            val waitMs = retryWaitMs(raw, retryCount)
                            retryCount++
                            sleeper(waitMs)
                            continue
                        }
                        if (reservationId != null) budgetLedger.release(reservationId)
                        if (raw.httpStatus == 401 || raw.httpStatus == 403) {
                            pauseProviderForAutoQueue(call.provider.id)
                        }
                        val latency = clock() - call.startedAtMs
                        recordAudit(
                            auditId = call.auditId, createdAtMs = call.startedAtMs, targetKind = call.endpointScope.name,
                            host = call.host, provider = call.provider, model = call.model, role = call.request.role.wire,
                            purpose = call.request.purpose, relatedFileId = call.request.fileContexts.firstOrNull()?.fileId,
                            payloadChars = call.bodyJson.length, estTokens = call.estimatedInputTokens,
                            actualTokens = null, isEstimated = false, desensitizeCounts = call.desensitizeCounts,
                            privacyDecision = "ALLOW", matchedRuleIds = emptyList(), httpStatus = raw.httpStatus,
                            errorType = raw.errorKind, latencyMs = latency, cacheHit = false, result = "FAILED",
                            retryCount = retryCount
                        )
                        val partial = raw.partialContent ?: contentBuffer.toString().ifEmpty { null }
                        sendEvent(
                            AiStreamEvent.Terminated(
                                AiResult.Failed(
                                    errorCode = raw.errorKind, httpStatus = raw.httpStatus, retryable = false,
                                    retryAfterMs = raw.retryAfterMs, userMessage = userMessageFor(raw),
                                    auditId = call.auditId, partialContent = partial
                                )
                            )
                        )
                        return
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (reservationId != null) {
                withContext(NonCancellable) { budgetLedger.release(reservationId) }
            }
            throw e
        }
    }

    private fun executeOnceNonStream(call: PreparedCall, bodyBytes: ByteArray): RawModelOutcome {
        val request = buildHttpRequest(call, bodyBytes, stream = false)
        return try {
            clientFor(call).newCall(request).execute().use { response ->
                val status = response.code
                if (response.isSuccessful) {
                    val body = response.body?.string().orEmpty()
                    parseChatCompletion(body, call.model, status)
                } else {
                    val errorBody = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                    val retryAfter = parseRetryAfterMs(response.header("Retry-After"), clock())
                    RawModelOutcome.HttpFailure(
                        httpStatus = status,
                        errorKind = classifyStatus(status, errorBody),
                        retryAfterMs = retryAfter,
                        message = scrubSecrets(errorBody, call.apiKey)
                    )
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: SocketTimeoutException) {
            RawModelOutcome.HttpFailure(null, "TIMEOUT", null, "Request timed out.")
        } catch (_: SSLException) {
            RawModelOutcome.HttpFailure(null, "TLS_ERROR", null, "TLS certificate verification failed.")
        } catch (_: UnknownHostException) {
            RawModelOutcome.HttpFailure(null, "NETWORK", null, "Network unavailable.")
        } catch (_: ConnectException) {
            RawModelOutcome.HttpFailure(null, "NETWORK", null, "Network unavailable.")
        } catch (_: IOException) {
            RawModelOutcome.HttpFailure(null, "NETWORK", null, "Network error.")
        } catch (_: Exception) {
            RawModelOutcome.HttpFailure(null, "NETWORK", null, "Network error.")
        }
    }

    private suspend fun executeStreamOnce(
        call: PreparedCall,
        bodyBytes: ByteArray,
        onDelta: suspend (String) -> Unit
    ): RawModelOutcome {
        val request = buildHttpRequest(call, bodyBytes, stream = true)
        val content = StringBuilder()
        return try {
            clientFor(call).newCall(request).execute().use { response ->
                val status = response.code
                if (!response.isSuccessful) {
                    val errorBody = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                    val retryAfter = parseRetryAfterMs(response.header("Retry-After"), clock())
                    return@use RawModelOutcome.HttpFailure(
                        httpStatus = status,
                        errorKind = classifyStatus(status, errorBody),
                        retryAfterMs = retryAfter,
                        message = scrubSecrets(errorBody, call.apiKey)
                    )
                }
                val source = response.body?.source()
                    ?: return@use RawModelOutcome.HttpFailure(status, "INVALID_RESPONSE", null, "Empty response body.")
                // 部分网关中继忽略 stream=true 直接返回普通 JSON：首非空行以 '{' 开头时按非流式响应解析。
                val peeked = source.peek()
                var firstNonBlankLine: String? = null
                while (true) {
                    val peekLine = peeked.readUtf8Line() ?: break
                    if (peekLine.isNotBlank()) {
                        firstNonBlankLine = peekLine
                        break
                    }
                }
                if (firstNonBlankLine != null &&
                    firstNonBlankLine.trimStart().trimStart('\uFEFF').startsWith("{")
                ) {
                    val plainJsonBody = source.readUtf8()
                    val parsed = parseChatCompletion(plainJsonBody, call.model, status)
                    if (parsed is RawModelOutcome.Completed && parsed.content.isNotEmpty()) {
                        onDelta(parsed.content)
                    }
                    return@use parsed
                }
                val toolAcc = sortedMapOf<Int, ToolAcc>()
                val reasoning = StringBuilder()
                var usage: TokenUsage? = null
                var model = call.model
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    val trimmed = line.trim()
                    if (!trimmed.startsWith("data:")) continue
                    val payload = trimmed.removePrefix("data:").trim()
                    if (payload == "[DONE]") break
                    if (payload.isEmpty()) continue
                    val root = runCatching { Json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: continue
                    (root["model"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { model = it }
                    parseUsage(root["usage"] as? JsonObject)?.let { usage = it }
                    val choices = root["choices"] as? JsonArray ?: continue
                    for (choiceEl in choices) {
                        val choice = choiceEl as? JsonObject ?: continue
                        val delta = choice["delta"] as? JsonObject ?: continue
                        val text = (delta["content"] as? JsonPrimitive)?.contentOrNull
                        if (!text.isNullOrEmpty()) {
                            content.append(text)
                            onDelta(text)
                        }
                        val reasoningText = (delta["reasoning_content"] as? JsonPrimitive)?.contentOrNull
                        if (!reasoningText.isNullOrEmpty()) {
                            reasoning.append(reasoningText)
                        }
                        val toolCalls = delta["tool_calls"] as? JsonArray
                        toolCalls?.forEachIndexed { pos, tcEl ->
                            val tc = tcEl as? JsonObject ?: return@forEachIndexed
                            val idx = (tc["index"] as? JsonPrimitive)?.intOrNull ?: pos
                            val acc = toolAcc.getOrPut(idx) { ToolAcc() }
                            (tc["id"] as? JsonPrimitive)?.contentOrNull
                                ?.takeIf { it.isNotBlank() && acc.id.isEmpty() }
                                ?.let { acc.id.append(it) }
                            val fn = tc["function"] as? JsonObject
                            val nameFrag = (fn?.get("name") as? JsonPrimitive)?.contentOrNull
                            if (!nameFrag.isNullOrEmpty() && acc.name.toString() != nameFrag) acc.name.append(nameFrag)
                            val argFrag = (fn?.get("arguments") as? JsonPrimitive)?.contentOrNull
                            if (!argFrag.isNullOrEmpty()) acc.args.append(argFrag)
                        }
                    }
                }
                val toolCalls = toolAcc.values.mapIndexed { i, acc ->
                    AiToolCall(
                        callId = acc.id.toString().ifBlank { "call_$i" },
                        toolName = acc.name.toString(),
                        argumentsJson = acc.args.toString().ifBlank { "{}" }
                    )
                }.filter { it.toolName.isNotBlank() }
                val finalContent = if (content.isNotBlank()) content.toString() else reasoning.toString()
                RawModelOutcome.Completed(finalContent, toolCalls, model, usage, status)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: SocketTimeoutException) {
            RawModelOutcome.HttpFailure(null, "TIMEOUT", null, "Request timed out.", content.toString().ifEmpty { null })
        } catch (_: SSLException) {
            RawModelOutcome.HttpFailure(null, "TLS_ERROR", null, "TLS certificate verification failed.", content.toString().ifEmpty { null })
        } catch (_: UnknownHostException) {
            RawModelOutcome.HttpFailure(null, "NETWORK", null, "Network unavailable.", content.toString().ifEmpty { null })
        } catch (_: ConnectException) {
            RawModelOutcome.HttpFailure(null, "NETWORK", null, "Network unavailable.", content.toString().ifEmpty { null })
        } catch (_: IOException) {
            RawModelOutcome.HttpFailure(null, "NETWORK", null, "Network error.", content.toString().ifEmpty { null })
        } catch (_: Exception) {
            RawModelOutcome.HttpFailure(null, "NETWORK", null, "Network error.", content.toString().ifEmpty { null })
        }
    }

    private fun buildHttpRequest(call: PreparedCall, bodyBytes: ByteArray, stream: Boolean): Request {
        val builder = Request.Builder()
            .url(call.provider.chatCompletionsUrl)
            .post(bodyBytes.toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", if (stream) "text/event-stream" else "application/json")
        if (call.apiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer ${call.apiKey}")
        }
        return builder.build()
    }

    private fun clientFor(call: PreparedCall): OkHttpClient {
        val timeoutMs = call.request.timeoutMs.coerceAtLeast(1_000L)
        return httpClient.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .connectTimeout(minOf(timeoutMs, 8_000L), TimeUnit.MILLISECONDS)
            .build()
    }

    // ------------------------------------------------------------------
    // 请求装配与响应解析
    // ------------------------------------------------------------------

    private fun buildRequestBodyJson(
        request: AiRequest,
        model: String,
        messages: List<AiMessage>,
        stream: Boolean,
        includeStreamOptions: Boolean
    ): String {
        val obj = buildJsonObject {
            put("model", model)
            put("messages", buildJsonArray {
                messages.forEach { message -> add(buildMessageJson(message)) }
            })
            put("max_tokens", request.maxOutputTokens)
            put("temperature", request.temperature)
            put("stream", stream)
            if (stream && includeStreamOptions) {
                put("stream_options", buildJsonObject { put("include_usage", true) })
            }
            if (request.tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    request.tools.forEach { tool -> add(buildToolJson(tool)) }
                })
            }
        }
        return obj.toString()
    }

    private fun buildMessageJson(message: AiMessage): JsonObject = buildJsonObject {
        put("role", message.role)
        val imageBase64 = message.imageBase64NoExif
        if (imageBase64 != null) {
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", message.text)
                })
                add(buildJsonObject {
                    put("type", "image_url")
                    put("image_url", buildJsonObject {
                        put("url", "data:image/jpeg;base64,$imageBase64")
                    })
                })
            })
        } else {
            put("content", message.text)
        }
        if (message.role == "assistant" && message.toolCalls.isNotEmpty()) {
            put("tool_calls", buildJsonArray {
                message.toolCalls.forEach { toolCall ->
                    add(buildJsonObject {
                        put("id", toolCall.callId)
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", toolCall.toolName)
                            put("arguments", toolCall.argumentsJson.ifBlank { "{}" })
                        })
                    })
                }
            })
        }
        val toolCallId = message.toolCallId
        if (toolCallId != null) {
            put("tool_call_id", toolCallId)
        }
    }

    private fun buildToolJson(tool: AiToolDefinition): JsonObject {
        val parameters = runCatching { Json.parseToJsonElement(tool.parametersJsonSchema) }.getOrNull()
            ?: buildJsonObject { put("type", "object") }
        return buildJsonObject {
            put("type", "function")
            put("function", buildJsonObject {
                put("name", tool.name)
                put("description", tool.description)
                put("parameters", parameters)
            })
        }
    }

    private fun parseChatCompletion(body: String, requestedModel: String, httpStatus: Int): RawModelOutcome {
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: return RawModelOutcome.HttpFailure(httpStatus, "INVALID_RESPONSE", null, "Invalid JSON response.")
        if (root["error"] is JsonObject) {
            return RawModelOutcome.HttpFailure(httpStatus, "INVALID_RESPONSE", null, "Provider returned an error payload.")
        }
        val model = (root["model"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: requestedModel
        val usage = parseUsage(root["usage"] as? JsonObject)
        val choices = root["choices"] as? JsonArray
        val first = choices?.firstOrNull() as? JsonObject
        val message = first?.get("message") as? JsonObject
        val rawContent = message?.get("content")
        val contentText = when (rawContent) {
            is JsonPrimitive -> rawContent.contentOrNull.orEmpty()
            is JsonArray -> rawContent.joinToString("") { part ->
                ((part as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty()
            }
            else -> ""
        }
        val content = contentText.ifBlank {
            (message?.get("reasoning_content") as? JsonPrimitive)?.contentOrNull.orEmpty()
        }
        val toolCalls = mutableListOf<AiToolCall>()
        (message?.get("tool_calls") as? JsonArray)?.forEachIndexed { idx, el ->
            val tc = el as? JsonObject ?: return@forEachIndexed
            val id = (tc["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: "call_$idx"
            val fn = tc["function"] as? JsonObject
            val name = (fn?.get("name") as? JsonPrimitive)?.contentOrNull.orEmpty()
            val argsRaw = (fn?.get("arguments") as? JsonPrimitive)?.contentOrNull
            if (name.isNotBlank()) {
                toolCalls.add(AiToolCall(id, name, if (argsRaw.isNullOrBlank()) "{}" else argsRaw))
            }
        }
        return RawModelOutcome.Completed(content, toolCalls, model, usage, httpStatus)
    }

    private fun parseUsage(obj: JsonObject?): TokenUsage? {
        if (obj == null) return null
        val prompt = (obj["prompt_tokens"] as? JsonPrimitive)?.intOrNull
        val completion = (obj["completion_tokens"] as? JsonPrimitive)?.intOrNull
        val total = (obj["total_tokens"] as? JsonPrimitive)?.intOrNull
        if (prompt == null && completion == null && total == null) return null
        val p = prompt ?: 0
        val c = completion ?: 0
        return TokenUsage(promptTokens = p, completionTokens = c, totalTokens = total ?: (p + c), isEstimated = false)
    }

    // ------------------------------------------------------------------
    // 审计与工具函数
    // ------------------------------------------------------------------

    private suspend fun recordAudit(
        auditId: String,
        createdAtMs: Long,
        targetKind: String,
        host: String?,
        provider: AiProviderConfig?,
        model: String,
        role: String,
        purpose: String,
        relatedFileId: String?,
        payloadChars: Int,
        estTokens: Int,
        actualTokens: Int?,
        isEstimated: Boolean,
        desensitizeCounts: Map<String, Int>,
        privacyDecision: String,
        matchedRuleIds: List<String>,
        httpStatus: Int?,
        errorType: String?,
        latencyMs: Long,
        cacheHit: Boolean,
        result: String,
        retryCount: Int
    ) {
        val countsJson = buildJsonObject {
            desensitizeCounts.forEach { (key, value) -> put(key, value) }
        }.toString()
        val matchedJson = buildJsonArray {
            matchedRuleIds.forEach { add(JsonPrimitive(it)) }
        }.toString()
        auditRepository?.insert(
            AuditRecord(
                auditId = auditId,
                createdAtMs = createdAtMs,
                targetKind = targetKind,
                host = host,
                providerId = provider?.id,
                providerName = provider?.displayName,
                model = model,
                role = role,
                purpose = purpose,
                relatedFileId = relatedFileId,
                convId = null,
                payloadChars = payloadChars,
                estTokens = estTokens,
                actualTokens = actualTokens,
                isEstimated = isEstimated,
                desensitizeCountsJson = countsJson,
                privacyDecision = privacyDecision,
                matchedRuleIdsJson = matchedJson,
                httpStatus = httpStatus,
                errorType = errorType,
                latencyMs = latencyMs,
                cacheHit = cacheHit,
                result = result,
                retryCount = retryCount
            )
        )
        stateStore?.appendAudit(
            OutboundAuditEntry(
                auditId = auditId,
                createdAtMs = createdAtMs,
                targetKind = targetKind,
                host = host,
                providerId = provider?.id,
                providerName = provider?.displayName,
                model = model,
                role = role,
                purpose = purpose,
                privacyDecision = privacyDecision,
                result = result,
                payloadChars = payloadChars,
                estTokens = estTokens,
                actualTokens = actualTokens,
                desensitizeCounts = desensitizeCounts,
                matchedRuleIds = matchedRuleIds,
                httpStatus = httpStatus,
                errorType = errorType,
                retryCount = retryCount,
                latencyMs = latencyMs
            )
        )
    }

    private suspend fun effectiveConfig(): AiRuntimeConfig {
        val store = stateStore
        if (!configLoaded && store != null) {
            val loaded = runCatching { store.loadConfig() }.getOrNull()
            if (loaded != null) currentConfig = loaded
            configLoaded = true
        }
        return currentConfig
    }

    private suspend fun resolveApiKey(provider: AiProviderConfig, override: String?): String {
        if (override != null) return override
        runCatching { keyProvider?.invoke(provider) }.getOrNull()?.let { return it }
        val chars = runCatching { stateStore?.readApiKey(provider.id) }.getOrNull()
        if (chars != null) {
            return try {
                String(chars)
            } finally {
                chars.fill('\u0000')
            }
        }
        return ""
    }

    private suspend fun confirmedCount(providerId: String): Int {
        val cfg = effectiveConfig()
        val storeCount = stateStore?.confirmedOutboundCount(providerId) ?: 0
        val local = confirmedCounts[providerId] ?: 0
        val cfgCount = if (cfg.activeProvider?.id == providerId) cfg.confirmedOutboundCount else 0
        return maxOf(storeCount, local, cfgCount)
    }

    private suspend fun incrementConfirmed(providerId: String) {
        val next = confirmedCount(providerId) + 1
        confirmedCounts[providerId] = next
        stateStore?.setConfirmedOutboundCount(providerId, next)
    }

    private suspend fun shouldPreview(cfg: AiRuntimeConfig, providerId: String): Boolean = when (cfg.previewMode) {
        OutboundPreviewMode.OFF -> false
        OutboundPreviewMode.ALWAYS -> true
        OutboundPreviewMode.FIRST_THREE -> confirmedCount(providerId) < cfg.previewQuota.coerceAtLeast(1)
    }

    private suspend fun pauseProviderForAutoQueue(providerId: String) {
        val cfg = effectiveConfig()
        if (providerId !in cfg.pausedProviderIds) {
            updateConfig(cfg.copy(pausedProviderIds = cfg.pausedProviderIds + providerId))
        }
    }

    private fun shouldRetry(raw: RawModelOutcome.HttpFailure): Boolean {
        val status = raw.httpStatus ?: return false
        return status == 429 || status in 500..599
    }

    private fun retryWaitMs(raw: RawModelOutcome.HttpFailure, retryCount: Int): Long {
        val retryAfter = raw.retryAfterMs
        if (raw.httpStatus == 429 && retryAfter != null) {
            return retryAfter.coerceIn(0L, 120_000L)
        }
        val cap = if (raw.httpStatus == 429) 30_000L else 20_000L
        return minOf(cap, 1_000L * (1L shl retryCount.coerceIn(0, 5)))
    }

    private fun classifyStatus(status: Int, errorBody: String): String = when (status) {
        401 -> "AUTH"
        403 -> "FORBIDDEN"
        404 -> "NOT_FOUND"
        429 -> "RATE_LIMITED"
        400 -> if (isContextLength400(errorBody)) "CONTEXT_TOO_LONG" else "INVALID_REQUEST"
        in 500..599 -> "SERVER_ERROR"
        in 400..499 -> "CLIENT_ERROR"
        else -> "UNKNOWN_HTTP"
    }

    private fun userMessageFor(raw: RawModelOutcome.HttpFailure): String = when (raw.errorKind) {
        "AUTH" -> "API Key 无效或已过期（HTTP 401），请到治理中心检查配置。"
        "FORBIDDEN" -> "API Key 权限不足或账户受限（HTTP 403），请到治理中心检查配置。"
        "NOT_FOUND" -> "模型名或接口路径不存在（HTTP 404），请核对模型 ID 与 Base URL。"
        "RATE_LIMITED" -> "触发接口速率限制（429），请稍后重试；本地检索仍可用。"
        "SERVER_ERROR" -> "模型服务暂时不可用（HTTP ${raw.httpStatus ?: 500}），本地功能不受影响。"
        "TIMEOUT" -> "模型请求超时，已即时降级本地功能。"
        "NETWORK" -> "当前无网络或无法连接模型服务，已即时降级本地功能。"
        "TLS_ERROR" -> "HTTPS 证书校验失败，应用不会绕过证书验证。"
        "CONTEXT_TOO_LONG" -> "上下文长度超出模型限制，请缩短输入后重试。"
        "INVALID_REQUEST", "CLIENT_ERROR" -> "请求被接口拒绝（HTTP ${raw.httpStatus ?: 400}）：${raw.message.take(160)}"
        "INVALID_RESPONSE" -> "模型返回内容无法解析，已降级本地功能。"
        "EMPTY_RESPONSE" -> "模型返回空内容，请检查模型名称或服务商接口配置"
        "CANCELLED" -> "请求已取消。"
        else -> "模型请求失败（${raw.errorKind}），本地功能不受影响。"
    }

    private fun emptyResponseFailure(): RawModelOutcome.HttpFailure = RawModelOutcome.HttpFailure(
        httpStatus = 200,
        errorKind = "EMPTY_RESPONSE",
        retryAfterMs = null,
        message = "模型返回空内容，请检查模型名称或服务商接口配置"
    )

    private fun parseRetryAfterMs(header: String?, nowEpochMs: Long): Long? {
        if (header.isNullOrBlank()) return null
        val trimmed = header.trim()
        trimmed.toLongOrNull()?.let { seconds ->
            return if (seconds >= 0) (seconds * 1000L).coerceAtMost(120_000L) else null
        }
        return runCatching {
            val instant = java.time.ZonedDateTime.parse(trimmed, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
            (instant.toEpochMilli() - nowEpochMs).coerceIn(0L, 120_000L)
        }.getOrNull()
    }

    private fun isStreamOptionsUnsupported400(message: String): Boolean {
        val low = message.lowercase()
        val mentions = low.contains("stream_options") || low.contains("include_usage") || low.contains("stream options")
        val unsupported = low.contains("unrecognized") || low.contains("unknown") || low.contains("not support") ||
            low.contains("unsupported") || low.contains("extra") || low.contains("invalid") || low.contains("unexpected")
        return mentions && unsupported
    }

    private fun isContextLength400(errorBody: String): Boolean {
        val low = errorBody.lowercase()
        return low.contains("context_length") || low.contains("context length") || low.contains("maximum context") ||
            low.contains("too many tokens") || low.contains("reduce the length")
    }

    private fun scrubSecrets(text: String, apiKey: String): String {
        var s = text
        if (apiKey.isNotBlank()) s = s.replace(apiKey, "[REDACTED]")
        s = s.replace(Regex("(?i)Bearer\\s+[A-Za-z0-9._\\-]+"), "Bearer [REDACTED]")
        s = s.replace(Regex("\\s+"), " ").trim()
        return s.take(160)
    }

    private fun extractHost(baseUrl: String): String? {
        val host = runCatching { URI(baseUrl).host }.getOrNull()
        if (!host.isNullOrBlank()) return host
        return baseUrl.substringAfter("://", baseUrl)
            .substringBefore("/")
            .substringBefore("?")
            .substringBefore("#")
            .substringAfter("@")
            .takeIf { it.isNotBlank() }
    }

    private fun estimateCost(provider: AiProviderConfig, inputTokens: Int, outputTokens: Int): Long? {
        val inPrice = provider.inputCostMicrosPerMillion ?: return null
        val outPrice = provider.outputCostMicrosPerMillion ?: return null
        return (inputTokens.toLong() * inPrice + outputTokens.toLong() * outPrice) / 1_000_000L
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private data class ToolAcc(
        val id: StringBuilder = StringBuilder(),
        val name: StringBuilder = StringBuilder(),
        val args: StringBuilder = StringBuilder()
    )

    private data class PreparedCall(
        val auditId: String,
        val startedAtMs: Long,
        val request: AiRequest,
        val provider: AiProviderConfig,
        val model: String,
        val endpointScope: TargetScope,
        val host: String?,
        val sanitizedMessages: List<AiMessage>,
        val originalMessages: List<String>,
        val desensitizeCounts: Map<String, Int>,
        val bodyBytes: ByteArray,
        val bodyJson: String,
        val estimatedInputTokens: Int,
        val estimatedMaxTokens: Int,
        val estimatedCostMicros: Long?,
        val apiKey: String,
        val stream: Boolean,
        val skipStreamOptions: Boolean,
        val reservationId: String?,
        val fromPreview: Boolean = false
    )

    private data class PendingPreview(
        val payload: OutboundPreviewPayload,
        val bodyBytes: ByteArray,
        val request: AiRequest,
        val provider: AiProviderConfig,
        val stream: Boolean,
        val estimatedMaxTokens: Int,
        val desensitizeCounts: Map<String, Int>,
        val endpointScope: TargetScope,
        val host: String?,
        val sanitizedMessages: List<AiMessage>
    )

    private sealed interface GateOutcome {
        data class Ready(val call: PreparedCall) : GateOutcome
        data class Preview(val preview: PendingPreview) : GateOutcome
        data class Terminated(val result: AiResult) : GateOutcome
    }

    private fun OutboundPreviewPayload.toPreviewRequired(): AiResult.PreviewRequired = AiResult.PreviewRequired(
        previewToken = previewToken,
        targetHost = targetHost,
        providerName = providerName,
        model = model,
        redactedMessages = redactedMessages,
        estimatedTokens = estimatedInputTokens,
        estimatedCostMicros = estimatedCostMicros,
        desensitizeCounts = desensitizeCounts,
        expiresAtMs = expiresAtMs
    )

    companion object {
        const val PREVIEW_TTL_MS: Long = 300_000L
        const val PREVIEW_RESERVATION_TTL_MS: Long = 300_000L

        fun createDefaultClient(timeoutSeconds: Long = 30L): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .build()

        /** DI 入口：OkHttpClient 仅在 core-ai 内部构造，调用方无需引入 okhttp3 依赖。 */
        fun create(
            privacyFirewall: PrivacyFirewall = PrivacyFirewall(),
            budgetLedger: BudgetLedger = BudgetLedger(),
            stateStore: AiStateStore? = null,
            desensitizer: TextDesensitizer = TextDesensitizer()
        ): AiGatewayImpl = AiGatewayImpl(
            httpClient = createDefaultClient(),
            privacyFirewall = privacyFirewall,
            textDesensitizer = desensitizer,
            budgetLedger = budgetLedger,
            stateStore = stateStore
        )
    }
}

/** 保守本地 Token 估算：CJK 字符按 1 Token，其他字符按 4 字符 1 Token 上取整。 */
internal object LocalTokenEstimator {
    fun estimateText(text: String): Int {
        if (text.isEmpty()) return 0
        var cjk = 0
        var other = 0
        for (ch in text) {
            val code = ch.code
            if (code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF || code in 0x3000..0x303F || code in 0xFF00..0xFFEF) {
                cjk++
            } else {
                other++
            }
        }
        return cjk + (other + 3) / 4
    }

    fun estimateMessages(messages: List<AiMessage>, tools: List<AiToolDefinition>): Int {
        var total = 4
        messages.forEach { message ->
            total += 4 + estimateText(message.text)
        }
        tools.forEach { tool ->
            total += estimateText(tool.name) + estimateText(tool.description) + estimateText(tool.parametersJsonSchema)
        }
        return total.coerceAtLeast(1)
    }
}
