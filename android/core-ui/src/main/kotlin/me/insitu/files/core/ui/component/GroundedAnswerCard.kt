package me.insitu.files.core.ui.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import java.util.Locale
import me.insitu.files.core.domain.chat.FileBrief
import me.insitu.files.core.domain.exec.PendingActionCreateRequest
import me.insitu.files.core.domain.exec.PendingActionPreview
import me.insitu.files.core.domain.exec.PendingActionType
import me.insitu.files.core.ui.InSituShapes
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.NeutralTokenBadge
import me.insitu.files.core.ui.R
import me.insitu.files.core.ui.SemanticTokenBadge

/** Verified file citation rendered as a clickable card with its real physical path. */
data class CitationFileUi(
    val fileId: String,
    val displayName: String,
    val physicalPath: String,
    val sourceLabel: String? = null,
    val sizeBytes: Long? = null,
    val isSensitive: Boolean = false
)

fun FileBrief.toCitationFileUi(): CitationFileUi = CitationFileUi(
    fileId = fileId,
    displayName = title,
    physicalPath = path,
    sizeBytes = sizeBytes,
    isSensitive = sensitiveFlag
)

data class AnswerUsageUi(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val estimatedCostMicros: Long? = null,
    val isEstimatedUsage: Boolean = true,
    val isCacheHit: Boolean = false,
    val modelName: String? = null,
    val toolCallCount: Int = 0
)

data class GroundedAnswerUi(
    val answerText: String,
    val citations: List<CitationFileUi> = emptyList(),
    val localHit: Boolean = false,
    val isLocalOnlyMode: Boolean = false,
    val usage: AnswerUsageUi = AnswerUsageUi(),
    val removedCitationCount: Int = 0,
    val citationNotice: String? = null,
    val sensitiveBlocked: Boolean = false,
    val sensitiveFiles: List<CitationFileUi> = emptyList(),
    val sensitiveRuleIds: List<String> = emptyList(),
    val sensitiveBlockReason: String? = null,
    val pendingPreview: PendingActionPreview? = null,
    val pendingRequest: PendingActionCreateRequest? = null,
    val relaxSuggestions: List<String> = emptyList(),
    val toolResultsTruncated: Boolean = false
)

