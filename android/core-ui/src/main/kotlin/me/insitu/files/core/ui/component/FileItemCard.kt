package me.insitu.files.core.ui.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.insitu.files.core.domain.model.FileState
import me.insitu.files.core.domain.model.VirtualCategory
import me.insitu.files.core.ui.InSituSemanticColors
import me.insitu.files.core.ui.InSituShapes
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.R

private data class SlimBadgeUi(
    val text: String,
    val containerColor: Color,
    val contentColor: Color
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileItemCard(
    file: FileCardData,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    selectionMode: Boolean = false,
    compact: Boolean = false,
    onSelectedChange: ((Boolean) -> Unit)? = null,
    onOpen: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    onAction: (FileAction) -> Unit = {},
    onDuplicateDedup: (keepPath: String, recyclePaths: List<String>) -> Unit = { _, _ -> },
    onCopyPath: (String) -> Unit = {},
    onViewInDirectory: (String) -> Unit = {},
    locating: Boolean = false,
    onLocate: (() -> Unit)? = null,
    onMoveToRecycle: (() -> Unit)? = null,
    customCategories: List<String> = emptyList(),
    onAssignCustomCategory: ((categoryPath: String, memoryNote: String?) -> Unit)? = null,
    onToggleFavorite: (() -> Unit)? = null,
    relatedItems: List<FileCardData> = emptyList(),
    onRelatedItemClick: ((FileCardData) -> Unit)? = null
) {
    val colors: InSituSemanticColors = InSituTheme.semanticColors
    val separator = stringResource(R.string.insitu_ui_a11y_separator)
    var sheetOpen by remember(file.fileId) { mutableStateOf(false) }
    var sheetDuplicatesExpanded by remember(file.fileId) { mutableStateOf(false) }

    val category = file.categoryHint ?: categoryForExtension(file.displayName.substringAfterLast('.', ""))
    val categoryName = categoryLabel(category)
    val originalName = file.originalName
    val sizeText = formatFileSize(file.sizeBytes)
    val dateText = formatDate(file.mtimeMs)
    val metaText = stringResource(R.string.insitu_ui_file_meta_format, sizeText, dateText)
    val group = file.duplicateGroup
    val copiesCount = group?.count ?: 0
    val copiesText = if (copiesCount > 1) {
        pluralStringResource(R.plurals.insitu_ui_copies_count, copiesCount, copiesCount)
    } else {
        ""
    }
    val copiesDescription = if (copiesCount > 1) {
        pluralStringResource(R.plurals.insitu_ui_copies_a11y, copiesCount, copiesCount)
    } else {
        ""
    }
    val pathDescription = stringResource(R.string.insitu_ui_file_path_a11y, file.physicalPath)
    val stateBadgeText = when {
        file.sourceUnavailable -> stringResource(R.string.insitu_ui_badge_source_unavailable)
        file.state == FileState.MOVED -> stringResource(R.string.insitu_ui_badge_moved)
        file.state == FileState.MISSING -> stringResource(R.string.insitu_ui_badge_missing)
        file.state == FileState.REPLACED -> stringResource(R.string.insitu_ui_badge_replaced)
        file.state == FileState.RECYCLED -> stringResource(R.string.insitu_ui_badge_recycled)
        else -> null
    }
    val pendingBadgeText = if (file.pendingActionId != null) {
        stringResource(R.string.insitu_ui_badge_pending)
    } else {
        null
    }

    val slimBadges = buildList {
        file.protectionBadges.forEach { badge ->
            when (badge) {
                ProtectionBadge.MOD_PROTECTION -> add(
                    SlimBadgeUi(
                        text = stringResource(R.string.insitu_ui_badge_mod_short),
                        containerColor = colors.modProtection.container,
                        contentColor = colors.modProtection.onContainer
                    )
                )
                ProtectionBadge.OLD_APK, ProtectionBadge.LOCAL_ONLY,
                ProtectionBadge.STALE_DOWNLOAD_FRAGMENT, ProtectionBadge.TORRENT_METADATA -> {
                    val visual = protectionBadgeVisual(badge)
                    val shortText = when (badge) {
                        ProtectionBadge.TORRENT_METADATA -> stringResource(R.string.insitu_ui_badge_torrent_short)
                        ProtectionBadge.STALE_DOWNLOAD_FRAGMENT -> stringResource(R.string.insitu_ui_badge_fragment_short)
                        else -> visual.text
                    }
                    add(SlimBadgeUi(shortText, visual.containerColor, visual.contentColor))
                }
            }
        }
        if (copiesCount > 1) {
            add(
                SlimBadgeUi(
                    text = copiesText,
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            )
        }
        if (stateBadgeText != null) {
            val semantic = if (file.state == FileState.MOVED) colors.localOnly else colors.modProtection
            add(SlimBadgeUi(stateBadgeText, semantic.container, semantic.onContainer))
        }
        if (pendingBadgeText != null) {
            add(
                SlimBadgeUi(
                    text = pendingBadgeText,
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            )
        }
    }.distinctBy { it.text }.take(2)

    val fullBadgeDescriptions = file.protectionBadges
        .map { protectionBadgeVisual(it).description }
        .joinToString(separator)
    val summaryDescription = listOfNotNull(
        file.displayName,
        pathDescription,
        metaText,
        fullBadgeDescriptions.takeIf { it.isNotBlank() },
        copiesDescription.takeIf { it.isNotBlank() },
        pendingBadgeText,
        stateBadgeText
    ).joinToString(separator)

    val isMissingLike = file.isOpenDisabled
    val cardModifier = modifier
        .fillMaxWidth()
        .alpha(if (isMissingLike) 0.86f else 1f)
        .clip(InSituShapes.card)
        .combinedClickable(
            onClick = {
                when {
                    selectionMode && isLockedForSelection(file) -> Unit
                    selectionMode && onSelectedChange != null -> onSelectedChange(!selected)
                    file.isOpenDisabled -> onLocate?.invoke()
                    else -> onOpen?.invoke()
                }
            },
            onLongClick = { onLongClick?.invoke() }
        )

    Box(modifier = cardModifier) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = InSituShapes.card,
            colors = CardDefaults.cardColors(
                containerColor = if (selected) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerLow
                }
            ),
            border = if (selected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = if (compact) 72.dp else 76.dp)
                    .padding(start = InSituSpacing.md, end = InSituSpacing.xs, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        val fallbackIcon: @Composable () -> Unit = {
                            Icon(
                                imageVector = categoryIcon(category),
                                contentDescription = null,
                                modifier = Modifier.size(22.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (category == VirtualCategory.IMAGE) {
                            LocalImageThumbnail(
                                path = file.physicalPath,
                                contentDescription = stringResource(R.string.insitu_ui_file_icon_a11y, categoryName),
                                fallback = fallbackIcon,
                                modifier = Modifier.size(40.dp)
                            )
                        } else {
                            fallbackIcon()
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .semantics(mergeDescendants = true) {
                            contentDescription = summaryDescription
                            heading()
                        },
                    verticalArrangement = Arrangement.spacedBy(1.dp)
                ) {
                    Text(
                        text = file.displayName,
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontSize = 15.sp,
                            lineHeight = 19.sp,
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = middleEllipsis(file.physicalPath),
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            fontFamily = FontFamily.Monospace
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = metaText,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 11.sp,
                                lineHeight = 14.sp,
                                fontFeatureSettings = "tnum"
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        slimBadges.forEach { badge ->
                            SlimBadge(badge = badge)
                        }
                    }
                }

                Box(
                    modifier = Modifier.size(InSituSpacing.minTouchTarget),
                    contentAlignment = Alignment.Center
                ) {
                    if (selectionMode) {
                        val selectDesc = stringResource(R.string.insitu_ui_file_select_a11y, file.displayName)
                        Checkbox(
                            checked = selected,
                            onCheckedChange = { checked ->
                                if (!isLockedForSelection(file)) onSelectedChange?.invoke(checked)
                            },
                            enabled = !isLockedForSelection(file) && onSelectedChange != null,
                            modifier = Modifier.semantics { contentDescription = selectDesc }
                        )
                    } else {
                        IconButton(
                            onClick = {
                                sheetDuplicatesExpanded = false
                                sheetOpen = true
                            },
                            modifier = Modifier.size(InSituSpacing.minTouchTarget)
                        ) {
                            Icon(
                                imageVector = Icons.Default.MoreVert,
                                contentDescription = stringResource(R.string.insitu_ui_action_more_options),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        if (locating) {
            LinearProgressIndicator(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(2.dp)
            )
        }
    }

    if (sheetOpen && !selectionMode) {
        FileActionBottomSheet(
            file = file,
            initialDuplicatesExpanded = sheetDuplicatesExpanded,
            onDismiss = { sheetOpen = false },
            onAction = { action ->
                sheetOpen = false
                if (action == FileAction.LOCATE && onLocate != null) {
                    onLocate()
                } else {
                    onAction(action)
                }
            },
            onDuplicateDedup = { keep, recycle ->
                sheetOpen = false
                onDuplicateDedup(keep, recycle)
            },
            onCopyPath = onCopyPath,
            onViewInDirectory = onViewInDirectory,
            onLocate = onLocate,
            onMoveToRecycle = onMoveToRecycle,
            locating = locating,
            customCategories = customCategories,
            onAssignCustomCategory = onAssignCustomCategory,
            onToggleFavorite = onToggleFavorite,
            relatedItems = relatedItems,
            onRelatedItemClick = onRelatedItemClick
        )
    }
}

/** Zero-dependency async local thumbnail decoder with BitmapFactory inSampleSize + LruCache on Dispatchers.IO. */
@Composable
fun LocalImageThumbnail(
    path: String,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    fallback: (@Composable () -> Unit)? = null
) {
    val cacheKey = "thumb:160:$path"
    var bitmap by remember(path) { mutableStateOf<ImageBitmap?>(localImageLruCache.get(cacheKey)) }

    LaunchedEffect(path) {
        val cached = localImageLruCache.get(cacheKey)
        if (cached != null) {
            bitmap = cached
            return@LaunchedEffect
        }
        val decoded = withContext(Dispatchers.IO) {
            if (!isLocalImageReadable(path)) null else decodeLocalImageBitmap(path, 160)
        }
        if (decoded != null) {
            localImageLruCache.put(cacheKey, decoded)
            bitmap = decoded
        } else {
            bitmap = null
        }
    }

    val current = bitmap
    if (current != null) {
        androidx.compose.foundation.Image(
            bitmap = current,
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = modifier
        )
    } else if (fallback != null) {
        fallback()
    }
}

@Composable
private fun SlimBadge(badge: SlimBadgeUi) {
    Surface(
        shape = InSituShapes.chip,
        color = badge.containerColor,
        contentColor = badge.contentColor
    ) {
        Text(
            text = badge.text,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 12.sp),
            color = badge.contentColor,
            maxLines = 1,
            softWrap = false
        )
    }
}

private fun isLockedForSelection(file: FileCardData): Boolean = file.isSelectionLocked

internal fun initialKeepPath(file: FileCardData): String? {
    val group = file.duplicateGroup ?: return null
    return group.paths.firstOrNull { it.recommendedKeep }?.physicalPath
        ?: group.paths.firstOrNull()?.physicalPath
}

internal fun initialDedupSelection(file: FileCardData): Set<String> {
    val group = file.duplicateGroup ?: return emptySet()
    if (group.isApproximate) return emptySet()
    val keep = initialKeepPath(file)
    return group.paths
        .filter { it.canSelectForDedup && !it.isProtectedCopy && it.physicalPath != keep }
        .map { it.physicalPath }
        .toSet()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DuplicateSection(
    group: DuplicateGroupUi,
    shownCopyCount: Int,
    keepPath: String?,
    dedupSelection: Set<String>,
    onShowMore: () -> Unit,
    onSetKeep: (String) -> Unit,
    onToggleSelect: (String, Boolean) -> Unit,
    onDedup: (String, List<String>) -> Unit,
    onCopyPath: (String) -> Unit,
    onViewInDirectory: (String) -> Unit
) {
    val colors: InSituSemanticColors = InSituTheme.semanticColors
    val separator = stringResource(R.string.insitu_ui_a11y_separator)
    val visibleCopies = group.paths.take(shownCopyCount)
    val selectedPaths = dedupSelection.filter { path ->
        path != keepPath && group.paths.any { it.physicalPath == path }
    }
    val wastedBytes = group.paths
        .filter { it.physicalPath in selectedPaths }
        .sumOf { it.sizeBytes }
    val selectableCopies = group.paths.filter { it.canSelectForDedup && !it.isProtectedCopy }
    val allProtected = selectableCopies.isEmpty()
    val keep = keepPath ?: group.paths.firstOrNull()?.physicalPath

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(InSituShapes.card)
            .padding(vertical = InSituSpacing.xs),
        verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
    ) {
        Text(
            text = stringResource(R.string.insitu_ui_duplicates_header, group.paths.size),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        if (group.isApproximate) {
            Text(
                text = stringResource(R.string.insitu_ui_duplicates_approximate_note),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.modProtection.foreground
            )
        }
        group.similarityScore?.let { score ->
            val percent = (score * 100.0).toInt().coerceIn(0, 100)
            Text(
                text = stringResource(R.string.insitu_ui_duplicates_similarity, percent),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (group.paths.any { it.protectionBadges.contains(ProtectionBadge.TORRENT_METADATA) }) {
            Text(
                text = stringResource(R.string.insitu_ui_duplicates_torrent_excluded),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        visibleCopies.forEach { copy ->
            val canSelect = copy.canSelectForDedup && !copy.isProtectedCopy && copy.physicalPath != keep
            DuplicateCopyRow(
                copy = copy,
                isKeep = copy.physicalPath == keep,
                selected = copy.physicalPath in selectedPaths,
                canSelect = canSelect,
                onSetKeep = { onSetKeep(copy.physicalPath) },
                onToggleSelect = { checked -> onToggleSelect(copy.physicalPath, checked) },
                onCopyPath = { onCopyPath(copy.physicalPath) },
                onViewInDirectory = { onViewInDirectory(copy.physicalPath) }
            )
        }

        if (group.paths.size > shownCopyCount) {
            TextButton(
                onClick = onShowMore,
                modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
            ) {
                Text(
                    text = stringResource(
                        R.string.insitu_ui_duplicates_expand_more,
                        group.paths.size - shownCopyCount
                    )
                )
            }
        }

        if (selectedPaths.isNotEmpty()) {
            Text(
                text = stringResource(
                    R.string.insitu_ui_duplicates_wasted,
                    formatFileSize(wastedBytes)
                ),
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (allProtected) {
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
                    text = stringResource(R.string.insitu_ui_duplicates_all_protected),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.modProtection.foreground
                )
            }
        } else if (selectedPaths.isEmpty()) {
            Text(
                text = stringResource(R.string.insitu_ui_duplicates_select_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Text(
            text = stringResource(R.string.insitu_ui_duplicates_preview_note),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        val dedupLabel = stringResource(R.string.insitu_ui_duplicates_dedup_button)
        val dedupGroupDescription = stringResource(R.string.insitu_ui_duplicates_header, group.paths.size)
        val dedupDescription = dedupLabel + separator + dedupGroupDescription
        Button(
            onClick = {
                if (keep != null && selectedPaths.isNotEmpty()) {
                    onDedup(keep, selectedPaths)
                }
            },
            enabled = !allProtected && keep != null && selectedPaths.isNotEmpty(),
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                .semantics { contentDescription = dedupDescription }
        ) {
            Text(text = dedupLabel)
        }
    }
}

@Composable
private fun DuplicateCopyRow(
    copy: DuplicatePathUi,
    isKeep: Boolean,
    selected: Boolean,
    canSelect: Boolean,
    onSetKeep: () -> Unit,
    onToggleSelect: (Boolean) -> Unit,
    onCopyPath: () -> Unit,
    onViewInDirectory: () -> Unit
) {
    val colors: InSituSemanticColors = InSituTheme.semanticColors
    val keepDesc = stringResource(R.string.insitu_ui_duplicates_set_keep_a11y, copy.physicalPath)
    val selectDesc = stringResource(R.string.insitu_ui_duplicates_select_copy_a11y, copy.physicalPath)
    val sizeText = formatFileSize(copy.sizeBytes)
    val dateText = formatDate(copy.mtimeMs)
    val metaText = stringResource(R.string.insitu_ui_file_meta_format, sizeText, dateText)
    val keepReasonText = when (copy.keepReason) {
        KeepReason.CANONICAL_PATH -> stringResource(R.string.insitu_ui_duplicates_keep_reason_canonical)
        KeepReason.NEWEST_MTIME -> stringResource(R.string.insitu_ui_duplicates_keep_reason_newest)
        KeepReason.USER_TAG_OR_FAVORITE -> stringResource(R.string.insitu_ui_duplicates_keep_reason_user_tag)
        KeepReason.PROTECTED_PRIORITY -> stringResource(R.string.insitu_ui_duplicates_keep_reason_protected)
        KeepReason.NONE -> null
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
            ) {
                RadioButton(
                    selected = isKeep,
                    onClick = onSetKeep,
                    modifier = Modifier.semantics { contentDescription = keepDesc }
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                ) {
                    if (copy.recommendedKeep) {
                        InsituSemanticBadge(
                            text = stringResource(R.string.insitu_ui_duplicates_recommended_keep),
                            icon = Icons.Default.CheckCircle,
                            containerColor = colors.localOnly.container,
                            contentColor = colors.localOnly.onContainer
                        )
                    }
                    if (copy.protectionBadges.isNotEmpty()) {
                        copy.protectionBadges.forEach { badge ->
                            val visual = protectionBadgeVisual(badge)
                            InsituBadge(
                                text = visual.text,
                                icon = visual.icon,
                                containerColor = visual.containerColor,
                                contentColor = visual.contentColor,
                                contentDescription = visual.description
                            )
                        }
                    }
                    if (copy.isFavorite) {
                        val favoriteLabel = stringResource(R.string.insitu_ui_badge_favorite)
                        InsituNeutralBadge(
                            text = favoriteLabel,
                            icon = Icons.Default.Star,
                            contentDescription = stringResource(R.string.insitu_ui_badge_favorite_a11y)
                        )
                    }
                }
                Checkbox(
                    checked = selected && canSelect,
                    onCheckedChange = onToggleSelect,
                    enabled = canSelect,
                    modifier = Modifier.semantics { contentDescription = selectDesc }
                )
            }
            MonoPathText(
                path = copy.physicalPath,
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = metaText,
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (copy.sourceBadge != SourceBadge.NONE) {
                val label = sourceBadgeLabel(copy.sourceBadge)
                InsituNeutralBadge(
                    text = label,
                    icon = sourceBadgeIcon(copy.sourceBadge),
                    contentDescription = stringResource(R.string.insitu_ui_file_source_a11y, label)
                )
            }
            if (copy.recommendedKeep && keepReasonText != null) {
                Text(
                    text = stringResource(R.string.insitu_ui_duplicates_keep_reason, keepReasonText),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (copy.isProtectedCopy) {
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
                        text = copy.protectReason ?: stringResource(R.string.insitu_ui_duplicates_locked_copy),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.modProtection.foreground
                    )
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = onCopyPath,
                    modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.insitu_ui_file_copy_path))
                }
                TextButton(
                    onClick = onViewInDirectory,
                    modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.insitu_ui_duplicates_view_in_dir))
                }
            }
        }
    }
}

@Composable
internal fun fileActionLabel(action: FileAction): String = when (action) {
    FileAction.PREVIEW -> stringResource(R.string.insitu_ui_action_preview)
    FileAction.OPEN_WITH -> stringResource(R.string.insitu_ui_action_open_with)
    FileAction.SHARE -> stringResource(R.string.insitu_ui_action_share)
    FileAction.LOCATE -> stringResource(R.string.insitu_ui_action_locate)
    FileAction.MOVE -> stringResource(R.string.insitu_ui_action_move)
    FileAction.EXTRACT -> stringResource(R.string.insitu_ui_action_extract)
    FileAction.COMPARE_VERSIONS -> stringResource(R.string.insitu_ui_action_compare_versions)
    FileAction.VIEW_PROTECTION_EVIDENCE -> stringResource(R.string.insitu_ui_action_view_evidence)
    FileAction.MORE -> stringResource(R.string.insitu_ui_action_more)
}

internal fun fileActionIcon(action: FileAction): ImageVector = when (action) {
    FileAction.PREVIEW -> Icons.Default.PlayArrow
    FileAction.OPEN_WITH -> Icons.Default.Share
    FileAction.SHARE -> Icons.Default.Share
    FileAction.LOCATE -> Icons.Default.Search
    FileAction.MOVE -> Icons.Default.KeyboardArrowRight
    FileAction.EXTRACT -> Icons.Default.Build
    FileAction.COMPARE_VERSIONS -> Icons.Default.Info
    FileAction.VIEW_PROTECTION_EVIDENCE -> Icons.Default.Lock
    FileAction.MORE -> Icons.Default.MoreVert
}

@Preview(showBackground = true, widthDp = 400, heightDp = 320)
@Composable
fun FileItemCardSlimPreview() {
    InSituTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            val now = System.currentTimeMillis()
            val dayMs = 24L * 60L * 60L * 1000L
            val copies = listOf(
                DuplicatePathUi(
                    fileId = "p-1",
                    physicalPath = "/storage/emulated/0/Download/Quark/modpack-resources.zip",
                    sizeBytes = 134_217_728L,
                    mtimeMs = now - 3 * dayMs,
                    recommendedKeep = true,
                    keepReason = KeepReason.CANONICAL_PATH
                ),
                DuplicatePathUi(
                    fileId = "p-2",
                    physicalPath = "/storage/emulated/0/Download/modpack-resources.zip",
                    sizeBytes = 134_217_728L,
                    mtimeMs = now - 10 * dayMs
                ),
                DuplicatePathUi(
                    fileId = "p-3",
                    physicalPath = "/storage/emulated/0/Download/WeiXin/modpack-resources.zip",
                    sizeBytes = 134_217_728L,
                    mtimeMs = now - 20 * dayMs
                )
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FileItemCard(
                    file = FileCardData(
                        fileId = "preview-image",
                        displayName = "IMG_20261226_103015.jpg",
                        physicalPath = "/storage/emulated/0/DCIM/Camera/IMG_20261226_103015.jpg",
                        sizeBytes = 4_280_000L,
                        mtimeMs = now - dayMs,
                        sourceBadge = SourceBadge.ALBUM,
                        protectionBadges = listOf(ProtectionBadge.LOCAL_ONLY),
                        categoryHint = VirtualCategory.IMAGE,
                        mimeType = "image/jpeg"
                    )
                )
                FileItemCard(
                    file = FileCardData(
                        fileId = "preview-doc",
                        displayName = "2026-annual-product-architecture-review-notes.pdf",
                        physicalPath = "/storage/emulated/0/Documents/Work/2026/annual-product-architecture-review-notes.pdf",
                        sizeBytes = 2_884_096L,
                        mtimeMs = now - 5 * dayMs,
                        categoryHint = VirtualCategory.DOCUMENT
                    )
                )
                FileItemCard(
                    file = FileCardData(
                        fileId = "preview-mod-zip",
                        displayName = "modpack-resources.zip",
                        physicalPath = "/storage/emulated/0/Download/Quark/modpack-resources.zip",
                        sizeBytes = 134_217_728L,
                        mtimeMs = now - 3 * dayMs,
                        sourceBadge = SourceBadge.QUARK,
                        protectionBadges = listOf(ProtectionBadge.MOD_PROTECTION),
                        duplicateGroup = DuplicateGroupUi(count = 3, paths = copies),
                        availActions = setOf(
                            FileAction.PREVIEW,
                            FileAction.SHARE,
                            FileAction.LOCATE,
                            FileAction.EXTRACT,
                            FileAction.VIEW_PROTECTION_EVIDENCE,
                            FileAction.MORE
                        ),
                        categoryHint = VirtualCategory.ARCHIVE
                    )
                )
            }
        }
    }
}
