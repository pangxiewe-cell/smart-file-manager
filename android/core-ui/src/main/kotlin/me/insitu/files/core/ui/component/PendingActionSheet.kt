package me.insitu.files.core.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.insitu.files.core.domain.exec.ActionCreator
import me.insitu.files.core.domain.exec.ConflictStrategy
import me.insitu.files.core.domain.exec.PendingActionPreview
import me.insitu.files.core.domain.exec.PendingActionType
import me.insitu.files.core.domain.exec.PendingPreviewItem
import me.insitu.files.core.ui.InSituRadius
import me.insitu.files.core.ui.InSituSemanticColors
import me.insitu.files.core.ui.InSituShapes
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.R

private const val REDLINE_MAX_COUNT = 500
private const val REDLINE_MAX_BYTES = 5L * 1024L * 1024L * 1024L
private const val BATCH_PAGE_SIZE = 20
private const val LARGE_LIST_THRESHOLD = 200

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PendingActionSheet(
    preview: PendingActionPreview,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
    onDismissRequest: () -> Unit = onCancel,
    extraDisableReason: String? = null,
    nowMs: Long = System.currentTimeMillis()
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val colors: InSituSemanticColors = InSituTheme.semanticColors
    val separator = stringResource(R.string.insitu_ui_a11y_separator)

    var showAllItems by remember(preview.actionId) { mutableStateOf(false) }
    var redLineChecked by remember(preview.actionId) { mutableStateOf(false) }
    var confirmLocked by remember(preview.actionId) { mutableStateOf(false) }

    LaunchedEffect(confirmLocked) {
        if (confirmLocked) {
            delay(500)
            confirmLocked = false
        }
    }

    val expired = nowMs >= preview.expiresAtMs
    val redLineRequired = preview.totalCount > REDLINE_MAX_COUNT || preview.totalBytes > REDLINE_MAX_BYTES
    val totalSizeText = formatFileSize(preview.totalBytes)
    val releaseText = formatFileSize(preview.estimatedReleasableBytes)
    val hasSamePath = preview.items.isNotEmpty() && preview.items.all { item ->
        item.targetPath != null && item.sourcePath == item.targetPath
    }
    val allLocked = preview.items.isNotEmpty() && preview.items.all { !it.selectable || it.lockedReason != null }
    val zeroRelease = preview.estimatedReleasableBytes <= 0L &&
        preview.actionType in setOf(
            PendingActionType.RECYCLE,
            PendingActionType.RESIDUAL_CLEAN,
            PendingActionType.PURGE_RECYCLE
        )
    val noPreviewData = preview.items.isEmpty() || preview.totalCount <= 0

    val disableReasons = mutableListOf<String>()
    if (noPreviewData) disableReasons.add(stringResource(R.string.insitu_pa_disable_no_preview))
    if (expired) disableReasons.add(stringResource(R.string.insitu_pa_disable_expired))
    if (!preview.canExecute && preview.disableReason.isNullOrBlank()) {
        disableReasons.add(stringResource(R.string.insitu_pa_disable_not_executable))
    }
    preview.disableReason?.takeIf { it.isNotBlank() }?.let { disableReasons.add(it) }
    if (hasSamePath) disableReasons.add(stringResource(R.string.insitu_pa_disable_same_path))
    if (zeroRelease) disableReasons.add(stringResource(R.string.insitu_pa_disable_zero_release))
    if (allLocked) disableReasons.add(stringResource(R.string.insitu_pa_disable_locked_all))
    if (redLineRequired && !redLineChecked) disableReasons.add(stringResource(R.string.insitu_pa_disable_redline))
    extraDisableReason?.takeIf { it.isNotBlank() }?.let { disableReasons.add(it) }
    val distinctDisableReasons = disableReasons.distinct()

    val title = pendingTitle(preview.actionType, preview.totalCount)
    val creatorLabel = creatorLabel(preview.creator)
    val confirmLabel = confirmButtonLabel(preview.actionType)
    val canConfirm = distinctDisableReasons.isEmpty() && !confirmLocked

    val confirmDescription = when {
        distinctDisableReasons.isNotEmpty() -> stringResource(R.string.insitu_pa_disable_a11y, distinctDisableReasons.first())
        preview.actionType == PendingActionType.PURGE_RECYCLE -> stringResource(
            R.string.insitu_pa_confirm_a11y_irreversible,
            confirmLabel,
            preview.totalCount
        )
        else -> stringResource(R.string.insitu_pa_confirm_a11y, confirmLabel, preview.totalCount)
    }

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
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
            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() }
                )
                InsituNeutralBadge(
                    text = stringResource(R.string.insitu_pa_creator_label, creatorLabel),
                    icon = Icons.Default.Info
                )
            }

            Surface(
                shape = InSituShapes.card,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(InSituSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                ) {
                    Text(
                        text = stringResource(R.string.insitu_pa_impact_scope),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(
                            R.string.insitu_pa_count_and_size,
                            preview.totalCount,
                            totalSizeText
                        ),
                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.insitu_pa_releasable, releaseText),
                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Text(
                text = stringResource(R.string.insitu_pa_source_to_target),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )

            if (preview.actionType in setOf(
                    PendingActionType.MOVE,
                    PendingActionType.RENAME,
                    PendingActionType.EXTRACT_ZIP,
                    PendingActionType.INBOX_INGEST
                )
            ) {
                Text(
                    text = stringResource(R.string.insitu_pa_conflict_auto_rename),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            val visibleItems = if (showAllItems) preview.items else preview.items.take(BATCH_PAGE_SIZE)
            if (showAllItems && preview.items.size > LARGE_LIST_THRESHOLD) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                ) {
                    itemsIndexed(visibleItems, key = { index, item -> "${item.itemId}-$index" }) { index, item ->
                        val previousDir = if (index == 0) null else {
                            visibleItems[index - 1].sourcePath.substringBeforeLast('/', "")
                        }
                        PendingPreviewItemRow(
                            item = item,
                            actionType = preview.actionType,
                            directoryHeader = if (preview.items.size > 1) {
                                item.sourcePath.substringBeforeLast('/', "").takeIf { it != previousDir }
                            } else {
                                null
                            }
                        )
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                    visibleItems.forEachIndexed { index, item ->
                        val previousDir = if (index == 0) null else {
                            visibleItems[index - 1].sourcePath.substringBeforeLast('/', "")
                        }
                        PendingPreviewItemRow(
                            item = item,
                            actionType = preview.actionType,
                            directoryHeader = if (preview.items.size > 1) {
                                item.sourcePath.substringBeforeLast('/', "").takeIf { it != previousDir }
                            } else {
                                null
                            }
                        )
                    }
                }
            }

            if (preview.items.size > BATCH_PAGE_SIZE) {
                TextButton(
                    onClick = { showAllItems = !showAllItems },
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                ) {
                    Text(
                        text = if (showAllItems) {
                            stringResource(R.string.insitu_pa_show_less)
                        } else {
                            stringResource(R.string.insitu_pa_show_all, preview.items.size)
                        }
                    )
                }
            }
            if (preview.omittedItemCount > 0) {
                Text(
                    text = stringResource(R.string.insitu_pa_omitted, preview.omittedItemCount),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            ReversibilityBlock(actionType = preview.actionType)

            val lockedItems = preview.items.filter { !it.selectable || it.lockedReason != null }
            val hasRiskContent = preview.crossVolumeWarning != null || lockedItems.isNotEmpty()
            if (hasRiskContent) {
                Surface(
                    shape = InSituShapes.card,
                    color = colors.modProtection.container,
                    contentColor = colors.modProtection.onContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(InSituSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                    ) {
                        if (preview.crossVolumeWarning != null) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = colors.modProtection.foreground,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = stringResource(R.string.insitu_pa_cross_volume),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.modProtection.onContainer
                                )
                            }
                        }
                        if (lockedItems.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.insitu_pa_locked_items),
                                style = MaterialTheme.typography.titleSmall,
                                color = colors.modProtection.onContainer
                            )
                            lockedItems.forEach { item ->
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Lock,
                                            contentDescription = null,
                                            tint = colors.modProtection.foreground,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Text(
                                            text = item.displayName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = colors.modProtection.onContainer
                                        )
                                    }
                                    MonoPathText(
                                        path = item.sourcePath,
                                        color = colors.modProtection.onContainer
                                    )
                                    Text(
                                        text = item.lockedReason
                                            ?: stringResource(R.string.insitu_pa_locked_reason),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.modProtection.onContainer
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
            ) {
                Icon(
                    imageVector = Icons.Default.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = stringResource(R.string.insitu_pa_l1_note),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = stringResource(R.string.insitu_pa_validity),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (redLineRequired) {
                val redLineLabel = stringResource(R.string.insitu_pa_redline_checkbox, releaseText)
                val stateText = if (redLineChecked) {
                    stringResource(R.string.insitu_pa_selected)
                } else {
                    stringResource(R.string.insitu_pa_not_selected)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(InSituShapes.card)
                        .background(colors.irreversible.container)
                        .toggleable(
                            value = redLineChecked,
                            role = Role.Checkbox,
                            onValueChange = { redLineChecked = it }
                        )
                        .padding(InSituSpacing.sm)
                        .semantics {
                            contentDescription = "$redLineLabel$separator$stateText"
                            stateDescription = stateText
                        }
                        .defaultMinSize(minHeight = InSituSpacing.minTouchTarget),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                ) {
                    Checkbox(checked = redLineChecked, onCheckedChange = null)
                    Icon(
                        imageVector = Icons.Default.Warning,
                        contentDescription = null,
                        tint = colors.irreversible.foreground,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = redLineLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.irreversible.onContainer
                    )
                }
            }

            if (distinctDisableReasons.isNotEmpty()) {
                Surface(
                    shape = InSituShapes.card,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(InSituSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                    ) {
                        Text(
                            text = stringResource(R.string.insitu_pa_disable_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        distinctDisableReasons.forEach { reason ->
                            Row(
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Info,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = reason,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.insitu_pa_cancel))
                }
                Button(
                    onClick = {
                        if (!confirmLocked && distinctDisableReasons.isEmpty()) {
                            confirmLocked = true
                            onConfirm()
                        }
                    },
                    enabled = canConfirm,
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                        .semantics { contentDescription = confirmDescription }
                ) {
                    Text(text = confirmLabel)
                }
            }
        }
    }
}

@Composable
private fun PendingPreviewItemRow(
    item: PendingPreviewItem,
    actionType: PendingActionType,
    directoryHeader: String?
) {
    val colors: InSituSemanticColors = InSituTheme.semanticColors
    val targetDisplay = item.targetPath ?: when (actionType) {
        PendingActionType.RECYCLE, PendingActionType.RESIDUAL_CLEAN, PendingActionType.PURGE_RECYCLE ->
            stringResource(R.string.insitu_pa_target_recycle)
        PendingActionType.RESTORE, PendingActionType.UNDO ->
            stringResource(R.string.insitu_pa_target_original)
        else -> stringResource(R.string.insitu_pa_target_none)
    }
    Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
        if (!directoryHeader.isNullOrBlank()) {
            Text(
                text = directoryHeader,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Surface(
            shape = InSituShapes.card,
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(InSituSpacing.md),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
            ) {
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.insitu_pa_source_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                MonoPathText(path = item.sourcePath, modifier = Modifier.fillMaxWidth())
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                ) {
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = stringResource(R.string.insitu_pa_target_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                MonoPathText(path = targetDisplay, modifier = Modifier.fillMaxWidth())
                if (item.conflictStrategy == ConflictStrategy.AUTO_RENAME) {
                    Text(
                        text = stringResource(R.string.insitu_pa_conflict_short),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (!item.selectable || item.lockedReason != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = null,
                            tint = colors.modProtection.foreground,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = item.lockedReason ?: stringResource(R.string.insitu_pa_locked_reason),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.modProtection.foreground
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ReversibilityBlock(actionType: PendingActionType) {
    val colors: InSituSemanticColors = InSituTheme.semanticColors
    val irreversible = actionType == PendingActionType.PURGE_RECYCLE
    val triple = if (irreversible) colors.irreversible else colors.localOnly
    val text = when (actionType) {
        PendingActionType.RECYCLE, PendingActionType.RESIDUAL_CLEAN ->
            stringResource(R.string.insitu_pa_reversibility_recycle)
        PendingActionType.MOVE, PendingActionType.RENAME ->
            stringResource(R.string.insitu_pa_reversibility_move)
        PendingActionType.EXTRACT_ZIP ->
            stringResource(R.string.insitu_pa_reversibility_extract)
        PendingActionType.RESTORE ->
            stringResource(R.string.insitu_pa_reversibility_restore)
        PendingActionType.PURGE_RECYCLE ->
            stringResource(R.string.insitu_pa_reversibility_purge)
        else -> stringResource(R.string.insitu_pa_reversibility_generic)
    }
    Surface(
        shape = InSituShapes.card,
        color = triple.container,
        contentColor = triple.onContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(InSituSpacing.md),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
            ) {
                Icon(
                    imageVector = if (irreversible) Icons.Default.Warning else Icons.Default.Lock,
                    contentDescription = null,
                    tint = triple.foreground,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = stringResource(R.string.insitu_pa_reversibility_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = triple.onContainer
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = triple.onContainer
            )
        }
    }
}

@Composable
private fun pendingTitle(type: PendingActionType, count: Int): String = when (type) {
    PendingActionType.MOVE -> stringResource(R.string.insitu_pa_title_move, count)
    PendingActionType.RECYCLE -> stringResource(R.string.insitu_pa_title_recycle, count)
    PendingActionType.RENAME -> stringResource(R.string.insitu_pa_title_rename, count)
    PendingActionType.RESTORE -> stringResource(R.string.insitu_pa_title_restore, count)
    PendingActionType.UNDO -> stringResource(R.string.insitu_pa_title_undo, count)
    PendingActionType.CREATE_DIR -> stringResource(R.string.insitu_pa_title_create_dir)
    PendingActionType.EXTRACT_ZIP -> stringResource(R.string.insitu_pa_title_extract, count)
    PendingActionType.RESIDUAL_CLEAN -> stringResource(R.string.insitu_pa_title_residual, count)
    PendingActionType.PURGE_RECYCLE -> stringResource(R.string.insitu_pa_title_purge, count)
    PendingActionType.INBOX_INGEST -> stringResource(R.string.insitu_pa_title_inbox_ingest, count)
}

@Composable
private fun creatorLabel(creator: ActionCreator): String = when (creator) {
    ActionCreator.USER_MANUAL -> stringResource(R.string.insitu_pa_creator_user)
    ActionCreator.AI_CHAT -> stringResource(R.string.insitu_pa_creator_ai)
    ActionCreator.CLEAN_RULE -> stringResource(R.string.insitu_pa_creator_clean_rule)
    ActionCreator.RULE_SUGGESTION -> stringResource(R.string.insitu_pa_creator_dialog)
    ActionCreator.SYSTEM_EXPIRE -> stringResource(R.string.insitu_pa_creator_system)
}

@Composable
private fun confirmButtonLabel(type: PendingActionType): String = when (type) {
    PendingActionType.MOVE -> stringResource(R.string.insitu_pa_confirm_move)
    PendingActionType.RECYCLE, PendingActionType.RESIDUAL_CLEAN ->
        stringResource(R.string.insitu_pa_confirm_recycle)
    PendingActionType.RENAME -> stringResource(R.string.insitu_pa_confirm_rename)
    PendingActionType.RESTORE -> stringResource(R.string.insitu_pa_confirm_restore)
    PendingActionType.UNDO -> stringResource(R.string.insitu_pa_confirm_undo)
    PendingActionType.CREATE_DIR -> stringResource(R.string.insitu_pa_confirm_create_dir)
    PendingActionType.EXTRACT_ZIP -> stringResource(R.string.insitu_pa_confirm_extract)
    PendingActionType.PURGE_RECYCLE -> stringResource(R.string.insitu_pa_confirm_purge)
    PendingActionType.INBOX_INGEST -> stringResource(R.string.insitu_pa_confirm_inbox_ingest)
}
