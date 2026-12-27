package me.insitu.files.di

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.insitu.files.core.ai.AiAutoTier
import me.insitu.files.core.ai.AiProviderConfig
import me.insitu.files.core.ai.AiRuntimeConfig
import me.insitu.files.core.ai.AiStateStore
import me.insitu.files.core.ai.AssistantAuthorityTier
import me.insitu.files.core.ai.AssistantWorkMode
import me.insitu.files.core.ai.DirectoryCategoryPolicy
import me.insitu.files.core.ai.OutboundAuditEntry
import me.insitu.files.core.ai.OutboundPreviewMode
import me.insitu.files.core.data.crypto.KeyStoreVault
import me.insitu.files.core.data.crypto.SecretReadResult
import me.insitu.files.core.data.db.InSituDatabase
import me.insitu.files.core.data.db.entities.OutboundAuditLogEntity
import me.insitu.files.core.data.diag.InSituDiagLog
import me.insitu.files.core.domain.model.AiRole

/** 应用级 AI 偏好（不涉及任何密钥内容）。 */
data class AiAppPrefs(
    val onboardingCompleted: Boolean = false,
    val byokSkippedLocalOnly: Boolean = true,
    val desensitizeEnabled: Boolean = true
)

@Serializable
private data class PersistedProvider(
    val id: String,
    val displayName: String,
    val baseUrl: String,
    val model: String,
    val purposeRole: String = AiRole.CHAT.wire,
    val isLocalPrivate: Boolean = false,
    val timeoutSeconds: Int = 60,
    val inputCostMicrosPerMillion: Long? = null,
    val outputCostMicrosPerMillion: Long? = null
)

@Serializable
private data class PersistedAiConfig(
    val schemaVersion: Int = 1,
    val activeProvider: PersistedProvider? = null,
    val providers: List<PersistedProvider> = emptyList(),
    val paused: Boolean = false,
    val autoTier: String = AiAutoTier.CONSERVATIVE_AUTO.wire,
    val previewMode: String = OutboundPreviewMode.FIRST_THREE.wire,
    val userGlobalLocalOnly: Boolean = false,
    val dailyBudgetTokens: Long = AiRuntimeConfig.DEFAULT_DAILY_BUDGET_TOKENS,
    val monthlyBudgetTokens: Long = AiRuntimeConfig.DEFAULT_MONTHLY_BUDGET_TOKENS,
    val previewQuota: Int = AiRuntimeConfig.DEFAULT_PREVIEW_QUOTA,
    val confirmedOutboundCount: Int = 0,
    val pausedProviderIds: List<String> = emptyList(),
    val confirmedCounts: Map<String, Int> = emptyMap(),
    val onboardingCompleted: Boolean = false,
    val byokSkippedLocalOnly: Boolean = true,
    val desensitizeEnabled: Boolean = true,
    val directoryCategoryPolicy: String = DirectoryCategoryPolicy.THEME_ONLY.name,
    val assistantAuthorityTier: String = AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS.name,
    val assistantWorkMode: String = AssistantWorkMode.WORK.name,
    val skipOutboundPreview: Boolean = false
)

/**
 * Room + 应用私有 SharedPreferences + KeyStoreVault 的持久化适配：
 * - SharedPreferences 仅保存 Provider 端点元数据、档位、预演模式、预算限额与计数，绝不保存 API Key 明文；
 * - 所有 SharedPreferences 读写严格在 Dispatchers.IO 内执行，避免主线程 StrictMode 磁盘读写违规；
 * - API Key 通过 KeyStoreVault 加解密（读出的 CharArray 由调用方用完清零）；
 * - 外发审计落 Room outbound_audit_logs；首次 3 次预演计数持久化到配置中。
 */
