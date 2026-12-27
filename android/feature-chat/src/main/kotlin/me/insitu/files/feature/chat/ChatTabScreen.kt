package me.insitu.files.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import java.util.Locale
import me.insitu.files.core.domain.exec.PendingActionPreview
import me.insitu.files.core.ui.InSituShapes
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.SemanticTokenBadge
import me.insitu.files.core.ui.component.GroundedAnswerCard
import me.insitu.files.core.ui.component.InlinePendingProposalCard
import me.insitu.files.core.ui.component.PendingActionSheet
import me.insitu.files.core.ui.component.SensitiveLocalOnlyCard
import me.insitu.files.core.ui.component.WorkingSetBar

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatTabScreen(
    modifier: Modifier = Modifier,
    state: ChatUiState = ChatUiState(),
    actions: ChatActions = ChatActions()
) {
    var inputText by rememberSaveable(state.currentConversationId) { mutableStateOf("") }
    var showHistorySheet by remember { mutableStateOf(false) }
    var showTierDialog by remember { mutableStateOf(false) }
    var localSheetPreview by remember { mutableStateOf<PendingActionPreview?>(null) }
    val listState = rememberLazyListState()

    val sheetPreview = state.activePendingPreview ?: localSheetPreview
    val isLoading = state.isSending || state.pageState == ChatPageState.S4_LOADING
    val lastAssistantIndex = state.messages.indexOfLast { it is ChatMessageUi.Assistant }

    LaunchedEffect(state.messages.size) {
        if (state.messages.isNotEmpty()) {
            listState.animateScrollToItem(state.messages.lastIndex)
        }
    }

    Column(
        modifier = modifier.fillMaxSize()
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(0.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(
                modifier = Modifier.padding(horizontal = InSituSpacing.lg, vertical = InSituSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = {
                            showHistorySheet = true
                            actions.onOpenHistory()
                        },
                        modifier = Modifier.size(InSituSpacing.minTouchTarget)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Menu,
                            contentDescription = stringResource(R.string.chat_history_open_a11y)
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.chat_assistant_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.semantics { heading() }
                        )
                        val subtitle = state.currentConversationTitle?.takeIf { it.isNotBlank() }
                        if (subtitle != null) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    LocalOnlineTogglePill(
                        localOnly = state.localOnly,
                        onToggle = { actions.onLocalOnlyChange(!state.localOnly) }
                    )
                    TopTokenBadge(state = state)
                }
                ChatModeControlRow(
                    state = state,
                    actions = actions,
                    onOpenTierDialog = { showTierDialog = true }
                )
            }
        }

        WorkingSetBar(
            items = state.workingSet,
            onRemoveItem = actions.onRemoveWorkingSetItem,
            onClear = actions.onClearWorkingSet,
            onItemClick = { chip -> actions.onWorkingSetItemClick(chip.fileId) },
            referenceEcho = state.referenceEcho,
            isReferenceAmbiguous = state.isReferenceAmbiguous,
            modifier = Modifier.padding(horizontal = InSituSpacing.lg, vertical = InSituSpacing.xs)
        )

        if (isLoading) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = InSituSpacing.lg)
            )
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(InSituSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
        ) {
            if (state.messages.isEmpty() && state.pageState != ChatPageState.S4_LOADING) {
                item(key = "chat_s1_examples", contentType = "s1_empty") {
                    S1EmptyExamples(
                        onExampleClick = { example -> actions.onSendMessage(example) }
                    )
                }
            }

            if (state.activeSteps.isNotEmpty() && !isLoading && lastAssistantIndex < 0) {
                item(key = "chat_agent_steps_orphan", contentType = "agent_steps") {
                    AgentStepsCard(steps = state.activeSteps)
                }
            }

            itemsIndexed(
                items = state.messages,
                key = { _, message -> message.id },
                contentType = { _, message -> messageContentType(message) }
            ) { index, message ->
                val showStepsAbove = state.activeSteps.isNotEmpty() &&
                    !isLoading &&
                    index == lastAssistantIndex
                Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)) {
                    if (showStepsAbove) {
                        AgentStepsCard(steps = state.activeSteps)
                    }
                    ChatMessageItem(
                        message = message,
                        actions = actions,
                        onLocalPreview = { preview -> localSheetPreview = preview }
                    )
                }
            }

            if (isLoading) {
                if (state.activeSteps.isNotEmpty()) {
                    item(key = "chat_agent_steps_loading", contentType = "agent_steps") {
                        AgentStepsCard(steps = state.activeSteps)
                    }
                }
                item(key = "chat_loading_row", contentType = "loading") {
                    LoadingStatusCard(state = state, onCancel = actions.onCancelRequest)
                }
            }
        }

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding(),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            tonalElevation = 2.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = InSituSpacing.lg, vertical = InSituSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
            ) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(text = stringResource(R.string.chat_input_hint)) },
                    minLines = 1,
                    maxLines = 4,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            val text = inputText.trim()
                            if (text.isNotEmpty() && !state.isSending) {
                                actions.onSendMessage(text)
                                inputText = ""
                            }
                        }
                    )
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = actions.onAddAttachment,
                        modifier = Modifier.size(InSituSpacing.minTouchTarget)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = stringResource(R.string.chat_add_working_set_a11y)
                        )
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    if (state.isSending) {
                        OutlinedButton(
                            onClick = actions.onCancelRequest,
                            modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                        ) {
                            Text(text = stringResource(R.string.chat_cancel_request))
                        }
                    } else {
                        val canSend = inputText.trim().isNotEmpty()
                        Button(
                            onClick = {
                                val text = inputText.trim()
                                if (text.isNotEmpty()) {
                                    actions.onSendMessage(text)
                                    inputText = ""
                                }
                            },
                            enabled = canSend,
                            modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.size(InSituSpacing.sm))
                            Text(text = stringResource(R.string.chat_send))
                        }
                    }
                }
            }
        }
    }

    if (showHistorySheet) {
        HistoryConversationsSheet(
            conversations = state.conversations,
            currentConversationId = state.currentConversationId,
            onSelect = { id ->
                showHistorySheet = false
                actions.onSelectConversation(id)
            },
            onNewConversation = {
                showHistorySheet = false
                actions.onNewConversation()
            },
            onDismiss = { showHistorySheet = false }
        )
    }

    if (sheetPreview != null) {
        PendingActionSheet(
            preview = sheetPreview,
            onCancel = {
                actions.onCancelPendingAction(sheetPreview.actionId)
                localSheetPreview = null
                actions.onDismissPendingPreview()
            },
            onConfirm = {
                actions.onConfirmPendingAction(sheetPreview.actionId)
                localSheetPreview = null
                actions.onDismissPendingPreview()
            }
        )
    }

    if (showTierDialog) {
        AuthorityTierDialog(
            current = state.authorityTier,
            onSelect = { tier ->
                actions.onAuthorityTierChange(tier)
                showTierDialog = false
            },
            onDismiss = { showTierDialog = false }
        )
    }

    if (state.attachmentPickerVisible) {
        AttachmentPickerDialog(
            query = state.attachmentSearchQuery,
            candidates = state.attachmentCandidates,
            onQueryChange = actions.onAttachmentSearchChange,
            onSelect = actions.onSelectAttachmentFile,
            onDismiss = actions.onDismissAttachmentPicker
        )
    }
}

