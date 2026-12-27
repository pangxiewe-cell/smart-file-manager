package me.insitu.files.feature.chat

import me.insitu.files.core.domain.exec.PendingActionCreateRequest
import me.insitu.files.core.domain.exec.PendingActionPreview
import me.insitu.files.core.ui.component.CitationFileUi
import me.insitu.files.core.ui.component.GroundedAnswerUi
import me.insitu.files.core.ui.component.WorkingSetChipUi

enum class ChatPageState {
    S1_EMPTY_FIRST_RUN,
    S2_DEGRADED,
    S3_LOCAL_ONLY,
    S4_LOADING,
    S5_PARTIAL_ERROR,
    S6_READY
}

enum class ChatLoadingKind {
    LOCAL_SEARCH,
    MODEL_WAIT
}

enum class ChatFailureKind {
    AUTH_REJECTED,
    RATE_LIMITED,
    NETWORK_OFFLINE,
    TIMEOUT,
    PERMISSION_LIMITED,
    UNKNOWN
}

data class ConversationSummaryUi(
    val id: String,
    val title: String,
    val updatedAtMs: Long = 0L,
    val messageCount: Int = 0
)

sealed interface ChatMessageUi {
    val id: String
    val timestampMs: Long

    data class User(
        override val id: String,
        val text: String,
        override val timestampMs: Long = 0L
    ) : ChatMessageUi

    data class Assistant(
        override val id: String,
        val answer: GroundedAnswerUi,
        override val timestampMs: Long = 0L
    ) : ChatMessageUi

    data class PendingProposal(
        override val id: String,
        val preview: PendingActionPreview? = null,
        val request: PendingActionCreateRequest? = null,
        override val timestampMs: Long = 0L
    ) : ChatMessageUi

    data class SensitiveBlock(
        override val id: String,
        val files: List<CitationFileUi> = emptyList(),
        val ruleIds: List<String> = emptyList(),
        val reason: String? = null,
        override val timestampMs: Long = 0L
    ) : ChatMessageUi

    data class Clarification(
        override val id: String,
        val candidates: List<CitationFileUi>,
        val prompt: String? = null,
        override val timestampMs: Long = 0L
    ) : ChatMessageUi

    data class Failure(
        override val id: String,
        val kind: ChatFailureKind,
        val canRetry: Boolean = true,
        override val timestampMs: Long = 0L,
        val errorDetail: String? = null
    ) : ChatMessageUi
}

enum class ChatWorkModeUi {
    CHAT,
    WORK
}

enum class AssistantTierUi {
    L1_READ_ONLY,
    L2_LOGICAL_AUTONOMOUS,
    L3_FULL_ACCESS_AUTO_CONFIRM
}

data class AttachmentCandidateUi(
    val fileId: String,
    val displayName: String,
    val physicalPath: String,
    val sizeBytes: Long
)

data class AgentStepUi(
    val index: Int,
    val label: String,
    val summary: String,
    val ok: Boolean
)

data class ChatUiState(
    val pageState: ChatPageState = ChatPageState.S1_EMPTY_FIRST_RUN,
    val messages: List<ChatMessageUi> = emptyList(),
    val conversations: List<ConversationSummaryUi> = emptyList(),
    val currentConversationId: String? = null,
    val currentConversationTitle: String? = null,
    val workingSet: List<WorkingSetChipUi> = emptyList(),
    val referenceEcho: String? = null,
    val isReferenceAmbiguous: Boolean = false,
    val localOnly: Boolean = false,
    val hasApiKey: Boolean = false,
    val isOffline: Boolean = false,
    val isAiPaused: Boolean = false,
    val isBudgetExhausted: Boolean = false,
    val lastTurnInputTokens: Int = 0,
    val lastTurnOutputTokens: Int = 0,
    val lastTurnCostMicros: Long? = null,
    val isLastTurnEstimated: Boolean = true,
    val isSending: Boolean = false,
    val loadingKind: ChatLoadingKind = ChatLoadingKind.LOCAL_SEARCH,
    val loadingModelName: String? = null,
    val loadingEstimatedTokens: Int? = null,
    val indexedCount: Int = 0,
    val hasDegradedPermission: Boolean = false,
    val degradedMessage: String? = null,
    val partialErrorCount: Int = 0,
    val partialErrorSummary: String? = null,
    val activePendingPreview: PendingActionPreview? = null,
    val workMode: ChatWorkModeUi = ChatWorkModeUi.WORK,
    val authorityTier: AssistantTierUi = AssistantTierUi.L2_LOGICAL_AUTONOMOUS,
    val activeSteps: List<AgentStepUi> = emptyList(),
    val attachmentPickerVisible: Boolean = false,
    val attachmentSearchQuery: String = "",
    val attachmentCandidates: List<AttachmentCandidateUi> = emptyList(),
    val preferenceCount: Int = 0
)

data class ChatActions(
    val onSendMessage: (String) -> Unit = {},
    val onCancelRequest: () -> Unit = {},
    val onLocalOnlyChange: (Boolean) -> Unit = {},
    val onNewConversation: () -> Unit = {},
    val onSelectConversation: (String) -> Unit = {},
    val onOpenHistory: () -> Unit = {},
    val onRemoveWorkingSetItem: (String) -> Unit = {},
    val onClearWorkingSet: () -> Unit = {},
    val onWorkingSetItemClick: (String) -> Unit = {},
    val onCitationClick: (String) -> Unit = {},
    val onPreviewPendingAction: (PendingActionPreview) -> Unit = {},
    val onRequestPendingPreview: (PendingActionCreateRequest) -> Unit = {},
    val onConfirmPendingAction: (String) -> Unit = {},
    val onCancelPendingAction: (String) -> Unit = {},
    val onDismissPendingPreview: () -> Unit = {},
    val onRetryLast: () -> Unit = {},
    val onUseLocalSearch: () -> Unit = {},
    val onRelaxQuery: (String) -> Unit = {},
    val onSelectCandidate: (String) -> Unit = {},
    val onOpenGovern: () -> Unit = {},
    val onOpenPermissionGuide: () -> Unit = {},
    val onStartLocalScan: () -> Unit = {},
    val onAddAttachment: () -> Unit = {},
    val onWorkModeChange: (ChatWorkModeUi) -> Unit = {},
    val onAuthorityTierChange: (AssistantTierUi) -> Unit = {},
    val onDismissAttachmentPicker: () -> Unit = {},
    val onSelectAttachmentFile: (String) -> Unit = {},
    val onAttachmentSearchChange: (String) -> Unit = {}
)
