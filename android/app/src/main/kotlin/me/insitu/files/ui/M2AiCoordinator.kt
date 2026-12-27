package me.insitu.files.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import me.insitu.files.R
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.insitu.files.core.ai.AgentHarness
import me.insitu.files.core.ai.AgentHarnessEvent
import me.insitu.files.core.ai.AiAutoTier
import me.insitu.files.core.ai.AiGatewayImpl
import me.insitu.files.core.ai.AiRuntimeConfig
import me.insitu.files.core.ai.AiStateStore
import me.insitu.files.core.ai.AssistantAuthorityTier
import me.insitu.files.core.ai.AssistantWorkMode
import me.insitu.files.core.ai.DirectoryCategoryPolicy
import me.insitu.files.core.ai.InSituChatOrchestrator
import me.insitu.files.core.ai.OutboundAuditEntry
import me.insitu.files.core.ai.OutboundPreviewPayload
import me.insitu.files.core.ai.ProviderPresets
import me.insitu.files.core.data.db.InSituDatabase
import me.insitu.files.core.data.db.entities.ConversationEntity
import me.insitu.files.core.data.db.entities.TokenUsageLedgerEntity
import me.insitu.files.core.data.db.entities.MessageEntity
import me.insitu.files.core.data.diag.InSituDiagLog
import me.insitu.files.core.domain.ai.AiMessage
import me.insitu.files.core.domain.ai.AiResult
import me.insitu.files.core.domain.ai.FilePrivacyContext
import me.insitu.files.core.domain.budget.BudgetLedger
import me.insitu.files.core.domain.chat.ChatStreamEvent
import me.insitu.files.core.domain.chat.ChatTurnRequest
import me.insitu.files.core.domain.chat.CitationValidator
import me.insitu.files.core.domain.chat.RuleBasedLocalQueryParser
import me.insitu.files.core.domain.model.WorkingSetItem
import me.insitu.files.core.domain.chat.WorkingSetSnapshot
import me.insitu.files.core.domain.exec.PendingActionCreateRequest
import me.insitu.files.core.domain.exec.PendingActionPreview
import me.insitu.files.core.domain.exec.SafeFileExecutor
import me.insitu.files.core.domain.privacy.PrivacyFirewall
import me.insitu.files.core.ui.component.CitationFileUi
import me.insitu.files.core.ui.component.GroundedAnswerUi
import me.insitu.files.core.ui.component.OnboardingGuideSection
import me.insitu.files.core.ui.component.OutboundPreviewUi
import me.insitu.files.core.ui.component.OutboundPurposeUi
import me.insitu.files.core.ui.component.OutboundTargetKind
import me.insitu.files.core.ui.component.WorkingSetChipUi
import me.insitu.files.core.ui.component.toCitationFileUi
import me.insitu.files.di.AppAgentSkillExecutor
import me.insitu.files.di.RoomAiStateStore
import me.insitu.files.di.RoomCustomCategoryService
import me.insitu.files.feature.chat.AgentStepUi
import me.insitu.files.feature.chat.AssistantTierUi
import me.insitu.files.feature.chat.AttachmentCandidateUi
import me.insitu.files.feature.chat.ChatActions
import me.insitu.files.feature.chat.ChatFailureKind
import me.insitu.files.feature.chat.ChatLoadingKind
import me.insitu.files.feature.chat.ChatMessageUi
import me.insitu.files.feature.chat.ChatPageState
import me.insitu.files.feature.chat.ChatUiState
import me.insitu.files.feature.chat.ChatWorkModeUi
import me.insitu.files.feature.chat.ConversationSummaryUi
import me.insitu.files.feature.govern.ByokConfigDraft
import me.insitu.files.feature.govern.ByokProviderSummaryUi
import me.insitu.files.feature.govern.ByokTestStatus
import me.insitu.files.feature.govern.ByokTier
import me.insitu.files.feature.govern.DiagFilter
import me.insitu.files.feature.govern.DirectoryPolicyUi
import me.insitu.files.feature.govern.GovernActions
import me.insitu.files.feature.govern.GovernAuthorityTierUi
import me.insitu.files.feature.govern.GovernUiState
import me.insitu.files.feature.govern.OutboundAuditFilterUi
import me.insitu.files.feature.govern.OutboundAuditItemUi
import me.insitu.files.feature.govern.OutboundAuditStatusUi
import me.insitu.files.feature.govern.OutboundPreviewSetting
import me.insitu.files.feature.govern.UserPreferenceUi

/**
 * M2 AI / BYOK 协调器：在 M1 的本地索引与物理安全执行基座之上，串联 0-Token 本地 FTS5 对话、
 * BYOK 在线流式回答、D5 外发预演、安全窗口标志与治理中心合并视图。
 * 不新增任何官方后端；所有密钥只经 AiStateStore/KeyStoreVault，绝不写入日志。
 */
