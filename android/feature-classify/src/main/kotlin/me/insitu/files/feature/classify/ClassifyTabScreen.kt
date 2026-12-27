package me.insitu.files.feature.classify

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MailOutline
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Snackbar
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import me.insitu.files.core.domain.model.VirtualCategory
import me.insitu.files.core.ui.InSituSemanticColors
import me.insitu.files.core.ui.InSituShapes
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.component.ApkCompareCard
import me.insitu.files.core.ui.component.ApkCompareData
import me.insitu.files.core.ui.component.ArchivePreviewData
import me.insitu.files.core.ui.component.ArchivePreviewSheet
import me.insitu.files.core.ui.component.CategoryGridTile
import me.insitu.files.core.ui.component.CategoryTileData
import me.insitu.files.core.ui.component.FileAction
import me.insitu.files.core.ui.component.FileCardData
import me.insitu.files.core.ui.component.FileItemCard
import me.insitu.files.core.ui.component.ImagePreviewDialog
import me.insitu.files.core.ui.component.ModEvidenceDialog
import me.insitu.files.core.ui.component.PendingActionSheet
import me.insitu.files.core.ui.component.RelocateFeedbackSheet
import me.insitu.files.core.ui.component.TextPreviewSheet
import me.insitu.files.core.ui.component.categoryLabel
import me.insitu.files.core.ui.component.formatCount
import me.insitu.files.core.ui.component.formatDateOrUnknown
import me.insitu.files.core.ui.component.formatFileSize

@Composable
fun ClassifyTabScreen(
    modifier: Modifier = Modifier,
    state: ClassifyUiState? = null,
    actions: ClassifyActions? = null
) {
    val holder = remember { ClassifyStateHolder() }
    val uiState = state ?: holder.state
    val uiActions = actions ?: holder
    ClassifyTabContent(modifier = modifier, state = uiState, actions = uiActions)
}

