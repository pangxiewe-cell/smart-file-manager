package me.insitu.files.core.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import me.insitu.files.core.ui.InSituRadius
import me.insitu.files.core.ui.InSituSemanticColors
import me.insitu.files.core.ui.InSituShapes
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.R

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CategoryGridTile(
    data: CategoryTileData,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onProtectedClick: (() -> Unit)? = null,
    onRescan: (() -> Unit)? = null,
    onViewSources: (() -> Unit)? = null
) {
    val label = categoryLabel(data.category)
    val countText = formatCount(data.itemCount)
    val sizeText = formatFileSize(data.totalSizeBytes)
    val colors: InSituSemanticColors = InSituTheme.semanticColors

    val subViewTexts = data.subViewBadges.map { badge ->
        when (badge.kind) {
            CategorySubViewKind.INFOGRAPHIC -> stringResource(R.string.insitu_ui_category_sub_infographic, badge.count)
            CategorySubViewKind.TORRENT -> stringResource(R.string.insitu_ui_category_sub_torrent, badge.count)
            CategorySubViewKind.OLD_APK -> stringResource(R.string.insitu_ui_category_sub_old_apk, badge.count)
            CategorySubViewKind.PENDING_CONFIRM -> stringResource(R.string.insitu_ui_category_sub_pending, badge.count)
        }
    }
    val separator = stringResource(R.string.insitu_ui_a11y_separator)
    val loadingLabel = stringResource(R.string.insitu_ui_category_loading)
    val baseDescription = stringResource(
        R.string.insitu_ui_category_a11y,
        label,
        countText,
        sizeText
    )
    val protectedDescription = if (data.protectedCount > 0) {
        stringResource(R.string.insitu_ui_category_protected_a11y, data.protectedCount)
    } else {
        ""
    }
    val degradedDescription = stringResource(R.string.insitu_ui_category_degraded_a11y)
    val emptyDescription = stringResource(R.string.insitu_ui_category_empty)
    val description = if (data.state == CategoryTileState.LOADING) {
        loadingLabel + separator + label
    } else {
        val parts = mutableListOf<String>()
        parts.add(baseDescription)
        if (subViewTexts.isNotEmpty()) parts.add(subViewTexts.joinToString(separator))
        if (data.protectedCount > 0) parts.add(protectedDescription)
        if (data.state == CategoryTileState.DEGRADED) parts.add(degradedDescription)
        if (data.state == CategoryTileState.EMPTY) parts.add(emptyDescription)
        parts.joinToString(separator)
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 124.dp)
            .clip(InSituShapes.tile)
            .clickable(
                enabled = data.state != CategoryTileState.LOADING,
                role = Role.Button,
                onClick = onClick
            ),
        shape = InSituShapes.tile,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(InSituSpacing.md),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
        ) {
            if (data.state == CategoryTileState.LOADING) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics(mergeDescendants = true) { contentDescription = description },
                    verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainer)
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.8f)
                            .height(14.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainer)
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.55f)
                            .height(12.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainer)
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics(mergeDescendants = true) {
                            contentDescription = description
                            heading()
                        },
                    verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = categoryIcon(data.category),
                                contentDescription = null,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                    Text(
                        text = label,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 3
                    )
                    Text(
                        text = stringResource(R.string.insitu_ui_category_meta, countText, sizeText),
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontFeatureSettings = "tnum"
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (subViewTexts.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                        ) {
                            data.subViewBadges.forEachIndexed { index, badge ->
                                InsituNeutralBadge(
                                    text = subViewTexts[index],
                                    icon = subViewIcon(badge.kind)
                                )
                            }
                        }
                    }
                    if (data.state == CategoryTileState.DEGRADED) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = null,
                                tint = colors.modProtection.foreground,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = stringResource(R.string.insitu_ui_category_degraded),
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.modProtection.onContainer
                            )
                        }
                    }
                    if (data.state == CategoryTileState.EMPTY) {
                        Text(
                            text = stringResource(R.string.insitu_ui_category_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (data.state == CategoryTileState.EMPTY) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                    ) {
                        if (onRescan != null) {
                            TextButton(
                                onClick = onRescan,
                                modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                            ) {
                                Text(text = stringResource(R.string.insitu_ui_category_empty_rescan))
                            }
                        }
                        if (onViewSources != null) {
                            TextButton(
                                onClick = onViewSources,
                                modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                            ) {
                                Text(text = stringResource(R.string.insitu_ui_category_empty_sources))
                            }
                        }
                    }
                }

                if (data.protectedCount > 0) {
                    val protectedText = stringResource(R.string.insitu_ui_category_protected, data.protectedCount)
                    Row(
                        modifier = Modifier
                            .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                            .clip(InSituShapes.chip)
                            .clickable(
                                enabled = onProtectedClick != null,
                                role = Role.Button,
                                onClick = { onProtectedClick?.invoke() }
                            )
                            .padding(horizontal = InSituSpacing.xs),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        InsituSemanticBadge(
                            text = protectedText,
                            icon = Icons.Default.CheckCircle,
                            containerColor = colors.modProtection.container,
                            contentColor = colors.modProtection.onContainer,
                            contentDescription = stringResource(
                                R.string.insitu_ui_category_protected_a11y,
                                data.protectedCount
                            )
                        )
                    }
                }
            }
        }
    }
}

private fun subViewIcon(kind: CategorySubViewKind): ImageVector = when (kind) {
    CategorySubViewKind.INFOGRAPHIC -> Icons.Default.Info
    CategorySubViewKind.TORRENT -> Icons.AutoMirrored.Filled.List
    CategorySubViewKind.OLD_APK -> Icons.Default.Info
    CategorySubViewKind.PENDING_CONFIRM -> Icons.Default.Info
}
