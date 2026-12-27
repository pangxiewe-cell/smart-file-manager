package me.insitu.files.core.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import me.insitu.files.core.ui.InSituRadius
import me.insitu.files.core.ui.InSituSemanticColors
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RelocateFeedbackSheet(
    feedback: RelocateFeedbackState,
    onDismiss: () -> Unit,
    onAction: (RelocateFeedbackState, RelocateAction) -> Unit,
    modifier: Modifier = Modifier
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val colors: InSituSemanticColors = InSituTheme.semanticColors
    val view = LocalView.current
    val focusRequester = remember { FocusRequester() }

    val title = when (feedback) {
        is RelocateFeedbackState.Found -> stringResource(R.string.insitu_ui_relocate_found_title)
        is RelocateFeedbackState.BackInPlace -> stringResource(R.string.insitu_ui_relocate_back_title)
        is RelocateFeedbackState.ContentUpdated -> stringResource(R.string.insitu_ui_relocate_updated_title)
        is RelocateFeedbackState.NotFound -> stringResource(R.string.insitu_ui_relocate_not_found_title)
        is RelocateFeedbackState.SourceUnavailable -> stringResource(R.string.insitu_ui_relocate_unavailable_title)
    }
    val announce = when (feedback) {
        is RelocateFeedbackState.Found -> stringResource(R.string.insitu_ui_relocate_found_announce)
        is RelocateFeedbackState.BackInPlace -> stringResource(R.string.insitu_ui_relocate_back_announce)
        is RelocateFeedbackState.ContentUpdated -> stringResource(R.string.insitu_ui_relocate_updated_announce)
        is RelocateFeedbackState.NotFound -> stringResource(R.string.insitu_ui_relocate_not_found_announce)
        is RelocateFeedbackState.SourceUnavailable -> stringResource(R.string.insitu_ui_relocate_unavailable_announce)
    }

    LaunchedEffect(feedback) {
        focusRequester.requestFocus()
        view.announceForAccessibility(announce)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = modifier,
        shape = RoundedCornerShape(topStart = InSituRadius.radiusSheet, topEnd = InSituRadius.radiusSheet),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = InSituSpacing.xl)
                .padding(bottom = InSituSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.md)
            ) {
                val icon = when (feedback) {
                    is RelocateFeedbackState.Found, is RelocateFeedbackState.BackInPlace -> Icons.Default.CheckCircle
                    is RelocateFeedbackState.ContentUpdated -> Icons.Default.Refresh
                    is RelocateFeedbackState.NotFound -> Icons.Default.Warning
                    is RelocateFeedbackState.SourceUnavailable -> Icons.Default.Info
                }
                val tint = when (feedback) {
                    is RelocateFeedbackState.Found, is RelocateFeedbackState.BackInPlace -> colors.localOnly.foreground
                    else -> colors.modProtection.foreground
                }
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(28.dp)
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(focusRequester)
                        .focusable()
                        .semantics { heading() }
                )
            }

            Text(
                text = feedback.displayName,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )

            when (feedback) {
                is RelocateFeedbackState.Found -> {
                    PathCompareBlock(
                        oldLabel = stringResource(R.string.insitu_ui_relocate_old_path),
                        oldPath = feedback.oldPath,
                        newLabel = stringResource(R.string.insitu_ui_relocate_new_path),
                        newPath = feedback.newPath
                    )
                    Text(
                        text = stringResource(R.string.insitu_ui_relocate_found_note),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    InsituSemanticBadge(
                        text = stringResource(R.string.insitu_ui_badge_moved),
                        icon = Icons.Default.CheckCircle,
                        containerColor = colors.localOnly.container,
                        contentColor = colors.localOnly.onContainer
                    )
                }
                is RelocateFeedbackState.BackInPlace -> {
                    PathBlock(label = stringResource(R.string.insitu_ui_file_real_path), path = feedback.path)
                    Text(
                        text = stringResource(R.string.insitu_ui_relocate_back_note),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                is RelocateFeedbackState.ContentUpdated -> {
                    PathBlock(label = stringResource(R.string.insitu_ui_file_real_path), path = feedback.path)
                    Text(
                        text = stringResource(R.string.insitu_ui_relocate_updated_note),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                is RelocateFeedbackState.NotFound -> {
                    PathBlock(label = stringResource(R.string.insitu_ui_relocate_old_path), path = feedback.oldPath)
                    Text(
                        text = stringResource(
                            R.string.insitu_ui_relocate_last_indexed,
                            formatDateOrUnknown(feedback.lastIndexedAtMs)
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(R.string.insitu_ui_relocate_not_found_note),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(R.string.insitu_ui_relocate_open_disabled),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.irreversible.onContainer
                    )
                }
                is RelocateFeedbackState.SourceUnavailable -> {
                    PathBlock(label = stringResource(R.string.insitu_ui_file_real_path), path = feedback.path)
                    Text(
                        text = stringResource(R.string.insitu_ui_relocate_unavailable_note),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            ActionColumn(
                feedback = feedback,
                onAction = onAction
            )

            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
            ) {
                Text(text = stringResource(R.string.insitu_ui_relocate_close))
            }
        }
    }
}

@Composable
private fun PathCompareBlock(
    oldLabel: String,
    oldPath: String,
    newLabel: String,
    newPath: String
) {
    Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
        PathBlock(label = oldLabel, path = oldPath)
        PathBlock(label = newLabel, path = newPath)
    }
}

@Composable
private fun PathBlock(label: String, path: String) {
    Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Surface(
            shape = RoundedCornerShape(InSituRadius.radiusChip),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth()
        ) {
            MonoPathText(
                path = path,
                modifier = Modifier.padding(InSituSpacing.md)
            )
        }
    }
}

@Composable
private fun ActionColumn(
    feedback: RelocateFeedbackState,
    onAction: (RelocateFeedbackState, RelocateAction) -> Unit
) {
    val primaryMinHeight = Modifier
        .fillMaxWidth()
        .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
    when (feedback) {
        is RelocateFeedbackState.Found -> {
            Button(
                onClick = { onAction(feedback, RelocateAction.UPDATE_INDEX_AND_OPEN) },
                modifier = primaryMinHeight
            ) {
                Text(text = stringResource(R.string.insitu_ui_relocate_update_and_open))
            }
            OutlinedButton(
                onClick = { onAction(feedback, RelocateAction.UPDATE_INDEX_ONLY) },
                modifier = primaryMinHeight
            ) {
                Text(text = stringResource(R.string.insitu_ui_relocate_update_only))
            }
            TextButton(
                onClick = { onAction(feedback, RelocateAction.NOT_NOW) },
                modifier = primaryMinHeight
            ) {
                Text(text = stringResource(R.string.insitu_ui_relocate_not_now))
            }
        }
        is RelocateFeedbackState.BackInPlace -> {
            Button(
                onClick = { onAction(feedback, RelocateAction.ACKNOWLEDGE) },
                modifier = primaryMinHeight
            ) {
                Text(text = stringResource(R.string.insitu_ui_relocate_ok))
            }
        }
        is RelocateFeedbackState.ContentUpdated -> {
            Button(
                onClick = { onAction(feedback, RelocateAction.REPARSE_AND_OPEN) },
                modifier = primaryMinHeight
            ) {
                Text(text = stringResource(R.string.insitu_ui_relocate_reparse_and_open))
            }
            OutlinedButton(
                onClick = { onAction(feedback, RelocateAction.REPARSE_LATER) },
                modifier = primaryMinHeight
            ) {
                Text(text = stringResource(R.string.insitu_ui_relocate_later))
            }
        }
        is RelocateFeedbackState.NotFound -> {
            Button(
                onClick = { onAction(feedback, RelocateAction.RESCAN) },
                modifier = primaryMinHeight
            ) {
                Text(text = stringResource(R.string.insitu_ui_relocate_rescan))
            }
            OutlinedButton(
                onClick = { onAction(feedback, RelocateAction.RESTORE_FROM_INBOX) },
                modifier = primaryMinHeight
            ) {
                Text(text = stringResource(R.string.insitu_ui_relocate_restore_inbox))
            }
            TextButton(
                onClick = { onAction(feedback, RelocateAction.REMOVE_FROM_INDEX) },
                modifier = primaryMinHeight
            ) {
                Text(text = stringResource(R.string.insitu_ui_relocate_remove_index))
            }
        }
        is RelocateFeedbackState.SourceUnavailable -> {
            Button(
                onClick = { onAction(feedback, RelocateAction.REAUTHORIZE) },
                modifier = primaryMinHeight
            ) {
                Text(text = stringResource(R.string.insitu_ui_relocate_reauthorize))
            }
            TextButton(
                onClick = { onAction(feedback, RelocateAction.NOT_NOW) },
                modifier = primaryMinHeight
            ) {
                Text(text = stringResource(R.string.insitu_ui_relocate_not_now))
            }
        }
    }
}