@Composable
private fun ClassifyTabContent(
    modifier: Modifier,
    state: ClassifyUiState,
    actions: ClassifyActions
) {
    val snackbar = state.snackbar
    LaunchedEffect(snackbar?.id) {
        if (snackbar != null) {
            delay(10_000)
            actions.onSnackbarDismiss()
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        when {
            state.screenState == ClassifyScreenState.S1_EMPTY_FIRST_RUN -> {
                FirstRunContent(
                    actions = actions,
                    modifier = Modifier.fillMaxSize()
                )
            }
            state.activeCategory != null || state.activeBaseCategory != null || state.isInboxAndFavoritesActive -> {
                CategoryDetailContent(
                    state = state,
                    actions = actions,
                    modifier = Modifier.fillMaxSize()
                )
            }
            else -> {
                HomeContent(
                    state = state,
                    actions = actions,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        if (state.selectionMode) {
            SelectionBar(
                selectedCount = state.selectedFileIds.size,
                actions = actions,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
            )
        }

        if (snackbar != null) {
            val message = when (snackbar.kind) {
                UndoKind.MOVED -> pluralStringResource(
                    R.plurals.insitu_classify_snackbar_moved,
                    snackbar.count,
                    snackbar.count
                )
                UndoKind.RECYCLED -> pluralStringResource(
                    R.plurals.insitu_classify_snackbar_recycled,
                    snackbar.count,
                    snackbar.count
                )
                UndoKind.RESTORED -> pluralStringResource(
                    R.plurals.insitu_classify_snackbar_restored,
                    snackbar.count,
                    snackbar.count
                )
            }
            Snackbar(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = InSituSpacing.lg)
                    .padding(bottom = if (state.selectionMode) 112.dp else InSituSpacing.md),
                action = {
                    TextButton(
                        onClick = actions::onSnackbarUndo,
                        modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.insitu_classify_undo))
                    }
                }
            ) {
                Text(text = message)
            }
        }
    }

    state.pendingAction?.let { preview ->
        PendingActionSheet(
            preview = preview,
            onCancel = actions::onPendingCancel,
            onConfirm = actions::onPendingConfirm,
            onDismissRequest = actions::onPendingDismiss
        )
    }

    state.modEvidence?.let { evidence ->
        ModEvidenceDialog(
            displayName = evidence.displayName,
            physicalPath = evidence.physicalPath,
            evidence = evidence.evidence,
            fileId = evidence.fileId,
            sensitive = evidence.sensitive,
            onDismiss = actions::onDismissModEvidence,
            onCorrectCategory = { target -> actions.onCorrectModCategory(evidence.fileId, target) },
            onUnlockConfirmed = { actions.onUnlockModProtection(evidence.fileId) }
        )
    }

    state.archivePreview?.let { archive ->
        ArchivePreviewSheet(
            data = archive,
            onDismiss = actions::onArchiveDismiss,
            onNextPreview = actions::onArchiveNextPreview,
            onOpenExternalBt = actions::onArchiveOpenExternalBt,
            onOpenModEvidence = actions::onArchiveOpenModEvidence,
            onSaveEntry = actions::onArchiveSaveEntry,
            onChooseTargetDir = actions::onArchiveChooseTargetDir,
            onOpenWithOtherApp = actions::onArchiveOpenWithOtherApp
        )
    }

    state.relocateFeedback?.let { feedback ->
        RelocateFeedbackSheet(
            feedback = feedback,
            onDismiss = actions::onRelocateDismiss,
            onAction = actions::onRelocateAction
        )
    }

    state.apkCompare?.let { apk ->
        ApkCompareDialog(
            apk = apk,
            actions = actions
        )
    }

    state.imagePreview?.let { image ->
        ImagePreviewDialog(
            data = image,
            onOpenWith = actions::onImagePreviewOpenWith,
            onShare = actions::onImagePreviewShare,
            onDismiss = actions::onDismissImagePreview
        )
    }

    state.textPreview?.let { text ->
        TextPreviewSheet(
            data = text,
            onOpenWith = actions::onTextPreviewOpenWith,
            onShare = actions::onTextPreviewShare,
            onDismiss = actions::onDismissTextPreview
        )
    }

    state.moveDialogFile?.let { file ->
        MoveFileDialog(file = file, actions = actions)
    }

    state.renameDialogFile?.let { file ->
        RenameFileDialog(file = file, actions = actions)
    }

    state.moreDialogFile?.let { file ->
        MoreActionsDialog(file = file, state = state, actions = actions)
    }

    state.archiveTargetDialog?.let { archive ->
        ArchiveTargetDialog(archive = archive, actions = actions)
    }
}

@Composable
private fun HomeContent(
    state: ClassifyUiState,
    actions: ClassifyActions,
    modifier: Modifier = Modifier
) {
    var showCreateDialog by remember { mutableStateOf(false) }
    var showClusterDialog by remember { mutableStateOf(false) }
    var editingHintCategory by remember { mutableStateOf<CustomCategoryUi?>(null) }
    val activeCustomPath = state.activeCustomCategoryPath
    var customFolderQuery by remember(activeCustomPath) { mutableStateOf("") }
    val searchResults = if (state.query.isNotBlank()) state.filteredFiles() else emptyList()

    LazyColumn(
        modifier = modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = InSituSpacing.lg,
                end = InSituSpacing.lg,
                top = InSituSpacing.md,
                bottom = 96.dp
            ),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
        ) {
            item(key = "search-bar", contentType = "search") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                ) {
                    OutlinedTextField(
                        value = state.query,
                        onValueChange = actions::onQueryChange,
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = {
                            Text(
                                text = stringResource(R.string.insitu_classify_search_placeholder),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp)
                            )
                        },
                        trailingIcon = if (state.query.isNotEmpty()) {
                            {
                                IconButton(onClick = { actions.onQueryChange("") }) {
                                    Icon(
                                        imageVector = Icons.Default.Clear,
                                        contentDescription = stringResource(R.string.insitu_classify_clear_search),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        } else {
                            null
                        }
                    )
                    IconButton(
                        onClick = actions::onImmediateRescan,
                        modifier = Modifier.size(InSituSpacing.minTouchTarget)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.insitu_classify_rescan)
                        )
                    }
                }
            }

            if (state.isScanning) {
                item(key = "scan-progress", contentType = "progress") {
                    val progress = state.scanProgress
                    val scanned = progress?.indexedCount ?: 0
                    val total = progress?.totalEstimate ?: 0
                    Card(
                        shape = InSituShapes.card,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = InSituSpacing.md, vertical = InSituSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = if (total > 0) {
                                            val percent = (scanned.toLong() * 100L / total.toLong()).coerceIn(0L, 100L).toInt()
                                            stringResource(
                                                R.string.insitu_classify_scan_progress_determinate,
                                                scanned,
                                                total,
                                                percent
                                            )
                                        } else {
                                            stringResource(R.string.insitu_classify_scan_progress_indeterminate, scanned)
                                        },
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    if (progress?.stageLabel?.isNotBlank() == true) {
                                        Text(
                                            text = progress.stageLabel,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                TextButton(
                                    onClick = { actions.onCancelScan() },
                                    modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                                ) {
                                    Text(text = stringResource(R.string.insitu_classify_stop_scan))
                                }
                            }
                            if (total > 0) {
                                LinearProgressIndicator(
                                    progress = { (scanned.toFloat() / total.toFloat()).coerceIn(0.02f, 0.99f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                )
                            }
                        }
                    }
                }
            }

            item(key = "custom-space-hero", contentType = "custom_space") {
                Card(
                    shape = InSituShapes.card,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(InSituSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                    ) {
                        Text(
                            text = stringResource(R.string.insitu_classify_custom_space_title),
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        if (activeCustomPath != null) {
                            CustomBreadcrumbRow(
                                activePath = activeCustomPath,
                                onSelect = actions::onCustomCategorySelect
                            )
                        }

                        val childCategories = state.customCategories.filter { cat ->
                            if (activeCustomPath == null) {
                                cat.parentPath.isNullOrBlank() ||
                                    state.customCategories.none { it.categoryPath == cat.parentPath }
                            } else {
                                cat.parentPath == activeCustomPath
                            }
                        }
                        childCategories.chunked(2).forEach { rowItems ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                            ) {
                                rowItems.forEach { cat ->
                                    CustomCategoryTile(
                                        category = cat,
                                        onClick = { actions.onCustomCategorySelect(cat.categoryPath) },
                                        onSmartMatch = { actions.onSmartMatchCustomCategory(cat.categoryPath) },
                                        onEditHint = { editingHintCategory = cat },
                                        onDelete = { actions.onDeleteCustomCategoryAction(cat.categoryPath) },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                if (rowItems.size == 1) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                        if (childCategories.isEmpty() && activeCustomPath != null) {
                            Text(
                                text = stringResource(R.string.insitu_classify_custom_leaf_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else if (state.customCategories.isEmpty()) {
                            Text(
                                text = stringResource(R.string.insitu_classify_custom_empty_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                        ) {
                            OutlinedButton(
                                onClick = { showCreateDialog = true },
                                shape = RoundedCornerShape(percent = 50),
                                contentPadding = PaddingValues(horizontal = InSituSpacing.sm, vertical = InSituSpacing.xs),
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 40.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.insitu_classify_new_category),
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1
                                )
                            }
                            OutlinedButton(
                                onClick = { showClusterDialog = true },
                                shape = RoundedCornerShape(percent = 50),
                                contentPadding = PaddingValues(horizontal = InSituSpacing.sm, vertical = InSituSpacing.xs),
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 40.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.insitu_classify_ai_cluster),
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            if (activeCustomPath != null) {
                val allCustomFiles = state.filesForCustomCategory(activeCustomPath)
                val trimmedFolderQuery = customFolderQuery.trim()
                val customFiles = if (trimmedFolderQuery.isEmpty()) {
                    allCustomFiles
                } else {
                    allCustomFiles.filter { f ->
                        f.displayName.contains(trimmedFolderQuery, ignoreCase = true) ||
                            f.physicalPath.contains(trimmedFolderQuery, ignoreCase = true)
                    }
                }
                item(key = "custom-files-search", contentType = "search") {
                    OutlinedTextField(
                        value = customFolderQuery,
                        onValueChange = { customFolderQuery = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        placeholder = {
                            Text(
                                text = "在「${activeCustomPath.substringAfterLast('/')}」内搜索文件名或路径",
                                style = MaterialTheme.typography.bodyMedium
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        trailingIcon = if (customFolderQuery.isNotEmpty()) {
                            {
                                IconButton(onClick = { customFolderQuery = "" }) {
                                    Icon(
                                        imageVector = Icons.Default.Clear,
                                        contentDescription = stringResource(R.string.insitu_classify_clear_search),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        } else null
                    )
                }
                item(key = "custom-files-header", contentType = "header") {
                    Text(
                        text = if (trimmedFolderQuery.isEmpty()) {
                            stringResource(R.string.insitu_classify_custom_files_title, customFiles.size)
                        } else {
                            "文件夹内匹配 ${customFiles.size} / ${allCustomFiles.size} 项"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = InSituSpacing.xs)
                    )
                }
                if (customFiles.isEmpty()) {
                    item(key = "custom-files-empty", contentType = "empty") {
                        Text(
                            text = stringResource(R.string.insitu_classify_detail_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = InSituSpacing.sm)
                        )
                    }
                } else {
                    customFiles.take(200).forEach { file ->
                        item(key = "custom-file-${file.fileId}", contentType = "file_card") {
                            ClassifyFileCard(file = file, state = state, actions = actions)
                        }
                    }
                }
            }

            if (state.query.isNotBlank()) {
                item(key = "search-results-header", contentType = "header") {
                    Text(
                        text = stringResource(R.string.insitu_classify_filter_result_count, stringResource(R.string.insitu_classify_search_result_subtitle), searchResults.size),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = InSituSpacing.xs)
                    )
                }
                if (searchResults.isEmpty()) {
                    item(key = "search-results-empty", contentType = "empty") {
                        Text(
                            text = stringResource(R.string.insitu_classify_detail_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = InSituSpacing.sm)
                        )
                    }
                } else {
                    searchResults.take(50).forEach { file ->
                        item(key = "search-file-${file.fileId}", contentType = "file_card") {
                            ClassifyFileCard(file = file, state = state, actions = actions)
                        }
                    }
                }
            }

            item(key = "base-categories", contentType = "base_categories") {
                Column(
                    verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                    modifier = Modifier.padding(top = InSituSpacing.xs)
                ) {
                    Text(
                        text = stringResource(R.string.insitu_classify_base_section_title),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    BaseCategoryTab.entries.chunked(4).forEach { rowTabs ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                        ) {
                            rowTabs.forEach { tab ->
                                Surface(
                                    shape = RoundedCornerShape(percent = 50),
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(percent = 50))
                                        .clickable(role = Role.Button) { actions.onBaseCategorySelect(tab) }
                                ) {
                                    Text(
                                        text = baseCategoryLabel(tab),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = InSituSpacing.xs, vertical = InSituSpacing.sm),
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                    )
                                }
                            }
                            repeat(4 - rowTabs.size) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
    }

    if (showCreateDialog) {
        var pathInput by remember { mutableStateOf("") }
        var hintInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            title = { Text(stringResource(R.string.insitu_classify_new_category_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                    OutlinedTextField(
                        value = pathInput,
                        onValueChange = { pathInput = it },
                        singleLine = true,
                        label = { Text(stringResource(R.string.insitu_classify_new_category_path_label)) },
                        placeholder = { Text(stringResource(R.string.insitu_classify_new_category_path_placeholder)) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = hintInput,
                        onValueChange = { hintInput = it },
                        singleLine = true,
                        label = { Text(stringResource(R.string.insitu_classify_new_category_memory_label)) },
                        placeholder = { Text(stringResource(R.string.insitu_classify_new_category_memory_placeholder)) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = pathInput.isNotBlank(),
                    onClick = {
                        actions.onCreateCustomCategory(pathInput.trim(), hintInput.trim().ifBlank { null })
                        showCreateDialog = false
                    }
                ) {
                    Text(stringResource(R.string.insitu_classify_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showCreateDialog = false }) {
                    Text(stringResource(R.string.insitu_classify_cancel))
                }
            }
        )
    }

    if (showClusterDialog) {
        var intentInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showClusterDialog = false },
            title = { Text(stringResource(R.string.insitu_classify_ai_cluster_title)) },
            text = {
                OutlinedTextField(
                    value = intentInput,
                    onValueChange = { intentInput = it },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.insitu_classify_ai_cluster_placeholder)) },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        actions.onAiClusterRequest(intentInput.trim().ifBlank { null })
                        showClusterDialog = false
                    }
                ) {
                    Text(stringResource(R.string.insitu_classify_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClusterDialog = false }) {
                    Text(stringResource(R.string.insitu_classify_cancel))
                }
            }
        )
    }

    editingHintCategory?.let { category ->
        var hintInput by remember(category.categoryPath) { mutableStateOf(category.memoryHint.orEmpty()) }
        AlertDialog(
            onDismissRequest = { editingHintCategory = null },
            title = { Text(stringResource(R.string.insitu_classify_custom_menu_edit_hint)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                    Text(
                        text = category.categoryPath,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = hintInput,
                        onValueChange = { hintInput = it },
                        singleLine = true,
                        label = { Text(stringResource(R.string.insitu_classify_new_category_memory_label)) },
                        placeholder = { Text(stringResource(R.string.insitu_classify_new_category_memory_placeholder)) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        actions.onUpdateCustomCategoryHint(category.categoryPath, hintInput.trim())
                        editingHintCategory = null
                    }
                ) {
                    Text(stringResource(R.string.insitu_classify_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { editingHintCategory = null }) {
                    Text(stringResource(R.string.insitu_classify_cancel))
                }
            }
        )
    }
}

@Composable
private fun CustomBreadcrumbRow(
    activePath: String,
    onSelect: (String?) -> Unit
) {
    val segments = activePath.split('/').filter { it.isNotBlank() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(
            onClick = { onSelect(null) },
            contentPadding = PaddingValues(horizontal = InSituSpacing.xs),
            modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 32.dp)
        ) {
            Text(stringResource(R.string.insitu_classify_filter_all), style = MaterialTheme.typography.labelLarge)
        }
        segments.forEachIndexed { index, segment ->
            val path = segments.take(index + 1).joinToString("/")
            Text(
                text = " › ",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            TextButton(
                onClick = { onSelect(path) },
                contentPadding = PaddingValues(horizontal = InSituSpacing.xs),
                modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 32.dp)
            ) {
                Text(
                    text = segment,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (index == segments.lastIndex) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun CustomCategoryTile(
    category: CustomCategoryUi,
    onClick: () -> Unit,
    onSmartMatch: () -> Unit,
    onEditHint: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Surface(
        shape = InSituShapes.tile,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier
            .clip(InSituShapes.tile)
            .clickable(role = Role.Button, onClick = onClick)
    ) {
        Column(
            modifier = Modifier.padding(InSituSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = category.displayName,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = formatCount(category.fileCount),
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.primary
                )
                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = stringResource(R.string.insitu_classify_custom_menu_cd),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.insitu_classify_custom_menu_match)) },
                            onClick = {
                                menuExpanded = false
                                onSmartMatch()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.insitu_classify_custom_menu_edit_hint)) },
                            onClick = {
                                menuExpanded = false
                                onEditHint()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.insitu_classify_custom_menu_delete)) },
                            onClick = {
                                menuExpanded = false
                                onDelete()
                            }
                        )
                    }
                }
            }
            category.memoryHint?.takeIf { it.isNotBlank() }?.let { hint ->
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun MoveFileDialog(
    file: FileCardData,
    actions: ClassifyActions
) {
    val presets = listOf(
        "/storage/emulated/0/Download",
        "/storage/emulated/0/Documents",
        "/storage/emulated/0/Pictures"
    )
    var targetDir by remember(file.fileId) {
        mutableStateOf(file.physicalPath.substringBeforeLast('/', "/storage/emulated/0/Download"))
    }
    AlertDialog(
        onDismissRequest = actions::onDismissMoveDialog,
        title = { Text(stringResource(R.string.insitu_classify_move_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                Text(
                    text = file.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                ) {
                    presets.forEach { preset ->
                        FilterChip(
                            selected = targetDir.trim().trimEnd('/') == preset,
                            onClick = { targetDir = preset },
                            label = { Text(preset.substringAfterLast('/')) }
                        )
                    }
                }
                OutlinedTextField(
                    value = targetDir,
                    onValueChange = { targetDir = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.insitu_classify_move_target_label)) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = targetDir.isNotBlank(),
                onClick = { actions.onConfirmMoveFile(file, targetDir.trim()) }
            ) {
                Text(stringResource(R.string.insitu_classify_move_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = actions::onDismissMoveDialog) {
                Text(stringResource(R.string.insitu_classify_cancel))
            }
        }
    )
}

@Composable
private fun RenameFileDialog(
    file: FileCardData,
    actions: ClassifyActions
) {
    var newName by remember(file.fileId) { mutableStateOf(file.displayName) }
    AlertDialog(
        onDismissRequest = actions::onDismissRenameDialog,
        title = { Text(stringResource(R.string.insitu_classify_rename_title)) },
        text = {
            OutlinedTextField(
                value = newName,
                onValueChange = { newName = it },
                singleLine = true,
                label = { Text(stringResource(R.string.insitu_classify_rename_label)) },
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                enabled = newName.isNotBlank() && newName.trim() != file.displayName,
                onClick = { actions.onConfirmRenameFile(file, newName.trim()) }
            ) {
                Text(stringResource(R.string.insitu_classify_rename_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = actions::onDismissRenameDialog) {
                Text(stringResource(R.string.insitu_classify_cancel))
            }
        }
    )
}

@Composable
private fun MoreActionsDialog(
    file: FileCardData,
    state: ClassifyUiState,
    actions: ClassifyActions
) {
    var pickerOpen by remember(file.fileId) { mutableStateOf(false) }
    var pickedPath by remember(file.fileId) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = actions::onDismissMoreDialog,
        title = { Text(stringResource(R.string.insitu_classify_more_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = file.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!pickerOpen) {
                    MoreActionRow(
                        text = stringResource(R.string.insitu_classify_more_add_custom),
                        onClick = { pickerOpen = true }
                    )
                    MoreActionRow(
                        text = stringResource(
                            if (file.isFavorite) R.string.insitu_classify_more_unfavorite
                            else R.string.insitu_classify_more_favorite
                        ),
                        onClick = {
                            actions.onToggleFavorite(file)
                            actions.onDismissMoreDialog()
                        }
                    )
                    MoreActionRow(
                        text = stringResource(R.string.insitu_classify_more_rename),
                        onClick = { actions.onOpenRenameDialog(file) }
                    )
                    MoreActionRow(
                        text = stringResource(R.string.insitu_classify_more_move),
                        onClick = {
                            actions.onDismissMoreDialog()
                            actions.onFileAction(file, FileAction.MOVE)
                        }
                    )
                    MoreActionRow(
                        text = stringResource(R.string.insitu_classify_more_share),
                        onClick = {
                            actions.onDismissMoreDialog()
                            actions.onFileAction(file, FileAction.SHARE)
                        }
                    )
                    MoreActionRow(
                        text = stringResource(R.string.insitu_classify_more_recycle),
                        onClick = {
                            actions.onDismissMoreDialog()
                            actions.onMoveToRecycle(file)
                        }
                    )
                } else {
                    Text(
                        text = stringResource(R.string.insitu_classify_pick_category_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (state.customCategories.isNotEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 180.dp)
                                .verticalScroll(rememberScrollState())
                        ) {
                            state.customCategories.forEach { category ->
                                TextButton(
                                    onClick = {
                                        actions.onAssignCustomCategory(file, category.categoryPath)
                                        actions.onDismissMoreDialog()
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = category.categoryPath,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }
                    }
                    OutlinedTextField(
                        value = pickedPath,
                        onValueChange = { pickedPath = it },
                        singleLine = true,
                        label = { Text(stringResource(R.string.insitu_classify_pick_category_path_label)) },
                        placeholder = { Text(stringResource(R.string.insitu_classify_pick_category_placeholder)) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            if (pickerOpen) {
                TextButton(
                    enabled = pickedPath.isNotBlank(),
                    onClick = {
                        actions.onAssignCustomCategory(file, pickedPath.trim())
                        actions.onDismissMoreDialog()
                    }
                ) {
                    Text(stringResource(R.string.insitu_classify_confirm))
                }
            } else {
                TextButton(onClick = actions::onDismissMoreDialog) {
                    Text(stringResource(R.string.insitu_classify_close))
                }
            }
        },
        dismissButton = {
            if (pickerOpen) {
                TextButton(onClick = { pickerOpen = false }) {
                    Text(stringResource(R.string.insitu_classify_cancel))
                }
            }
        }
    )
}

@Composable
private fun MoreActionRow(
    text: String,
    onClick: () -> Unit
) {
    TextButton(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 40.dp),
        contentPadding = PaddingValues(horizontal = InSituSpacing.xs)
    ) {
        Text(text = text, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun ArchiveTargetDialog(
    archive: ArchivePreviewData,
    actions: ClassifyActions
) {
    val initialDir = archive.suggestedTargetDir?.takeIf { it.isNotBlank() }
        ?: (archive.physicalPath.substringBeforeLast('/', "") + "/Extract_" + archive.archiveName.substringBeforeLast('.'))
    var targetDir by remember(archive.physicalPath, archive.archiveName) { mutableStateOf(initialDir) }
    AlertDialog(
        onDismissRequest = actions::onDismissArchiveTargetDialog,
        title = { Text(stringResource(R.string.insitu_classify_extract_target_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                Text(
                    text = archive.archiveName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = targetDir,
                    onValueChange = { targetDir = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.insitu_classify_extract_target_label)) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = targetDir.isNotBlank(),
                onClick = { actions.onConfirmArchiveExtract(archive, targetDir.trim()) }
            ) {
                Text(stringResource(R.string.insitu_classify_extract_target_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = actions::onDismissArchiveTargetDialog) {
                Text(stringResource(R.string.insitu_classify_cancel))
            }
        }
    )
}

@Composable
private fun baseCategoryLabel(tab: BaseCategoryTab): String = when (tab) {
    BaseCategoryTab.DOCUMENT -> stringResource(R.string.insitu_classify_base_document)
    BaseCategoryTab.IMAGE -> stringResource(R.string.insitu_classify_base_image)
    BaseCategoryTab.MEDIA -> stringResource(R.string.insitu_classify_base_media)
    BaseCategoryTab.APK -> stringResource(R.string.insitu_classify_base_apk)
    BaseCategoryTab.ARCHIVE -> stringResource(R.string.insitu_classify_base_archive)
    BaseCategoryTab.SOFTWARE -> stringResource(R.string.insitu_classify_base_software)
    BaseCategoryTab.OTHER -> stringResource(R.string.insitu_classify_base_other)
}

@Composable
private fun ClassifyFileCard(
    file: FileCardData,
    state: ClassifyUiState,
    actions: ClassifyActions,
    compact: Boolean = false
) {
    val related = state.activeFileRelatedItems.filter { it.fileId != file.fileId }.take(3)
    FileItemCard(
        file = file,
        selected = file.fileId in state.selectedFileIds,
        selectionMode = state.selectionMode,
        compact = compact,
        onSelectedChange = { checked -> actions.onFileSelectionChange(file.fileId, checked) },
        onOpen = { actions.onFileClick(file) },
        onLongClick = { actions.onEnterSelectionMode(file.fileId) },
        onAction = { action -> actions.onFileAction(file, action) },
        onDuplicateDedup = { keepPath, recyclePaths -> actions.onDuplicateDedup(keepPath, recyclePaths) },
        locating = state.locatingFileId == file.fileId,
        onLocate = { actions.onFileAction(file, FileAction.LOCATE) },
        onMoveToRecycle = { actions.onMoveToRecycle(file) },
        customCategories = state.customCategories.map { it.categoryPath },
        onAssignCustomCategory = { path, note -> actions.onAssignCustomCategory(file, path, note) },
        onToggleFavorite = { actions.onToggleFavorite(file) },
        relatedItems = related,
        onRelatedItemClick = if (related.isNotEmpty()) {
            { relatedFile -> actions.onRelatedFileClick(relatedFile) }
        } else {
            null
        }
    )
}

private fun orderedCategoryTiles(categories: List<CategoryTileData>): List<CategoryTileData> =
    VirtualCategory.entries.map { category ->
        categories.firstOrNull { it.category == category } ?: CategoryTileData(category = category)
    }

@Composable
private fun ActiveFilterResults(
    state: ClassifyUiState,
    actions: ClassifyActions
) {
    val files = state.filteredFiles()
    Surface(
        shape = InSituShapes.card,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(InSituSpacing.md),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (state.activeSourceFilter == SourceFilter.INBOX) {
                            stringResource(R.string.insitu_classify_inbox)
                        } else {
                            stringResource(R.string.insitu_classify_filter_result_title)
                        },
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() }
                    )
                    Text(
                        text = stringResource(
                            R.string.insitu_classify_filter_result_count,
                            if (state.activeSourceFilter != SourceFilter.ALL) {
                                sourceFilterLabel(state.activeSourceFilter)
                            } else {
                                stringResource(R.string.insitu_classify_search_result_subtitle)
                            },
                            files.size
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(
                    onClick = {
                        actions.onSourceFilterSelect(SourceFilter.ALL)
                        actions.onQueryChange("")
                    },
                    modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.insitu_classify_clear_filter))
                }
            }
            if (files.isEmpty()) {
                Text(
                    text = stringResource(R.string.insitu_classify_detail_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                    files.take(MAX_HOME_FILTER_PREVIEW).forEach { file ->
                        FileItemCard(
                            file = file,
                            selected = file.fileId in state.selectedFileIds,
                            selectionMode = state.selectionMode,
                            compact = false,
                            onSelectedChange = { checked -> actions.onFileSelectionChange(file.fileId, checked) },
                            onOpen = { actions.onFileClick(file) },
                            onLongClick = { actions.onEnterSelectionMode(file.fileId) },
                            onAction = { action -> actions.onFileAction(file, action) },
                            onDuplicateDedup = { keepPath, recyclePaths ->
                                actions.onDuplicateDedup(keepPath, recyclePaths)
                            },
                            locating = state.locatingFileId == file.fileId,
                            onLocate = { actions.onFileAction(file, FileAction.LOCATE) },
                            onMoveToRecycle = { actions.onMoveToRecycle(file) }
                        )
                    }
                }
                if (files.size > MAX_HOME_FILTER_PREVIEW) {
                    Text(
                        text = stringResource(R.string.insitu_classify_filter_showing_first, MAX_HOME_FILTER_PREVIEW),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

private const val MAX_HOME_FILTER_PREVIEW: Int = 30

@Composable
private fun CollapsibleSourceFilter(
    state: ClassifyUiState,
    actions: ClassifyActions
) {
    var expanded by remember { mutableStateOf(state.activeSourceFilter != SourceFilter.ALL) }
    val expandLabel = stringResource(R.string.insitu_classify_source_filter_expand)
    val collapseLabel = stringResource(R.string.insitu_classify_source_filter_collapse)
    Surface(
        shape = InSituShapes.card,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(InSituShapes.card)
                    .clickable(role = Role.Button, onClick = { expanded = !expanded })
                    .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                    .padding(horizontal = InSituSpacing.md, vertical = InSituSpacing.sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = stringResource(R.string.insitu_classify_source_filter_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = if (state.activeSourceFilter != SourceFilter.ALL) {
                            stringResource(
                                R.string.insitu_classify_source_filter_active,
                                sourceFilterLabel(state.activeSourceFilter)
                            )
                        } else {
                            stringResource(R.string.insitu_classify_source_filter_subtitle)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (state.activeSourceFilter != SourceFilter.ALL) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    contentDescription = if (expanded) collapseLabel else expandLabel,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = InSituSpacing.md)
                        .padding(bottom = InSituSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                ) {
                    SourceFilterRow(state = state, actions = actions)
                    if (state.activeSourceFilter != SourceFilter.ALL || state.activeNetdiskFilter != null) {
                        TextButton(
                            onClick = {
                                actions.onSourceFilterSelect(SourceFilter.ALL)
                                actions.onNetdiskFilterSelect(null)
                            },
                            modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                        ) {
                            Text(text = stringResource(R.string.insitu_classify_clear_source_filter))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TopHeader(
    state: ClassifyUiState,
    actions: ClassifyActions
) {
    val rescanDescription = stringResource(R.string.insitu_classify_rescan)
    val searchDescription = stringResource(R.string.insitu_classify_search_a11y)
    Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.classify_title),
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() }
                )
                Text(
                    text = stringResource(R.string.insitu_classify_brand_tagline),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(
                onClick = actions::onImmediateRescan,
                modifier = Modifier
                    .size(InSituSpacing.minTouchTarget)
                    .semantics { contentDescription = rescanDescription }
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
        OutlinedTextField(
            value = state.query,
            onValueChange = actions::onQueryChange,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = searchDescription },
            singleLine = true,
            placeholder = { Text(text = stringResource(R.string.insitu_classify_search_placeholder)) },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = null
                )
            },
            trailingIcon = if (state.query.isNotEmpty()) {
                {
                    IconButton(
                        onClick = { actions.onQueryChange("") },
                        modifier = Modifier.size(InSituSpacing.minTouchTarget)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Clear,
                            contentDescription = stringResource(R.string.insitu_classify_clear_search)
                        )
                    }
                }
            } else {
                null
            }
        )
    }
}

@Composable
private fun StatusArea(
    state: ClassifyUiState,
    actions: ClassifyActions
) {
    val colors: InSituSemanticColors = InSituTheme.semanticColors
    Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
        Surface(
            shape = InSituShapes.card,
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(InSituSpacing.md),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
            ) {
                val healthLabel = when (state.indexStatus.health) {
                    IndexHealth.GOOD -> stringResource(R.string.insitu_classify_index_health_good)
                    IndexHealth.PARTIAL -> stringResource(R.string.insitu_classify_index_health_partial)
                    IndexHealth.NOT_READY -> stringResource(R.string.insitu_classify_index_health_not_ready)
                }
                val lastScan = state.indexStatus.lastScanAtMs?.let { formatDateOrUnknown(it) }
                    ?: stringResource(R.string.insitu_classify_index_never_scanned)
                Text(
                    text = stringResource(
                        R.string.insitu_classify_index_status,
                        lastScan,
                        state.indexStatus.channelsSummary,
                        healthLabel
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (state.screenState == ClassifyScreenState.S4_LOADING) {
                    val progress = state.scanProgress
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                    ) {
                        Text(
                            text = stringResource(
                                R.string.insitu_classify_scanning_progress,
                                progress?.indexedCount ?: state.allFiles.size
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = { actions.onCancelScan() },
                            modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                        ) {
                            Text(text = stringResource(R.string.insitu_classify_cancel))
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                ) {
                    OutlinedButton(
                        onClick = { actions.onImmediateRescan() },
                        modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.insitu_classify_rescan))
                    }
                    TextButton(
                        onClick = { actions.onReauthorize() },
                        modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.insitu_classify_expand_authorization))
                    }
                    TextButton(
                        onClick = { actions.onViewSources() },
                        modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.insitu_classify_view_sources))
                    }
                }
            }
        }

        if (state.screenState == ClassifyScreenState.S2_DEGRADED) {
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
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.insitu_classify_banner_degraded),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(R.string.insitu_classify_banner_degraded_private_cache),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                    ) {
                        TextButton(
                            onClick = actions::onViewSources,
                            modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                        ) {
                            Text(text = stringResource(R.string.insitu_classify_view_sources))
                        }
                        TextButton(
                            onClick = actions::onViewPermissionGuide,
                            modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                        ) {
                            Text(text = stringResource(R.string.insitu_classify_permission_guide))
                        }
                    }
                }
            }
        }

        if (state.screenState == ClassifyScreenState.S3_LOCAL_ONLY) {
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
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = stringResource(R.string.insitu_classify_banner_local_only),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    TextButton(
                        onClick = actions::onConfigureByok,
                        modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.insitu_classify_configure_byok))
                    }
                }
            }
        }

        if (state.screenState == ClassifyScreenState.S5_PARTIAL_ERROR) {
            Surface(
                shape = InSituShapes.card,
                color = colors.modProtection.container,
                contentColor = colors.modProtection.onContainer,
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
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = colors.modProtection.foreground,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = stringResource(
                                R.string.insitu_classify_banner_partial_error,
                                state.failedItemCount
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.modProtection.onContainer
                        )
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                    ) {
                        TextButton(
                            onClick = actions::onViewFailureQueue,
                            modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                        ) {
                            Text(text = stringResource(R.string.insitu_classify_view_failure_queue))
                        }
                        TextButton(
                            onClick = actions::onRetryFailed,
                            modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                        ) {
                            Text(text = stringResource(R.string.insitu_classify_retry_failed))
                        }
                        TextButton(
                            onClick = actions::onReauthorize,
                            modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                        ) {
                            Text(text = stringResource(R.string.insitu_classify_reauthorize))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SourceFilterRow(
    state: ClassifyUiState,
    actions: ClassifyActions
) {
    Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
        ) {
            SourceFilter.entries.forEach { filter ->
                FilterChip(
                    selected = state.activeSourceFilter == filter,
                    onClick = { actions.onSourceFilterSelect(filter) },
                    label = { Text(text = sourceFilterLabel(filter)) },
                    modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                )
            }
        }
        if (state.activeSourceFilter == SourceFilter.NETDISK) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                NetdiskSubFilter.entries.forEach { sub ->
                    val selected = state.activeNetdiskFilter == sub
                    FilterChip(
                        selected = selected,
                        onClick = { actions.onNetdiskFilterSelect(if (selected) null else sub) },
                        label = { Text(text = netdiskFilterLabel(sub)) },
                        modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                    )
                }
            }
        }
    }
}

@Composable
private fun sourceFilterLabel(filter: SourceFilter): String = when (filter) {
    SourceFilter.ALL -> stringResource(R.string.insitu_classify_filter_all)
    SourceFilter.WECHAT -> stringResource(R.string.insitu_classify_filter_wechat)
    SourceFilter.QQ -> stringResource(R.string.insitu_classify_filter_qq)
    SourceFilter.DOWNLOAD -> stringResource(R.string.insitu_classify_filter_download)
    SourceFilter.NETDISK -> stringResource(R.string.insitu_classify_filter_netdisk)
    SourceFilter.BT -> stringResource(R.string.insitu_classify_filter_bt)
    SourceFilter.ALBUM -> stringResource(R.string.insitu_classify_filter_album)
    SourceFilter.INBOX -> stringResource(R.string.insitu_classify_filter_inbox)
    SourceFilter.CUSTOM -> stringResource(R.string.insitu_classify_filter_custom)
}

@Composable
private fun netdiskFilterLabel(filter: NetdiskSubFilter): String = when (filter) {
    NetdiskSubFilter.BAIDU -> stringResource(R.string.insitu_classify_netdisk_baidu)
    NetdiskSubFilter.QUARK -> stringResource(R.string.insitu_classify_netdisk_quark)
    NetdiskSubFilter.ALIYUN -> stringResource(R.string.insitu_classify_netdisk_aliyun)
    NetdiskSubFilter.THUNDER -> stringResource(R.string.insitu_classify_netdisk_thunder)
    NetdiskSubFilter.PAN123 -> stringResource(R.string.insitu_classify_netdisk_pan123)
}

@Composable
private fun DirectoryAndInboxEntries(
    state: ClassifyUiState,
    actions: ClassifyActions
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
    ) {
        Card(
            modifier = Modifier
                .weight(1f)
                .clip(InSituShapes.card)
                .clickable(role = Role.Button, onClick = actions::onOpenPhysicalBrowser),
            shape = InSituShapes.card,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
        ) {
            Column(
                modifier = Modifier.padding(InSituSpacing.md),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.List,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Text(
                    text = stringResource(R.string.insitu_classify_browse_folders),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.insitu_classify_browse_folders_sub),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Card(
            modifier = Modifier
                .weight(1f)
                .clip(InSituShapes.card)
                .clickable(role = Role.Button, onClick = actions::onOpenInbox),
            shape = InSituShapes.card,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
        ) {
            Column(
                modifier = Modifier.padding(InSituSpacing.md),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
            ) {
                Icon(
                    imageVector = Icons.Default.MailOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Text(
                    text = stringResource(R.string.insitu_classify_inbox),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.insitu_classify_inbox_sub),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = stringResource(R.string.insitu_classify_inbox_count, state.inboxCount),
                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@Composable
private fun CategoryDetailContent(
    state: ClassifyUiState,
    actions: ClassifyActions,
    modifier: Modifier = Modifier
) {
    val category = state.activeCategory
    val detailTitle = when {
        state.isInboxAndFavoritesActive -> stringResource(R.string.insitu_classify_inbox_fav_title)
        state.activeBaseCategory != null -> baseCategoryLabel(state.activeBaseCategory)
        category != null -> categoryLabel(category)
        else -> stringResource(R.string.insitu_classify_filter_all)
    }
    val files = state.filteredFiles()
    val totalBytes = files.sumOf { it.sizeBytes }
    val fontScale = LocalDensity.current.fontScale
    val backDescription = stringResource(R.string.insitu_classify_back_to_categories)
    BoxWithConstraints(modifier = modifier) {
        val columns = if (state.layout == ClassifyLayout.GRID) 2 else 1
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = InSituSpacing.lg,
                end = InSituSpacing.lg,
                top = InSituSpacing.md,
                bottom = 112.dp
            ),
            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
        ) {
            item(span = { GridItemSpan(maxLineSpan) }, key = "detail-header", contentType = "header") {
                Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                    ) {
                        IconButton(
                            onClick = actions::onBackToGrid,
                            modifier = Modifier
                                .size(InSituSpacing.minTouchTarget)
                                .semantics { contentDescription = backDescription }
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = null
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = detailTitle,
                                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.semantics { heading() }
                            )
                            Text(
                                text = stringResource(
                                    R.string.insitu_classify_detail_meta,
                                    formatCount(files.size),
                                    formatFileSize(totalBytes)
                                ),
                                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    OutlinedTextField(
                        value = state.detailQuery,
                        onValueChange = actions::onDetailQueryChange,
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        placeholder = { Text(text = stringResource(R.string.insitu_classify_detail_search_placeholder)) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = null
                            )
                        },
                        trailingIcon = if (state.detailQuery.isNotEmpty()) {
                            {
                                IconButton(
                                    onClick = { actions.onDetailQueryChange("") },
                                    modifier = Modifier.size(InSituSpacing.minTouchTarget)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Clear,
                                        contentDescription = stringResource(R.string.insitu_classify_clear_search)
                                    )
                                }
                            }
                        } else {
                            null
                        }
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                    ) {
                        DetailFilter.entries.forEach { filter ->
                            FilterChip(
                                selected = state.detailFilter == filter,
                                onClick = { actions.onDetailFilterChange(filter) },
                                label = { Text(text = detailFilterLabel(filter)) },
                                modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                    ) {
                        val layoutDescription = stringResource(R.string.insitu_classify_layout_switch)
                        IconButton(
                            onClick = actions::onToggleLayout,
                            modifier = Modifier
                                .size(InSituSpacing.minTouchTarget)
                                .semantics { contentDescription = layoutDescription }
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.List,
                                contentDescription = null
                            )
                        }
                        if (state.selectionMode) {
                            Text(
                                text = stringResource(R.string.insitu_classify_selected_count, state.selectedFileIds.size),
                                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f)
                            )
                        } else {
                            Spacer(modifier = Modifier.weight(1f))
                            TextButton(
                                onClick = { actions.onEnterSelectionMode(null) },
                                modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                            ) {
                                Text(text = stringResource(R.string.insitu_classify_select))
                            }
                        }
                    }
                }
            }

            if (files.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "detail-empty", contentType = "empty") {
                    Surface(
                        shape = InSituShapes.card,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = stringResource(R.string.insitu_classify_detail_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(InSituSpacing.lg)
                        )
                    }
                }
            } else {
                items(
                    items = files,
                    key = { it.fileId },
                    contentType = { "file_card" }
                ) { file ->
                    ClassifyFileCard(
                        file = file,
                        state = state,
                        actions = actions,
                        compact = state.layout == ClassifyLayout.GRID && fontScale < 1.6f
                    )
                }
            }
        }
    }
}

@Composable
private fun detailFilterLabel(filter: DetailFilter): String = when (filter) {
    DetailFilter.ALL -> stringResource(R.string.insitu_classify_filter_all)
    DetailFilter.RECENT_7_DAYS -> stringResource(R.string.insitu_classify_filter_recent_7_days)
    DetailFilter.LARGE_FILES -> stringResource(R.string.insitu_classify_filter_large_files)
    DetailFilter.FAVORITE -> stringResource(R.string.insitu_classify_filter_favorite)
    DetailFilter.TAGGED -> stringResource(R.string.insitu_classify_filter_tagged)
}

@Composable
private fun SelectionBar(
    selectedCount: Int,
    actions: ClassifyActions,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.padding(horizontal = InSituSpacing.lg, vertical = InSituSpacing.md),
        shape = InSituShapes.tile,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shadowElevation = 4.dp
    ) {
        Column(
            modifier = Modifier.padding(InSituSpacing.md),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
        ) {
            Text(
                text = stringResource(R.string.insitu_classify_selected_count, selectedCount),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = actions::onExitSelectionMode,
                    modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.insitu_classify_cancel_selection))
                }
                TextButton(
                    onClick = actions::onSelectAllUnprotected,
                    modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.insitu_classify_select_all_unprotected))
                }
                Spacer(modifier = Modifier.weight(1f))
                Button(
                    onClick = actions::onGeneratePendingPreview,
                    enabled = selectedCount > 0,
                    modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.insitu_classify_generate_preview, selectedCount))
                }
            }
        }
    }
}

@Composable
private fun FirstRunContent(
    actions: ClassifyActions,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(InSituSpacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(InSituSpacing.lg)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = stringResource(R.string.classify_title),
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { heading() }
            )
            Text(
                text = stringResource(R.string.insitu_classify_brand_tagline),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Surface(
            modifier = Modifier.size(140.dp),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.List,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(52.dp)
                )
            }
        }
        Text(
            text = stringResource(R.string.insitu_classify_first_run_title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = stringResource(R.string.insitu_classify_first_run_body),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Button(
            onClick = { actions.onStartLocalScan() },
            enabled = true,
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
        ) {
            Text(text = stringResource(R.string.insitu_classify_start_scan))
        }
        OutlinedButton(
            onClick = { actions.onReauthorize() },
            enabled = true,
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
        ) {
            Text(text = stringResource(R.string.insitu_classify_expand_authorization))
        }
        OutlinedButton(
            onClick = actions::onShareToInboxInfo,
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
        ) {
            Text(text = stringResource(R.string.insitu_classify_share_to_inbox))
        }
    }
}

@Composable
private fun ApkCompareDialog(
    apk: ApkCompareData,
    actions: ClassifyActions
) {
    Dialog(
        onDismissRequest = actions::onApkDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(InSituSpacing.lg),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(InSituSpacing.xl),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
            ) {
                Text(
                    text = stringResource(R.string.insitu_classify_apk_dialog_title),
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() }
                )
                ApkCompareCard(
                    data = apk,
                    onOpenInstaller = actions::onApkOpenInstaller,
                    onSendToCleanPreview = actions::onApkSendToCleanPreview,
                    onOpenGovernPermission = actions::onApkOpenGovernPermission
                )
                TextButton(
                    onClick = actions::onApkDismiss,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.insitu_classify_close))
                }
            }
        }
    }
}
