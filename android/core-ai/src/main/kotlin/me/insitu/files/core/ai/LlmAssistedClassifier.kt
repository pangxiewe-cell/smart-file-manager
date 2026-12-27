package me.insitu.files.core.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import me.insitu.files.core.domain.ai.AiGateway
import me.insitu.files.core.domain.ai.AiMessage
import me.insitu.files.core.domain.ai.AiRequest
import me.insitu.files.core.domain.ai.AiResult
import me.insitu.files.core.domain.ai.FilePrivacyContext
import me.insitu.files.core.domain.ai.RequestOrigin
import me.insitu.files.core.domain.classify.AiClassificationHint
import me.insitu.files.core.domain.classify.ClassificationInput
import me.insitu.files.core.domain.classify.ClassificationResult
import me.insitu.files.core.domain.classify.DefaultVirtualClassifierEngine
import me.insitu.files.core.domain.classify.ModSignatureRule
import me.insitu.files.core.domain.classify.VirtualClassifierEngine
import me.insitu.files.core.domain.model.AiRole
import me.insitu.files.core.domain.model.PrimaryCategory
import me.insitu.files.core.domain.model.ResourceType

data class LlmAssistOutcome(
    val result: ClassificationResult,
    val aiAttempted: Boolean,
    val aiHintApplied: Boolean,
    val skippedReason: String? = null,
    val aiHint: AiClassificationHint? = null
)

/**
 * 可选 BYOK LLM 辅助分类：
 * - 仅在 CONSERVATIVE_AUTO / ACTIVE 且非暂停时运行；
 * - 仅针对 !sensitiveFlag、非 manual_override、且落入 OTHER / 低置信度 / 未命中固定清单的 ZIP 内部目录树；
 * - 结果经 VirtualClassifierEngine.mergeAiHint 合并，绝不覆盖 manual_override 与敏感文件；
 * - 采纳后标注 "AI 建议" 与 recognitionSource = "ai"。
 */
