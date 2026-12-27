package me.insitu.files.core.ai

import kotlinx.serialization.Serializable

/** 目录类分类策略：仅按主题归类 / 允许按来源与应用目录归类。 */
@Serializable
enum class DirectoryCategoryPolicy {
    THEME_ONLY,
    ALLOW_ALL_SOURCES
}

/** 助手权限档位：L1 仅只读 / L2 逻辑自治 / L3 全权限自动确认。 */
@Serializable
enum class AssistantAuthorityTier {
    L1_READ_ONLY,
    L2_LOGICAL_AUTONOMOUS,
    L3_FULL_ACCESS_AUTO_CONFIRM
}

/** 助手工作模式：轻量对话 / 多步执行工作。 */
@Serializable
enum class AssistantWorkMode {
    CHAT,
    WORK
}

/** AI 自动标注档位：保守自动 / 积极 / 仅手动。 */
enum class AiAutoTier(val wire: String) {
    CONSERVATIVE_AUTO("CONSERVATIVE_AUTO"),
    ACTIVE("ACTIVE"),
    MANUAL_ONLY("MANUAL_ONLY")
}

/** D5 外发预演模式：首次 3 次 / 每次 / 关闭。 */
enum class OutboundPreviewMode(val wire: String) {
    FIRST_THREE("FIRST_THREE"),
    ALWAYS("ALWAYS"),
    OFF("OFF")
}

/**
 * 运行期 AI 配置（持久化由 AiStateStore 负责）。
 * 仅保存端点元数据、开关、档位与预算上限，不保存任何 API Key 明文。
 */
data class AiRuntimeConfig(
    val activeProvider: AiProviderConfig? = null,
    val providers: List<AiProviderConfig> = emptyList(),
    val paused: Boolean = false,
    val autoTier: AiAutoTier = AiAutoTier.CONSERVATIVE_AUTO,
    val previewMode: OutboundPreviewMode = OutboundPreviewMode.FIRST_THREE,
    val userGlobalLocalOnly: Boolean = false,
    val dailyBudgetTokens: Long = DEFAULT_DAILY_BUDGET_TOKENS,
    val monthlyBudgetTokens: Long = DEFAULT_MONTHLY_BUDGET_TOKENS,
    val previewQuota: Int = DEFAULT_PREVIEW_QUOTA,
    val confirmedOutboundCount: Int = 0,
    val pausedProviderIds: Set<String> = emptySet(),
    val directoryCategoryPolicy: DirectoryCategoryPolicy = DirectoryCategoryPolicy.THEME_ONLY,
    val assistantAuthorityTier: AssistantAuthorityTier = AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS,
    val assistantWorkMode: AssistantWorkMode = AssistantWorkMode.WORK,
    val skipOutboundPreview: Boolean = false
) {
    fun resolveProvider(providerId: String?): AiProviderConfig? {
        if (providerId.isNullOrBlank()) return activeProvider
        return providers.firstOrNull { it.id == providerId }
            ?: activeProvider?.takeIf { it.id == providerId }
    }

    companion object {
        const val DEFAULT_DAILY_BUDGET_TOKENS: Long = 100_000L
        const val DEFAULT_MONTHLY_BUDGET_TOKENS: Long = 2_000_000L
        const val DEFAULT_PREVIEW_QUOTA: Int = 3
    }
}

/**
 * 面向治理中心的外发审计摘要。只含元数据与统计，绝不含提示词正文、原值映射或 API Key。
 */
data class OutboundAuditEntry(
    val auditId: String,
    val createdAtMs: Long,
    val targetKind: String,
    val host: String?,
    val providerId: String?,
    val providerName: String?,
    val model: String,
    val role: String,
    val purpose: String,
    val privacyDecision: String,
    val result: String,
    val payloadChars: Int,
    val estTokens: Int,
    val actualTokens: Int?,
    val desensitizeCounts: Map<String, Int>,
    val matchedRuleIds: List<String> = emptyList(),
    val httpStatus: Int? = null,
    val errorType: String? = null,
    val retryCount: Int = 0,
    val latencyMs: Long = 0L
)

/**
 * D5 外发预演载荷：actualRequestBodyJson 与实际 HTTP Body 逐字节一致（同一 ByteArray 发送）。
 */
data class OutboundPreviewPayload(
    val previewToken: String,
    val previewIndex: Int,
    val previewQuota: Int,
    val mode: OutboundPreviewMode,
    val providerId: String,
    val providerName: String,
    val model: String,
    val targetHost: String,
    val redactedMessages: List<String>,
    val originalMessagesLocalOnly: List<String>,
    val actualRequestBodyJson: String,
    val requestBodySha256: String,
    val desensitizeCounts: Map<String, Int>,
    val estimatedInputTokens: Int,
    val estimatedMaxTokens: Int,
    val estimatedCostMicros: Long?,
    val createdAtMs: Long,
    val expiresAtMs: Long
)

/**
 * :core-ai 对持久化层的回调接口。TASK-08C 在 :app 侧对接 Room 与 KeyStoreVault；
 * 单测使用 InMemoryAiStateStore。API Key 仅以 CharArray 传递且不落日志。
 */
interface AiStateStore {
    suspend fun loadConfig(): AiRuntimeConfig = AiRuntimeConfig()
    suspend fun saveConfig(config: AiRuntimeConfig) {}
    suspend fun readApiKey(providerId: String): CharArray? = null
    suspend fun saveApiKey(providerId: String, key: CharArray) {}
    suspend fun appendAudit(entry: OutboundAuditEntry) {}
    suspend fun recentAudits(limit: Int = 50): List<OutboundAuditEntry> = emptyList()
    suspend fun confirmedOutboundCount(providerId: String): Int = 0
    suspend fun setConfirmedOutboundCount(providerId: String, count: Int) {}
}

/** 纯 JVM 内存实现，供单测与本地无持久化场景使用。 */
class InMemoryAiStateStore(initialConfig: AiRuntimeConfig = AiRuntimeConfig()) : AiStateStore {
    private val lock = Any()
    private var config: AiRuntimeConfig = initialConfig
    private val keys = HashMap<String, CharArray>()
    private val audits = ArrayList<OutboundAuditEntry>()
    private val outboundCounts = HashMap<String, Int>()

    override suspend fun loadConfig(): AiRuntimeConfig = synchronized(lock) { config }

    override suspend fun saveConfig(config: AiRuntimeConfig) {
        synchronized(lock) { this.config = config }
    }

    override suspend fun readApiKey(providerId: String): CharArray? =
        synchronized(lock) { keys[providerId]?.copyOf() }

    override suspend fun saveApiKey(providerId: String, key: CharArray) {
        synchronized(lock) { keys[providerId] = key.copyOf() }
    }

    override suspend fun appendAudit(entry: OutboundAuditEntry) {
        synchronized(lock) {
            audits.add(entry)
            while (audits.size > 200) audits.removeAt(0)
        }
    }

    override suspend fun recentAudits(limit: Int): List<OutboundAuditEntry> = synchronized(lock) {
        val safeLimit = limit.coerceAtLeast(0)
        if (safeLimit == 0) emptyList() else audits.takeLast(safeLimit).reversed()
    }

    override suspend fun confirmedOutboundCount(providerId: String): Int =
        synchronized(lock) { outboundCounts[providerId] ?: 0 }

    override suspend fun setConfirmedOutboundCount(providerId: String, count: Int) {
        synchronized(lock) { outboundCounts[providerId] = count }
    }
}
