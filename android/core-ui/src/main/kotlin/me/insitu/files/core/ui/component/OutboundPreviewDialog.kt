package me.insitu.files.core.ui.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.text.NumberFormat
import java.util.Locale
import me.insitu.files.core.ui.InSituShapes
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.NeutralTokenBadge
import me.insitu.files.core.ui.R
import me.insitu.files.core.ui.SemanticTokenBadge

enum class OutboundPurposeUi {
    LABELING,
    CHAT,
    VISION,
    TRANSCRIPTION,
    CLEANUP_RATING
}

enum class OutboundTargetKind {
    PUBLIC_PROVIDER,
    PRIVATE_ENDPOINT,
    LOCAL_ENDPOINT
}

/**
 * Pure-UI snapshot of an outbound preview. [redactedPayload] must be the exact payload body that
 * would be sent (headers and model parameters excluded). [originalPayloadLocalOnly] is never sent.
 */
data class OutboundPreviewUi(
    val providerName: String,
    val model: String,
    val host: String,
    val redactedPayload: String,
    val originalPayloadLocalOnly: String? = null,
    val purpose: OutboundPurposeUi = OutboundPurposeUi.CHAT,
    val targetKind: OutboundTargetKind = OutboundTargetKind.PUBLIC_PROVIDER,
    val estimatedTokens: Int = 0,
    val estimatedCostMicros: Long? = null,
    val desensitizeCounts: Map<String, Int> = emptyMap(),
    val matchedRuleIds: List<String> = emptyList(),
    val attachedFileNames: List<String> = emptyList(),
    val previewStep: Int = 1,
    val previewTotalSteps: Int = 3,
    val showFirstThreeProgress: Boolean = true,
    val isImagePayload: Boolean = false,
    val isOffline: Boolean = false
)

private val placeholderRegex = Regex("\\[(ID|PHONE|CARD|EMAIL)_\\d+\\]")

