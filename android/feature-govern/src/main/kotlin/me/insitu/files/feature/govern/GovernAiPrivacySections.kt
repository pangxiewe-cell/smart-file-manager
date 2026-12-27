package me.insitu.files.feature.govern

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import me.insitu.files.core.ui.InSituShapes
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.NeutralTokenBadge
import me.insitu.files.core.ui.SemanticTokenBadge
import me.insitu.files.core.ui.component.ByokPresetOption
import me.insitu.files.core.ui.component.OnboardingGuideSection

private val auditTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT)

@Composable
fun ByokBudgetCard(
    state: GovernUiState,
    actions: GovernActions,
    onConfigureKey: (String) -> Unit
) {
    val semantic = InSituTheme.semanticColors
    val activeProvider = state.byokProviders.firstOrNull { it.isActive }
        ?: state.byokProviders.firstOrNull { it.presetId == state.activePresetId }
    val showKeyConfigured = state.hasByokKey && !state.byokSkippedLocalOnly

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(InSituSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                Text(
                    text = stringResource(R.string.govern_byok_card_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() }
                )
                Text(
                    text = stringResource(R.string.govern_byok_card_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                when {
                    state.aiPaused -> SemanticTokenBadge(
                        text = stringResource(R.string.govern_byok_status_paused),
                        triple = semantic.aiBudget,
                        icon = { SmallGovernIcon(Icons.Default.Warning) }
                    )
                    showKeyConfigured -> SemanticTokenBadge(
                        text = stringResource(R.string.govern_byok_status_configured),
                        triple = semantic.localOnly,
                        icon = { SmallGovernIcon(Icons.Default.CheckCircle) }
                    )
                    else -> NeutralTokenBadge(text = stringResource(R.string.govern_byok_status_local))
                }
            }

            if (activeProvider != null && (state.hasByokKey || activeProvider.isLocalEndpoint)) {
                Text(
                    text = stringResource(
                        R.string.govern_byok_active_provider,
                        activeProvider.displayName.ifBlank { activeProvider.presetId },
                        activeProvider.model.ifBlank { "-" }
                    ),
                    style = MaterialTheme.typography.bodyMedium
                )
            } else {
                Text(
                    text = stringResource(R.string.govern_byok_no_provider),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (state.byokProviders.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.govern_byok_providers_list_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                state.byokProviders.take(7).forEach { provider ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = InSituShapes.tile,
                        color = MaterialTheme.colorScheme.surfaceContainerLow
                    ) {
                        Row(
                            modifier = Modifier.padding(InSituSpacing.sm),
                            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = provider.displayName.ifBlank { provider.presetId },
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                if (provider.model.isNotBlank()) {
                                    Text(
                                        text = provider.model,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                                    if (provider.isLocalEndpoint) {
                                        NeutralTokenBadge(text = stringResource(R.string.govern_byok_local_endpoint_tag))
                                    } else {
                                        NeutralTokenBadge(
                                            text = stringResource(
                                                if (provider.hasApiKey) R.string.govern_byok_provider_has_key
                                                else R.string.govern_byok_provider_no_key
                                            )
                                        )
                                    }
                                }
                            }
                            OutlinedButton(
                                onClick = { onConfigureKey(provider.presetId) },
                                contentPadding = PaddingValues(horizontal = InSituSpacing.md, vertical = InSituSpacing.xs),
                                modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                            ) {
                                Text(text = stringResource(R.string.govern_byok_edit_action))
                            }
                        }
                    }
                }
            }

            Button(
                onClick = { onConfigureKey(state.activePresetId.ifBlank { "deepseek" }) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = InSituSpacing.minTouchTarget)
            ) {
                Text(text = stringResource(R.string.govern_byok_configure_action))
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = InSituShapes.tile,
                color = MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                Column(
                    modifier = Modifier.padding(InSituSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
                ) {
                    BudgetProgressBlock(
                        label = stringResource(R.string.govern_budget_daily_label),
                        used = state.todayUsedTokens,
                        limit = state.dailyTokenLimit
                    )
                    BudgetProgressBlock(
                        label = stringResource(R.string.govern_budget_monthly_label),
                        used = state.monthUsedTokens,
                        limit = state.monthlyTokenLimit
                    )
                    Text(
                        text = stringResource(R.string.govern_budget_ok_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                Text(
                    text = stringResource(R.string.govern_tier_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                ByokTier.values().forEach { tier ->
                    FilterChip(
                        selected = state.byokTier == tier,
                        onClick = { actions.onTierChange(tier) },
                        label = {
                            Text(
                                text = stringResource(
                                    when (tier) {
                                        ByokTier.CONSERVATIVE_AUTO -> R.string.govern_tier_conservative
                                        ByokTier.ACTIVE -> R.string.govern_tier_active
                                        ByokTier.MANUAL_ONLY -> R.string.govern_tier_manual
                                    }
                                )
                            )
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = InSituSpacing.minTouchTarget)
                    )
                }
                Text(
                    text = stringResource(
                        when (state.byokTier) {
                            ByokTier.CONSERVATIVE_AUTO -> R.string.govern_tier_desc_conservative
                            ByokTier.ACTIVE -> R.string.govern_tier_desc_active
                            ByokTier.MANUAL_ONLY -> R.string.govern_tier_desc_manual
                        }
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = state.aiPaused,
                        role = Role.Switch,
                        onValueChange = { actions.onAiPausedChange(it) }
                    ),
                shape = InSituShapes.tile,
                color = if (state.aiPaused) semantic.aiBudget.container else MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                Row(
                    modifier = Modifier.padding(InSituSpacing.md),
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.govern_ai_pause_label),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = stringResource(R.string.govern_ai_pause_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = state.aiPaused,
                        onCheckedChange = null
                    )
                }
            }
        }
    }
}

@Composable
private fun BudgetProgressBlock(
    label: String,
    used: Long,
    limit: Long
) {
    val semantic = InSituTheme.semanticColors
    val ratio = if (limit > 0L) (used.toFloat() / limit.toFloat()).coerceIn(0f, 1f) else 0f
    val percent = (ratio * 100f).toInt()
    val progressColor = when {
        ratio >= 1f -> semantic.irreversible.foreground
        ratio >= 0.8f -> semantic.aiBudget.foreground
        else -> MaterialTheme.colorScheme.primary
    }
    val formatter = NumberFormat.getIntegerInstance(Locale.getDefault())

    Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        LinearProgressIndicator(
            progress = { ratio },
            color = progressColor,
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            text = stringResource(R.string.govern_budget_usage_format, formatter.format(used), formatter.format(limit), percent),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        when {
            ratio >= 1f -> SemanticTokenBadge(
                text = stringResource(R.string.govern_budget_circuit_badge),
                triple = semantic.irreversible,
                icon = { SmallGovernIcon(Icons.Default.Warning) }
            )
            ratio >= 0.8f -> SemanticTokenBadge(
                text = stringResource(R.string.govern_budget_warn_badge),
                triple = semantic.aiBudget,
                icon = { SmallGovernIcon(Icons.Default.Info) }
            )
            else -> Unit
        }
    }
}

@Composable
fun ByokKeyDialog(
    initialPresetId: String,
    state: GovernUiState,
    onDismiss: () -> Unit,
    actions: GovernActions
) {
    val initialOption = ByokPresetOption.entries.firstOrNull { it.presetId == initialPresetId }
        ?: ByokPresetOption.DEEPSEEK

    fun initialBaseUrl(option: ByokPresetOption): String {
        val existing = state.byokProviders.firstOrNull { it.presetId == option.presetId }
        return existing?.baseUrl?.takeIf { it.isNotBlank() } ?: option.defaultBaseUrl
    }

    fun initialModel(option: ByokPresetOption): String {
        val existing = state.byokProviders.firstOrNull { it.presetId == option.presetId }
        return existing?.model?.takeIf { it.isNotBlank() } ?: option.defaultModel
    }

    var selectedPreset by remember { mutableStateOf(initialOption) }
    var baseUrl by remember { mutableStateOf(initialBaseUrl(initialOption)) }
    var model by remember { mutableStateOf(initialModel(initialOption)) }
    // API key is intentionally kept in plain remember (never rememberSaveable / Bundle).
    var keyInput by remember { mutableStateOf("") }
    var keyVisible by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { actions.onSecureWindowRequired(true) }
    DisposableEffect(Unit) {
        onDispose { actions.onSecureWindowRequired(false) }
    }

    val existingForPreset = state.byokProviders.firstOrNull { it.presetId == selectedPreset.presetId }
    val canSave = baseUrl.isNotBlank() && model.isNotBlank() &&
        (selectedPreset.isLocalEndpoint || keyInput.isNotBlank() || existingForPreset?.hasApiKey == true)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .widthIn(max = 560.dp),
            shape = InSituShapes.card,
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(
                modifier = Modifier.padding(InSituSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        tint = InSituTheme.semanticColors.localOnly.foreground
                    )
                    Text(
                        text = stringResource(R.string.govern_key_dialog_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
                ) {
                    Text(
                        text = stringResource(R.string.govern_key_dialog_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                        Text(
                            text = stringResource(R.string.govern_key_preset_label),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        ByokPresetOption.entries.chunked(3).forEach { rowPresets ->
                            Row(horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                                rowPresets.forEach { preset ->
                                    FilterChip(
                                        selected = selectedPreset == preset,
                                        onClick = {
                                            selectedPreset = preset
                                            baseUrl = initialBaseUrl(preset)
                                            model = initialModel(preset)
                                        },
                                        label = {
                                            Text(
                                                text = stringResource(preset.labelRes),
                                                style = MaterialTheme.typography.labelMedium,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        },
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = InSituSpacing.minTouchTarget)
                                    )
                                }
                                repeat(3 - rowPresets.size) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }

                    OutlinedTextField(
                        value = keyInput,
                        onValueChange = { keyInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(text = stringResource(R.string.govern_key_field_label)) },
                        placeholder = {
                            Text(
                                text = stringResource(
                                    if (selectedPreset.isLocalEndpoint) R.string.govern_key_field_placeholder_local
                                    else R.string.govern_key_field_placeholder_keep
                                )
                            )
                        },
                        singleLine = true,
                        visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        trailingIcon = {
                            TextButton(
                                onClick = { keyVisible = !keyVisible },
                                modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                            ) {
                                Text(
                                    text = stringResource(
                                        if (keyVisible) R.string.govern_key_hide_action else R.string.govern_key_show_action
                                    )
                                )
                            }
                        }
                    )
                    Text(
                        text = stringResource(R.string.govern_key_security_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(R.string.govern_byok_saved_keys_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(text = stringResource(R.string.govern_base_url_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                    )

                    OutlinedTextField(
                        value = model,
                        onValueChange = { model = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(text = stringResource(R.string.govern_model_label)) },
                        singleLine = true
                    )

                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = InSituShapes.tile,
                        color = MaterialTheme.colorScheme.surfaceContainer
                    ) {
                        Column(
                            modifier = Modifier.padding(InSituSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                        ) {
                            Text(
                                text = stringResource(R.string.govern_self_test_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            ByokTestStatusBadge(status = state.byokTestStatus)
                            if (!state.byokTestMessage.isNullOrBlank()) {
                                Text(
                                    text = state.byokTestMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Text(
                                text = stringResource(R.string.govern_self_test_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedButton(
                                onClick = {
                                    actions.onTestByokConnection(
                                        ByokConfigDraft(
                                            presetId = selectedPreset.presetId,
                                            baseUrl = baseUrl.trim(),
                                            model = model.trim(),
                                            apiKey = keyInput
                                        )
                                    )
                                },
                                enabled = state.byokTestStatus != ByokTestStatus.TESTING,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = InSituSpacing.minTouchTarget)
                            ) {
                                if (state.byokTestStatus == ByokTestStatus.TESTING) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp
                                    )
                                    Spacer(modifier = Modifier.size(InSituSpacing.sm))
                                    Text(text = stringResource(R.string.govern_self_test_testing))
                                } else {
                                    Text(text = stringResource(R.string.govern_self_test_action))
                                }
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                    Button(
                        onClick = {
                            actions.onSaveByokConfig(
                                ByokConfigDraft(
                                    presetId = selectedPreset.presetId,
                                    baseUrl = baseUrl.trim(),
                                    model = model.trim(),
                                    apiKey = keyInput
                                )
                            )
                            onDismiss()
                        },
                        enabled = canSave,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.govern_key_save_action))
                    }
                    OutlinedButton(
                        onClick = {
                            actions.onSkipByokConfig()
                            onDismiss()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.govern_key_skip_action))
                    }
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.govern_key_cancel_action))
                    }
                }
            }
        }
    }
}

@Composable
private fun ByokTestStatusBadge(status: ByokTestStatus) {
    val semantic = InSituTheme.semanticColors
    when (status) {
        ByokTestStatus.SUCCESS -> SemanticTokenBadge(
            text = stringResource(R.string.govern_test_status_success),
            triple = semantic.localOnly,
            icon = { SmallGovernIcon(Icons.Default.CheckCircle) }
        )
        ByokTestStatus.AUTH_FAILED -> SemanticTokenBadge(
            text = stringResource(R.string.govern_test_status_auth_failed),
            triple = semantic.irreversible,
            icon = { SmallGovernIcon(Icons.Default.Warning) }
        )
        ByokTestStatus.NETWORK_FAILED -> SemanticTokenBadge(
            text = stringResource(R.string.govern_test_status_network_failed),
            triple = semantic.modProtection,
            icon = { SmallGovernIcon(Icons.Default.Warning) }
        )
        ByokTestStatus.INVALID_CONFIG -> SemanticTokenBadge(
            text = stringResource(R.string.govern_test_status_invalid_config),
            triple = semantic.modProtection,
            icon = { SmallGovernIcon(Icons.Default.Info) }
        )
        ByokTestStatus.TESTING -> SemanticTokenBadge(
            text = stringResource(R.string.govern_self_test_testing),
            triple = semantic.aiBudget,
            icon = { SmallGovernIcon(Icons.Default.Info) }
        )
        ByokTestStatus.IDLE -> NeutralTokenBadge(text = stringResource(R.string.govern_test_status_idle))
    }
}

@Composable
fun PrivacyFirewallAuditCard(
    state: GovernUiState,
    actions: GovernActions
) {
    val semantic = InSituTheme.semanticColors
    val filteredAudits = remember(state.outboundAudits, state.auditFilter) {
        state.outboundAudits
            .filter { item ->
                when (state.auditFilter) {
                    OutboundAuditFilterUi.ALL -> true
                    OutboundAuditFilterUi.INTERCEPTED_OR_BUDGET ->
                        item.status == OutboundAuditStatusUi.BLOCKED || item.status == OutboundAuditStatusUi.BUDGET_BLOCKED
                    OutboundAuditFilterUi.CANCELLED -> item.status == OutboundAuditStatusUi.CANCELLED
                    OutboundAuditFilterUi.SUCCESS -> item.status == OutboundAuditStatusUi.SUCCESS
                }
            }
            .sortedByDescending { it.timestampMs }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(InSituSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                Text(
                    text = stringResource(R.string.govern_fw_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() }
                )
                Text(
                    text = stringResource(R.string.govern_fw_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                SemanticTokenBadge(
                    text = stringResource(R.string.govern_local_only_badge),
                    triple = semantic.localOnly,
                    icon = { SmallGovernIcon(Icons.Default.Lock) }
                )
            }

            FirewallLayerRow(
                text = stringResource(R.string.govern_fw_layer_dir, state.privacyDirRuleCount)
            )
            FirewallLayerRow(
                text = stringResource(R.string.govern_fw_layer_name, state.privacyNameRuleCount)
            )
            FirewallLayerRow(
                text = stringResource(R.string.govern_fw_layer_content, state.privacyContentRuleCount)
            )

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = state.privacyDesensitizeEnabled,
                        role = Role.Switch,
                        onValueChange = { actions.onDesensitizeChange(it) }
                    ),
                shape = InSituShapes.tile,
                color = MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                Row(
                    modifier = Modifier.padding(InSituSpacing.md),
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.govern_fw_desensitize_label),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = stringResource(R.string.govern_fw_desensitize_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = state.privacyDesensitizeEnabled,
                        onCheckedChange = null
                    )
                }
            }

            AssistantPolicyControls(state = state, actions = actions)

            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                Text(
                    text = stringResource(R.string.govern_fw_preview_label),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                ) {
                    listOf(
                        OutboundPreviewSetting.FIRST_THREE to R.string.govern_fw_preview_opt_first_three,
                        OutboundPreviewSetting.ALWAYS to R.string.govern_fw_preview_opt_always,
                        OutboundPreviewSetting.OFF to R.string.govern_fw_preview_opt_off
                    ).forEach { (setting, labelRes) ->
                        FilterChip(
                            selected = state.outboundPreviewSetting == setting,
                            onClick = { actions.onPreviewModeChange(setting) },
                            label = { Text(text = stringResource(labelRes)) },
                            modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                        )
                    }
                }
                if (state.outboundPreviewSetting == OutboundPreviewSetting.FIRST_THREE) {
                    Text(
                        text = stringResource(
                            R.string.govern_fw_preview_progress,
                            state.outboundPreviewCompletedCount.coerceIn(0, 3)
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                Text(
                    text = stringResource(R.string.govern_audit_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() }
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                ) {
                    listOf(
                        OutboundAuditFilterUi.ALL to R.string.govern_filter_all,
                        OutboundAuditFilterUi.INTERCEPTED_OR_BUDGET to R.string.govern_audit_filter_intercepted,
                        OutboundAuditFilterUi.CANCELLED to R.string.govern_audit_filter_cancelled,
                        OutboundAuditFilterUi.SUCCESS to R.string.govern_audit_filter_success
                    ).forEach { (filter, labelRes) ->
                        FilterChip(
                            selected = state.auditFilter == filter,
                            onClick = { actions.onAuditFilterChange(filter) },
                            label = { Text(text = stringResource(labelRes)) },
                            modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                        )
                    }
                }

                if (filteredAudits.isEmpty()) {
                    Text(
                        text = stringResource(R.string.govern_audit_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    filteredAudits.take(10).forEach { item ->
                        OutboundAuditRow(item = item)
                    }
                    if (filteredAudits.size > 10) {
                        Text(
                            text = stringResource(R.string.govern_audit_more_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.govern_audit_privacy_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun FirewallLayerRow(text: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = InSituShapes.tile,
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Row(
            modifier = Modifier.padding(InSituSpacing.md),
            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.CheckCircle,
                contentDescription = null,
                tint = InSituTheme.semanticColors.localOnly.foreground,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun OutboundAuditRow(item: OutboundAuditItemUi) {
    val semantic = InSituTheme.semanticColors
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = InSituShapes.tile,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(InSituSpacing.md),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                when (item.status) {
                    OutboundAuditStatusUi.BLOCKED -> SemanticTokenBadge(
                        text = stringResource(R.string.govern_audit_status_blocked),
                        triple = semantic.modProtection,
                        icon = { SmallGovernIcon(Icons.Default.Lock) }
                    )
                    OutboundAuditStatusUi.BUDGET_BLOCKED -> SemanticTokenBadge(
                        text = stringResource(R.string.govern_audit_status_budget),
                        triple = semantic.aiBudget,
                        icon = { SmallGovernIcon(Icons.Default.Warning) }
                    )
                    OutboundAuditStatusUi.CANCELLED -> NeutralTokenBadge(
                        text = stringResource(R.string.govern_audit_status_cancelled)
                    )
                    OutboundAuditStatusUi.SUCCESS -> SemanticTokenBadge(
                        text = stringResource(R.string.govern_audit_status_success),
                        triple = semantic.localOnly,
                        icon = { SmallGovernIcon(Icons.Default.CheckCircle) }
                    )
                }
                if (item.timestampMs > 0L) {
                    val timeText = remember(item.timestampMs) {
                        auditTimeFormatter.format(
                            Instant.ofEpochMilli(item.timestampMs).atZone(ZoneId.systemDefault())
                        )
                    }
                    Text(
                        text = timeText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Text(
                text = stringResource(
                    R.string.govern_audit_item_meta,
                    item.host.ifBlank { item.providerName },
                    item.model.ifBlank { "-" },
                    item.tokens
                ),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (item.purpose.isNotBlank()) {
                Text(
                    text = item.purpose,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (item.matchedRuleIds.isNotEmpty()) {
                Text(
                    text = stringResource(
                        R.string.govern_audit_rules_hit,
                        item.matchedRuleIds.joinToString(", ")
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
fun PermissionRomEntryCard(
    state: GovernUiState,
    onOpenGuide: (OnboardingGuideSection) -> Unit
) {
    val semantic = InSituTheme.semanticColors
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(InSituSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = stringResource(R.string.govern_perm_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() }
                )
            }
            Text(
                text = stringResource(R.string.govern_perm_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(R.string.govern_perm_rom_list),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.govern_health_l1),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = InSituSpacing.sm)
                )
                if (state.health.hasAllFilesAccess) {
                    SemanticTokenBadge(
                        text = stringResource(R.string.govern_status_granted),
                        triple = semantic.localOnly,
                        icon = { SmallGovernIcon(Icons.Default.CheckCircle) }
                    )
                } else {
                    SemanticTokenBadge(
                        text = stringResource(R.string.govern_status_not_granted),
                        triple = semantic.modProtection,
                        icon = { SmallGovernIcon(Icons.Default.Warning) }
                    )
                }
            }
            Button(
                onClick = { onOpenGuide(OnboardingGuideSection.ONBOARDING) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = InSituSpacing.minTouchTarget)
            ) {
                Text(text = stringResource(R.string.govern_perm_open_guide))
            }
        }
    }
}

@Composable
private fun SmallGovernIcon(imageVector: androidx.compose.ui.graphics.vector.ImageVector) {
    Icon(
        imageVector = imageVector,
        contentDescription = null,
        modifier = Modifier.size(14.dp)
    )
}