class LlmAssistedClassifier(
    private val gateway: AiGateway,
    private val engine: VirtualClassifierEngine = DefaultVirtualClassifierEngine(),
    private val stateStore: AiStateStore? = null,
    private val configProvider: suspend () -> AiRuntimeConfig = {
        stateStore?.loadConfig() ?: AiRuntimeConfig()
    },
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val conservativeMinConfidence: Double = 0.8,
    private val activeMinConfidence: Double = 0.6
) {

    suspend fun classify(
        input: ClassificationInput,
        rules: List<ModSignatureRule>,
        sensitiveFlag: Boolean
    ): LlmAssistOutcome {
        val local = engine.classifyLocal(input, rules)
        return assist(input, local, sensitiveFlag)
    }

    suspend fun assist(
        input: ClassificationInput,
        local: ClassificationResult,
        sensitiveFlag: Boolean
    ): LlmAssistOutcome {
        if (sensitiveFlag) {
            return LlmAssistOutcome(local, aiAttempted = false, aiHintApplied = false, skippedReason = "SENSITIVE_LOCAL_ONLY")
        }
        if (local.manualOverride || input.existingManualOverride != null) {
            return LlmAssistOutcome(local, aiAttempted = false, aiHintApplied = false, skippedReason = "MANUAL_OVERRIDE_PROTECTED")
        }
        val config = runCatching { configProvider() }.getOrElse { AiRuntimeConfig() }
        if (config.autoTier == AiAutoTier.MANUAL_ONLY) {
            return LlmAssistOutcome(local, aiAttempted = false, aiHintApplied = false, skippedReason = "MANUAL_ONLY_TIER")
        }
        if (config.paused) {
            return LlmAssistOutcome(local, aiAttempted = false, aiHintApplied = false, skippedReason = "AI_PAUSED")
        }
        if (!isEligibleArchiveTree(input, local)) {
            return LlmAssistOutcome(local, aiAttempted = false, aiHintApplied = false, skippedReason = "NOT_ELIGIBLE")
        }
        val provider = config.resolveProvider(null)
            ?: return LlmAssistOutcome(local, aiAttempted = false, aiHintApplied = false, skippedReason = "PROVIDER_NOT_CONFIGURED")

        val request = buildRequest(input, provider)
        val aiResult = try {
            gateway.execute(request)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return LlmAssistOutcome(local, aiAttempted = true, aiHintApplied = false, skippedReason = "GATEWAY_ERROR")
        }
        return when (aiResult) {
            is AiResult.BlockedLocalOnly ->
                LlmAssistOutcome(local, aiAttempted = true, aiHintApplied = false, skippedReason = "PRIVACY_BLOCKED")
            is AiResult.BudgetBlocked ->
                LlmAssistOutcome(local, aiAttempted = true, aiHintApplied = false, skippedReason = "BUDGET_BLOCKED")
            is AiResult.PreviewRequired ->
                LlmAssistOutcome(local, aiAttempted = true, aiHintApplied = false, skippedReason = "PREVIEW_REQUIRED")
            is AiResult.Failed ->
                LlmAssistOutcome(local, aiAttempted = true, aiHintApplied = false, skippedReason = aiResult.errorCode)
            is AiResult.Success -> {
                val hint = parseHint(aiResult.content)
                    ?: return LlmAssistOutcome(local, aiAttempted = true, aiHintApplied = false, skippedReason = "UNPARSEABLE_AI_RESPONSE")
                val minConfidence = if (config.autoTier == AiAutoTier.ACTIVE) activeMinConfidence else conservativeMinConfidence
                val confirmed = hint.confidence >= minConfidence &&
                    hint.suggestedCategory != PrimaryCategory.APK
                val merged = engine.mergeAiHint(
                    local = local,
                    hint = hint,
                    confirmedByUser = confirmed,
                    sensitiveFlag = sensitiveFlag
                )
                val applied = merged.recognitionSource == "ai" && !local.manualOverride
                val finalResult = if (applied) {
                    merged.copy(
                        auxTags = (merged.auxTags + "AI 建议").distinct(),
                        evidence = (merged.evidence + "AI 建议（${hint.reason}）").distinct()
                    )
                } else {
                    merged
                }
                LlmAssistOutcome(
                    result = finalResult,
                    aiAttempted = true,
                    aiHintApplied = applied,
                    skippedReason = if (applied) null else "LOW_CONFIDENCE_OR_INELIGIBLE_HINT",
                    aiHint = hint
                )
            }
        }
    }

    private fun isEligibleArchiveTree(input: ClassificationInput, local: ClassificationResult): Boolean {
        val entries = input.archiveEntries ?: return false
        if (entries.none { !it.isDir }) return false
        val ext = input.extension.trimStart('.').lowercase()
        val zipLike = input.probe.detectedFormat.uppercase().contains("ZIP") ||
            ext in setOf("zip", "apk", "apks", "xapk", "mcpack", "mcworld", "mcaddon")
        if (!zipLike) return false
        if (local.primaryCategory == PrimaryCategory.APK) return false
        val fallbackOnly = local.matchedRuleIds.isEmpty() || local.matchedRuleIds.all { id ->
            id.startsWith("builtin.fallback") ||
                id == "builtin.magic_or_mime.ARCHIVE" ||
                id == "builtin.magic_or_mime.OTHER" ||
                id == "builtin.magic_or_mime.DOCUMENT"
        }
        return local.primaryCategory == PrimaryCategory.OTHER ||
            local.confidence < 0.6 ||
            local.needsUserConfirmation ||
            fallbackOnly
    }

    private fun buildRequest(input: ClassificationInput, provider: AiProviderConfig): AiRequest {
        val entries = input.archiveEntries.orEmpty().filter { !it.isDir }.take(200)
        val treeText = entries.joinToString("\n") { "${it.innerPath} (${it.uncompressedSize}B)" }.take(8000)
        val systemPrompt = "你是文件分类助手。仅根据给出的压缩包内部目录树判断用途分类，只返回 JSON：" +
            "{\"category\":\"OTHER|DOCUMENT|IMAGE|VIDEO|AUDIO|ARCHIVE|APK|MOD_RESOURCE\"," +
            "\"resource_type\":\"unknown|mod|plugin|resource_pack|data_pack|obb|offline_model|font|software_resource\"," +
            "\"confidence\":0.0,\"reason\":\"简短原因\"}。不要编造未提供的信息。"
        val userPrompt = buildString {
            appendLine("文件名: ${input.displayName}")
            appendLine("扩展名: ${input.extension}")
            appendLine("所在目录: ${input.relativeParentDir}")
            appendLine("来源标签: ${input.sourceTag}")
            if (input.archiveFeatureHits.isNotEmpty()) {
                appendLine("特征命中: ${input.archiveFeatureHits.joinToString(",")}")
            }
            appendLine("ZIP 内部目录树（前 ${entries.size} 项）:")
            appendLine(treeText)
        }
        val fileContexts = listOf(
            FilePrivacyContext(
                fileId = input.fileId,
                physicalPath = input.relativeParentDir,
                displayName = input.displayName,
                extension = input.extension,
                userTags = emptyList(),
                preMarkedSensitive = false,
                textSample = null
            )
        )
        return AiRequest(
            requestId = "cls-${input.fileId}-${nowMs()}",
            role = AiRole.LABELING,
            messages = listOf(AiMessage("system", systemPrompt), AiMessage("user", userPrompt)),
            fileContexts = fileContexts,
            tools = emptyList(),
            providerId = provider.id,
            modelOverride = null,
            maxOutputTokens = 256,
            temperature = 0.0,
            timeoutMs = provider.timeoutSeconds.coerceAtLeast(5) * 1000L,
            cacheKey = null,
            origin = RequestOrigin.AUTO_LABEL_QUEUE,
            purpose = "labeling"
        )
    }

    private fun parseHint(raw: String): AiClassificationHint? {
        var cleaned = raw.trim()
        if (cleaned.startsWith("```")) {
            val firstNewline = cleaned.indexOf('\n')
            val lastFence = cleaned.lastIndexOf("```")
            if (firstNewline >= 0 && lastFence > firstNewline) {
                cleaned = cleaned.substring(firstNewline + 1, lastFence).trim()
            }
        }
        val obj = runCatching { Json.parseToJsonElement(cleaned) as? JsonObject }.getOrNull()
            ?: runCatching {
                val start = cleaned.indexOf('{')
                val end = cleaned.lastIndexOf('}')
                if (start >= 0 && end > start) {
                    Json.parseToJsonElement(cleaned.substring(start, end + 1)) as? JsonObject
                } else null
            }.getOrNull()
            ?: return null
        val categoryRaw = (obj["category"] ?: obj["primary_category"])?.let { (it as? JsonPrimitive)?.contentOrNull }?.trim()
        val resourceRaw = (obj["resource_type"] ?: obj["resourceType"])?.let { (it as? JsonPrimitive)?.contentOrNull }?.trim()
        val suggestedCategory = parseCategory(categoryRaw)
        val suggestedResourceType = parseResourceType(resourceRaw)
        val confidence = (obj["confidence"] as? JsonPrimitive)?.doubleOrNull?.coerceIn(0.0, 1.0) ?: 0.0
        val reason = ((obj["reason"] as? JsonPrimitive)?.contentOrNull ?: "").trim().take(120)
        if (suggestedCategory == null && suggestedResourceType == null) return null
        return AiClassificationHint(
            suggestedCategory = suggestedCategory,
            suggestedResourceType = suggestedResourceType,
            confidence = confidence,
            reason = reason
        )
    }

    private fun parseCategory(raw: String?): PrimaryCategory? {
        if (raw.isNullOrBlank()) return null
        return PrimaryCategory.entries.firstOrNull { category ->
            category.wire.equals(raw, ignoreCase = true) ||
                category.name.equals(raw, ignoreCase = true) ||
                category.displayName == raw
        }
    }

    private fun parseResourceType(raw: String?): ResourceType? {
        if (raw.isNullOrBlank()) return null
        return ResourceType.entries.firstOrNull { type ->
            type.wire.equals(raw, ignoreCase = true) || type.name.equals(raw, ignoreCase = true)
        }
    }
}