@Composable
fun OutboundPreviewDialog(
    preview: OutboundPreviewUi,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    onSecureWindowRequired: (Boolean) -> Unit = {}
) {
    var showOriginalLocal by remember(preview.providerName, preview.model) { mutableStateOf(false) }

    LaunchedEffect(Unit) { onSecureWindowRequired(true) }
    DisposableEffect(Unit) {
        onDispose { onSecureWindowRequired(false) }
    }

    Dialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = modifier
                .fillMaxWidth(0.95f)
                .widthIn(max = 560.dp),
            shape = InSituShapes.tile,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(
                modifier = Modifier.padding(InSituSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.insitu_outbound_title),
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.semantics { heading() }
                        )
                        Text(
                            text = stringResource(R.string.insitu_outbound_secure_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(
                        onClick = onCancel,
                        modifier = Modifier.size(InSituSpacing.minTouchTarget)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.insitu_outbound_cancel)
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
                ) {
                    if (preview.showFirstThreeProgress) {
                        val step = preview.previewStep.coerceIn(1, preview.previewTotalSteps.coerceAtLeast(1))
                        SemanticTokenBadge(
                            text = stringResource(
                                R.string.insitu_outbound_first_progress,
                                step,
                                preview.previewTotalSteps.coerceAtLeast(1)
                            ),
                            triple = InSituTheme.semanticColors.aiBudget,
                            icon = {
                                Icon(
                                    imageVector = Icons.Default.Info,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        )
                    }

                    TargetSummaryCard(preview)

                    val totalReplacements = preview.desensitizeCounts.values.sum()
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = InSituShapes.chip,
                        color = MaterialTheme.colorScheme.surfaceContainerLow
                    ) {
                        Column(
                            modifier = Modifier.padding(InSituSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.insitu_outbound_cost_line,
                                    formatGroupedNumber(preview.estimatedTokens),
                                    preview.estimatedCostMicros?.let { micros ->
                                        stringResource(
                                            R.string.insitu_ui_cost_amount,
                                            String.format(Locale.getDefault(), "%.4f", micros / 1_000_000.0)
                                        )
                                    } ?: stringResource(R.string.insitu_ui_cost_unknown)
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = stringResource(R.string.insitu_outbound_cost_disclaimer),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = stringResource(R.string.insitu_outbound_desensitize_summary, totalReplacements),
                                style = MaterialTheme.typography.bodySmall
                            )
                            if (preview.desensitizeCounts.isNotEmpty()) {
                                preview.desensitizeCounts.filterValues { it > 0 }.forEach { (type, count) ->
                                    Text(
                                        text = stringResource(
                                            R.string.insitu_outbound_desensitize_row,
                                            desensitizeTypeLabel(type),
                                            count
                                        ),
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                            if (preview.matchedRuleIds.isNotEmpty()) {
                                Text(
                                    text = stringResource(
                                        R.string.insitu_outbound_rule_ids,
                                        preview.matchedRuleIds.joinToString("、")
                                    ),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            if (preview.attachedFileNames.isNotEmpty()) {
                                Text(
                                    text = stringResource(
                                        R.string.insitu_outbound_attached_files,
                                        preview.attachedFileNames.joinToString("、")
                                    ),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }

                    if (preview.isImagePayload) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                                tint = InSituTheme.semanticColors.localOnly.foreground
                            )
                            Text(
                                text = stringResource(R.string.insitu_outbound_image_note),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                    ) {
                        FilterChip(
                            selected = !showOriginalLocal,
                            onClick = { showOriginalLocal = false },
                            label = { Text(text = stringResource(R.string.insitu_outbound_tab_redacted)) },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = InSituSpacing.minTouchTarget)
                        )
                        FilterChip(
                            selected = showOriginalLocal,
                            onClick = { showOriginalLocal = true },
                            label = { Text(text = stringResource(R.string.insitu_outbound_tab_original)) },
                            enabled = preview.originalPayloadLocalOnly != null,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = InSituSpacing.minTouchTarget)
                        )
                    }

                    if (showOriginalLocal) {
                        SemanticTokenBadge(
                            text = stringResource(R.string.insitu_outbound_local_view_badge),
                            triple = InSituTheme.semanticColors.localOnly,
                            icon = {
                                Icon(
                                    imageVector = Icons.Default.Lock,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        )
                        Text(
                            text = stringResource(R.string.insitu_outbound_local_view_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = InSituTheme.semanticColors.localOnly.foreground
                        )
                    } else {
                        PlaceholderLegend()
                    }

                    val payloadText = if (showOriginalLocal) {
                        preview.originalPayloadLocalOnly.orEmpty()
                    } else {
                        preview.redactedPayload
                    }
                    val payloadDescription = stringResource(R.string.insitu_outbound_payload_a11y)
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = InSituShapes.chip,
                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        SelectionContainer {
                            Text(
                                text = highlightPlaceholders(payloadText),
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                modifier = Modifier
                                    .padding(InSituSpacing.md)
                                    .semantics { contentDescription = payloadDescription }
                            )
                        }
                    }

                    if (preview.isOffline) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = InSituShapes.chip,
                            color = InSituTheme.semanticColors.modProtection.container,
                            contentColor = InSituTheme.semanticColors.modProtection.onContainer
                        ) {
                            Row(
                                modifier = Modifier.padding(InSituSpacing.md),
                                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Warning,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = stringResource(R.string.insitu_outbound_offline_note),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                }

                Text(
                    text = stringResource(R.string.insitu_outbound_byte_promise),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                ) {
                    OutlinedButton(
                        onClick = onCancel,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.insitu_outbound_cancel))
                    }
                    Button(
                        onClick = onConfirm,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.insitu_outbound_confirm))
                    }
                }
            }
        }
    }
}

@Composable
private fun TargetSummaryCard(preview: OutboundPreviewUi) {
    val cleanHost = remember(preview.host) { sanitizeHostForDisplay(preview.host) }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = InSituShapes.chip,
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier.padding(InSituSpacing.md),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = preview.providerName,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f)
                )
                NeutralTokenBadge(text = targetKindLabel(preview.targetKind))
            }
            Text(
                text = stringResource(R.string.insitu_outbound_model_line, preview.model),
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                text = stringResource(R.string.insitu_outbound_host_line, cleanHost),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(R.string.insitu_outbound_purpose_line, purposeLabel(preview.purpose)),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
private fun PlaceholderLegend() {
    val semantic = InSituTheme.semanticColors.aiBudget
    Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
        Text(
            text = stringResource(R.string.insitu_outbound_legend_title),
            style = MaterialTheme.typography.labelLarge
        )
        listOf("ID", "PHONE", "CARD", "EMAIL").chunked(2).forEach { pair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                pair.forEach { type ->
                    Surface(
                        modifier = Modifier.weight(1f),
                        shape = InSituShapes.chip,
                        color = semantic.container,
                        contentColor = semantic.onContainer
                    ) {
                        Row(
                            modifier = Modifier.padding(InSituSpacing.sm),
                            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Lock,
                                contentDescription = null,
                                modifier = Modifier.size(12.dp)
                            )
                            Text(
                                text = stringResource(desensitizeLegendRes(type)),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun highlightPlaceholders(text: String): AnnotatedString {
    val bg = InSituTheme.semanticColors.aiBudget.container
    val fg = InSituTheme.semanticColors.aiBudget.onContainer
    return buildAnnotatedString {
        append(text)
        placeholderRegex.findAll(text).forEach { match ->
            addStyle(
                style = SpanStyle(
                    background = bg,
                    color = fg,
                    fontWeight = FontWeight.Bold
                ),
                start = match.range.first,
                end = match.range.last + 1
            )
        }
    }
}

@Composable
private fun desensitizeTypeLabel(type: String): String = when (type.uppercase(Locale.ROOT)) {
    "ID", "ID_CARD" -> stringResource(R.string.insitu_outbound_type_id)
    "PHONE" -> stringResource(R.string.insitu_outbound_type_phone)
    "CARD", "BANK_CARD" -> stringResource(R.string.insitu_outbound_type_card)
    "EMAIL" -> stringResource(R.string.insitu_outbound_type_email)
    else -> type
}

private fun desensitizeLegendRes(type: String): Int = when (type) {
    "ID" -> R.string.insitu_outbound_legend_id
    "PHONE" -> R.string.insitu_outbound_legend_phone
    "CARD" -> R.string.insitu_outbound_legend_card
    else -> R.string.insitu_outbound_legend_email
}

@Composable
private fun targetKindLabel(kind: OutboundTargetKind): String = when (kind) {
    OutboundTargetKind.PUBLIC_PROVIDER -> stringResource(R.string.insitu_outbound_target_public)
    OutboundTargetKind.PRIVATE_ENDPOINT -> stringResource(R.string.insitu_outbound_target_private)
    OutboundTargetKind.LOCAL_ENDPOINT -> stringResource(R.string.insitu_outbound_target_local)
}

@Composable
private fun purposeLabel(purpose: OutboundPurposeUi): String = when (purpose) {
    OutboundPurposeUi.LABELING -> stringResource(R.string.insitu_outbound_purpose_labeling)
    OutboundPurposeUi.CHAT -> stringResource(R.string.insitu_outbound_purpose_chat)
    OutboundPurposeUi.VISION -> stringResource(R.string.insitu_outbound_purpose_vision)
    OutboundPurposeUi.TRANSCRIPTION -> stringResource(R.string.insitu_outbound_purpose_transcription)
    OutboundPurposeUi.CLEANUP_RATING -> stringResource(R.string.insitu_outbound_purpose_cleanup)
}

@Composable
private fun formatGroupedNumber(value: Int): String =
    remember(value) { NumberFormat.getIntegerInstance(Locale.getDefault()).format(value) }

internal fun sanitizeHostForDisplay(rawHost: String): String {
    return rawHost.trim()
        .removePrefix("https://")
        .removePrefix("http://")
        .substringAfterLast('@')
        .substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
}
