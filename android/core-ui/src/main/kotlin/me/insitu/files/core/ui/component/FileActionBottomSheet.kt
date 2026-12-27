package me.insitu.files.core.ui.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import me.insitu.files.core.domain.model.FileState
import me.insitu.files.core.ui.InSituShapes
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.R

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun FileActionBottomSheet(
    file: FileCardData,
    onDismiss: () -> Unit,
    onAction: (FileAction) -> Unit,
    onDuplicateDedup: (keepPath: String, recyclePaths: List<String>) -> Unit,
    onCopyPath: (String) -> Unit,
    onViewInDirectory: (String) -> Unit,
    onLocate: (() -> Unit)? = null,
    onMoveToRecycle: (() -> Unit)? = null,
    locating: Boolean = false,
    initialDuplicatesExpanded: Boolean = false,
    customCategories: List<String> = emptyList(),
    onAssignCustomCategory: ((categoryPath: String, memoryNote: String?) -> Unit)? = null,
    onToggleFavorite: (() -> Unit)? = null,
    relatedItems: List<FileCardData> = emptyList(),
    onRelatedItemClick: ((FileCardData) -> Unit)? = null
) {
    val clipboardManager = LocalClipboardManager.current
    var copied by remember(file.fileId) { mutableStateOf(false) }
    var duplicatesExpanded by remember(file.fileId) { mutableStateOf(initialDuplicatesExpanded) }
    var customAssignExpanded by remember(file.fileId) { mutableStateOf(false) }
    var customPathInput by remember(file.fileId) { mutableStateOf(file.customCategoryPaths.firstOrNull().orEmpty()) }
    var customNoteInput by remember(file.fileId) { mutableStateOf("") }
    var shownCopyCount by remember(file.fileId) { mutableStateOf(20) }
    var keepPath by remember(file.fileId, file.duplicateGroup?.count) {
        mutableStateOf(initialKeepPath(file))
    }
    var dedupSelection by remember(file.fileId, file.duplicateGroup?.count) {
        mutableStateOf(initialDedupSelection(file))
    }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = InSituSpacing.lg)
                .padding(bottom = InSituSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
        ) {
            Text(
                text = file.displayName,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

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
                        text = file.physicalPath,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        ),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                    ) {
                        val metaText = stringResource(
                            R.string.insitu_ui_file_meta_format,
                            formatFileSize(file.sizeBytes),
                            formatDate(file.mtimeMs)
                        )
                        Text(
                            text = metaText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = {
                                clipboardManager.setText(AnnotatedString(file.physicalPath))
                                copied = true
                                onCopyPath(file.physicalPath)
                            },
                            modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                        ) {
                            Text(
                                text = if (copied) {
                                    stringResource(R.string.insitu_ui_file_path_copied)
                                } else {
                                    stringResource(R.string.insitu_ui_file_copy_path)
                                }
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.heightIn(min = InSituSpacing.xs))

            if (FileAction.PREVIEW in file.availActions) {
                SheetMenuItem(
                    label = fileActionLabel(FileAction.PREVIEW),
                    icon = fileActionIcon(FileAction.PREVIEW),
                    enabled = !file.isOpenDisabled && !locating,
                    onClick = { onAction(FileAction.PREVIEW) }
                )
            }
            if (FileAction.OPEN_WITH in file.availActions) {
                SheetMenuItem(
                    label = fileActionLabel(FileAction.OPEN_WITH),
                    icon = fileActionIcon(FileAction.OPEN_WITH),
                    enabled = !file.isOpenDisabled && !locating,
                    onClick = { onAction(FileAction.OPEN_WITH) }
                )
            }
            if (FileAction.SHARE in file.availActions) {
                SheetMenuItem(
                    label = fileActionLabel(FileAction.SHARE),
                    icon = fileActionIcon(FileAction.SHARE),
                    enabled = !file.isOpenDisabled && !locating,
                    onClick = { onAction(FileAction.SHARE) }
                )
            }
            if (FileAction.MOVE in file.availActions) {
                SheetMenuItem(
                    label = fileActionLabel(FileAction.MOVE),
                    icon = fileActionIcon(FileAction.MOVE),
                    enabled = file.pendingActionId == null && !locating,
                    onClick = { onAction(FileAction.MOVE) }
                )
            }
            if (FileAction.EXTRACT in file.availActions) {
                SheetMenuItem(
                    label = fileActionLabel(FileAction.EXTRACT),
                    icon = fileActionIcon(FileAction.EXTRACT),
                    enabled = file.pendingActionId == null && !locating,
                    onClick = { onAction(FileAction.EXTRACT) }
                )
            }
            if (FileAction.COMPARE_VERSIONS in file.availActions) {
                SheetMenuItem(
                    label = fileActionLabel(FileAction.COMPARE_VERSIONS),
                    icon = fileActionIcon(FileAction.COMPARE_VERSIONS),
                    enabled = !file.isOpenDisabled,
                    onClick = { onAction(FileAction.COMPARE_VERSIONS) }
                )
            }
            if (FileAction.VIEW_PROTECTION_EVIDENCE in file.availActions ||
                ProtectionBadge.MOD_PROTECTION in file.protectionBadges ||
                file.protectReason != null
            ) {
                SheetMenuItem(
                    label = fileActionLabel(FileAction.VIEW_PROTECTION_EVIDENCE),
                    icon = fileActionIcon(FileAction.VIEW_PROTECTION_EVIDENCE),
                    onClick = { onAction(FileAction.VIEW_PROTECTION_EVIDENCE) }
                )
            }
            if (FileAction.LOCATE in file.availActions || onLocate != null || file.isOpenDisabled) {
                SheetMenuItem(
                    label = fileActionLabel(FileAction.LOCATE),
                    icon = fileActionIcon(FileAction.LOCATE),
                    onClick = { onAction(FileAction.LOCATE) }
                )
            }

            if (onToggleFavorite != null) {
                SheetMenuItem(
                    label = stringResource(
                        if (file.isFavorite) R.string.insitu_ui_action_unfavorite else R.string.insitu_ui_action_favorite
                    ),
                    icon = Icons.Default.Star,
                    onClick = {
                        onToggleFavorite()
                        onDismiss()
                    }
                )
            }

            if (onAssignCustomCategory != null) {
                SheetMenuItem(
                    label = stringResource(R.string.insitu_ui_action_assign_custom_category),
                    icon = Icons.AutoMirrored.Filled.List,
                    trailingIcon = if (customAssignExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    onClick = { customAssignExpanded = !customAssignExpanded }
                )
                if (customAssignExpanded) {
                    Surface(
                        shape = InSituShapes.card,
                        color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = InSituSpacing.xs)
                    ) {
                        Column(
                            modifier = Modifier.padding(InSituSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                        ) {
                            Text(
                                text = stringResource(R.string.insitu_ui_custom_category_picker_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (customCategories.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs),
                                    verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                                ) {
                                    customCategories.distinct().take(12).forEach { path ->
                                        Surface(
                                            shape = InSituShapes.chip,
                                            color = if (customPathInput == path) {
                                                MaterialTheme.colorScheme.primaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.surfaceContainerHigh
                                            },
                                            modifier = Modifier
                                                .clip(InSituShapes.chip)
                                                .clickable(role = Role.Button) { customPathInput = path }
                                        ) {
                                            Text(
                                                text = path,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.padding(horizontal = InSituSpacing.sm, vertical = InSituSpacing.xs)
                                            )
                                        }
                                    }
                                }
                            }
                            OutlinedTextField(
                                value = customPathInput,
                                onValueChange = { customPathInput = it },
                                singleLine = true,
                                placeholder = { Text(stringResource(R.string.insitu_ui_custom_category_path_hint)) },
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = customNoteInput,
                                onValueChange = { customNoteInput = it },
                                singleLine = true,
                                placeholder = { Text(stringResource(R.string.insitu_ui_custom_category_memory_hint)) },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(
                                    enabled = customPathInput.isNotBlank(),
                                    onClick = {
                                        val normalized = customPathInput.trim().replace('\\', '/').trim('/')
                                        if (normalized.isNotBlank()) {
                                            onAssignCustomCategory(normalized, customNoteInput.trim().ifBlank { null })
                                            onDismiss()
                                        }
                                    }
                                ) {
                                    Text(stringResource(R.string.insitu_ui_custom_category_confirm))
                                }
                            }
                        }
                    }
                }
            }

            if (onRelatedItemClick != null && relatedItems.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = InSituSpacing.sm, vertical = InSituSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                ) {
                    Text(
                        text = stringResource(R.string.insitu_ui_related_files_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                    ) {
                        relatedItems.take(3).forEach { related ->
                            Surface(
                                shape = InSituShapes.chip,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier
                                    .clip(InSituShapes.chip)
                                    .clickable(role = Role.Button) {
                                        onRelatedItemClick(related)
                                        onDismiss()
                                    }
                            ) {
                                Text(
                                    text = related.displayName,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .padding(horizontal = InSituSpacing.sm, vertical = InSituSpacing.xs)
                                        .widthIn(max = 180.dp)
                                )
                            }
                        }
                    }
                }
            }

            val group = file.duplicateGroup
            if (group != null && group.count > 1) {
                SheetMenuItem(
                    label = stringResource(
                        if (duplicatesExpanded) {
                            R.string.insitu_ui_action_dedup_collapse
                        } else {
                            R.string.insitu_ui_action_dedup_expand
                        }
                    ),
                    icon = Icons.AutoMirrored.Filled.List,
                    trailingIcon = if (duplicatesExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    onClick = { duplicatesExpanded = !duplicatesExpanded }
                )
                if (duplicatesExpanded) {
                    Surface(
                        shape = InSituShapes.card,
                        color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = InSituSpacing.xs)
                    ) {
                        DuplicateSection(
                            group = group,
                            shownCopyCount = shownCopyCount,
                            keepPath = keepPath,
                            dedupSelection = dedupSelection,
                            onShowMore = { shownCopyCount += 20 },
                            onSetKeep = { path ->
                                keepPath = path
                                dedupSelection = dedupSelection - path
                            },
                            onToggleSelect = { path, checked ->
                                dedupSelection = if (checked) dedupSelection + path else dedupSelection - path
                            },
                            onDedup = { keep, recycle -> onDuplicateDedup(keep, recycle) },
                            onCopyPath = { path ->
                                clipboardManager.setText(AnnotatedString(path))
                                onCopyPath(path)
                            },
                            onViewInDirectory = onViewInDirectory
                        )
                    }
                }
            }

            if (onMoveToRecycle != null && file.state != FileState.RECYCLED) {
                HorizontalDivider(modifier = Modifier.padding(vertical = InSituSpacing.xs))
                SheetMenuItem(
                    label = stringResource(R.string.insitu_pa_confirm_recycle),
                    icon = Icons.Default.Delete,
                    enabled = file.pendingActionId == null && !locating,
                    tint = MaterialTheme.colorScheme.error,
                    onClick = onMoveToRecycle
                )
            }
        }
    }
}

@Composable
private fun SheetMenuItem(
    label: String,
    icon: ImageVector,
    enabled: Boolean = true,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    trailingIcon: ImageVector? = null,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(InSituShapes.chip)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = InSituSpacing.minTouchTarget)
            .padding(horizontal = InSituSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.md)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (enabled) tint else tint.copy(alpha = 0.38f),
            modifier = Modifier.size(22.dp)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        if (trailingIcon != null) {
            Icon(
                imageVector = trailingIcon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
        Spacer(modifier = Modifier.width(InSituSpacing.xs))
    }
}