@Composable
private fun ChatModeControlRow(
    state: ChatUiState,
    actions: ChatActions,
    onOpenTierDialog: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FilterChip(
            selected = state.workMode == ChatWorkModeUi.CHAT,
            onClick = { actions.onWorkModeChange(ChatWorkModeUi.CHAT) },
            label = { Text(text = stringResource(R.string.chat_mode_chat)) },
            modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
        )
        FilterChip(
            selected = state.workMode == ChatWorkModeUi.WORK,
            onClick = { actions.onWorkModeChange(ChatWorkModeUi.WORK) },
            label = { Text(text = stringResource(R.string.chat_mode_work)) },
            modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
        )
        Surface(
            shape = RoundedCornerShape(percent = 50),
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier
                .heightIn(min = InSituSpacing.minTouchTarget)
                .clip(RoundedCornerShape(percent = 50))
                .clickable(role = Role.Button, onClick = onOpenTierDialog)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = InSituSpacing.md),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = stringResource(authorityTierShortRes(state.authorityTier)),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun AuthorityTierDialog(
    current: AssistantTierUi,
    onSelect: (AssistantTierUi) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.chat_tier_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                Text(
                    text = stringResource(R.string.chat_tier_dialog_intro),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                AssistantTierUi.entries.forEach { tier ->
                    val selected = tier == current
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(InSituShapes.tile)
                            .clickable { onSelect(tier) },
                        shape = InSituShapes.tile,
                        color = if (selected) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerLow
                        },
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Column(
                            modifier = Modifier.padding(InSituSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                            ) {
                                Text(
                                    text = stringResource(authorityTierTitleRes(tier)),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f)
                                )
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Default.CheckCircle,
                                        contentDescription = stringResource(R.string.chat_tier_selected_a11y),
                                        modifier = Modifier.size(18.dp),
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                            Text(
                                text = stringResource(authorityTierDescRes(tier)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
            ) {
                Text(text = stringResource(R.string.chat_tier_dialog_close))
            }
        }
    )
}

@Composable
private fun AgentStepsCard(
    steps: List<AgentStepUi>,
    modifier: Modifier = Modifier
) {
    var expanded by rememberSaveable(steps.size) { mutableStateOf(true) }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = InSituShapes.chip,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(InSituSpacing.md),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(InSituShapes.chip)
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                Icon(
                    imageVector = Icons.Default.List,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = stringResource(R.string.chat_agent_steps_title, steps.size),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    contentDescription = stringResource(R.string.chat_agent_steps_toggle_a11y),
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (expanded) {
                steps.sortedBy { it.index }.forEach { step ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                    ) {
                        Icon(
                            imageVector = if (step.ok) Icons.Default.CheckCircle else Icons.Default.Warning,
                            contentDescription = stringResource(
                                if (step.ok) R.string.chat_step_ok_a11y else R.string.chat_step_failed_a11y
                            ),
                            modifier = Modifier.size(16.dp),
                            tint = if (step.ok) {
                                InSituTheme.semanticColors.localOnly.foreground
                            } else {
                                InSituTheme.semanticColors.modProtection.foreground
                            }
                        )
                        Text(
                            text = stringResource(R.string.chat_step_number_format, step.index),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = step.label,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (step.summary.isNotBlank()) {
                                Text(
                                    text = step.summary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AttachmentPickerDialog(
    query: String,
    candidates: List<AttachmentCandidateUi>,
    onQueryChange: (String) -> Unit,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.chat_attachment_picker_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(text = stringResource(R.string.chat_attachment_search_hint)) },
                    singleLine = true,
                    leadingIcon = {
                        Icon(imageVector = Icons.Default.Search, contentDescription = null)
                    }
                )
                if (candidates.isEmpty()) {
                    Text(
                        text = stringResource(R.string.chat_attachment_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 280.dp),
                        verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                    ) {
                        items(
                            items = candidates,
                            key = { item -> item.fileId },
                            contentType = { "attachment_candidate" }
                        ) { item ->
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = InSituSpacing.minTouchTarget)
                                    .clip(InSituShapes.chip)
                                    .clickable { onSelect(item.fileId) },
                                shape = InSituShapes.chip,
                                color = MaterialTheme.colorScheme.surfaceContainerLow
                            ) {
                                Column(
                                    modifier = Modifier.padding(InSituSpacing.sm),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = item.displayName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = item.physicalPath,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
            ) {
                Text(text = stringResource(R.string.chat_attachment_close))
            }
        }
    )
}

@Composable
private fun ChatMessageItem(
    message: ChatMessageUi,
    actions: ChatActions,
    onLocalPreview: (PendingActionPreview) -> Unit
) {
    when (message) {
        is ChatMessageUi.User -> UserMessageBubble(text = message.text)
        is ChatMessageUi.Assistant -> GroundedAnswerCard(
            answer = message.answer,
            onCitationClick = { citation -> actions.onCitationClick(citation.fileId) },
            onPreviewPendingAction = { preview ->
                actions.onPreviewPendingAction(preview)
                onLocalPreview(preview)
            },
            onRequestPendingPreview = actions.onRequestPendingPreview,
            onRelaxSuggestion = actions.onRelaxQuery
        )
        is ChatMessageUi.PendingProposal -> {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(InSituSpacing.sm)) {
                    InlinePendingProposalCard(
                        preview = message.preview,
                        request = message.request,
                        onPreviewClick = {
                            message.preview?.let { preview ->
                                actions.onPreviewPendingAction(preview)
                                onLocalPreview(preview)
                            } ?: message.request?.let(actions.onRequestPendingPreview)
                        }
                    )
                }
            }
        }
        is ChatMessageUi.SensitiveBlock -> SensitiveLocalOnlyCard(
            files = message.files,
            ruleIds = message.ruleIds,
            reason = message.reason,
            onFileClick = { citation -> actions.onCitationClick(citation.fileId) }
        )
        is ChatMessageUi.Clarification -> ClarificationMessageCard(
            message = message,
            onCandidateClick = { fileId -> actions.onSelectCandidate(fileId) }
        )
        is ChatMessageUi.Failure -> FailureMessageCard(
            message = message,
            onRetry = actions.onRetryLast,
            onUseLocal = {
                actions.onLocalOnlyChange(true)
                actions.onUseLocalSearch()
            },
            onOpenGovern = actions.onOpenGovern,
            onOpenPermissionGuide = actions.onOpenPermissionGuide
        )
    }
}

private fun authorityTierShortRes(tier: AssistantTierUi): Int = when (tier) {
    AssistantTierUi.L1_READ_ONLY -> R.string.chat_tier_l1_short
    AssistantTierUi.L2_LOGICAL_AUTONOMOUS -> R.string.chat_tier_l2_short
    AssistantTierUi.L3_FULL_ACCESS_AUTO_CONFIRM -> R.string.chat_tier_l3_short
}

private fun authorityTierTitleRes(tier: AssistantTierUi): Int = when (tier) {
    AssistantTierUi.L1_READ_ONLY -> R.string.chat_tier_l1_title
    AssistantTierUi.L2_LOGICAL_AUTONOMOUS -> R.string.chat_tier_l2_title
    AssistantTierUi.L3_FULL_ACCESS_AUTO_CONFIRM -> R.string.chat_tier_l3_title
}

private fun authorityTierDescRes(tier: AssistantTierUi): Int = when (tier) {
    AssistantTierUi.L1_READ_ONLY -> R.string.chat_tier_l1_desc
    AssistantTierUi.L2_LOGICAL_AUTONOMOUS -> R.string.chat_tier_l2_desc
    AssistantTierUi.L3_FULL_ACCESS_AUTO_CONFIRM -> R.string.chat_tier_l3_desc
}

@Composable
private fun TopTokenBadge(state: ChatUiState) {
    val totalTokens = (state.lastTurnInputTokens + state.lastTurnOutputTokens).coerceAtLeast(0)
    val formattedTokens = NumberFormat.getIntegerInstance(Locale.getDefault()).format(totalTokens)
    val costText = state.lastTurnCostMicros?.let { micros ->
        stringResource(
            R.string.chat_cost_amount_format,
            String.format(Locale.getDefault(), "%.4f", micros / 1_000_000.0)
        )
    }
    val label = when {
        state.localOnly || totalTokens == 0 -> stringResource(R.string.chat_turn_zero_tokens)
        costText != null && state.isLastTurnEstimated -> stringResource(R.string.chat_turn_tokens_with_cost, formattedTokens, costText)
        else -> stringResource(R.string.chat_turn_tokens_only, formattedTokens)
    }
    SemanticTokenBadge(
        text = label,
        triple = if (state.localOnly || totalTokens == 0) {
            InSituTheme.semanticColors.localOnly
        } else {
            InSituTheme.semanticColors.aiBudget
        }
    )
}

@Composable
private fun ChatStatusBanners(state: ChatUiState, actions: ChatActions) {
    val showPermissionDegraded = state.pageState == ChatPageState.S2_DEGRADED || state.hasDegradedPermission
    if (showPermissionDegraded) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = InSituShapes.chip,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(
                modifier = Modifier.padding(InSituSpacing.md),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
            ) {
                Text(
                    text = state.degradedMessage?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.chat_s2_banner_default),
                    style = MaterialTheme.typography.bodyMedium
                )
                OutlinedButton(
                    onClick = actions.onOpenPermissionGuide,
                    modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.chat_view_permission_guide))
                }
            }
        }
    }

    val localReasonRes = when {
        state.isBudgetExhausted -> R.string.chat_s3_reason_budget
        state.isAiPaused -> R.string.chat_s3_reason_paused
        state.isOffline -> R.string.chat_s3_reason_offline
        state.localOnly -> R.string.chat_s3_reason_switch
        else -> R.string.chat_s3_reason_no_key
    }
    val showLocalBanner = state.pageState == ChatPageState.S3_LOCAL_ONLY ||
        state.localOnly || state.isAiPaused || state.isBudgetExhausted || state.isOffline ||
        (!state.hasApiKey && state.messages.isNotEmpty())
    if (showLocalBanner) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = InSituShapes.chip,
            color = InSituTheme.semanticColors.localOnly.container,
            contentColor = InSituTheme.semanticColors.localOnly.onContainer
        ) {
            Column(
                modifier = Modifier.padding(InSituSpacing.md),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                ) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.chat_local_mode_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Text(text = stringResource(localReasonRes), style = MaterialTheme.typography.bodySmall)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                ) {
                    OutlinedButton(
                        onClick = {
                            actions.onLocalOnlyChange(true)
                            actions.onUseLocalSearch()
                        },
                        modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.chat_use_local_search))
                    }
                    TextButton(
                        onClick = actions.onOpenGovern,
                        modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.chat_go_govern_byok))
                    }
                }
            }
        }
    }

    if (state.pageState == ChatPageState.S5_PARTIAL_ERROR || state.partialErrorCount > 0 || !state.partialErrorSummary.isNullOrBlank()) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = InSituShapes.chip,
            color = InSituTheme.semanticColors.modProtection.container,
            contentColor = InSituTheme.semanticColors.modProtection.onContainer
        ) {
            Column(
                modifier = Modifier.padding(InSituSpacing.md),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                Text(
                    text = state.partialErrorSummary?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.chat_s5_banner_default, state.partialErrorCount),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Row(horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                    OutlinedButton(
                        onClick = actions.onRetryLast,
                        modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.chat_retry))
                    }
                    TextButton(
                        onClick = {
                            actions.onLocalOnlyChange(true)
                            actions.onUseLocalSearch()
                        },
                        modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.chat_switch_local_short))
                    }
                }
            }
        }
    }
}

