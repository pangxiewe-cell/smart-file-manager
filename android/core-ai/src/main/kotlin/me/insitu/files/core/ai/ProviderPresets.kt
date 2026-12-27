package me.insitu.files.core.ai

import me.insitu.files.core.domain.model.AiRole

/**
 * BYOK Provider 配置。只描述端点与模型，绝不包含 API Key 字段；
 * 密钥由 KeyStoreVault / AiStateStore 在运行时注入，且永不写入日志与异常文本。
 */
data class AiProviderConfig(
    val id: String,
    val displayName: String,
    val baseUrl: String,
    val model: String,
    val purposeRole: AiRole = AiRole.CHAT,
    val isLocalPrivate: Boolean = false,
    val timeoutSeconds: Int = 60,
    val inputCostMicrosPerMillion: Long? = null,
    val outputCostMicrosPerMillion: Long? = null
) {
    /** OpenAI 兼容聊天补全端点：baseUrl 已包含 /v1、/api/v3 等版本前缀。 */
    val chatCompletionsUrl: String
        get() = baseUrl.trim().trimEnd('/') + "/chat/completions"
}

/**
 * 7 大 OpenAI 兼容预设模板。全部为公开端点与模型 ID，0 硬编码真实密钥。
 */
object ProviderPresets {

    const val CUSTOM_ID: String = "custom"
    const val OLLAMA_LOCAL_ID: String = "ollama_local"

    val DEEPSEEK: AiProviderConfig = AiProviderConfig(
        id = "deepseek",
        displayName = "DeepSeek",
        baseUrl = "https://api.deepseek.com/v1",
        model = "deepseek-chat",
        purposeRole = AiRole.CHAT,
        isLocalPrivate = false,
        timeoutSeconds = 60
    )

    val VOLCENGINE_ARK: AiProviderConfig = AiProviderConfig(
        id = "volcengine_ark",
        displayName = "火山方舟 / Volcengine Ark",
        baseUrl = "https://ark.cn-beijing.volces.com/api/v3",
        model = "doubao-1-5-pro-32k-250115",
        purposeRole = AiRole.CHAT,
        isLocalPrivate = false,
        timeoutSeconds = 60
    )

    val SILICONFLOW: AiProviderConfig = AiProviderConfig(
        id = "siliconflow",
        displayName = "硅基流动 / SiliconFlow",
        baseUrl = "https://api.siliconflow.cn/v1",
        model = "Qwen/Qwen2.5-7B-Instruct",
        purposeRole = AiRole.CHAT,
        isLocalPrivate = false,
        timeoutSeconds = 60
    )

    val OPENROUTER: AiProviderConfig = AiProviderConfig(
        id = "openrouter",
        displayName = "OpenRouter",
        baseUrl = "https://openrouter.ai/api/v1",
        model = "openai/gpt-4o-mini",
        purposeRole = AiRole.CHAT,
        isLocalPrivate = false,
        timeoutSeconds = 60
    )

    val GEMINI_OPENAI: AiProviderConfig = AiProviderConfig(
        id = "gemini_openai",
        displayName = "Gemini (OpenAI 兼容)",
        baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
        model = "gemini-2.0-flash",
        purposeRole = AiRole.CHAT,
        isLocalPrivate = false,
        timeoutSeconds = 60
    )

    val OLLAMA_LOCAL: AiProviderConfig = AiProviderConfig(
        id = OLLAMA_LOCAL_ID,
        displayName = "Ollama 本地端点",
        baseUrl = "http://127.0.0.1:11434/v1",
        model = "qwen2.5:7b",
        purposeRole = AiRole.CHAT,
        isLocalPrivate = true,
        timeoutSeconds = 120
    )

    val CUSTOM: AiProviderConfig = AiProviderConfig(
        id = CUSTOM_ID,
        displayName = "自定义 / Custom",
        baseUrl = "",
        model = "",
        purposeRole = AiRole.CHAT,
        isLocalPrivate = false,
        timeoutSeconds = 60
    )

    val ALL: List<AiProviderConfig> = listOf(
        DEEPSEEK,
        VOLCENGINE_ARK,
        SILICONFLOW,
        OPENROUTER,
        GEMINI_OPENAI,
        OLLAMA_LOCAL,
        CUSTOM
    )

    fun all(): List<AiProviderConfig> = ALL

    fun byId(id: String): AiProviderConfig? = ALL.firstOrNull { it.id == id }
}
