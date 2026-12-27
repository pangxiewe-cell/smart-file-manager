package me.insitu.files.feature.clean

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import me.insitu.files.core.domain.exec.ActionCreator
import me.insitu.files.core.domain.exec.PendingActionType
import me.insitu.files.core.domain.model.InSituPaths
import me.insitu.files.core.ui.InSituSemanticColors
import me.insitu.files.core.ui.InSituShapes
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.component.MonoPathText
import me.insitu.files.core.ui.component.PendingActionSheet
import me.insitu.files.core.ui.component.formatDateTime
import me.insitu.files.core.ui.component.formatFileSize

private const val DEFAULT_VISIBLE_APPS = 5

@Composable
fun CleanTabScreen(
    modifier: Modifier = Modifier,
    state: CleanUiState? = null,
    actions: CleanActions? = null
) {
    val holder = remember { CleanStateHolder() }
    val uiState = state ?: holder.state
    val uiActions = actions ?: holder
    CleanTabContent(modifier = modifier, state = uiState, actions = uiActions)
}

@Composable
private fun CleanTabContent(
    modifier: Modifier,
    state: CleanUiState,
    actions: CleanActions
) {
    val snackbar = state.snackbar
    LaunchedEffect(snackbar?.id) {
        if (snackbar != null) {
            delay(10_000)
            actions.onSnackbarDismiss()
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        if (state.screenState == CleanScreenState.S1_EMPTY_FIRST_RUN) {
            FirstRunContent(actions = actions, modifier = Modifier.fillMaxSize())
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                CleanHeader(state = state, actions = actions)
                when (state.activeTab) {
                    CleanTab.OVERVIEW -> OverviewTab(
                        state = state,
                        actions = actions,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    )
                    CleanTab.RECYCLE_BIN -> RecycleBinTab(
                        state = state,
                        actions = actions,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    )
                    CleanTab.AUDIT_LOG -> AuditLogTab(
                        state = state,
                        actions = actions,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    )
                }
            }
        }

        if (snackbar != null) {
            val message = when (snackbar.kind) {
                CleanSnackbarKind.RECYCLED -> pluralStringResource(
                    R.plurals.insitu_clean_snackbar_recycled,
                    snackbar.count,
                    snackbar.count
                )
                CleanSnackbarKind.RESTORED -> pluralStringResource(
                    R.plurals.insitu_clean_snackbar_restored,
                    snackbar.count,
                    snackbar.count
                )
                CleanSnackbarKind.PURGED -> pluralStringResource(
                    R.plurals.insitu_clean_snackbar_purged,
                    snackbar.count,
                    snackbar.count
                )
                CleanSnackbarKind.UNDONE -> pluralStringResource(
                    R.plurals.insitu_clean_snackbar_undone,
                    snackbar.count,
                    snackbar.count
                )
            }
            Snackbar(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = InSituSpacing.lg)
                    .padding(bottom = InSituSpacing.md),
                action = {
                    if (snackbar.canUndo) {
                        TextButton(
                            onClick = actions::onSnackbarUndo,
                            modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                        ) {
                            Text(text = stringResource(R.string.insitu_clean_undo))
                        }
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

    state.purgeConfirmEntry?.let { entry ->
        PurgeConfirmDialog(
            entry = entry,
            checked = state.purgeConfirmChecked,
            actions = actions
        )
    }

    state.activeFindingDetail?.let { detail ->
        FindingDetailDialog(detail = detail, actions = actions)
    }
}

@Composable
private fun CleanHeader(
    state: CleanUiState,
    actions: CleanActions
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = InSituSpacing.lg)
            .padding(top = InSituSpacing.md, bottom = InSituSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = stringResource(R.string.clean_title),
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { heading() }
            )
            Text(
                text = stringResource(R.string.clean_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (state.activeTab == CleanTab.RECYCLE_BIN) {
            TextButton(
                onClick = { actions.onTabSelect(CleanTab.OVERVIEW) },
                modifier = Modifier.defaultMinSize(minHeight = 36.dp)
            ) {
                Text(text = stringResource(R.string.insitu_clean_back_to_dashboard))
            }
        } else {
            OutlinedButton(
                onClick = { actions.onOpenRecycleBin() },
                shape = RoundedCornerShape(percent = 50),
                contentPadding = PaddingValues(horizontal = InSituSpacing.sm, vertical = InSituSpacing.xs),
                modifier = Modifier.defaultMinSize(minHeight = 36.dp)
            ) {
                Text(
                    text = if (state.recycleBin.isEmpty()) {
                        stringResource(R.string.insitu_clean_tab_recycle)
                    } else {
                        stringResource(R.string.insitu_clean_tab_recycle) + " (${state.recycleBin.size})"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun OverviewTab(
    state: CleanUiState,
    actions: CleanActions,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(
            start = InSituSpacing.lg,
            end = InSituSpacing.lg,
            top = InSituSpacing.xs,
            bottom = InSituSpacing.lg
        ),
        verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
    ) {
        if (state.screenState == CleanScreenState.S4_LOADING) {
            item(key = "scan-progress", contentType = "progress") {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                )
            }
        }
        item(key = "storage", contentType = "storage_dashboard") {
            StorageDashboard(storage = state.storage, actions = actions)
        }
        item(key = "space-checkup", contentType = "space_checkup") {
            SpaceCheckupCard(state = state, actions = actions)
        }
    }
}

@Composable
private fun StorageDashboard(storage: StorageOverview, actions: CleanActions) {
    val visibleSegments = storage.segments
        .filter { it.kind != StorageSegmentKind.FREE && it.bytes > 0L }
        .sortedByDescending { it.bytes }
    val indexedBytes = visibleSegments.sumOf { it.bytes }
    val indexedBarTotal = indexedBytes.coerceAtLeast(1L)
    val appsBytes = if (storage.hasUsageStatsAccess) storage.appsTotalBytes.coerceAtLeast(0L) else 0L
    val systemBytes = if (storage.hasUsageStatsAccess) {
        storage.systemAndReservedBytes.coerceAtLeast(0L)
    } else {
        storage.systemAndAppPrivateBytes.coerceAtLeast(0L)
    }
    val freeBytes = storage.freeBytes.coerceAtLeast(0L)
    val deviceBarSegments = listOf(
        indexedBytes to MaterialTheme.colorScheme.primary,
        appsBytes to MaterialTheme.colorScheme.secondary,
        systemBytes to MaterialTheme.colorScheme.outlineVariant,
        freeBytes to MaterialTheme.colorScheme.surfaceVariant
    ).filter { it.first > 0L }
    val bandDescription = stringResource(
        R.string.insitu_clean_storage_band_a11y,
        storage.usedPercent,
        (100 - storage.usedPercent).coerceAtLeast(0)
    )
    Surface(
        shape = InSituShapes.card,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(InSituSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                Text(
                    text = stringResource(R.string.insitu_clean_device_storage_title),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { heading() }
                )
                Text(
                    text = stringResource(
                        R.string.insitu_clean_device_storage_used,
                        formatFileSize(storage.usedBytes),
                        formatFileSize(storage.totalBytes)
                    ),
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.End
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .semantics { contentDescription = bandDescription },
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (deviceBarSegments.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                    )
                } else {
                    deviceBarSegments.forEach { (bytes, color) ->
                        Box(
                            modifier = Modifier
                                .weight(bytes.toFloat())
                                .fillMaxHeight()
                                .background(color)
                        )
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.lg)
                ) {
                    StorageKpiCell(
                        label = stringResource(R.string.insitu_clean_kpi_indexed),
                        value = formatFileSize(indexedBytes),
                        modifier = Modifier.weight(1f)
                    )
                    StorageKpiCell(
                        label = stringResource(R.string.insitu_clean_kpi_apps),
                        value = if (storage.hasUsageStatsAccess) {
                            formatFileSize(appsBytes)
                        } else {
                            stringResource(R.string.insitu_clean_usage_unauthorized)
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.lg)
                ) {
                    StorageKpiCell(
                        label = stringResource(R.string.insitu_clean_kpi_system),
                        value = formatFileSize(systemBytes),
                        modifier = Modifier.weight(1f)
                    )
                    StorageKpiCell(
                        label = stringResource(R.string.insitu_clean_kpi_free),
                        value = formatFileSize(freeBytes),
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            if (!storage.hasUsageStatsAccess) {
                FilledTonalButton(
                    onClick = { actions.onRequestUsageStatsAccess() },
                    contentPadding = PaddingValues(horizontal = InSituSpacing.md, vertical = InSituSpacing.xs),
                    modifier = Modifier.defaultMinSize(minHeight = 36.dp)
                ) {
                    Text(
                        text = stringResource(R.string.insitu_clean_view_exact_apps),
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            } else {
                AppStorageRanking(
                    topApps = storage.topApps,
                    onOpenApp = actions::onOpenAppStorageSettings,
                    onRefresh = { actions.onStartLocalScan() }
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Text(
                text = stringResource(R.string.insitu_clean_indexed_breakdown_title),
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { heading() }
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(10.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .semantics { contentDescription = bandDescription },
                horizontalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                visibleSegments.forEach { segment ->
                    val weight = (segment.bytes.toFloat() / indexedBarTotal.toFloat()).coerceAtLeast(0.001f)
                    Box(
                        modifier = Modifier
                            .weight(weight)
                            .fillMaxHeight()
                            .background(storageSegmentColor(segment.kind))
                    )
                }
            }
            visibleSegments.chunked(2).forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.lg)
                ) {
                    row.forEach { segment ->
                        StorageLegendCell(
                            label = segmentLabel(segment.kind),
                            color = storageSegmentColor(segment.kind),
                            sizeText = formatFileSize(segment.bytes),
                            percent = ((segment.bytes * 100.0) / indexedBarTotal).toInt().coerceIn(0, 100),
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (row.size == 1) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun StorageKpiCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium.copy(
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum"
            ),
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun AppStorageRanking(
    topApps: List<AppStorageUsageEntry>,
    onOpenApp: (String) -> Unit,
    onRefresh: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val visibleApps = if (expanded || topApps.size <= DEFAULT_VISIBLE_APPS) {
        topApps
    } else {
        topApps.take(DEFAULT_VISIBLE_APPS)
    }
    Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
        Text(
            text = stringResource(R.string.insitu_clean_top_apps_ranking, visibleApps.size),
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 40.dp)
                .padding(vertical = InSituSpacing.xs)
        )
        visibleApps.forEach { entry ->
            AppStorageEntryRow(
                entry = entry,
                onClick = { onOpenApp(entry.packageName) }
            )
        }
        if (topApps.isEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                Text(
                    text = stringResource(R.string.insitu_clean_top_apps_empty_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = onRefresh,
                    modifier = Modifier.defaultMinSize(minHeight = 36.dp)
                ) {
                    Text(text = stringResource(R.string.insitu_clean_top_apps_refresh))
                }
            }
        } else if (topApps.size > DEFAULT_VISIBLE_APPS) {
            TextButton(
                onClick = { expanded = !expanded },
                modifier = Modifier.defaultMinSize(minHeight = 36.dp)
            ) {
                Text(
                    text = if (expanded) {
                        stringResource(R.string.insitu_clean_top_apps_collapse)
                    } else {
                        stringResource(R.string.insitu_clean_top_apps_expand_all, topApps.size)
                    }
                )
            }
        }
    }
}

@Composable
private fun AppStorageEntryRow(
    entry: AppStorageUsageEntry,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
            .padding(vertical = InSituSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.md)
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = entry.appName,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = stringResource(
                    R.string.insitu_clean_app_storage_parts,
                    formatFileSize(entry.appBytes),
                    formatFileSize(entry.dataBytes),
                    formatFileSize(entry.cacheBytes)
                ),
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Text(
            text = formatFileSize(entry.totalBytes),
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum"
            ),
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.End
        )
    }
}

@Composable
private fun StorageLegendCell(
    label: String,
    color: Color,
    sizeText: String,
    percent: Int,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(color)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = sizeText,
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.End,
                maxLines = 1,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "$percent%",
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun storageSegmentColor(kind: StorageSegmentKind): Color {
    val colors: InSituSemanticColors = InSituTheme.semanticColors
    return when (kind) {
        StorageSegmentKind.VIDEO -> MaterialTheme.colorScheme.primary
        StorageSegmentKind.IMAGE -> MaterialTheme.colorScheme.secondary
        StorageSegmentKind.MOD_RESOURCE -> colors.modProtection.foreground
        StorageSegmentKind.ARCHIVE -> MaterialTheme.colorScheme.tertiary
        StorageSegmentKind.APK -> MaterialTheme.colorScheme.inversePrimary
        StorageSegmentKind.DOCUMENT -> MaterialTheme.colorScheme.outline
        StorageSegmentKind.OTHER -> MaterialTheme.colorScheme.secondaryContainer
        StorageSegmentKind.FREE -> MaterialTheme.colorScheme.surfaceVariant
    }
}

@Composable
private fun segmentLabel(kind: StorageSegmentKind): String = when (kind) {
    StorageSegmentKind.APK -> stringResource(R.string.insitu_clean_seg_apk)
    StorageSegmentKind.ARCHIVE -> stringResource(R.string.insitu_clean_seg_archive)
    StorageSegmentKind.IMAGE -> stringResource(R.string.insitu_clean_seg_image)
    StorageSegmentKind.VIDEO -> stringResource(R.string.insitu_clean_seg_video)
    StorageSegmentKind.DOCUMENT -> stringResource(R.string.insitu_clean_seg_document)
    StorageSegmentKind.MOD_RESOURCE -> stringResource(R.string.insitu_clean_seg_mod_resource)
    StorageSegmentKind.OTHER -> stringResource(R.string.insitu_clean_seg_other)
    StorageSegmentKind.FREE -> stringResource(R.string.insitu_clean_seg_free)
}

private data class CheckupRow(
    val title: String,
    val count: Int,
    val bytes: Long,
    val onView: () -> Unit
)

@Composable
private fun SpaceCheckupCard(
    state: CleanUiState,
    actions: CleanActions
) {
    val duplicateRule = state.rules.firstOrNull { it.kind == CleanRuleKind.DUPLICATE_FILES }
    val largeRule = state.rules.firstOrNull { it.kind == CleanRuleKind.LARGE_FILES }
    val staleRule = state.rules.firstOrNull { it.kind == CleanRuleKind.STALE_DOWNLOAD_FRAGMENTS }
    val rows = listOf(
        CheckupRow(
            title = stringResource(R.string.insitu_clean_rule_duplicate_title),
            count = duplicateRule?.candidateCount ?: 0,
            bytes = duplicateRule?.candidateBytes ?: 0L,
            onView = { actions.onViewFindingList(CleanFindingKind.DUPLICATE_FILES) }
        ),
        CheckupRow(
            title = stringResource(R.string.insitu_clean_rule_large_title),
            count = largeRule?.candidateCount ?: 0,
            bytes = largeRule?.candidateBytes ?: 0L,
            onView = { actions.onViewFindingList(CleanFindingKind.LARGE_FILES) }
        ),
        CheckupRow(
            title = stringResource(R.string.insitu_clean_finding_residual_title),
            count = state.uninstallResidualCount,
            bytes = state.uninstallResidualBytes,
            onView = { actions.onViewFindingList(CleanFindingKind.UNINSTALL_RESIDUAL) }
        ),
        CheckupRow(
            title = stringResource(R.string.insitu_clean_finding_stale_title),
            count = staleRule?.candidateCount ?: 0,
            bytes = staleRule?.candidateBytes ?: 0L,
            onView = { actions.onViewFindingList(CleanFindingKind.STALE_DOWNLOAD_FRAGMENTS) }
        )
    )
    Surface(
        shape = InSituShapes.card,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = InSituSpacing.md),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = stringResource(R.string.insitu_clean_findings_title),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .padding(vertical = InSituSpacing.sm)
                    .semantics { heading() }
            )
            rows.forEachIndexed { index, row ->
                if (index > 0) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(MaterialTheme.colorScheme.outlineVariant)
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                ) {
                    Text(
                        text = row.title,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (row.count > 0) {
                            stringResource(R.string.insitu_clean_rule_count_meta, row.count, formatFileSize(row.bytes))
                        } else {
                            stringResource(R.string.insitu_clean_none)
                        },
                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                        color = if (row.count > 0) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        textAlign = TextAlign.End,
                        maxLines = 1
                    )
                    if (row.count > 0) {
                        TextButton(
                            onClick = row.onView,
                            contentPadding = PaddingValues(horizontal = InSituSpacing.xs, vertical = 0.dp),
                            modifier = Modifier.defaultMinSize(minHeight = 36.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.insitu_clean_view_action),
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecycleBinTab(
    state: CleanUiState,
    actions: CleanActions,
    modifier: Modifier = Modifier
) {
    val now = System.currentTimeMillis()
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(
            start = InSituSpacing.lg,
            end = InSituSpacing.lg,
            top = InSituSpacing.sm,
            bottom = 96.dp
        ),
        verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
    ) {
        item(key = "recycle-header", contentType = "header") {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.insitu_clean_recycle_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() }
                )
                Text(
                    text = stringResource(
                        R.string.insitu_clean_recycle_note,
                        InSituPaths.RECYCLE_DEFAULT_RETAIN_DAYS
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (state.recycleBin.isEmpty()) {
            item(key = "recycle-empty", contentType = "empty") {
                EmptyCard(
                    title = stringResource(R.string.insitu_clean_recycle_empty),
                    hint = stringResource(R.string.insitu_clean_recycle_empty_hint)
                )
            }
        } else {
            items(
                items = state.recycleBin,
                key = { it.entryId },
                contentType = { "recycle_entry" }
            ) { entry ->
                RecycleEntryCard(entry = entry, nowMs = now, actions = actions)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecycleEntryCard(
    entry: RecycleBinEntry,
    nowMs: Long,
    actions: CleanActions
) {
    val colors: InSituSemanticColors = InSituTheme.semanticColors
    val remainingDays = entry.remainingDays(nowMs)
    val expiring = remainingDays <= 1
    val badgeContainer = if (expiring) colors.irreversible.container else MaterialTheme.colorScheme.secondaryContainer
    val badgeContent = if (expiring) colors.irreversible.onContainer else MaterialTheme.colorScheme.onSecondaryContainer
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
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = entry.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${formatFileSize(entry.sizeBytes)} \u00B7 ${formatDateTime(entry.deletedAtMs)}",
                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Surface(
                shape = InSituShapes.chip,
                color = badgeContainer,
                contentColor = badgeContent
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = InSituSpacing.sm, vertical = InSituSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                ) {
                    Icon(
                        imageVector = if (expiring) Icons.Default.Warning else Icons.Default.DateRange,
                        contentDescription = null,
                        tint = badgeContent,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = if (expiring) {
                            stringResource(R.string.insitu_clean_recycle_expiring)
                        } else {
                            stringResource(R.string.insitu_clean_recycle_remaining, remainingDays)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = badgeContent
                    )
                }
            }
            Text(
                text = stringResource(R.string.insitu_clean_recycle_original_path),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            MonoPathText(
                path = entry.originalPath,
                maxLines = 2,
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = stringResource(R.string.insitu_clean_recycle_recycle_path),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            MonoPathText(
                path = entry.recyclePath,
                maxLines = 1,
                modifier = Modifier.fillMaxWidth()
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
            ) {
                OutlinedButton(
                    onClick = { actions.onRestoreEntry(entry.entryId) },
                    modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.insitu_clean_recycle_restore))
                }
                TextButton(
                    onClick = { actions.onRequestPurge(entry.entryId) },
                    modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                ) {
                    Text(
                        text = stringResource(R.string.insitu_clean_recycle_purge),
                        color = colors.irreversible.foreground
                    )
                }
            }
        }
    }
}

@Composable
private fun PurgeConfirmDialog(
    entry: RecycleBinEntry,
    checked: Boolean,
    actions: CleanActions
) {
    val colors: InSituSemanticColors = InSituTheme.semanticColors
    Dialog(
        onDismissRequest = actions::onDismissPurgeConfirm,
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                ) {
                    Icon(
                        imageVector = Icons.Default.Warning,
                        contentDescription = null,
                        tint = colors.irreversible.foreground
                    )
                    Text(
                        text = stringResource(R.string.insitu_clean_purge_dialog_title),
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() }
                    )
                }
                Text(
                    text = stringResource(R.string.insitu_clean_purge_dialog_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Surface(
                    shape = InSituShapes.card,
                    color = colors.irreversible.container,
                    contentColor = colors.irreversible.onContainer
                ) {
                    Column(
                        modifier = Modifier.padding(InSituSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                    ) {
                        Text(
                            text = entry.displayName,
                            style = MaterialTheme.typography.titleSmall,
                            color = colors.irreversible.onContainer
                        )
                        MonoPathText(
                            path = entry.recyclePath,
                            color = colors.irreversible.onContainer,
                            maxLines = 2,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = formatFileSize(entry.sizeBytes),
                            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                            color = colors.irreversible.onContainer
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(InSituShapes.card)
                        .toggleable(
                            value = checked,
                            role = Role.Checkbox,
                            onValueChange = actions::onPurgeConfirmCheckedChange
                        )
                        .padding(vertical = InSituSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                ) {
                    Checkbox(checked = checked, onCheckedChange = null)
                    Text(
                        text = stringResource(R.string.insitu_clean_purge_dialog_checkbox),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = actions::onDismissPurgeConfirm,
                        modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.insitu_clean_purge_dialog_cancel))
                    }
                    Button(
                        onClick = { actions.onConfirmPurgeSecond(entry.entryId) },
                        enabled = checked,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.irreversible.foreground,
                            contentColor = MaterialTheme.colorScheme.surface
                        ),
                        modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.insitu_clean_purge_dialog_continue))
                    }
                }
            }
        }
    }
}

@Composable
private fun FindingDetailDialog(
    detail: CleanFindingDetailUi,
    actions: CleanActions
) {
    var selectedPaths by remember(detail) { mutableStateOf(emptySet<String>()) }
    val selectedFiles = detail.files.filter {
        !it.isProtected && it.physicalPath in selectedPaths
    }
    Dialog(
        onDismissRequest = actions::onDismissFindingDetail,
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
                    .padding(InSituSpacing.xl),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = findingKindTitle(detail.kind),
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() }
                    )
                    Text(
                        text = stringResource(
                            R.string.insitu_clean_finding_detail_meta,
                            detail.files.size,
                            formatFileSize(detail.files.sumOf { it.sizeBytes })
                        ),
                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                ) {
                    items(
                        items = detail.files,
                        key = { "${it.fileId}|${it.physicalPath}" },
                        contentType = { "finding_detail_file" }
                    ) { file ->
                        val checked = file.physicalPath in selectedPaths
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                        ) {
                            Checkbox(
                                checked = checked,
                                enabled = !file.isProtected,
                                onCheckedChange = { next ->
                                    selectedPaths = if (next) {
                                        selectedPaths + file.physicalPath
                                    } else {
                                        selectedPaths - file.physicalPath
                                    }
                                }
                            )
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { actions.onOpenFindingFile(file) }
                                    .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                                    .padding(vertical = InSituSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = file.displayName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = formatFileSize(file.sizeBytes),
                                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = shortenPhysicalPath(file.physicalPath),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (file.isProtected) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Lock,
                                            contentDescription = null,
                                            modifier = Modifier.size(12.dp),
                                            tint = InSituTheme.semanticColors.modProtection.foreground
                                        )
                                        Text(
                                            text = stringResource(R.string.insitu_clean_finding_detail_protected),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = InSituTheme.semanticColors.modProtection.foreground
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = actions::onDismissFindingDetail,
                        modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.insitu_clean_finding_detail_close))
                    }
                    Button(
                        onClick = { actions.onRecycleFindingFiles(detail.kind, selectedFiles) },
                        enabled = selectedFiles.isNotEmpty(),
                        modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                    ) {
                        Text(
                            text = stringResource(
                                R.string.insitu_clean_finding_detail_recycle,
                                selectedFiles.size
                            )
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun findingKindTitle(kind: CleanFindingKind): String = when (kind) {
    CleanFindingKind.LARGE_FILES -> stringResource(R.string.insitu_clean_finding_detail_title_large)
    CleanFindingKind.DUPLICATE_FILES -> stringResource(R.string.insitu_clean_finding_detail_title_duplicate)
    CleanFindingKind.UNINSTALL_RESIDUAL -> stringResource(R.string.insitu_clean_finding_detail_title_residual)
    CleanFindingKind.STALE_DOWNLOAD_FRAGMENTS -> stringResource(R.string.insitu_clean_finding_detail_title_stale)
}

private fun shortenPhysicalPath(path: String): String =
    if (path.length <= 56) path else "…${path.takeLast(52)}"

@Composable
private fun AuditLogTab(
    state: CleanUiState,
    actions: CleanActions,
    modifier: Modifier = Modifier
) {
    val now = System.currentTimeMillis()
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(
            start = InSituSpacing.lg,
            end = InSituSpacing.lg,
            top = InSituSpacing.sm,
            bottom = 96.dp
        ),
        verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
    ) {
        item(key = "audit-header", contentType = "header") {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.insitu_clean_audit_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() }
                )
                Text(
                    text = stringResource(R.string.insitu_clean_audit_note),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (state.auditLogs.isEmpty()) {
            item(key = "audit-empty", contentType = "empty") {
                EmptyCard(
                    title = stringResource(R.string.insitu_clean_audit_empty),
                    hint = stringResource(R.string.insitu_clean_audit_empty_hint)
                )
            }
        } else {
            items(
                items = state.auditLogs,
                key = { it.logId },
                contentType = { "audit_log" }
            ) { log ->
                AuditLogCard(log = log, nowMs = now, actions = actions)
            }
        }
    }
}

@Composable
private fun AuditLogCard(
    log: AuditLogEntry,
    nowMs: Long,
    actions: CleanActions
) {
    val colors: InSituSemanticColors = InSituTheme.semanticColors
    val undoable = log.isUndoable(nowMs)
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
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                Icon(
                    imageVector = auditIcon(log.actionType),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = auditActionTitle(log.actionType),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(
                            R.string.insitu_clean_audit_meta,
                            formatDateTime(log.timestampMs),
                            log.itemCount,
                            formatFileSize(log.totalBytes)
                        ),
                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = auditCreatorLabel(log.creator),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (undoable) {
                val hours = log.undoRemainingHours(nowMs).coerceAtLeast(1)
                Surface(
                    shape = InSituShapes.chip,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = InSituSpacing.sm, vertical = InSituSpacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = stringResource(R.string.insitu_clean_audit_undoable_hours, hours),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
                OutlinedButton(
                    onClick = { actions.onAuditUndo(log.logId) },
                    modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.insitu_clean_audit_undo))
                }
            } else {
                val statusText = if (
                    log.actionType == PendingActionType.PURGE_RECYCLE ||
                    log.actionType == PendingActionType.UNDO
                ) {
                    stringResource(R.string.insitu_clean_audit_irreversible)
                } else {
                    stringResource(R.string.insitu_clean_audit_undo_expired)
                }
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (log.actionType == PendingActionType.PURGE_RECYCLE) {
                        colors.irreversible.foreground
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }
    }
}

private fun auditIcon(type: PendingActionType): ImageVector = when (type) {
    PendingActionType.RECYCLE, PendingActionType.RESIDUAL_CLEAN -> Icons.Default.Refresh
    PendingActionType.RESTORE -> Icons.Default.CheckCircle
    PendingActionType.UNDO -> Icons.Default.Refresh
    PendingActionType.PURGE_RECYCLE -> Icons.Default.Delete
    else -> Icons.Default.Info
}

@Composable
private fun auditActionTitle(type: PendingActionType): String = when (type) {
    PendingActionType.RECYCLE -> stringResource(R.string.insitu_clean_audit_action_move)
    PendingActionType.RESIDUAL_CLEAN -> stringResource(R.string.insitu_clean_audit_action_residual)
    PendingActionType.RESTORE -> stringResource(R.string.insitu_clean_audit_action_restore)
    PendingActionType.UNDO -> stringResource(R.string.insitu_clean_audit_action_undo)
    PendingActionType.PURGE_RECYCLE -> stringResource(R.string.insitu_clean_audit_action_purge)
    else -> stringResource(R.string.insitu_clean_audit_action_other)
}

@Composable
private fun auditCreatorLabel(creator: ActionCreator): String = when (creator) {
    ActionCreator.CLEAN_RULE, ActionCreator.RULE_SUGGESTION -> stringResource(R.string.insitu_clean_audit_creator_clean_rule)
    ActionCreator.USER_MANUAL, ActionCreator.AI_CHAT -> stringResource(R.string.insitu_clean_audit_creator_user)
    ActionCreator.SYSTEM_EXPIRE -> stringResource(R.string.insitu_clean_audit_creator_system)
}

@Composable
private fun EmptyCard(
    title: String,
    hint: String
) {
    Surface(
        shape = InSituShapes.card,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(InSituSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = hint,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun FirstRunContent(
    actions: CleanActions,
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
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = stringResource(R.string.clean_title),
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { heading() }
            )
            Text(
                text = stringResource(R.string.clean_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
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
                    imageVector = Icons.Default.Refresh,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(52.dp)
                )
            }
        }
        Text(
            text = stringResource(R.string.insitu_clean_first_run_title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = stringResource(R.string.insitu_clean_first_run_body),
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
            Text(text = stringResource(R.string.insitu_clean_start_scan))
        }
        OutlinedButton(
            onClick = { actions.onReauthorize() },
            enabled = true,
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
        ) {
            Text(text = stringResource(R.string.insitu_clean_expand_authorization))
        }
    }
}