@Composable
private fun LocalOnlineTogglePill(
    localOnly: Boolean,
    onToggle: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(percent = 50),
        color = if (localOnly) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier
            .padding(end = InSituSpacing.xs)
            .clip(RoundedCornerShape(percent = 50))
            .clickable(role = Role.Button, onClick = onToggle)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = InSituSpacing.sm, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (localOnly) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
            Text(
                text = stringResource(if (localOnly) R.string.chat_pill_local else R.string.chat_pill_online),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun S1EmptyExamples(onExampleClick: (String) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = InSituSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
    ) {
        Text(
            text = stringResource(R.string.chat_s1_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = stringResource(R.string.chat_s1_lead),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        val examples = listOf(
            stringResource(R.string.chat_example_1),
            stringResource(R.string.chat_example_2),
            stringResource(R.string.chat_example_3)
        )
        examples.forEach { example ->
            OutlinedButton(
                onClick = { onExampleClick(example) },
                shape = RoundedCornerShape(percent = 50),
                contentPadding = PaddingValues(horizontal = InSituSpacing.md, vertical = InSituSpacing.xs),
                modifier = Modifier.heightIn(min = 40.dp)
            ) {
                Text(text = example, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun UserMessageBubble(text: String) {
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Surface(
            modifier = Modifier.widthIn(max = 340.dp),
            shape = InSituShapes.tile,
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(horizontal = InSituSpacing.lg, vertical = InSituSpacing.md)
            )
        }
    }
}

@Composable
private fun ClarificationMessageCard(
    message: ChatMessageUi.Clarification,
    onCandidateClick: (String) -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(InSituSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
        ) {
            Text(
                text = message.prompt?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.chat_clarification_default),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            if (message.candidates.isEmpty()) {
                Text(
                    text = stringResource(R.string.chat_clarification_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            message.candidates.forEach { candidate ->
                OutlinedButton(
                    onClick = { onCandidateClick(candidate.fileId) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = candidate.displayName)
                }
                Text(
                    text = stringResource(R.string.chat_candidate_path_format, candidate.physicalPath),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun FailureMessageCard(
    message: ChatMessageUi.Failure,
    onRetry: () -> Unit,
    onUseLocal: () -> Unit,
    onOpenGovern: () -> Unit,
    onOpenPermissionGuide: () -> Unit
) {
    val (whatRes, reasonRes, nextRes) = failureCopyRes(message.kind)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(InSituSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = InSituTheme.semanticColors.modProtection.foreground
                )
                Text(
                    text = stringResource(whatRes),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Text(
                text = stringResource(R.string.chat_error_reason_format, stringResource(reasonRes)),
                style = MaterialTheme.typography.bodyMedium
            )
            if (!message.errorDetail.isNullOrBlank()) {
                Text(
                    text = message.errorDetail.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = stringResource(R.string.chat_error_next_format, stringResource(nextRes)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                if (message.canRetry && message.kind != ChatFailureKind.AUTH_REJECTED) {
                    OutlinedButton(
                        onClick = onRetry,
                        modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.chat_retry))
                    }
                }
                if (message.kind == ChatFailureKind.AUTH_REJECTED) {
                    OutlinedButton(
                        onClick = onOpenGovern,
                        modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.chat_go_govern_byok))
                    }
                }
                if (message.kind == ChatFailureKind.PERMISSION_LIMITED) {
                    OutlinedButton(
                        onClick = onOpenPermissionGuide,
                        modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.chat_view_permission_guide))
                    }
                }
                TextButton(
                    onClick = onUseLocal,
                    modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.chat_switch_local_short))
                }
            }
        }
    }
}

private fun failureCopyRes(kind: ChatFailureKind): Triple<Int, Int, Int> = when (kind) {
    ChatFailureKind.AUTH_REJECTED -> Triple(
        R.string.chat_err_auth_what,
        R.string.chat_err_auth_reason,
        R.string.chat_err_auth_next
    )
    ChatFailureKind.RATE_LIMITED -> Triple(
        R.string.chat_err_rate_what,
        R.string.chat_err_rate_reason,
        R.string.chat_err_rate_next
    )
    ChatFailureKind.NETWORK_OFFLINE -> Triple(
        R.string.chat_err_offline_what,
        R.string.chat_err_offline_reason,
        R.string.chat_err_offline_next
    )
    ChatFailureKind.TIMEOUT -> Triple(
        R.string.chat_err_timeout_what,
        R.string.chat_err_timeout_reason,
        R.string.chat_err_timeout_next
    )
    ChatFailureKind.PERMISSION_LIMITED -> Triple(
        R.string.chat_err_perm_what,
        R.string.chat_err_perm_reason,
        R.string.chat_err_perm_next
    )
    ChatFailureKind.UNKNOWN -> Triple(
        R.string.chat_err_unknown_what,
        R.string.chat_err_unknown_reason,
        R.string.chat_err_unknown_next
    )
}

@Composable
private fun LoadingStatusCard(state: ChatUiState, onCancel: () -> Unit) {
    val isModel = state.loadingKind == ChatLoadingKind.MODEL_WAIT && !state.localOnly
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = InSituShapes.chip,
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier.padding(InSituSpacing.md),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                Icon(
                    imageVector = if (isModel) Icons.Default.Info else Icons.Default.Search,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = if (isModel) {
                        stringResource(
                            R.string.chat_loading_model,
                            state.loadingModelName?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.chat_loading_default_model),
                            state.loadingEstimatedTokens?.let { tokens ->
                                stringResource(R.string.chat_loading_est_tokens, tokens)
                            } ?: stringResource(R.string.chat_loading_est_unknown)
                        )
                    } else {
                        stringResource(R.string.chat_loading_local)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
            }
            if (!isModel) {
                Text(
                    text = stringResource(R.string.chat_loading_local_hint, state.indexedCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
            ) {
                Text(text = stringResource(R.string.chat_cancel_request))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HistoryConversationsSheet(
    conversations: List<ConversationSummaryUi>,
    currentConversationId: String?,
    onSelect: (String) -> Unit,
    onNewConversation: () -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = InSituSpacing.lg)
                .padding(bottom = InSituSpacing.xxl),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
        ) {
            Text(
                text = stringResource(R.string.chat_history_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { heading() }
            )
            Button(
                onClick = onNewConversation,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = InSituSpacing.minTouchTarget)
            ) {
                Icon(imageVector = Icons.Default.Add, contentDescription = null)
                Spacer(modifier = Modifier.size(InSituSpacing.sm))
                Text(text = stringResource(R.string.chat_new_conversation))
            }
            if (conversations.isEmpty()) {
                Text(
                    text = stringResource(R.string.chat_history_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = InSituSpacing.md)
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                ) {
                    items(
                        items = conversations,
                        key = { item -> item.id },
                        contentType = { "conversation_item" }
                    ) { conversation ->
                        val selected = conversation.id == currentConversationId
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = InSituSpacing.minTouchTarget)
                                .clickable { onSelect(conversation.id) },
                            shape = InSituShapes.chip,
                            color = if (selected) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerLow
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(InSituSpacing.md),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.List,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = conversation.title,
                                    style = MaterialTheme.typography.bodyLarge,
                                    modifier = Modifier.weight(1f)
                                )
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Default.CheckCircle,
                                        contentDescription = stringResource(R.string.chat_history_current),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun messageContentType(message: ChatMessageUi): String = when (message) {
    is ChatMessageUi.User -> "msg_user"
    is ChatMessageUi.Assistant -> "msg_assistant_answer"
    is ChatMessageUi.PendingProposal -> "msg_pending_proposal"
    is ChatMessageUi.SensitiveBlock -> "msg_sensitive_block"
    is ChatMessageUi.Clarification -> "msg_clarification"
    is ChatMessageUi.Failure -> "msg_failure"
}
