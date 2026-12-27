package me.insitu.files.core.ui.component

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.insitu.files.core.ui.InSituShapes
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.R
import me.insitu.files.core.ui.SemanticTokenBadge

/** One file chip in the recent working sets (up to 3 turns retained by the caller). */
data class WorkingSetChipUi(
    val fileId: String,
    val title: String,
    val path: String,
    val ordinal: Int,
    val turnIndex: Int = 1,
    val sourceBadge: SourceBadge = SourceBadge.NONE
)

/**
 * Horizontal chip strip for recent working sets, with single removal, clear and local reference echo.
 * When more than 3 turn indexes are supplied, only the latest 3 turns are rendered.
 */
@Composable
fun WorkingSetBar(
    items: List<WorkingSetChipUi>,
    onRemoveItem: (String) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
    onItemClick: (WorkingSetChipUi) -> Unit = {},
    referenceEcho: String? = null,
    isReferenceAmbiguous: Boolean = false,
    maxTurns: Int = 3
) {
    val recentTurns = items.map { it.turnIndex }.distinct().sortedDescending().take(maxOf(1, maxTurns)).toSet()
    val visibleItems = items.filter { it.turnIndex in recentTurns }
        .sortedWith(compareByDescending<WorkingSetChipUi> { it.turnIndex }.thenBy { it.ordinal })
    val hasEcho = !referenceEcho.isNullOrBlank()

    if (visibleItems.isEmpty() && !hasEcho) return

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
    ) {
        if (visibleItems.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.insitu_ui_ws_title, visibleItems.size),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(
                    onClick = onClear,
                    modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.insitu_ui_ws_clear))
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                visibleItems.forEach { chip ->
                    val removeDescription = stringResource(R.string.insitu_ui_ws_remove_a11y, chip.title)
                    val chipDescription = stringResource(
                        R.string.insitu_ui_ws_chip_a11y,
                        chip.ordinal,
                        chip.title,
                        chip.path
                    )
                    Surface(
                        shape = RoundedCornerShape(InSituSpacing.lg),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSurface
                    ) {
                        Row(
                            modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = { onItemClick(chip) },
                                modifier = Modifier
                                    .heightIn(min = InSituSpacing.minTouchTarget)
                                    .semantics { contentDescription = chipDescription }
                            ) {
                                Text(
                                    text = stringResource(R.string.insitu_ui_ws_chip_label, chip.ordinal, chip.title),
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            IconButton(
                                onClick = { onRemoveItem(chip.fileId) },
                                modifier = Modifier
                                    .size(InSituSpacing.minTouchTarget)
                                    .semantics { contentDescription = removeDescription }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        if (hasEcho) {
            val echoColor = if (isReferenceAmbiguous) {
                InSituTheme.semanticColors.modProtection
            } else {
                InSituTheme.semanticColors.localOnly
            }
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = InSituShapes.chip,
                color = echoColor.container,
                contentColor = echoColor.onContainer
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
                    Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                        Text(
                            text = if (isReferenceAmbiguous) {
                                stringResource(R.string.insitu_ui_ws_reference_ambiguous, referenceEcho.orEmpty())
                            } else {
                                stringResource(R.string.insitu_ui_ws_reference_echo, referenceEcho.orEmpty())
                            },
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = stringResource(R.string.insitu_ui_ws_reference_local_note),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }
        }
    }
}

/** Small non-interactive label used when callers need to expose local-only working set status. */
@Composable
fun WorkingSetLocalBadge(modifier: Modifier = Modifier) {
    SemanticTokenBadge(
        text = stringResource(R.string.insitu_ui_ws_local_badge),
        triple = InSituTheme.semanticColors.localOnly,
        modifier = modifier
    )
}