@Singleton
class M2AiCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val m1Coordinator: M1AppCoordinator,
    private val db: InSituDatabase,
    private val aiStateStore: AiStateStore,
    private val aiGateway: AiGatewayImpl,
    private val chatOrchestrator: InSituChatOrchestrator,
    private val budgetLedger: BudgetLedger,
    private val privacyFirewall: PrivacyFirewall,
    private val safeFileExecutor: SafeFileExecutor,
    private val customCategoryService: RoomCustomCategoryService,
    private val agentHarness: AgentHarness,
    private val appAgentSkillExecutor: AppAgentSkillExecutor
) {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, t ->
            InSituDiagLog.error(InSituDiagLog.TAG_APP, "M2 coordinator coroutine failed (non-fatal)", t)
        }
    )

    private val _chatState = MutableStateFlow(ChatUiState())
    val chatState: StateFlow<ChatUiState> = _chatState.asStateFlow()

    private val _governState = MutableStateFlow(GovernUiState())
    val governState: StateFlow<GovernUiState> = _governState.asStateFlow()

    private val _secureWindowRequired = MutableStateFlow(false)
    val secureWindowRequired: StateFlow<Boolean> = _secureWindowRequired.asStateFlow()

    private val _showOnboarding = MutableStateFlow(false)
    val showOnboarding: StateFlow<Boolean> = _showOnboarding.asStateFlow()

    private val _onboardingSection = MutableStateFlow(OnboardingGuideSection.ONBOARDING)
    val onboardingSection: StateFlow<OnboardingGuideSection> = _onboardingSection.asStateFlow()

    private val _navigateToTab = MutableSharedFlow<Int>(extraBufferCapacity = 2)
    val navigateToTab: SharedFlow<Int> = _navigateToTab.asSharedFlow()

    private val _snackbarMessages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val snackbarMessages: SharedFlow<String> = _snackbarMessages.asSharedFlow()

    private val _outboundPreview = MutableStateFlow<OutboundPreviewUi?>(null)
    val outboundPreview: StateFlow<OutboundPreviewUi?> = _outboundPreview.asStateFlow()

    private var activePreviewToken: String? = null
    private var activePreviewClusterToken: String? = null
    private var activePreviewConversationId: String? = null
    private var activePreviewUserInput: String? = null
    private var streamingJob: Job? = null
    private var byokSecureWindowHeld = false
    private var previewSecureWindowHeld = false
    private var started = false
    private var lastFailedInput: String? = null

    private val queryParser = RuleBasedLocalQueryParser()
    private val citationValidator = CitationValidator()
    private val m2GovernExtras = MutableStateFlow(M2GovernExtras())

    val chatActions: ChatActions = ChatActions(
        onSendMessage = ::onSendMessage,
        onCancelRequest = ::onCancelRequest,
        onLocalOnlyChange = ::onLocalOnlyChange,
        onNewConversation = ::onNewConversation,
        onSelectConversation = ::onSelectConversation,
        onOpenHistory = ::refreshConversations,
        onRemoveWorkingSetItem = ::onRemoveWorkingSetItem,
        onClearWorkingSet = ::onClearWorkingSet,
        onWorkingSetItemClick = ::onCitationClick,
        onCitationClick = ::onCitationClick,
        onPreviewPendingAction = ::onPreviewPendingAction,
        onRequestPendingPreview = ::onRequestPendingPreview,
        onConfirmPendingAction = ::onConfirmPendingAction,
        onCancelPendingAction = ::onCancelPendingAction,
        onDismissPendingPreview = ::onDismissPendingPreview,
        onRetryLast = ::onRetryLast,
        onUseLocalSearch = ::onUseLocalSearch,
        onRelaxQuery = ::onRelaxQuery,
        onSelectCandidate = ::onCitationClick,
        onOpenGovern = { _navigateToTab.tryEmit(GOVERN_TAB_INDEX) },
        onOpenPermissionGuide = { openOnboardingGuide(OnboardingGuideSection.RESTRICTED_SETTINGS) },
        onStartLocalScan = { m1Coordinator.onStartLocalScan() },
        onAddAttachment = ::onAddAttachment,
        onWorkModeChange = ::onWorkModeChange,
        onAuthorityTierChange = ::onChatAuthorityTierChange,
        onDismissAttachmentPicker = ::onDismissAttachmentPicker,
        onSelectAttachmentFile = ::onSelectAttachmentFile,
        onAttachmentSearchChange = ::onAttachmentSearchChange
    )

    val governActions: GovernActions = M2GovernActions()

    fun start() {
        if (started) return
        started = true
        appAgentSkillExecutor.onTriggerScan = { full ->
            m1Coordinator.triggerScanFromAssistant(full)
        }
        appAgentSkillExecutor.onMutatedState = {
            m1Coordinator.refreshCustomCategoriesFromAi()
            scope.launch { refreshUserPreferencesUi() }
        }
        scope.launch {
            withContext(Dispatchers.IO) {
                val cfg = aiStateStore.loadConfig()
                aiGateway.updateConfig(cfg)
                _chatState.update {
                    it.copy(
                        localOnly = cfg.userGlobalLocalOnly,
                        workMode = cfg.assistantWorkMode.toChatWorkModeUi(),
                        authorityTier = cfg.assistantAuthorityTier.toChatTierUi()
                    )
                }
                m2GovernExtras.update {
                    it.copy(
                        directoryPolicy = cfg.directoryCategoryPolicy.toDirectoryPolicyUi(),
                        authorityTier = cfg.assistantAuthorityTier.toGovernTierUi(),
                        skipOutboundPreview = cfg.skipOutboundPreview
                    )
                }
                budgetLedger.setGlobalPaused(cfg.paused)
                budgetLedger.updateLimits(cfg.dailyBudgetTokens, cfg.monthlyBudgetTokens)
                val snapshot = budgetLedger.snapshot("GLOBAL")
                val dayRow = db.budgetLedgerDao().getLedger("DAY", snapshot.dayKey, "GLOBAL")
                val monthRow = db.budgetLedgerDao().getLedger("MONTH", snapshot.monthKey, "GLOBAL")
                if (dayRow != null || monthRow != null) {
                    budgetLedger.restorePeriodUsage(
                        scope = "GLOBAL",
                        dayKey = snapshot.dayKey,
                        dayUsed = dayRow?.usedTokens ?: 0L,
                        monthKey = snapshot.monthKey,
                        monthUsed = monthRow?.usedTokens ?: 0L
                    )
                }
                // v0.2 不再自动弹出旧 3 页引导，由 MainActivity 的一键权限链弹窗承接首次授权；
                // 手动打开引导（如权限说明）仍然可用。
                _showOnboarding.value = false
                refreshUserPreferencesUi()
                refreshGovernData()
                refreshChatMetadata()
            }
            m1Coordinator.onClusterPreviewRequired = { token -> showClusterOutboundPreview(token) }
            launch {
                m1Coordinator.governState.collect { m1State ->
                    publishMergedGovernState(m1State)
                }
            }
            launch {
                m2GovernExtras.collect { extras ->
                    publishMergedGovernState(m1Coordinator.governState.value, extras)
                }
            }
        }
    }

    fun stop() {
        if (!started) return
        started = false
        streamingJob?.cancel()
        streamingJob = null
        // 仅取消当前子协程，保留 @Singleton 的 SupervisorJob，确保同进程再次打开 Activity 时助手可用。
        scope.coroutineContext.cancelChildren()
        _chatState.update { it.copy(isSending = false) }
        updateChatPageState()
    }

    fun dismissOnboarding() {
        _showOnboarding.value = false
        scope.launch(Dispatchers.IO) {
            (aiStateStore as? RoomAiStateStore)?.setOnboardingCompleted(true)
        }
    }

    fun openOnboardingGuide(section: OnboardingGuideSection = OnboardingGuideSection.ONBOARDING) {
        _onboardingSection.value = section
        _showOnboarding.value = true
    }

    fun onOutboundPreviewSecureWindowRequired(secure: Boolean) {
        previewSecureWindowHeld = secure
        syncSecureWindow()
    }

    fun onConfirmOutboundPreview() {
        val token = activePreviewToken ?: return
        if (activePreviewClusterToken == token) {
            activePreviewToken = null
            activePreviewClusterToken = null
            activePreviewConversationId = null
            activePreviewUserInput = null
            _outboundPreview.value = null
            // FLAG_SECURE 保持到 confirmPreview 真正结束，避免外发窗口期间截图泄露
            syncSecureWindow()
            scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        customCategoryService.confirmIntentClusteringPreview(token)
                    }
                    m1Coordinator.refreshCustomCategoryState(reloadActiveView = true)
                    val message = result.errorMessage ?: context.getString(
                        R.string.custom_cluster_preview_done,
                        result.categories.size,
                        result.assignments.size
                    )
                    m1Coordinator.emitSnackbar(message)
                } finally {
                    previewSecureWindowHeld = false
                    syncSecureWindow()
                }
            }
            return
        }
        val convId = activePreviewConversationId
        val userInput = activePreviewUserInput
        activePreviewToken = null
        activePreviewConversationId = null
        activePreviewUserInput = null
        _outboundPreview.value = null
        // FLAG_SECURE 保持到 confirmPreview 真正结束，避免外发窗口期间截图泄露
        syncSecureWindow()
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { aiGateway.confirmPreview(token) }
                when (result) {
                    is AiResult.Success -> {
                        if (convId != null && userInput != null) {
                            appendOnlineSuccess(convId, userInput, result)
                        }
                    }
                    is AiResult.BlockedLocalOnly -> appendSensitiveBlock(
                        convId,
                        result.matchedRuleIds,
                        result.reason
                    )
                    is AiResult.BudgetBlocked -> appendFailure(
                        convId,
                        ChatFailureKind.UNKNOWN,
                        canRetry = false
                    )
                    is AiResult.Failed -> appendFailure(
                        convId,
                        failureKindOf(result.errorCode, result.httpStatus, result.retryable),
                        canRetry = result.retryable,
                        errorDetail = result.userMessage
                    )
                    is AiResult.PreviewRequired -> Unit
                }
            } finally {
                previewSecureWindowHeld = false
                syncSecureWindow()
            }
        }
    }

    fun onCancelOutboundPreview() {
        val token = activePreviewToken ?: return
        activePreviewToken = null
        activePreviewClusterToken = null
        activePreviewConversationId = null
        activePreviewUserInput = null
        _outboundPreview.value = null
        previewSecureWindowHeld = false
        syncSecureWindow()
        // 取消即 0 字节外发：仅注销预演令牌并写审计，不触发任何 HTTP 请求。
        scope.launch {
            withContext(Dispatchers.IO) { aiGateway.cancelPreview(token) }
            appendLocalNotice("已取消外发预演，未向任何服务发送内容。")
        }
    }

    /** 智能归类命中 D5 外发预演时，复用同一 OutboundPreviewDialog 与 FLAG_SECURE 窗口。 */
    private fun showClusterOutboundPreview(token: String) {
        scope.launch {
            val payload = withContext(Dispatchers.IO) { aiGateway.getPreviewPayload(token) }
            if (payload == null) {
                m1Coordinator.emitSnackbar("外发预演已失效，请重新发起智能归类。")
                return@launch
            }
            activePreviewToken = token
            activePreviewClusterToken = token
            activePreviewConversationId = null
            activePreviewUserInput = null
            _outboundPreview.value = payload.toOutboundPreviewUi()
            previewSecureWindowHeld = true
            syncSecureWindow()
        }
    }

    // ------------------------------------------------------------------
    // Chat
    // ------------------------------------------------------------------

    private fun onSendMessage(rawInput: String) {
        val text = rawInput.trim()
        if (text.isEmpty() || _chatState.value.isSending) return
        if (!started) start()
        lastFailedInput = text
        streamingJob?.cancel()
        val convId = _chatState.value.currentConversationId ?: newConversationId()
        val now = System.currentTimeMillis()
        _chatState.update { state ->
            state.copy(
                currentConversationId = convId,
                currentConversationTitle = state.currentConversationTitle ?: text.take(24),
                messages = state.messages + ChatMessageUi.User(
                    id = "u_$now",
                    text = text,
                    timestampMs = now
                ),
                isSending = true,
                loadingKind = ChatLoadingKind.LOCAL_SEARCH,
                pageState = ChatPageState.S4_LOADING
            )
        }
        streamingJob = scope.launch {
            try {
                val cfg = withContext(Dispatchers.IO) {
                    val current = aiGateway.currentConfig()
                    if (current.activeProvider != null) {
                        current
                    } else {
                        aiStateStore.loadConfig().also { loaded -> aiGateway.updateConfig(loaded) }
                    }
                }
                val mode = _chatState.value.workMode
                val provider = cfg.activeProvider
                val hasUsableKey = provider != null && (
                    provider.isLocalPrivate || withContext(Dispatchers.IO) {
                        val key = aiStateStore.readApiKey(provider.id)
                        try {
                            key != null && key.any { !it.isWhitespace() }
                        } finally {
                            key?.fill('\u0000')
                        }
                    }
                )
                val blockReason: String? = when {
                    _chatState.value.localOnly -> "当前处于本地模式"
                    cfg.userGlobalLocalOnly -> "全局设置为仅本地模式"
                    isOffline() -> "当前设备无可用网络连接"
                    cfg.paused || budgetLedger.isAiGloballyPaused() -> "设置中已开启暂停 AI 外发"
                    isBudgetExhausted() -> "已达到 Token 预算上限，可在设置中调高预算"
                    provider == null -> "尚未在设置中保存模型服务商"
                    !hasUsableKey -> "未读取到已保存的 API Key，请到设置重新保存"
                    else -> null
                }
                val canGoOnline = blockReason == null
                InSituDiagLog.info(
                    InSituDiagLog.TAG_APP,
                    "chat route: canGoOnline=$canGoOnline, mode=${mode.name}, " +
                        "provider=${provider?.id.orEmpty()}, model=${provider?.model.orEmpty()}, " +
                        "reason=${blockReason ?: "ONLINE"}"
                )
                if (canGoOnline) {
                    streamHarnessTurn(convId, text, cfg, mode.toDomainWorkMode())
                } else {
                    val localResult = collectLocalTurn(convId, text)
                    val annotatedLocal = if (!_chatState.value.localOnly && blockReason != null) {
                        localResult.copy(
                            answerText = "未调用在线模型（$blockReason），已切换本地检索：\n\n${localResult.answerText}"
                        )
                    } else {
                        localResult
                    }
                    finishLocalTurn(convId, text, annotatedLocal)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                InSituDiagLog.error(InSituDiagLog.TAG_APP, "chat turn failed (non-fatal)", t)
                appendFailure(convId, ChatFailureKind.UNKNOWN, errorDetail = t.message?.take(200))
            } finally {
                // 无论取消、异常还是正常结束，都必须解除发送态，避免输入区永久转圈。
                _chatState.update { it.copy(isSending = false) }
                refreshChatMetadata()
            }
        }
    }

    private data class LocalTurnResult(
        val answerText: String,
        val citations: List<CitationFileUi>,
        val pendingPreview: PendingActionPreview?,
        val clarification: List<CitationFileUi>,
        val inputTokens: Int,
        val outputTokens: Int,
        val canAnswerLocally: Boolean
    )

    private suspend fun collectLocalTurn(convId: String, text: String): LocalTurnResult {
        val intent = queryParser.parse(text, System.currentTimeMillis())
        var answer = StringBuilder()
        val citations = LinkedHashMap<String, CitationFileUi>()
        var pending: PendingActionPreview? = null
        var clarification = emptyList<CitationFileUi>()
        var inputTokens = 0
        var outputTokens = 0
        chatOrchestrator.streamTurn(
            ChatTurnRequest(
                conversationId = convId,
                userInput = text,
                localOnly = true,
                boundChatModelAvailable = false
            )
        ).collect { event ->
            when (event) {
                is ChatStreamEvent.TextDelta -> answer.append(event.chunk)
                is ChatStreamEvent.Cards -> event.files.forEach { brief ->
                    citations.putIfAbsent(brief.fileId, brief.toCitationFileUi())
                }
                is ChatStreamEvent.PendingCard -> pending = event.preview
                is ChatStreamEvent.ClarificationNeeded -> clarification = event.candidates.map { it.toCitationFileUi() }
                is ChatStreamEvent.Done -> {
                    event.citedFileIds.forEach { id ->
                        if (!citations.containsKey(id)) {
                            val entity = withContext(Dispatchers.IO) { db.fileDao().getById(id) }
                            if (entity != null) {
                                citations[id] = CitationFileUi(
                                    fileId = entity.fileId,
                                    displayName = entity.displayName,
                                    physicalPath = entity.physicalPath,
                                    sizeBytes = entity.sizeBytes,
                                    isSensitive = entity.sensitiveFlag
                                )
                            }
                        }
                    }
                    inputTokens = event.inputTokensEst
                    outputTokens = event.outputTokensEst
                    if (answer.isBlank() && event.fullText.isNotBlank()) answer.append(event.fullText)
                }
                is ChatStreamEvent.UiAction -> Unit
            }
        }
        val textAnswer = answer.toString().trim().ifEmpty {
            if (citations.isEmpty()) "本地索引暂无匹配结果，请换个关键词或先发起本地扫描。" else "已在本地索引中找到 ${citations.size} 个相关文件。"
        }
        return LocalTurnResult(
            answerText = textAnswer,
            citations = citations.values.toList(),
            pendingPreview = pending,
            clarification = clarification,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            canAnswerLocally = intent.canAnswerLocally
        )
    }

    private suspend fun finishLocalTurn(convId: String, text: String, local: LocalTurnResult) {
        val now = System.currentTimeMillis()
        val grounded = GroundedAnswerUi(
            answerText = local.answerText,
            citations = local.citations,
            localHit = true,
            isLocalOnlyMode = true,
            usage = me.insitu.files.core.ui.component.AnswerUsageUi(
                inputTokens = local.inputTokens,
                outputTokens = local.outputTokens,
                isEstimatedUsage = true
            ),
            pendingPreview = local.pendingPreview
        )
        val messages = mutableListOf<ChatMessageUi>()
        if (local.clarification.isNotEmpty()) {
            messages += ChatMessageUi.Clarification(
                id = "c_$now",
                candidates = local.clarification,
                prompt = "请点选要继续操作的文件：",
                timestampMs = now
            )
        }
        if (local.pendingPreview != null) {
            messages += ChatMessageUi.PendingProposal(
                id = "p_$now",
                preview = local.pendingPreview,
                timestampMs = now
            )
        }
        messages += ChatMessageUi.Assistant(id = "a_$now", answer = grounded, timestampMs = now)
        _chatState.update { state ->
            state.copy(
                messages = state.messages + messages,
                activePendingPreview = local.pendingPreview ?: state.activePendingPreview,
                lastTurnInputTokens = local.inputTokens,
                lastTurnOutputTokens = local.outputTokens,
                lastTurnCostMicros = 0L,
                isLastTurnEstimated = true,
                isSending = false
            )
        }
        refreshWorkingSetChips(convId)
        persistAssistantMessage(convId, local.answerText, local.inputTokens, local.outputTokens, null)
        refreshConversations()
        updateChatPageState()
    }

    private suspend fun streamHarnessTurn(
        convId: String,
        text: String,
        cfg: AiRuntimeConfig,
        mode: AssistantWorkMode
    ) {
        val history = _chatState.value.messages
            .dropLast(1)
            .takeLast(6)
            .mapNotNull { message ->
                when (message) {
                    is ChatMessageUi.User -> AiMessage("user", message.text)
                    is ChatMessageUi.Assistant -> AiMessage("assistant", message.answer.answerText)
                    else -> null
                }
            }
        val userPreferences = withContext(Dispatchers.IO) {
            runCatching { db.userPreferenceDao().listAll(30) }.getOrDefault(emptyList())
        }.map { pref ->
            buildString {
                if (pref.keyTopic.isNotBlank()) append(pref.keyTopic)
                if (pref.ruleText.isNotBlank()) {
                    if (isNotEmpty()) append("：")
                    append(pref.ruleText)
                }
                if (pref.targetCategoryPath.isNotBlank()) append("（目标分类：").append(pref.targetCategoryPath).append("）")
            }
        }.filter { it.isNotBlank() }
        val existingCategoriesSummary = withContext(Dispatchers.IO) {
            runCatching { customCategoryService.listAllCategories().take(30) }.getOrDefault(emptyList())
        }.joinToString("\n") { node ->
            val hint = node.memoryHint.takeIf { it.isNotBlank() }?.let { " · 提示：${it.take(60)}" }.orEmpty()
            "- ${node.categoryPath}（${node.fileCount} 项）$hint"
        }
        val snapshots = chatOrchestrator.recentWorkingSets(convId).take(3)
        val workingIds = LinkedHashSet<String>()
        snapshots.forEach { snapshot -> snapshot.items.forEach { workingIds.add(it.fileId) } }
        _chatState.value.workingSet.forEach { workingIds.add(it.fileId) }
        val contextEntities = withContext(Dispatchers.IO) {
            if (workingIds.isEmpty()) {
                emptyList()
            } else {
                runCatching { db.fileDao().listByIds(workingIds.toList()) }.getOrDefault(emptyList())
            }
        }
        val sensitiveIds = contextEntities.filter { it.sensitiveFlag }.map { it.fileId }.toSet()
        val deviceInventoryBlock = withContext(Dispatchers.IO) {
            runCatching {
                val totalIndexed = db.fileDao().countFtsVisible()
                val recentRows = db.fileDao().listFtsVisible(limit = 20, offset = 0)
                    .filter { !it.sensitiveFlag }
                    .take(12)
                val catMap = if (recentRows.isEmpty()) {
                    emptyMap()
                } else {
                    db.classificationDao().listByFileIds(recentRows.map { it.fileId })
                        .associateBy { it.fileId }
                }
                buildString {
                    appendLine("本机已索引可见文件总数：$totalIndexed 项（可通过 search_files 检索或按分类列出更多）。")
                    if (recentRows.isNotEmpty()) {
                        appendLine("最近更新的文件样本（已排除高敏文件）：")
                        recentRows.forEachIndexed { idx, f ->
                            val cat = catMap[f.fileId]?.primaryCategory ?: "OTHER"
                            appendLine("${idx + 1}. ${f.displayName} [file:${f.fileId}] | $cat | ${f.physicalPath}")
                        }
                    }
                }.trim()
            }.getOrDefault("")
        }
        val workingSetContext = buildString {
            if (deviceInventoryBlock.isNotBlank()) {
                appendLine(deviceInventoryBlock)
            }
            for (snapshot in snapshots) {
                val visibleItems = snapshot.items.filter { it.fileId !in sensitiveIds }
                if (visibleItems.isEmpty()) continue
                appendLine("第 ${snapshot.turnIndex} 轮工作集：")
                visibleItems.take(8).forEach { item ->
                    appendLine("${item.ordinal}. ${item.title} [file:${item.fileId}] | ${item.path}")
                }
            }
        }.trim()
        val fileContexts = contextEntities
            .filter { !it.sensitiveFlag }
            .map { entity ->
                FilePrivacyContext(
                    fileId = entity.fileId,
                    physicalPath = entity.physicalPath,
                    displayName = entity.displayName,
                    extension = entity.extension,
                    userTags = emptyList(),
                    preMarkedSensitive = false
                )
            }

        val assistantId = "a_${System.currentTimeMillis()}"
        val streamingMessage = ChatMessageUi.Assistant(
            id = assistantId,
            answer = GroundedAnswerUi(
                answerText = "",
                isLocalOnlyMode = false,
                usage = me.insitu.files.core.ui.component.AnswerUsageUi(
                    modelName = cfg.activeProvider?.model,
                    isEstimatedUsage = true
                )
            ),
            timestampMs = System.currentTimeMillis()
        )
        _chatState.update { state ->
            state.copy(
                messages = state.messages + streamingMessage,
                loadingKind = ChatLoadingKind.MODEL_WAIT,
                loadingModelName = cfg.activeProvider?.model,
                isSending = true,
                activeSteps = emptyList()
            )
        }
        var terminated = false
        agentHarness.runTurn(
            conversationId = convId,
            userInput = text,
            history = history,
            mode = mode,
            authorityTier = cfg.assistantAuthorityTier,
            userPreferences = userPreferences,
            existingCategoriesSummary = existingCategoriesSummary,
            workingSetContext = workingSetContext,
            fileContexts = fileContexts,
            executor = appAgentSkillExecutor,
            maxSteps = 6
        ).collect { event ->
            when (event) {
                is AgentHarnessEvent.StepStarted -> {
                    val step = AgentStepUi(
                        index = event.stepIndex,
                        label = event.label,
                        summary = "执行中…",
                        ok = true
                    )
                    _chatState.update { state ->
                        state.copy(
                            activeSteps = (state.activeSteps.filterNot { it.index == event.stepIndex } + step)
                                .sortedBy { it.index }
                        )
                    }
                }

                is AgentHarnessEvent.StepCompleted -> {
                    _chatState.update { state ->
                        val existing = state.activeSteps.firstOrNull { it.index == event.stepIndex }
                        val updated = AgentStepUi(
                            index = event.stepIndex,
                            label = existing?.label ?: event.toolName,
                            summary = event.summary,
                            ok = event.ok
                        )
                        state.copy(
                            activeSteps = (state.activeSteps.filterNot { it.index == event.stepIndex } + updated)
                                .sortedBy { it.index }
                        )
                    }
                }

                is AgentHarnessEvent.TextDelta -> {
                    updateStreamingAnswer(assistantId) { current ->
                        current.copy(answerText = current.answerText + event.chunk)
                    }
                }

                is AgentHarnessEvent.PendingProposal -> {
                    val now = System.currentTimeMillis()
                    _chatState.update { state ->
                        val alreadyShown = state.messages.any {
                            it is ChatMessageUi.PendingProposal && it.preview?.actionId == event.preview.actionId
                        }
                        if (alreadyShown) {
                            state
                        } else {
                            state.copy(
                                messages = state.messages + ChatMessageUi.PendingProposal(
                                    id = "p_${event.preview.actionId}_$now",
                                    preview = event.preview,
                                    timestampMs = now
                                ),
                                activePendingPreview = event.preview
                            )
                        }
                    }
                }

                is AgentHarnessEvent.Completed -> {
                    terminated = true
                    val allowedIds = allowedCitationIds(convId, event.citedFileIds.toSet())
                    val cleaned = citationValidator.sanitize(event.finalText, allowedIds)
                    val citationIds = if (cleaned.validFileIds.isNotEmpty()) {
                        cleaned.validFileIds
                    } else {
                        event.citedFileIds.filter { it in allowedIds }
                    }.distinct()
                    val citationEntities = withContext(Dispatchers.IO) {
                        if (citationIds.isEmpty()) {
                            emptyList()
                        } else {
                            runCatching { db.fileDao().listByIds(citationIds) }.getOrDefault(emptyList())
                        }
                    }
                    val byId = citationEntities.associateBy { it.fileId }
                    val citations = citationIds.mapNotNull { id ->
                        val entity = byId[id] ?: return@mapNotNull null
                        CitationFileUi(
                            fileId = entity.fileId,
                            displayName = entity.displayName,
                            physicalPath = entity.physicalPath,
                            sizeBytes = entity.sizeBytes,
                            isSensitive = entity.sensitiveFlag
                        )
                    }
                    val finalText = cleaned.cleanedText.ifBlank {
                        if (citations.isNotEmpty()) {
                            "已找到 ${citations.size} 个相关文件。"
                        } else {
                            "模型本次未返回文字内容，请换个问法重试，或关闭联网使用本地检索。"
                        }
                    }
                    val modelName = event.model ?: cfg.activeProvider?.model
                    updateStreamingAnswer(assistantId) { current ->
                        current.copy(
                            answerText = finalText,
                            citations = citations,
                            citationNotice = cleaned.notice,
                            removedCitationCount = cleaned.removedInvalidIds.size,
                            usage = current.usage.copy(
                                inputTokens = event.inputTokens,
                                outputTokens = event.outputTokens,
                                estimatedCostMicros = event.costMicros,
                                isEstimatedUsage = event.isEstimated,
                                modelName = modelName,
                                toolCallCount = event.steps.size
                            )
                        )
                    }
                    _chatState.update { state ->
                        state.copy(
                            isSending = false,
                            loadingModelName = null,
                            lastTurnInputTokens = event.inputTokens,
                            lastTurnOutputTokens = event.outputTokens,
                            lastTurnCostMicros = event.costMicros,
                            isLastTurnEstimated = event.isEstimated
                        )
                    }
                    persistAssistantMessage(convId, finalText, event.inputTokens, event.outputTokens, modelName)
                    persistBudgetLedgerSnapshot()
                    refreshConversations()
                    updateChatPageState()
                    refreshUserPreferencesUi()
                }

                is AgentHarnessEvent.Terminated -> {
                    terminated = true
                    when (val block = event.result) {
                        is AiResult.PreviewRequired -> {
                            val payload = withContext(Dispatchers.IO) {
                                aiGateway.getPreviewPayload(block.previewToken)
                            }
                            activePreviewToken = block.previewToken
                            activePreviewConversationId = convId
                            activePreviewUserInput = text
                            _chatState.update { it.copy(isSending = false, loadingModelName = null) }
                            if (payload != null) {
                                removeStreamingMessage(assistantId)
                                _outboundPreview.value = payload.toOutboundPreviewUi()
                                previewSecureWindowHeld = true
                                syncSecureWindow()
                            } else {
                                removeStreamingMessage(assistantId)
                                appendFailure(convId, ChatFailureKind.UNKNOWN)
                            }
                            updateChatPageState()
                        }
                        is AiResult.BlockedLocalOnly -> {
                            removeStreamingMessage(assistantId)
                            appendSensitiveBlock(convId, block.matchedRuleIds, block.reason)
                        }
                        is AiResult.BudgetBlocked -> {
                            removeStreamingMessage(assistantId)
                            appendFailure(convId, ChatFailureKind.UNKNOWN, canRetry = false)
                        }
                        is AiResult.Failed -> {
                            removeStreamingMessage(assistantId)
                            appendFailure(
                                convId,
                                failureKindOf(block.errorCode, block.httpStatus, block.retryable),
                                canRetry = block.retryable,
                                errorDetail = block.userMessage
                            )
                        }
                        is AiResult.Success -> Unit
                    }
                }
            }
        }
        if (!terminated) {
            updateStreamingAnswer(assistantId) { current ->
                if (current.answerText.isBlank()) {
                    current.copy(answerText = "本次连接未返回完整内容，请重试或使用本地搜索。")
                } else current
            }
            _chatState.update { it.copy(isSending = false, loadingModelName = null) }
            updateChatPageState()
        }
        refreshWorkingSetChips(convId)
    }

    private fun updateStreamingAnswer(
        assistantId: String,
        transform: (GroundedAnswerUi) -> GroundedAnswerUi
    ) {
        _chatState.update { state ->
            state.copy(messages = state.messages.map { message ->
                if (message is ChatMessageUi.Assistant && message.id == assistantId) {
                    message.copy(answer = transform(message.answer))
                } else message
            })
        }
    }

    private fun removeStreamingMessage(assistantId: String) {
        _chatState.update { state ->
            state.copy(messages = state.messages.filterNot {
                it is ChatMessageUi.Assistant && it.id == assistantId
            })
        }
    }

    private suspend fun appendOnlineSuccess(convId: String, userInput: String, success: AiResult.Success) {
        val now = System.currentTimeMillis()
        val cleanedContent = citationValidator.sanitize(success.content, allowedCitationIds(convId)).cleanedText
        _chatState.update { state ->
            state.copy(
                messages = state.messages + ChatMessageUi.Assistant(
                    id = "a_$now",
                    answer = GroundedAnswerUi(
                        answerText = cleanedContent,
                        isLocalOnlyMode = false,
                        usage = me.insitu.files.core.ui.component.AnswerUsageUi(
                            inputTokens = success.inputTokens,
                            outputTokens = success.outputTokens,
                            estimatedCostMicros = success.costEstMicros,
                            isEstimatedUsage = success.isEstimatedUsage,
                            isCacheHit = success.cacheHit,
                            modelName = success.model
                        )
                    ),
                    timestampMs = now
                ),
                lastTurnInputTokens = success.inputTokens,
                lastTurnOutputTokens = success.outputTokens,
                lastTurnCostMicros = success.costEstMicros,
                isLastTurnEstimated = success.isEstimatedUsage,
                isSending = false
            )
        }
        persistAssistantMessage(convId, cleanedContent, success.inputTokens, success.outputTokens, success.model)
        persistBudgetLedgerSnapshot()
        refreshConversations()
        updateChatPageState()
        refreshWorkingSetChips(convId)
        if (userInput.isNotBlank()) lastFailedInput = userInput
    }

    private suspend fun appendSensitiveBlock(convId: String?, ruleIds: List<String>, reason: String) {
        val now = System.currentTimeMillis()
        _chatState.update { state ->
            state.copy(
                messages = state.messages + ChatMessageUi.SensitiveBlock(
                    id = "s_$now",
                    ruleIds = ruleIds,
                    reason = reason,
                    timestampMs = now
                ),
                isSending = false
            )
        }
        updateChatPageState()
        refreshWorkingSetChips(convId)
    }

    private suspend fun appendFailure(
        convId: String?,
        kind: ChatFailureKind,
        canRetry: Boolean = true,
        errorDetail: String? = null
    ) {
        val now = System.currentTimeMillis()
        _chatState.update { state ->
            state.copy(
                messages = state.messages + ChatMessageUi.Failure(
                    id = "f_$now",
                    kind = kind,
                    canRetry = canRetry,
                    errorDetail = errorDetail?.takeIf { it.isNotBlank() }?.take(300),
                    timestampMs = now
                ),
                partialErrorCount = state.partialErrorCount + 1,
                isSending = false
            )
        }
        updateChatPageState()
        refreshWorkingSetChips(convId)
    }

    private fun appendLocalNotice(text: String) {
        val now = System.currentTimeMillis()
        _chatState.update { state ->
            state.copy(
                messages = state.messages + ChatMessageUi.Assistant(
                    id = "n_$now",
                    answer = GroundedAnswerUi(
                        answerText = text,
                        isLocalOnlyMode = true,
                        localHit = true
                    ),
                    timestampMs = now
                ),
                isSending = false
            )
        }
        updateChatPageState()
    }

    private fun failureKindOf(errorCode: String, httpStatus: Int?, retryable: Boolean): ChatFailureKind {
        val code = errorCode.uppercase()
        return when {
            httpStatus == 401 || httpStatus == 403 || code.contains("AUTH") -> ChatFailureKind.AUTH_REJECTED
            httpStatus == 429 || code.contains("RATE") -> ChatFailureKind.RATE_LIMITED
            code.contains("TIMEOUT") -> ChatFailureKind.TIMEOUT
            !retryable && (code.contains("OFFLINE") || code.contains("NETWORK")) -> ChatFailureKind.NETWORK_OFFLINE
            code.contains("NETWORK") || code.contains("OFFLINE") -> ChatFailureKind.NETWORK_OFFLINE
            else -> ChatFailureKind.UNKNOWN
        }
    }

    private fun onCancelRequest() {
        streamingJob?.cancel()
        streamingJob = null
        activePreviewToken?.let { token ->
            activePreviewToken = null
            activePreviewClusterToken = null
            activePreviewConversationId = null
            activePreviewUserInput = null
            _outboundPreview.value = null
            previewSecureWindowHeld = false
            syncSecureWindow()
            scope.launch {
                withContext(Dispatchers.IO) { aiGateway.cancelPreview(token) }
            }
        }
        _chatState.update { it.copy(isSending = false, loadingModelName = null) }
        updateChatPageState()
    }

    private fun onLocalOnlyChange(enabled: Boolean) {
        _chatState.update { it.copy(localOnly = enabled) }
        scope.launch(Dispatchers.IO) { aiGateway.setGlobalLocalOnly(enabled) }
        updateChatPageState()
    }

    private fun onUseLocalSearch() {
        onLocalOnlyChange(true)
        onRetryLast()
    }

    private fun onRetryLast() {
        val input = lastFailedInput ?: return
        _chatState.update { state ->
            state.copy(messages = state.messages.dropLastWhile { it is ChatMessageUi.Failure })
        }
        onSendMessage(input)
    }

    private fun onRelaxQuery(query: String) {
        onSendMessage(query)
    }

    private fun onNewConversation() {
        streamingJob?.cancel()
        val now = System.currentTimeMillis()
        val id = newConversationId()
        scope.launch(Dispatchers.IO) {
            db.conversationDao().upsert(
                ConversationEntity(convId = id, title = "新对话", createdAtMs = now, updatedAtMs = now)
            )
        }
        _chatState.update { state ->
            state.copy(
                currentConversationId = id,
                currentConversationTitle = "新对话",
                messages = emptyList(),
                workingSet = emptyList(),
                activePendingPreview = null,
                isSending = false,
                partialErrorCount = 0
            )
        }
        refreshConversations()
        updateChatPageState()
    }

    private fun onSelectConversation(id: String) {
        streamingJob?.cancel()
        scope.launch {
            val data = withContext(Dispatchers.IO) {
                val conv = db.conversationDao().getById(id) ?: return@withContext null
                val messages = db.messageDao().listByConversation(id)
                conv to messages
            } ?: return@launch
            val (conv, rows) = data
            val uiMessages = rows.map { row ->
                when (row.role) {
                    "user" -> ChatMessageUi.User(
                        id = row.msgId,
                        text = row.content,
                        timestampMs = row.createdAtMs
                    )
                    else -> ChatMessageUi.Assistant(
                        id = row.msgId,
                        answer = GroundedAnswerUi(
                            answerText = row.content,
                            usage = me.insitu.files.core.ui.component.AnswerUsageUi(
                                inputTokens = row.tokenInput,
                                outputTokens = row.tokenOutput,
                                estimatedCostMicros = row.costEstMicros,
                                isEstimatedUsage = row.isEstimated,
                                modelName = row.model
                            )
                        ),
                        timestampMs = row.createdAtMs
                    )
                }
            }
            _chatState.update { state ->
                state.copy(
                    currentConversationId = conv.convId,
                    currentConversationTitle = conv.title,
                    messages = uiMessages,
                    activePendingPreview = null,
                    isSending = false
                )
            }
            refreshWorkingSetChips(conv.convId)
            updateChatPageState()
        }
    }

    private fun onRemoveWorkingSetItem(fileId: String) {
        _chatState.update { state ->
            state.copy(workingSet = state.workingSet.filterNot { it.fileId == fileId })
        }
    }

    private fun onClearWorkingSet() {
        _chatState.update { it.copy(workingSet = emptyList()) }
    }

    private fun onWorkModeChange(mode: ChatWorkModeUi) {
        _chatState.update { it.copy(workMode = mode) }
        scope.launch {
            withContext(Dispatchers.IO) {
                val next = aiGateway.currentConfig().copy(
                    assistantWorkMode = mode.toDomainWorkMode()
                )
                aiStateStore.saveConfig(next)
                aiGateway.updateConfig(next)
            }
        }
    }

    private fun onChatAuthorityTierChange(tier: AssistantTierUi) {
        applyAuthorityTier(tier.toDomainAuthorityTier())
    }

    private fun applyAuthorityTier(tier: AssistantAuthorityTier) {
        _chatState.update { it.copy(authorityTier = tier.toChatTierUi()) }
        m2GovernExtras.update { it.copy(authorityTier = tier.toGovernTierUi()) }
        scope.launch {
            withContext(Dispatchers.IO) {
                val next = aiGateway.currentConfig().copy(assistantAuthorityTier = tier)
                aiStateStore.saveConfig(next)
                aiGateway.updateConfig(next)
            }
            _snackbarMessages.tryEmit("助手权限已切换为 ${tier.displayLabel()}")
        }
    }

    private fun onAddAttachment() {
        _chatState.update {
            it.copy(
                attachmentPickerVisible = true,
                attachmentSearchQuery = "",
                attachmentCandidates = emptyList()
            )
        }
        scope.launch {
            val rows = withContext(Dispatchers.IO) {
                runCatching { db.fileDao().listFtsVisible(ATTACHMENT_CANDIDATE_LIMIT, 0) }
                    .getOrDefault(emptyList())
            }
            val candidates = rows.map { entity ->
                AttachmentCandidateUi(
                    fileId = entity.fileId,
                    displayName = entity.displayName,
                    physicalPath = entity.physicalPath,
                    sizeBytes = entity.sizeBytes
                )
            }
            _chatState.update { state ->
                if (state.attachmentPickerVisible && state.attachmentSearchQuery.isBlank()) {
                    state.copy(attachmentCandidates = candidates)
                } else {
                    state
                }
            }
        }
    }

    private fun onAttachmentSearchChange(query: String) {
        _chatState.update { it.copy(attachmentSearchQuery = query) }
        scope.launch {
            val trimmed = query.trim()
            val rows = withContext(Dispatchers.IO) {
                runCatching {
                    if (trimmed.isEmpty()) {
                        db.fileDao().listFtsVisible(ATTACHMENT_CANDIDATE_LIMIT, 0)
                    } else {
                        db.fileDao().searchVisibleByNameOrPath(trimmed, ATTACHMENT_CANDIDATE_LIMIT)
                    }
                }.getOrDefault(emptyList())
            }
            val candidates = rows.map { entity ->
                AttachmentCandidateUi(
                    fileId = entity.fileId,
                    displayName = entity.displayName,
                    physicalPath = entity.physicalPath,
                    sizeBytes = entity.sizeBytes
                )
            }
            _chatState.update { state ->
                if (state.attachmentPickerVisible && state.attachmentSearchQuery.trim() == trimmed) {
                    state.copy(attachmentCandidates = candidates)
                } else {
                    state
                }
            }
        }
    }

    private fun onDismissAttachmentPicker() {
        _chatState.update {
            it.copy(
                attachmentPickerVisible = false,
                attachmentSearchQuery = "",
                attachmentCandidates = emptyList()
            )
        }
    }

    private fun onSelectAttachmentFile(fileId: String) {
        scope.launch {
            val entity = withContext(Dispatchers.IO) {
                runCatching { db.fileDao().getById(fileId) }.getOrNull()
            }
            if (entity == null) {
                _snackbarMessages.tryEmit("未找到该文件，可能已被移动或索引已更新。")
                return@launch
            }
            val existingConvId = _chatState.value.currentConversationId
            val convId = if (existingConvId != null) {
                existingConvId
            } else {
                val id = newConversationId()
                val now = System.currentTimeMillis()
                _chatState.update { state ->
                    state.copy(
                        currentConversationId = id,
                        currentConversationTitle = state.currentConversationTitle ?: "新对话"
                    )
                }
                withContext(Dispatchers.IO) {
                    runCatching {
                        db.conversationDao().upsert(
                            ConversationEntity(
                                convId = id,
                                title = "新对话",
                                createdAtMs = now,
                                updatedAtMs = now
                            )
                        )
                    }
                }
                id
            }
            val existingSnapshots = chatOrchestrator.recentWorkingSets(convId)
            val latest = existingSnapshots.firstOrNull()
            val items = latest?.items.orEmpty()
                .filterNot { it.fileId == entity.fileId }
                .toMutableList()
            items.add(
                WorkingSetItem(
                    fileId = entity.fileId,
                    title = entity.displayName,
                    path = entity.physicalPath,
                    ordinal = items.size + 1
                )
            )
            val normalized = items.mapIndexed { index, item -> item.copy(ordinal = index + 1) }
            val snapshot = WorkingSetSnapshot(
                turnIndex = (latest?.turnIndex ?: 0) + 1,
                items = normalized,
                lastSingleFileId = normalized.singleOrNull()?.fileId,
                lastMentionedIdsInAssistantReply = normalized.map { it.fileId },
                userMentionedFileIds = listOf(entity.fileId)
            )
            chatOrchestrator.seedWorkingSets(convId, listOf(snapshot) + existingSnapshots.take(2))
            refreshWorkingSetChips(convId)
            _chatState.update {
                it.copy(
                    attachmentPickerVisible = false,
                    attachmentSearchQuery = "",
                    attachmentCandidates = emptyList()
                )
            }
            _snackbarMessages.tryEmit("已加入工作集：${entity.displayName}")
        }
    }

    private suspend fun refreshUserPreferencesUi() {
        val rows = withContext(Dispatchers.IO) {
            runCatching { db.userPreferenceDao().listAll(50) }.getOrDefault(emptyList())
        }
        val prefs = rows.map { row ->
            UserPreferenceUi(
                prefId = row.prefId,
                kind = row.kind,
                keyTopic = row.keyTopic,
                ruleText = row.ruleText,
                targetCategoryPath = row.targetCategoryPath
            )
        }
        _chatState.update { it.copy(preferenceCount = prefs.size) }
        m2GovernExtras.update { it.copy(userPreferences = prefs) }
    }

    private fun onCitationClick(fileId: String) {
        scope.launch {
            val entity = withContext(Dispatchers.IO) { db.fileDao().getById(fileId) } ?: return@launch
            val card = me.insitu.files.core.ui.component.FileCardData(
                fileId = entity.fileId,
                displayName = entity.displayName,
                physicalPath = entity.physicalPath,
                sizeBytes = entity.sizeBytes,
                mtimeMs = entity.mtimeMs,
                mimeType = entity.mimeType,
                protectReason = entity.protectReason
            )
            withContext(Dispatchers.Main.immediate) {
                m1Coordinator.onFileClick(card)
                _navigateToTab.tryEmit(CLASSIFY_TAB_INDEX)
            }
        }
    }

    private fun onPreviewPendingAction(preview: PendingActionPreview) {
        _chatState.update { it.copy(activePendingPreview = preview) }
    }

    private fun onRequestPendingPreview(request: PendingActionCreateRequest) {
        scope.launch {
            val preview = withContext(Dispatchers.IO) {
                runCatching { safeFileExecutor.createPendingAction(request) }
                    .onFailure {
                        InSituDiagLog.error(InSituDiagLog.TAG_APP, "create pending action failed", it)
                    }.getOrNull()
            }
            if (preview != null) {
                val now = System.currentTimeMillis()
                _chatState.update { state ->
                    state.copy(
                        activePendingPreview = preview,
                        messages = state.messages + ChatMessageUi.PendingProposal(
                            id = "p_$now",
                            preview = preview,
                            request = request,
                            timestampMs = now
                        )
                    )
                }
            }
        }
    }

    private fun onConfirmPendingAction(actionId: String) {
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { safeFileExecutor.confirmAndExecute(actionId) }.getOrNull()
            }
            _chatState.update { it.copy(activePendingPreview = null) }
            if (outcome != null) {
                appendLocalNotice(outcome.message)
            }
        }
    }

    private fun onCancelPendingAction(actionId: String) {
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { safeFileExecutor.cancelPendingAction(actionId) }
            }
            _chatState.update { it.copy(activePendingPreview = null) }
            appendLocalNotice("已取消待确认操作，文件保持原位。")
        }
    }

    private fun onDismissPendingPreview() {
        _chatState.update { it.copy(activePendingPreview = null) }
    }

    private suspend fun refreshWorkingSetChips(convId: String?) {
        if (convId == null) return
        val snapshots = chatOrchestrator.recentWorkingSets(convId).take(3)
        val chips = snapshots.flatMap { snapshot ->
            snapshot.items.take(6).map { item ->
                WorkingSetChipUi(
                    fileId = item.fileId,
                    title = item.title,
                    path = item.path,
                    ordinal = item.ordinal,
                    turnIndex = snapshot.turnIndex
                )
            }
        }
        _chatState.update { it.copy(workingSet = chips) }
    }

    private suspend fun refreshChatMetadata() {
        val indexed = withContext(Dispatchers.IO) {
            runCatching { db.fileDao().countFtsVisible() }.getOrDefault(0)
        }
        val budget = budgetLedger.snapshot("GLOBAL")
        val cfg = aiGateway.currentConfig()
        val hasKey = cfg.activeProvider?.let { provider ->
            withContext(Dispatchers.IO) {
                val key = aiStateStore.readApiKey(provider.id)
                try {
                    key != null && key.any { !it.isWhitespace() }
                } finally {
                    key?.fill('\u0000')
                }
            }
        } ?: false
        val exhausted = budget.dayUsed + budget.dayReserved >= budget.dailyLimit ||
            budget.monthUsed + budget.monthReserved >= budget.monthlyLimit
        _chatState.update { state ->
            state.copy(
                indexedCount = indexed,
                hasApiKey = hasKey,
                isOffline = isOffline(),
                isAiPaused = cfg.paused,
                isBudgetExhausted = exhausted,
                hasDegradedPermission = !m1Coordinator.governState.value.health.hasAllFilesAccess,
                degradedMessage = if (m1Coordinator.governState.value.health.hasAllFilesAccess) {
                    null
                } else {
                    "未获得全部文件访问权限，仅能检索原位收件箱。"
                }
            )
        }
        refreshConversations()
        updateChatPageState()
    }

    private fun refreshConversations() {
        scope.launch {
            val rows = withContext(Dispatchers.IO) { db.conversationDao().list(50, 0) }
            _chatState.update { state ->
                state.copy(
                    conversations = rows.map {
                        ConversationSummaryUi(
                            id = it.convId,
                            title = it.title,
                            updatedAtMs = it.updatedAtMs,
                            messageCount = 0
                        )
                    }
                )
            }
        }
    }

    private fun updateChatPageState() {
        _chatState.update { state ->
            val pageState = when {
                state.isSending -> ChatPageState.S4_LOADING
                state.messages.isEmpty() -> ChatPageState.S1_EMPTY_FIRST_RUN
                state.hasDegradedPermission -> ChatPageState.S2_DEGRADED
                state.partialErrorCount > 0 -> ChatPageState.S5_PARTIAL_ERROR
                state.localOnly || !state.hasApiKey || state.isOffline ||
                    state.isAiPaused || state.isBudgetExhausted -> ChatPageState.S3_LOCAL_ONLY
                else -> ChatPageState.S6_READY
            }
            state.copy(pageState = pageState)
        }
    }

    private suspend fun isBudgetExhausted(): Boolean {
        val snapshot = budgetLedger.snapshot("GLOBAL")
        return snapshot.dayUsed + snapshot.dayReserved >= snapshot.dailyLimit ||
            snapshot.monthUsed + snapshot.monthReserved >= snapshot.monthlyLimit
    }

    private fun isOffline(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = cm.activeNetwork ?: return true
            val caps = cm.getNetworkCapabilities(network) ?: return false
            // 国内 ROM 与代理/VPN 环境下 NET_CAPABILITY_VALIDATED 常因无法访问 Google 检测点误判为 false，
            // 只校验具备基础网络能力即可，具体连通错误交给 OkHttp 实测反馈。
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        } else {
            @Suppress("DEPRECATION")
            cm.activeNetworkInfo?.isConnected != true
        }
    }

    private fun newConversationId(): String = "conv_${UUID.randomUUID()}"

    private fun persistAssistantMessage(
        convId: String,
        content: String,
        inputTokens: Int,
        outputTokens: Int,
        model: String?
    ) {
        val now = System.currentTimeMillis()
        scope.launch(Dispatchers.IO) {
            runCatching {
                val conv = db.conversationDao().getById(convId)
                db.conversationDao().upsert(
                    ConversationEntity(
                        convId = convId,
                        title = conv?.title ?: "新对话",
                        pinned = conv?.pinned ?: false,
                        lastModel = model ?: conv?.lastModel,
                        createdAtMs = conv?.createdAtMs ?: now,
                        updatedAtMs = now
                    )
                )
                db.messageDao().insert(
                    MessageEntity(
                        msgId = "m_${UUID.randomUUID()}",
                        convId = convId,
                        role = "assistant",
                        content = content,
                        tokenInput = inputTokens,
                        tokenOutput = outputTokens,
                        model = model,
                        createdAtMs = now
                    )
                )
            }.onFailure {
                InSituDiagLog.error(InSituDiagLog.TAG_APP, "persist chat message failed", it)
            }
        }
    }

    // ------------------------------------------------------------------
    // Govern
    // ------------------------------------------------------------------

    private fun syncSecureWindow() {
        _secureWindowRequired.value = byokSecureWindowHeld || previewSecureWindowHeld
    }

    private suspend fun applyBudgetLimitsFromConfig() {
        val cfg = aiGateway.currentConfig()
        budgetLedger.updateLimits(cfg.dailyBudgetTokens, cfg.monthlyBudgetTokens)
    }

    private suspend fun persistBudgetLedgerSnapshot() = withContext(Dispatchers.IO) {
        runCatching {
            val snap = budgetLedger.snapshot("GLOBAL")
            val now = System.currentTimeMillis()
            db.budgetLedgerDao().upsertLedger(
                TokenUsageLedgerEntity(
                    periodType = "DAY",
                    periodKey = snap.dayKey,
                    scope = "GLOBAL",
                    reservedTokens = snap.dayReserved,
                    usedTokens = snap.dayUsed,
                    limitTokens = snap.dailyLimit,
                    warnNotified = false,
                    updatedAtMs = now
                )
            )
            db.budgetLedgerDao().upsertLedger(
                TokenUsageLedgerEntity(
                    periodType = "MONTH",
                    periodKey = snap.monthKey,
                    scope = "GLOBAL",
                    reservedTokens = snap.monthReserved,
                    usedTokens = snap.monthUsed,
                    limitTokens = snap.monthlyLimit,
                    warnNotified = false,
                    updatedAtMs = now
                )
            )
        }.onFailure {
            InSituDiagLog.error(InSituDiagLog.TAG_APP, "persist budget ledger failed", it)
        }
    }

    /** 在线回答只允许引用最近 3 轮工作集与当前检索得到的真实文件 ID。 */
    private fun allowedCitationIds(convId: String?, extraIds: Set<String> = emptySet()): Set<String> {
        val ids = LinkedHashSet<String>()
        ids.addAll(extraIds)
        if (convId != null) {
            chatOrchestrator.recentWorkingSets(convId).take(3).forEach { snapshot ->
                snapshot.items.forEach { ids.add(it.fileId) }
            }
        }
        _chatState.value.workingSet.forEach { ids.add(it.fileId) }
        return ids
    }

    private fun publishMergedGovernState(
        m1State: GovernUiState,
        extras: M2GovernExtras = m2GovernExtras.value
    ) {
        _governState.value = m1State.copy(
            byokProviders = extras.byokProviders,
            activePresetId = extras.activePresetId,
            hasByokKey = extras.hasByokKey,
            byokSkippedLocalOnly = extras.byokSkippedLocalOnly,
            byokTestStatus = extras.byokTestStatus,
            byokTestMessage = extras.byokTestMessage,
            dailyTokenLimit = extras.dailyTokenLimit,
            monthlyTokenLimit = extras.monthlyTokenLimit,
            todayUsedTokens = extras.todayUsedTokens,
            monthUsedTokens = extras.monthUsedTokens,
            byokTier = extras.byokTier,
            aiPaused = extras.aiPaused,
            privacyDesensitizeEnabled = extras.privacyDesensitizeEnabled,
            privacyDirRuleCount = extras.privacyDirRuleCount,
            privacyNameRuleCount = extras.privacyNameRuleCount,
            privacyContentRuleCount = extras.privacyContentRuleCount,
            outboundPreviewSetting = extras.outboundPreviewSetting,
            outboundPreviewCompletedCount = extras.outboundPreviewCompletedCount,
            outboundAudits = extras.outboundAudits,
            auditFilter = extras.auditFilter,
            detectedBrandId = Build.MANUFACTURER.orEmpty().lowercase(),
            androidVersionLabel = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            isScanning = m1State.isScanning,
            scanScannedCount = m1State.scanScannedCount,
            scanTotalEstimate = m1State.scanTotalEstimate,
            scanStageText = m1State.scanStageText,
            directoryPolicy = extras.directoryPolicy,
            authorityTier = extras.authorityTier,
            skipOutboundPreview = extras.skipOutboundPreview,
            userPreferences = extras.userPreferences
        )
    }

    private suspend fun refreshGovernData() {
        val cfg = aiGateway.currentConfig()
        val budget = budgetLedger.snapshot("GLOBAL")
        val prefs = (aiStateStore as? RoomAiStateStore)?.loadAppPrefs()
        val rules = privacyFirewall.rules()
        val audits = aiStateStore.recentAudits(50)
        val filter = m2GovernExtras.value.auditFilter
        val presetIds = ProviderPresets.ALL.map { it.id }.toSet()
        val presetProviders = ProviderPresets.ALL.map { preset ->
            val configured = cfg.providers.firstOrNull { it.id == preset.id } ?: preset
            ByokProviderSummaryUi(
                presetId = preset.id,
                displayName = configured.displayName,
                model = configured.model,
                baseUrl = configured.baseUrl,
                hasApiKey = aiStateStore.readApiKey(preset.id) != null,
                isActive = cfg.activeProvider?.id == preset.id,
                isLocalEndpoint = preset.isLocalPrivate
            )
        }
        val customProviders = (cfg.providers + listOfNotNull(cfg.activeProvider))
            .distinctBy { it.id }
            .filter { it.id.isNotBlank() && it.id !in presetIds }
            .map { custom ->
                ByokProviderSummaryUi(
                    presetId = custom.id,
                    displayName = custom.displayName,
                    model = custom.model,
                    baseUrl = custom.baseUrl,
                    hasApiKey = aiStateStore.readApiKey(custom.id) != null,
                    isActive = cfg.activeProvider?.id == custom.id,
                    isLocalEndpoint = custom.isLocalPrivate
                )
            }
        val providers = presetProviders + customProviders
        val activeId = cfg.activeProvider?.id.orEmpty()
        m2GovernExtras.value = M2GovernExtras(
            byokProviders = providers,
            activePresetId = activeId,
            hasByokKey = cfg.activeProvider?.let { aiStateStore.readApiKey(it.id) != null } == true,
            byokSkippedLocalOnly = prefs?.byokSkippedLocalOnly ?: true,
            byokTestStatus = m2GovernExtras.value.byokTestStatus,
            byokTestMessage = m2GovernExtras.value.byokTestMessage,
            dailyTokenLimit = budget.dailyLimit,
            monthlyTokenLimit = budget.monthlyLimit,
            todayUsedTokens = budget.dayUsed + budget.dayReserved,
            monthUsedTokens = budget.monthUsed + budget.monthReserved,
            byokTier = when (cfg.autoTier) {
                AiAutoTier.ACTIVE -> ByokTier.ACTIVE
                AiAutoTier.MANUAL_ONLY -> ByokTier.MANUAL_ONLY
                else -> ByokTier.CONSERVATIVE_AUTO
            },
            aiPaused = cfg.paused,
            privacyDesensitizeEnabled = prefs?.desensitizeEnabled ?: true,
            privacyDirRuleCount = rules.count { it.patternType == me.insitu.files.core.domain.model.PrivacyPatternType.GLOB },
            privacyNameRuleCount = rules.count {
                it.patternType == me.insitu.files.core.domain.model.PrivacyPatternType.EXTENSION_PLUS_KEYWORD ||
                    it.patternType == me.insitu.files.core.domain.model.PrivacyPatternType.KEYWORD_ANY
            },
            privacyContentRuleCount = rules.count {
                it.patternType == me.insitu.files.core.domain.model.PrivacyPatternType.REGEX ||
                    it.patternType == me.insitu.files.core.domain.model.PrivacyPatternType.BUILTIN_ALGORITHM
            },
            outboundPreviewSetting = when (cfg.previewMode.wire) {
                "ALWAYS" -> OutboundPreviewSetting.ALWAYS
                "OFF" -> OutboundPreviewSetting.OFF
                else -> OutboundPreviewSetting.FIRST_THREE
            },
            outboundPreviewCompletedCount = cfg.confirmedOutboundCount,
            outboundAudits = audits.filter { matchesAuditFilter(it, filter) }.map(::mapAudit),
            auditFilter = filter,
            directoryPolicy = cfg.directoryCategoryPolicy.toDirectoryPolicyUi(),
            authorityTier = cfg.assistantAuthorityTier.toGovernTierUi(),
            skipOutboundPreview = cfg.skipOutboundPreview,
            userPreferences = m2GovernExtras.value.userPreferences
        )
        publishMergedGovernState(m1Coordinator.governState.value, m2GovernExtras.value)
        refreshChatMetadata()
    }

    private fun matchesAuditFilter(entry: OutboundAuditEntry, filter: OutboundAuditFilterUi): Boolean {
        val status = auditStatusOf(entry.result)
        return when (filter) {
            OutboundAuditFilterUi.ALL -> true
            OutboundAuditFilterUi.INTERCEPTED_OR_BUDGET ->
                status == OutboundAuditStatusUi.BLOCKED || status == OutboundAuditStatusUi.BUDGET_BLOCKED
            OutboundAuditFilterUi.CANCELLED -> status == OutboundAuditStatusUi.CANCELLED
            OutboundAuditFilterUi.SUCCESS -> status == OutboundAuditStatusUi.SUCCESS
        }
    }

    private fun auditStatusOf(raw: String): OutboundAuditStatusUi = when (raw.uppercase()) {
        "BLOCKED", "LOCAL_ONLY", "PRIVACY_BLOCKED" -> OutboundAuditStatusUi.BLOCKED
        "BUDGET_BLOCKED" -> OutboundAuditStatusUi.BUDGET_BLOCKED
        "CANCELLED", "PREVIEW_CANCELLED" -> OutboundAuditStatusUi.CANCELLED
        else -> OutboundAuditStatusUi.SUCCESS
    }

    private fun mapAudit(entry: OutboundAuditEntry): OutboundAuditItemUi = OutboundAuditItemUi(
        id = entry.auditId,
        timestampMs = entry.createdAtMs,
        providerName = entry.providerName.orEmpty(),
        host = entry.host.orEmpty(),
        model = entry.model,
        purpose = entry.purpose,
        status = auditStatusOf(entry.result),
        tokens = entry.actualTokens ?: entry.estTokens,
        matchedRuleIds = entry.matchedRuleIds
    )

    private fun OutboundPreviewPayload.toOutboundPreviewUi(): OutboundPreviewUi {
        val host = targetHost.lowercase()
        val isLocal = host == "127.0.0.1" || host == "localhost" || host == "::1" ||
            aiGateway.currentConfig().activeProvider?.isLocalPrivate == true
        val targetKind = if (isLocal) OutboundTargetKind.LOCAL_ENDPOINT else OutboundTargetKind.PUBLIC_PROVIDER
        val firstThree = mode.wire == "FIRST_THREE"
        return OutboundPreviewUi(
            providerName = providerName,
            model = model,
            host = targetHost,
            redactedPayload = actualRequestBodyJson,
            originalPayloadLocalOnly = originalMessagesLocalOnly.joinToString("\n\n"),
            purpose = OutboundPurposeUi.CHAT,
            targetKind = targetKind,
            estimatedTokens = estimatedInputTokens,
            estimatedCostMicros = estimatedCostMicros,
            desensitizeCounts = desensitizeCounts,
            matchedRuleIds = emptyList(),
            attachedFileNames = emptyList(),
            previewStep = if (firstThree) previewIndex else 1,
            previewTotalSteps = if (firstThree) previewQuota else 1,
            showFirstThreeProgress = firstThree,
            isImagePayload = false,
            isOffline = false
        )
    }

    private fun resolvePresetConfig(draft: ByokConfigDraft): me.insitu.files.core.ai.AiProviderConfig {
        val preset = when (draft.presetId) {
            "volcano_ark", "volcengine_ark" -> ProviderPresets.VOLCENGINE_ARK
            "siliconflow" -> ProviderPresets.SILICONFLOW
            "openrouter" -> ProviderPresets.OPENROUTER
            "gemini", "gemini_openai" -> ProviderPresets.GEMINI_OPENAI
            "ollama", ProviderPresets.OLLAMA_LOCAL_ID -> ProviderPresets.OLLAMA_LOCAL
            "deepseek" -> ProviderPresets.DEEPSEEK
            else -> ProviderPresets.CUSTOM
        }
        return preset.copy(
            id = if (draft.presetId == ProviderPresets.CUSTOM.id) ProviderPresets.CUSTOM.id else preset.id,
            displayName = if (preset == ProviderPresets.CUSTOM) "自定义 / Custom" else preset.displayName,
            baseUrl = draft.baseUrl.trim().ifBlank { preset.baseUrl },
            model = draft.model.trim().ifBlank { preset.model }
        )
    }

    private inner class M2GovernActions : GovernActions() {
        // ---- M1 Health & Diagnostic Log Center：完整透传，不丢任何回调 ----
        override fun onRunSelfCheck() = m1Coordinator.governActions.onRunSelfCheck()
        override fun onRefreshLogs() = m1Coordinator.governActions.onRefreshLogs()
        override fun onCopyReport() = m1Coordinator.governActions.onCopyReport()
        override fun onShareLogFile() = m1Coordinator.governActions.onShareLogFile()
        override fun onClearLogs() = m1Coordinator.governActions.onClearLogs()
        override fun onFilterChange(filter: DiagFilter) = m1Coordinator.governActions.onFilterChange(filter)
        override fun onRequestAllFilesPermission() = m1Coordinator.governActions.onRequestAllFilesPermission()
        override fun onOpenAllFilesSettings() = m1Coordinator.governActions.onOpenAllFilesSettings()
        override fun onOpenAppListPermissionSettings() =
            m1Coordinator.governActions.onOpenAppListPermissionSettings()

        override fun onOpenBatterySettings() = m1Coordinator.governActions.onOpenBatterySettings()
        override fun onOpenBackgroundSelfCheck() = m1Coordinator.governActions.onOpenBackgroundSelfCheck()
        override fun onDeepRescan() = m1Coordinator.onDeepRescan()
        override fun onCancelScan() = m1Coordinator.onCancelScan()
        override fun onCopyDiagnosticLogs() = m1Coordinator.governActions.onCopyReport()

        // ---- M2 BYOK / 预算 / 隐私 ----
        override fun onSecureWindowRequired(secure: Boolean) {
            byokSecureWindowHeld = secure
            syncSecureWindow()
        }

        override fun onSaveByokConfig(draft: ByokConfigDraft) {
            val config = resolvePresetConfig(draft)
            val keyChars = draft.apiKey.toCharArray()
            val hasKeyToSave = keyChars.isNotEmpty()
            scope.launch {
                val savedOk = withContext(Dispatchers.IO) {
                    try {
                        aiGateway.configureProvider(config, keyChars.takeIf { it.isNotEmpty() })
                        aiGateway.setPaused(false)
                        budgetLedger.setGlobalPaused(false)
                        aiGateway.setGlobalLocalOnly(false)
                        (aiStateStore as? RoomAiStateStore)?.setByokSkippedLocalOnly(false)
                        _chatState.update { it.copy(localOnly = false) }
                        applyBudgetLimitsFromConfig()
                        val persistedCfg = runCatching { aiStateStore.loadConfig() }.getOrNull()
                        val configVerified = persistedCfg != null &&
                            persistedCfg.activeProvider?.id == config.id &&
                            persistedCfg.providers.any { it.id == config.id }
                        val keyVerified = if (hasKeyToSave || !config.isLocalPrivate) {
                            val readBack = runCatching { aiStateStore.readApiKey(config.id) }.getOrNull()
                            try {
                                readBack != null && readBack.isNotEmpty()
                            } finally {
                                readBack?.fill('\u0000')
                            }
                        } else {
                            true
                        }
                        InSituDiagLog.info(
                            InSituDiagLog.TAG_APP,
                            "byok saved: provider=${config.id}, model=${config.model}, keyVerified=$keyVerified"
                        )
                        runCatching { refreshGovernData() }
                        configVerified && keyVerified
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        InSituDiagLog.error(InSituDiagLog.TAG_APP, "save BYOK config failed", t)
                        false
                    } finally {
                        keyChars.fill('\u0000')
                    }
                }
                _snackbarMessages.tryEmit(
                    context.getString(
                        if (savedOk) R.string.byok_save_success else R.string.byok_save_failed
                    )
                )
            }
            byokSecureWindowHeld = false
            syncSecureWindow()
        }

        override fun onTestByokConnection(draft: ByokConfigDraft) {
            val config = resolvePresetConfig(draft)
            val keyChars = draft.apiKey.toCharArray()
            m2GovernExtras.update { it.copy(byokTestStatus = ByokTestStatus.TESTING, byokTestMessage = null) }
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    try {
                        runCatching {
                            aiGateway.testConnectivity(
                                providerOverride = config,
                                apiKeyOverride = keyChars.takeIf { it.isNotEmpty() }
                            )
                        }.getOrNull()
                    } finally {
                        keyChars.fill('\u0000')
                    }
                }
                val (status, message) = when (result) {
                    is AiResult.Success -> ByokTestStatus.SUCCESS to "连通正常（${config.model}）"
                    is AiResult.BlockedLocalOnly -> ByokTestStatus.INVALID_CONFIG to result.reason
                    is AiResult.BudgetBlocked -> ByokTestStatus.INVALID_CONFIG to "预算熔断中，请稍后再试"
                    is AiResult.Failed -> when {
                        result.httpStatus == 401 || result.httpStatus == 403 ->
                            ByokTestStatus.AUTH_FAILED to "鉴权失败，请检查 API Key"
                        result.errorCode.contains("TIMEOUT", ignoreCase = true) ||
                            result.retryable ->
                            ByokTestStatus.NETWORK_FAILED to "网络或端点不可达"
                        else -> ByokTestStatus.INVALID_CONFIG to result.userMessage
                    }
                    is AiResult.PreviewRequired, null -> ByokTestStatus.NETWORK_FAILED to "连通性自检未完成"
                }
                m2GovernExtras.update { it.copy(byokTestStatus = status, byokTestMessage = message) }
                persistBudgetLedgerSnapshot()
                refreshGovernData()
            }
        }

        override fun onSkipByokConfig() {
            scope.launch(Dispatchers.IO) {
                (aiStateStore as? RoomAiStateStore)?.setByokSkippedLocalOnly(true)
                refreshGovernData()
            }
            byokSecureWindowHeld = false
            syncSecureWindow()
        }

        override fun onTierChange(tier: ByokTier) {
            scope.launch {
                withContext(Dispatchers.IO) {
                    aiGateway.setAutoTier(
                        when (tier) {
                            ByokTier.ACTIVE -> AiAutoTier.ACTIVE
                            ByokTier.MANUAL_ONLY -> AiAutoTier.MANUAL_ONLY
                            else -> AiAutoTier.CONSERVATIVE_AUTO
                        }
                    )
                    refreshGovernData()
                }
            }
        }

        override fun onAiPausedChange(paused: Boolean) {
            scope.launch {
                withContext(Dispatchers.IO) {
                    aiGateway.setPaused(paused)
                    budgetLedger.setGlobalPaused(paused)
                    refreshGovernData()
                }
            }
        }

        override fun onPreviewModeChange(setting: OutboundPreviewSetting) {
            scope.launch {
                withContext(Dispatchers.IO) {
                    aiGateway.setPreviewMode(
                        when (setting) {
                            OutboundPreviewSetting.ALWAYS -> me.insitu.files.core.ai.OutboundPreviewMode.ALWAYS
                            OutboundPreviewSetting.OFF -> me.insitu.files.core.ai.OutboundPreviewMode.OFF
                            else -> me.insitu.files.core.ai.OutboundPreviewMode.FIRST_THREE
                        }
                    )
                    refreshGovernData()
                }
            }
        }

        override fun onDesensitizeChange(enabled: Boolean) {
            scope.launch(Dispatchers.IO) {
                (aiStateStore as? RoomAiStateStore)?.setDesensitizeEnabled(enabled)
                refreshGovernData()
            }
        }

        override fun onAuditFilterChange(filter: OutboundAuditFilterUi) {
            scope.launch(Dispatchers.IO) {
                m2GovernExtras.update { it.copy(auditFilter = filter) }
                refreshGovernData()
            }
        }

        override fun onDirectoryPolicyChange(policy: DirectoryPolicyUi) {
            m2GovernExtras.update { it.copy(directoryPolicy = policy) }
            scope.launch {
                withContext(Dispatchers.IO) {
                    val next = aiGateway.currentConfig().copy(
                        directoryCategoryPolicy = policy.toDomainDirectoryPolicy()
                    )
                    aiStateStore.saveConfig(next)
                    aiGateway.updateConfig(next)
                }
                _snackbarMessages.tryEmit(
                    if (policy == DirectoryPolicyUi.ALLOW_ALL_SOURCES) {
                        "目录归类策略已切换为：允许按来源与应用目录归类"
                    } else {
                        "目录归类策略已切换为：仅按主题归类"
                    }
                )
            }
        }

        override fun onAuthorityTierChange(tier: GovernAuthorityTierUi) {
            applyAuthorityTier(tier.toDomainAuthorityTier())
        }

        override fun onSkipOutboundPreviewChange(skip: Boolean) {
            m2GovernExtras.update { it.copy(skipOutboundPreview = skip) }
            scope.launch {
                withContext(Dispatchers.IO) {
                    val next = aiGateway.currentConfig().copy(skipOutboundPreview = skip)
                    aiStateStore.saveConfig(next)
                    aiGateway.updateConfig(next)
                }
                _snackbarMessages.tryEmit(
                    if (skip) {
                        "已开启跳过外发预演：高敏文件仍强制仅本地处理"
                    } else {
                        "已恢复外发预演确认"
                    }
                )
            }
        }

        override fun onDeleteUserPreference(prefId: String) {
            scope.launch {
                withContext(Dispatchers.IO) {
                    runCatching { db.userPreferenceDao().deleteById(prefId) }
                }
                refreshUserPreferencesUi()
                _snackbarMessages.tryEmit("已删除该条偏好记忆")
            }
        }
    }

    private fun AssistantWorkMode.toChatWorkModeUi(): ChatWorkModeUi = when (this) {
        AssistantWorkMode.CHAT -> ChatWorkModeUi.CHAT
        AssistantWorkMode.WORK -> ChatWorkModeUi.WORK
    }

    private fun ChatWorkModeUi.toDomainWorkMode(): AssistantWorkMode = when (this) {
        ChatWorkModeUi.CHAT -> AssistantWorkMode.CHAT
        ChatWorkModeUi.WORK -> AssistantWorkMode.WORK
    }

    private fun AssistantAuthorityTier.toChatTierUi(): AssistantTierUi = when (this) {
        AssistantAuthorityTier.L1_READ_ONLY -> AssistantTierUi.L1_READ_ONLY
        AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS -> AssistantTierUi.L2_LOGICAL_AUTONOMOUS
        AssistantAuthorityTier.L3_FULL_ACCESS_AUTO_CONFIRM -> AssistantTierUi.L3_FULL_ACCESS_AUTO_CONFIRM
    }

    private fun AssistantTierUi.toDomainAuthorityTier(): AssistantAuthorityTier = when (this) {
        AssistantTierUi.L1_READ_ONLY -> AssistantAuthorityTier.L1_READ_ONLY
        AssistantTierUi.L2_LOGICAL_AUTONOMOUS -> AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS
        AssistantTierUi.L3_FULL_ACCESS_AUTO_CONFIRM -> AssistantAuthorityTier.L3_FULL_ACCESS_AUTO_CONFIRM
    }

    private fun AssistantAuthorityTier.toGovernTierUi(): GovernAuthorityTierUi = when (this) {
        AssistantAuthorityTier.L1_READ_ONLY -> GovernAuthorityTierUi.L1_READ_ONLY
        AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS -> GovernAuthorityTierUi.L2_LOGICAL_AUTONOMOUS
        AssistantAuthorityTier.L3_FULL_ACCESS_AUTO_CONFIRM -> GovernAuthorityTierUi.L3_FULL_ACCESS_AUTO_CONFIRM
    }

    private fun GovernAuthorityTierUi.toDomainAuthorityTier(): AssistantAuthorityTier = when (this) {
        GovernAuthorityTierUi.L1_READ_ONLY -> AssistantAuthorityTier.L1_READ_ONLY
        GovernAuthorityTierUi.L2_LOGICAL_AUTONOMOUS -> AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS
        GovernAuthorityTierUi.L3_FULL_ACCESS_AUTO_CONFIRM -> AssistantAuthorityTier.L3_FULL_ACCESS_AUTO_CONFIRM
    }

    private fun DirectoryCategoryPolicy.toDirectoryPolicyUi(): DirectoryPolicyUi = when (this) {
        DirectoryCategoryPolicy.THEME_ONLY -> DirectoryPolicyUi.THEME_ONLY
        DirectoryCategoryPolicy.ALLOW_ALL_SOURCES -> DirectoryPolicyUi.ALLOW_ALL_SOURCES
    }

    private fun DirectoryPolicyUi.toDomainDirectoryPolicy(): DirectoryCategoryPolicy = when (this) {
        DirectoryPolicyUi.THEME_ONLY -> DirectoryCategoryPolicy.THEME_ONLY
        DirectoryPolicyUi.ALLOW_ALL_SOURCES -> DirectoryCategoryPolicy.ALLOW_ALL_SOURCES
    }

    private fun AssistantAuthorityTier.displayLabel(): String = when (this) {
        AssistantAuthorityTier.L1_READ_ONLY -> "L1 仅只读"
        AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS -> "L2 逻辑自治"
        AssistantAuthorityTier.L3_FULL_ACCESS_AUTO_CONFIRM -> "L3 全权限自动确认"
    }

    private data class M2GovernExtras(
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
        val directoryPolicy: DirectoryPolicyUi = DirectoryPolicyUi.THEME_ONLY,
        val authorityTier: GovernAuthorityTierUi = GovernAuthorityTierUi.L2_LOGICAL_AUTONOMOUS,
        val skipOutboundPreview: Boolean = false,
        val userPreferences: List<UserPreferenceUi> = emptyList()
    )

    companion object {
        const val CLASSIFY_TAB_INDEX = 0
        const val GOVERN_TAB_INDEX = 3
        private const val ATTACHMENT_CANDIDATE_LIMIT = 30
    }
}