@Composable
fun GroundedAnswerCard(
    answer: GroundedAnswerUi,
    onCitationClick: (CitationFileUi) -> Unit,
    modifier: Modifier = Modifier,
    onPreviewPendingAction: (PendingActionPreview) -> Unit = {},
    onRequestPendingPreview: (PendingActionCreateRequest) -> Unit = {},
    onViewBlockReason: (() -> Unit)? = null,
    onRelaxSuggestion: (String) -> Unit = {}
) {
    val semantic = InSituTheme.semanticColors
    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(InSituSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
        ) {
            CostBadgeRow(answer = answer)

            if (answer.isLocalOnlyMode) {
                SemanticTokenBadge(
                    text = stringResource(R.string.insitu_ui_answer_local_only_mode),
                    triple = semantic.localOnly,
                    icon = {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                )
            }

            val bodyText = remember(answer.answerText, answer.citations) {
                stripRawCitationMarkers(answer.answerText, answer.citations)
            }
            val hasPending = answer.pendingPreview != null || answer.pendingRequest != null
            if (bodyText.isNotBlank()) {
                Text(
                    text = bodyText,
                    style = MaterialTheme.typography.bodyLarge
                )
            } else if (answer.citations.isEmpty() && !hasPending && !answer.sensitiveBlocked) {
                Text(
                    text = stringResource(R.string.insitu_ui_answer_no_results),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium
                )
            }

            if (answer.toolResultsTruncated) {
                Text(
                    text = stringResource(R.string.insitu_ui_answer_truncated_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            val removedCount = answer.removedCitationCount
            if (removedCount > 0 || !answer.citationNotice.isNullOrBlank()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = InSituShapes.chip,
                    color = semantic.modProtection.container,
                    contentColor = semantic.modProtection.onContainer
                ) {
                    Row(
                        modifier = Modifier.padding(InSituSpacing.sm),
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = answer.citationNotice?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.insitu_ui_answer_removed_citations, removedCount),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            answer.citations.forEach { citation ->
                CitationFileCard(
                    citation = citation,
                    onClick = { onCitationClick(citation) }
                )
            }

            if (bodyText.isBlank() && answer.citations.isEmpty() && !hasPending) {
                val defaultSuggestions = listOf(
                    stringResource(R.string.insitu_ui_answer_relax_time),
                    stringResource(R.string.insitu_ui_answer_relax_scope),
                    stringResource(R.string.insitu_ui_answer_relax_keyword)
                )
                val suggestions = answer.relaxSuggestions.ifEmpty { defaultSuggestions }
                Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                    suggestions.forEach { suggestion ->
                        OutlinedButton(
                            onClick = { onRelaxSuggestion(suggestion) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = InSituSpacing.minTouchTarget)
                        ) {
                            Text(text = suggestion)
                        }
                    }
                }
            }

            if (answer.sensitiveBlocked) {
                SensitiveLocalOnlyCard(
                    files = answer.sensitiveFiles,
                    ruleIds = answer.sensitiveRuleIds,
                    reason = answer.sensitiveBlockReason,
                    onFileClick = onCitationClick,
                    onViewReason = onViewBlockReason
                )
            }

            InlinePendingProposalCard(
                preview = answer.pendingPreview,
                request = answer.pendingRequest,
                onPreviewClick = {
                    answer.pendingPreview?.let(onPreviewPendingAction)
                        ?: answer.pendingRequest?.let(onRequestPendingPreview)
                }
            )
        }
    }
}

@Composable
private fun CostBadgeRow(answer: GroundedAnswerUi) {
    val semantic = InSituTheme.semanticColors
    var expanded by remember(answer.usage.modelName, answer.usage.inputTokens) { mutableStateOf(false) }
    val numberFormat = remember { NumberFormat.getIntegerInstance(Locale.getDefault()) }
    val costText = answer.usage.estimatedCostMicros?.let { micros ->
        stringResource(
            R.string.insitu_ui_cost_amount,
            String.format(Locale.getDefault(), "%.4f", micros / 1_000_000.0)
        )
    } ?: stringResource(R.string.insitu_ui_cost_unknown)

    val primaryBadge = when {
        answer.localHit || (answer.isLocalOnlyMode && answer.usage.inputTokens == 0 && answer.usage.outputTokens == 0) -> {
            stringResource(R.string.insitu_ui_answer_local_hit_zero)
        }
        answer.usage.isEstimatedUsage -> {
            stringResource(
                R.string.insitu_ui_answer_cost_estimated,
                numberFormat.format(answer.usage.inputTokens),
                numberFormat.format(answer.usage.outputTokens),
                costText
            )
        }
        else -> {
            stringResource(
                R.string.insitu_ui_answer_cost_actual,
                numberFormat.format(answer.usage.inputTokens),
                numberFormat.format(answer.usage.outputTokens),
                costText
            )
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { expanded = !expanded }
                .heightIn(min = InSituSpacing.minTouchTarget),
            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (answer.localHit || (answer.isLocalOnlyMode && answer.usage.inputTokens == 0 && answer.usage.outputTokens == 0)) {
                SemanticTokenBadge(
                    text = primaryBadge,
                    triple = semantic.localOnly,
                    icon = {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                )
            } else {
                SemanticTokenBadge(
                    text = primaryBadge,
                    triple = semantic.aiBudget
                )
            }
            if (answer.usage.isCacheHit) {
                NeutralTokenBadge(text = stringResource(R.string.insitu_ui_answer_cache_hit))
            }
            Icon(
                imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                contentDescription = stringResource(
                    if (expanded) R.string.insitu_ui_answer_collapse_usage else R.string.insitu_ui_answer_expand_usage
                ),
                modifier = Modifier.size(20.dp)
            )
        }
        if (expanded) {
            Text(
                text = stringResource(
                    R.string.insitu_ui_answer_usage_detail,
                    answer.usage.modelName?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.insitu_ui_answer_default_model),
                    answer.usage.toolCallCount
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(R.string.insitu_ui_answer_cost_disclaimer),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun CitationFileCard(
    citation: CitationFileUi,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val pathA11y = stringResource(R.string.insitu_ui_file_path_a11y, citation.physicalPath)
    val cardA11y = stringResource(R.string.insitu_ui_answer_citation_a11y, citation.displayName, citation.physicalPath)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .semantics { contentDescription = cardA11y },
        shape = InSituShapes.tile,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = InSituSpacing.minTouchTarget)
                .padding(InSituSpacing.md),
            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.List,
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
            ) {
                Text(
                    text = citation.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = stringResource(R.string.insitu_ui_answer_path_line, citation.physicalPath),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { contentDescription = pathA11y }
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    citation.sourceLabel?.takeIf { it.isNotBlank() }?.let { label ->
                        NeutralTokenBadge(text = label)
                    }
                    citation.sizeBytes?.let { bytes ->
                        Text(
                            text = formatFileSize(bytes),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (citation.isSensitive) {
                        NeutralTokenBadge(
                            text = stringResource(R.string.insitu_ui_badge_local_only),
                            containerColor = InSituTheme.semanticColors.localOnly.container,
                            contentColor = InSituTheme.semanticColors.localOnly.onContainer
                        )
                    }
                }
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun SensitiveLocalOnlyCard(
    files: List<CitationFileUi>,
    ruleIds: List<String>,
    reason: String?,
    modifier: Modifier = Modifier,
    onFileClick: (CitationFileUi) -> Unit = {},
    onViewReason: (() -> Unit)? = null
) {
    val semantic = InSituTheme.semanticColors.localOnly
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = InSituShapes.tile,
        color = semantic.container,
        contentColor = semantic.onContainer,
        border = BorderStroke(1.dp, semantic.foreground.copy(alpha = 0.4f))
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
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = stringResource(R.string.insitu_ui_sensitive_lock_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                SemanticTokenBadge(
                    text = stringResource(R.string.insitu_ui_badge_local_only),
                    triple = semantic
                )
            }
            Text(
                text = reason?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.insitu_ui_sensitive_lock_default_reason),
                style = MaterialTheme.typography.bodyMedium
            )
            if (ruleIds.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.insitu_ui_sensitive_lock_rules, ruleIds.joinToString("、")),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            files.forEach { file ->
                CitationFileCard(citation = file, onClick = { onFileClick(file) })
            }
            Text(
                text = stringResource(R.string.insitu_ui_sensitive_lock_next_step),
                style = MaterialTheme.typography.bodySmall
            )
            if (onViewReason != null) {
                OutlinedButton(
                    onClick = onViewReason,
                    modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.insitu_ui_sensitive_view_reason))
                }
            }
        }
    }
}

@Composable
fun InlinePendingProposalCard(
    preview: PendingActionPreview?,
    request: PendingActionCreateRequest?,
    onPreviewClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (preview == null && request == null) return
    val count = preview?.totalCount ?: request?.items?.size ?: 0
    val title = preview?.title?.takeIf { it.isNotBlank() } ?: previewTypeLabel(
        preview?.actionType ?: request?.actionType ?: PendingActionType.MOVE,
        count
    )
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = androidx.compose.material3.CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer
        )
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
                    imageVector = Icons.Default.Info,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = stringResource(R.string.insitu_ui_pending_inline_title, title, count),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
            }
            Text(
                text = stringResource(R.string.insitu_pa_creator_label, stringResource(R.string.insitu_pa_creator_ai)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(R.string.insitu_ui_pending_inline_note),
                style = MaterialTheme.typography.bodySmall
            )
            Button(
                onClick = onPreviewClick,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = InSituSpacing.minTouchTarget)
            ) {
                Text(text = stringResource(R.string.insitu_ui_pending_preview_button))
            }
        }
    }
}

@Composable
private fun previewTypeLabel(type: PendingActionType, count: Int): String = when (type) {
    PendingActionType.MOVE -> stringResource(R.string.insitu_pa_title_move, count)
    PendingActionType.RENAME -> stringResource(R.string.insitu_pa_title_rename, count)
    PendingActionType.RECYCLE -> stringResource(R.string.insitu_pa_title_recycle, count)
    PendingActionType.RESTORE -> stringResource(R.string.insitu_pa_title_restore, count)
    PendingActionType.UNDO -> stringResource(R.string.insitu_pa_title_undo, count)
    PendingActionType.CREATE_DIR -> stringResource(R.string.insitu_pa_title_create_dir)
    PendingActionType.EXTRACT_ZIP -> stringResource(R.string.insitu_pa_title_extract, count)
    PendingActionType.RESIDUAL_CLEAN -> stringResource(R.string.insitu_pa_title_residual, count)
    PendingActionType.PURGE_RECYCLE -> stringResource(R.string.insitu_pa_title_purge, count)
    PendingActionType.INBOX_INGEST -> stringResource(R.string.insitu_pa_title_inbox_ingest, count)
}

private fun stripRawCitationMarkers(text: String, citations: List<CitationFileUi>): String {
    val namesById = citations.associateBy({ it.fileId }, { it.displayName })
    val regex = Regex("\\[file:([A-Za-z0-9_\\-]{1,64})\\]")
    return text.replace(regex) { match -> namesById[match.groupValues[1]] ?: "" }
        .replace(Regex("[ \\t]{2,}"), " ")
        .replace(Regex(" *\\n *"), "\n")
        .trim()
}
