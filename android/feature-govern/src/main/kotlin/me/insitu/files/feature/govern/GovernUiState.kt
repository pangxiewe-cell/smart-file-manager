package me.insitu.files.feature.govern

enum class DiagLevel {
    INFO,
    WARN,
    ERROR
}

enum class DiagFilter {
    ALL,
    ERRORS,
    SCAN,
    SHARE,
    DB
}

data class DiagLogItemUi(
    val id: String = "",
    val timestampMs: Long = 0L,
    val level: DiagLevel = DiagLevel.INFO,
    val tag: String = "",
    val message: String = "",
    val detail: String? = null
)

data class DiagHealthSnapshot(
    val dbFtsReady: Boolean = false,
    val l0InboxPath: String = "",
    val l0InboxWritable: Boolean = false,
    val hasAllFilesAccess: Boolean = false,
    val scanSourceCount: Int = 0,
    val indexedFileCount: Int = 0,
    val lastScanSummary: String? = null,
    val errorCount: Int = 0,
    val lastCheckedAtMs: Long? = null
)

enum class ByokTier {
    CONSERVATIVE_AUTO,
    ACTIVE,
    MANUAL_ONLY
}

enum class OutboundPreviewSetting {
    FIRST_THREE,
    ALWAYS,
    OFF
}

enum class OutboundAuditStatusUi {
    BLOCKED,
    BUDGET_BLOCKED,
    CANCELLED,
    SUCCESS
}

enum class OutboundAuditFilterUi {
    ALL,
    INTERCEPTED_OR_BUDGET,
    CANCELLED,
    SUCCESS
}

enum class ByokTestStatus {
    IDLE,
    TESTING,
    SUCCESS,
    AUTH_FAILED,
    NETWORK_FAILED,
    INVALID_CONFIG
}

data class ByokProviderSummaryUi(
    val presetId: String = "",
    val displayName: String = "",
    val model: String = "",
    val baseUrl: String = "",
    val hasApiKey: Boolean = false,
    val isActive: Boolean = false,
    val isLocalEndpoint: Boolean = false
)

/** Draft passed only in memory from the secure Key dialog to the host; never persisted by UI. */
data class ByokConfigDraft(
    val presetId: String = "deepseek",
    val baseUrl: String = "",
    val model: String = "",
    val apiKey: String = ""
)

/** Outbound audit record summary. Never carries raw sensitive values or API keys. */
data class OutboundAuditItemUi(
    val id: String = "",
    val timestampMs: Long = 0L,
    val providerName: String = "",
    val host: String = "",
    val model: String = "",
    val purpose: String = "",
    val status: OutboundAuditStatusUi = OutboundAuditStatusUi.SUCCESS,
    val tokens: Int = 0,
    val matchedRuleIds: List<String> = emptyList()
)

enum class DirectoryPolicyUi {
    THEME_ONLY,
    ALLOW_ALL_SOURCES
}

enum class GovernAuthorityTierUi {
    L1_READ_ONLY,
    L2_LOGICAL_AUTONOMOUS,
    L3_FULL_ACCESS_AUTO_CONFIRM
}

data class UserPreferenceUi(
    val prefId: String,
    val kind: String,
    val keyTopic: String,
    val ruleText: String,
    val targetCategoryPath: String = ""
)

data class GovernUiState(
    val health: DiagHealthSnapshot = DiagHealthSnapshot(),
    val logs: List<DiagLogItemUi> = emptyList(),
    val selectedFilter: DiagFilter = DiagFilter.ALL,
    val isChecking: Boolean = false,
    val byokProviders: List<ByokProviderSummaryUi> = emptyList(),
    val activePresetId: String = "",
    val hasByokKey: Boolean = false,
    val byokSkippedLocalOnly: Boolean = true,
    val byokTestStatus: ByokTestStatus = ByokTestStatus.IDLE,
    val byokTestMessage: String? = null,
    val dailyTokenLimit: Long = 100_000L,
    val monthlyTokenLimit: Long = 2_000_000L,
    val todayUsedTokens: Long = 0L,
    val monthUsedTokens: Long = 0L,
    val byokTier: ByokTier = ByokTier.CONSERVATIVE_AUTO,
    val aiPaused: Boolean = false,
    val privacyDesensitizeEnabled: Boolean = true,
    val privacyDirRuleCount: Int = 0,
    val privacyNameRuleCount: Int = 0,
    val privacyContentRuleCount: Int = 0,
    val outboundPreviewSetting: OutboundPreviewSetting = OutboundPreviewSetting.FIRST_THREE,
    val outboundPreviewCompletedCount: Int = 0,
    val outboundAudits: List<OutboundAuditItemUi> = emptyList(),
    val auditFilter: OutboundAuditFilterUi = OutboundAuditFilterUi.ALL,
    val detectedBrandId: String = "",
    val androidVersionLabel: String = "",
    val isScanning: Boolean = false,
    val scanScannedCount: Int = 0,
    val scanTotalEstimate: Int = 0,
    val scanStageText: String = "",
    val directoryPolicy: DirectoryPolicyUi = DirectoryPolicyUi.THEME_ONLY,
    val authorityTier: GovernAuthorityTierUi = GovernAuthorityTierUi.L2_LOGICAL_AUTONOMOUS,
    val skipOutboundPreview: Boolean = false,
    val userPreferences: List<UserPreferenceUi> = emptyList()
)

open class GovernActions {
    open fun onRunSelfCheck() {}
    open fun onRefreshLogs() {}
    open fun onCopyReport() {}
    open fun onShareLogFile() {}
    open fun onClearLogs() {}
    open fun onFilterChange(filter: DiagFilter) {}
    open fun onRequestAllFilesPermission() {}

    open fun onSaveByokConfig(draft: ByokConfigDraft) {}
    open fun onTestByokConnection(draft: ByokConfigDraft) {}
    open fun onSkipByokConfig() {}
    open fun onTierChange(tier: ByokTier) {}
    open fun onAiPausedChange(paused: Boolean) {}
    open fun onPreviewModeChange(setting: OutboundPreviewSetting) {}
    open fun onDesensitizeChange(enabled: Boolean) {}
    open fun onAuditFilterChange(filter: OutboundAuditFilterUi) {}
    open fun onSecureWindowRequired(secure: Boolean) {}
    open fun onOpenAllFilesSettings() {
        onRequestAllFilesPermission()
    }
    open fun onOpenAppListPermissionSettings() {}
    open fun onOpenBatterySettings() {}
    open fun onOpenBackgroundSelfCheck() {
        onRunSelfCheck()
    }
    open fun onDeepRescan() {
        onRunSelfCheck()
    }
    open fun onCancelScan() {}
    open fun onCopyDiagnosticLogs() {
        onCopyReport()
    }

    open fun onDirectoryPolicyChange(policy: DirectoryPolicyUi) {}
    open fun onAuthorityTierChange(tier: GovernAuthorityTierUi) {}
    open fun onSkipOutboundPreviewChange(skip: Boolean) {}
    open fun onDeleteUserPreference(prefId: String) {}
}