class RoomAiStateStore(
    @ApplicationContext private val context: Context,
    private val db: InSituDatabase,
    private val keyStoreVault: KeyStoreVault
) : AiStateStore {

    private val prefs: SharedPreferences
        get() = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val mutex = Mutex()
    @Volatile
    private var cached: PersistedAiConfig? = null

    override suspend fun loadConfig(): AiRuntimeConfig {
        val persisted = loadPersisted()
        return AiRuntimeConfig(
            activeProvider = persisted.activeProvider?.toDomain(),
            providers = persisted.providers.map { it.toDomain() },
            paused = persisted.paused,
            autoTier = runCatching { AiAutoTier.valueOf(persisted.autoTier) }
                .getOrDefault(AiAutoTier.CONSERVATIVE_AUTO),
            previewMode = runCatching { OutboundPreviewMode.valueOf(persisted.previewMode) }
                .getOrDefault(OutboundPreviewMode.FIRST_THREE),
            userGlobalLocalOnly = persisted.userGlobalLocalOnly,
            dailyBudgetTokens = persisted.dailyBudgetTokens,
            monthlyBudgetTokens = persisted.monthlyBudgetTokens,
            previewQuota = persisted.previewQuota,
            confirmedOutboundCount = persisted.confirmedOutboundCount,
            pausedProviderIds = persisted.pausedProviderIds.toSet(),
            directoryCategoryPolicy = runCatching { DirectoryCategoryPolicy.valueOf(persisted.directoryCategoryPolicy) }
                .getOrDefault(DirectoryCategoryPolicy.THEME_ONLY),
            assistantAuthorityTier = runCatching { AssistantAuthorityTier.valueOf(persisted.assistantAuthorityTier) }
                .getOrDefault(AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS),
            assistantWorkMode = runCatching { AssistantWorkMode.valueOf(persisted.assistantWorkMode) }
                .getOrDefault(AssistantWorkMode.WORK),
            skipOutboundPreview = persisted.skipOutboundPreview
        )
    }

    override suspend fun saveConfig(config: AiRuntimeConfig) {
        updatePersisted { current ->
            current.copy(
                activeProvider = config.activeProvider?.toPersisted(),
                providers = config.providers.map { it.toPersisted() },
                paused = config.paused,
                autoTier = config.autoTier.wire,
                previewMode = config.previewMode.wire,
                userGlobalLocalOnly = config.userGlobalLocalOnly,
                dailyBudgetTokens = config.dailyBudgetTokens,
                monthlyBudgetTokens = config.monthlyBudgetTokens,
                previewQuota = config.previewQuota,
                confirmedOutboundCount = config.confirmedOutboundCount,
                pausedProviderIds = config.pausedProviderIds.toList(),
                directoryCategoryPolicy = config.directoryCategoryPolicy.name,
                assistantAuthorityTier = config.assistantAuthorityTier.name,
                assistantWorkMode = config.assistantWorkMode.name,
                skipOutboundPreview = config.skipOutboundPreview
            )
        }
    }

    override suspend fun readApiKey(providerId: String): CharArray? = withContext(Dispatchers.IO) {
        if (providerId.isBlank()) return@withContext null
        when (val result = keyStoreVault.readProviderKey(providerId)) {
            is SecretReadResult.Found -> result.keyPlaintext
            SecretReadResult.Missing -> null
            is SecretReadResult.NeedsReentry -> {
                InSituDiagLog.warn(InSituDiagLog.TAG_APP, "api key needs reentry: providerId=$providerId, reason=${result.reason}")
                null
            }
        }
    }

    override suspend fun saveApiKey(providerId: String, key: CharArray) {
        withContext(Dispatchers.IO) {
            if (providerId.isBlank()) {
                key.fill('\u0000')
                return@withContext
            }
            val saved = keyStoreVault.saveProviderKey(providerId, key)
            if (!saved) {
                InSituDiagLog.warn(InSituDiagLog.TAG_APP, "byok key store failed: providerId=$providerId")
            }
        }
    }

    override suspend fun appendAudit(entry: OutboundAuditEntry) {
        withContext(Dispatchers.IO) {
            runCatching { db.outboundAuditDao().insert(entry.toEntity()) }
                .onFailure { InSituDiagLog.warn(InSituDiagLog.TAG_APP, "append outbound audit failed") }
        }
    }

    override suspend fun recentAudits(limit: Int): List<OutboundAuditEntry> = withContext(Dispatchers.IO) {
        val safeLimit = limit.coerceAtLeast(0)
        if (safeLimit == 0) return@withContext emptyList()
        runCatching { db.outboundAuditDao().listRecent(safeLimit, 0).map { it.toDomain() } }
            .getOrDefault(emptyList())
    }

    override suspend fun confirmedOutboundCount(providerId: String): Int =
        loadPersisted().confirmedCounts[providerId] ?: 0

    override suspend fun setConfirmedOutboundCount(providerId: String, count: Int) {
        updatePersisted { current ->
            val nextCounts = current.confirmedCounts + (providerId to count.coerceAtLeast(0))
            val nextConfigCount = if (current.activeProvider?.id == providerId) {
                count.coerceAtLeast(0)
            } else {
                current.confirmedOutboundCount
            }
            current.copy(confirmedCounts = nextCounts, confirmedOutboundCount = nextConfigCount)
        }
    }

    suspend fun loadAppPrefs(): AiAppPrefs = loadPersisted().let {
        AiAppPrefs(
            onboardingCompleted = it.onboardingCompleted,
            byokSkippedLocalOnly = it.byokSkippedLocalOnly,
            desensitizeEnabled = it.desensitizeEnabled
        )
    }

    suspend fun setOnboardingCompleted(completed: Boolean) {
        updatePersisted { it.copy(onboardingCompleted = completed) }
    }

    suspend fun setByokSkippedLocalOnly(skipped: Boolean) {
        updatePersisted { it.copy(byokSkippedLocalOnly = skipped) }
    }

    suspend fun setDesensitizeEnabled(enabled: Boolean) {
        updatePersisted { it.copy(desensitizeEnabled = enabled) }
    }

    private suspend fun loadPersisted(): PersistedAiConfig = withContext(Dispatchers.IO) {
        mutex.withLock {
            cached ?: readPrefsLocked().also { cached = it }
        }
    }

    private suspend fun updatePersisted(transform: (PersistedAiConfig) -> PersistedAiConfig) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val current = cached ?: readPrefsLocked()
                val next = transform(current)
                writePrefsLocked(next)
                cached = next
            }
        }
    }

    private fun readPrefsLocked(): PersistedAiConfig {
        val raw = prefs.getString(KEY_CONFIG_JSON, null) ?: return PersistedAiConfig()
        return runCatching {
            json.decodeFromString<PersistedAiConfig>(raw)
        }.onFailure {
            InSituDiagLog.warn(InSituDiagLog.TAG_APP, "ai config prefs unreadable, using defaults", it)
        }.getOrDefault(PersistedAiConfig())
    }

    private fun writePrefsLocked(config: PersistedAiConfig) {
        val committed = runCatching {
            prefs.edit().putString(KEY_CONFIG_JSON, json.encodeToString(config)).commit()
        }.onFailure {
            InSituDiagLog.warn(InSituDiagLog.TAG_APP, "ai config prefs write failed", it)
        }.getOrDefault(false)
        if (!committed) {
            InSituDiagLog.warn(InSituDiagLog.TAG_APP, "ai config prefs commit returned false")
        }
    }

    private fun PersistedProvider.toDomain(): AiProviderConfig = AiProviderConfig(
        id = id,
        displayName = displayName,
        baseUrl = baseUrl,
        model = model,
        purposeRole = AiRole.entries.firstOrNull { it.wire == purposeRole || it.name == purposeRole }
            ?: AiRole.CHAT,
        isLocalPrivate = isLocalPrivate,
        timeoutSeconds = timeoutSeconds,
        inputCostMicrosPerMillion = inputCostMicrosPerMillion,
        outputCostMicrosPerMillion = outputCostMicrosPerMillion
    )

    private fun AiProviderConfig.toPersisted(): PersistedProvider = PersistedProvider(
        id = id,
        displayName = displayName,
        baseUrl = baseUrl,
        model = model,
        purposeRole = purposeRole.wire,
        isLocalPrivate = isLocalPrivate,
        timeoutSeconds = timeoutSeconds,
        inputCostMicrosPerMillion = inputCostMicrosPerMillion,
        outputCostMicrosPerMillion = outputCostMicrosPerMillion
    )

    private fun OutboundAuditEntry.toEntity(): OutboundAuditLogEntity = OutboundAuditLogEntity(
        auditId = auditId,
        createdAtMs = createdAtMs,
        targetKind = targetKind,
        host = host,
        providerId = providerId,
        providerName = providerName,
        model = model,
        role = role,
        purpose = purpose,
        relatedFileId = null,
        convId = null,
        payloadChars = payloadChars,
        estTokens = estTokens,
        actualTokens = actualTokens,
        isEstimated = actualTokens == null,
        desensitizeCountsJson = runCatching { json.encodeToString(desensitizeCounts) }.getOrDefault("{}"),
        privacyDecision = privacyDecision,
        matchedRuleIdsJson = runCatching { json.encodeToString(matchedRuleIds) }.getOrDefault("[]"),
        httpStatus = httpStatus,
        errorType = errorType,
        latencyMs = latencyMs,
        cacheHit = false,
        result = result,
        retryCount = retryCount
    )

    private fun OutboundAuditLogEntity.toDomain(): OutboundAuditEntry = OutboundAuditEntry(
        auditId = auditId,
        createdAtMs = createdAtMs,
        targetKind = targetKind,
        host = host,
        providerId = providerId,
        providerName = providerName,
        model = model.orEmpty(),
        role = role,
        purpose = purpose,
        privacyDecision = privacyDecision,
        result = result,
        payloadChars = payloadChars,
        estTokens = estTokens,
        actualTokens = actualTokens,
        desensitizeCounts = runCatching {
            json.decodeFromString<Map<String, Int>>(desensitizeCountsJson)
        }.getOrDefault(emptyMap()),
        matchedRuleIds = runCatching {
            json.decodeFromString<List<String>>(matchedRuleIdsJson)
        }.getOrDefault(emptyList()),
        httpStatus = httpStatus,
        errorType = errorType,
        retryCount = retryCount,
        latencyMs = latencyMs
    )

    companion object {
        const val PREFS_NAME: String = "insitu_ai_state"
        private const val KEY_CONFIG_JSON: String = "ai_config_json"
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}
