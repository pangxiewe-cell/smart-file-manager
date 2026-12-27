package me.insitu.files.feature.govern

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import me.insitu.files.core.ui.InSituShapes
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.NeutralTokenBadge
import me.insitu.files.core.ui.SemanticTokenBadge
import me.insitu.files.core.ui.component.OnboardingAndRomGuideSheet
import me.insitu.files.core.ui.component.OnboardingGuideSection

private val shortTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.ROOT)
private val fullTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

@Composable
fun GovernTabScreen(
    modifier: Modifier = Modifier,
    state: GovernUiState = GovernUiState(),
    actions: GovernActions = GovernActions()
) {
    var byokDialogPresetId by rememberSaveable { mutableStateOf<String?>(null) }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    val errorCount = maxOf(
        state.health.errorCount,
        state.logs.count { it.level == DiagLevel.ERROR }
    )

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(InSituSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
    ) {
        item(key = "govern-header") {
            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                Text(
                    text = stringResource(R.string.govern_title),
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.semantics { heading() }
                )
                Text(
                    text = stringResource(R.string.govern_header_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        item(key = "govern-section-byok") {
            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                Text(
                    text = stringResource(R.string.govern_section_byok),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                ByokBudgetCard(
                    state = state,
                    actions = actions,
                    onConfigureKey = { presetId -> byokDialogPresetId = presetId }
                )
            }
        }

        item(key = "govern-section-privacy") {
            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                Text(
                    text = stringResource(R.string.govern_section_privacy),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                PrivacyFirewallAuditCard(state = state, actions = actions)
            }
        }

        item(key = "govern-section-advanced") {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { advancedExpanded = !advancedExpanded }
                            .heightIn(min = InSituSpacing.minTouchTarget)
                            .padding(horizontal = InSituSpacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                    ) {
                        Text(
                            text = stringResource(R.string.govern_section_advanced),
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        if (errorCount > 0) {
                            Surface(
                                shape = InSituShapes.chip,
                                color = MaterialTheme.colorScheme.errorContainer
                            ) {
                                Text(
                                    text = errorCount.toString(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.padding(horizontal = InSituSpacing.sm, vertical = 2.dp)
                                )
                            }
                        }
                        Icon(
                            imageVector = if (advancedExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (advancedExpanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = InSituSpacing.md,
                                    end = InSituSpacing.md,
                                    bottom = InSituSpacing.md
                                ),
                            verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                        ) {
                            Text(
                                text = stringResource(
                                    if (state.health.hasAllFilesAccess) {
                                        R.string.govern_quick_status_granted
                                    } else {
                                        R.string.govern_quick_status_denied
                                    },
                                    state.health.indexedFileCount
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            OutlinedButton(
                                onClick = actions::onRunSelfCheck,
                                enabled = !state.isChecking,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = InSituSpacing.minTouchTarget)
                            ) {
                                Text(text = stringResource(R.string.govern_check_or_permission))
                            }
                            OutlinedButton(
                                onClick = actions::onDeepRescan,
                                enabled = !state.isChecking && !state.isScanning,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = InSituSpacing.minTouchTarget)
                            ) {
                                Text(text = stringResource(R.string.govern_deep_rescan))
                            }
                            if (state.isScanning) {
                                Card(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = InSituShapes.card
                                ) {
                                    Column(
                                        modifier = Modifier.padding(InSituSpacing.md),
                                        verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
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
                                                val scanned = state.scanScannedCount
                                                val total = state.scanTotalEstimate
                                                Text(
                                                    text = if (total > 0) {
                                                        val percent = (scanned.toLong() * 100L / total.toLong())
                                                            .coerceIn(0L, 100L).toInt()
                                                        stringResource(
                                                            R.string.govern_scan_progress_determinate,
                                                            scanned,
                                                            total,
                                                            percent
                                                        )
                                                    } else {
                                                        stringResource(R.string.govern_scan_progress_indeterminate, scanned)
                                                    },
                                                    style = MaterialTheme.typography.labelLarge,
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                                if (state.scanStageText.isNotBlank()) {
                                                    Text(
                                                        text = state.scanStageText,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            }
                                            TextButton(
                                                onClick = actions::onCancelScan,
                                                modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                                            ) {
                                                Text(text = stringResource(R.string.govern_stop_scan))
                                            }
                                        }
                                        if (state.scanTotalEstimate > 0) {
                                            LinearProgressIndicator(
                                                progress = {
                                                    (state.scanScannedCount.toFloat() / state.scanTotalEstimate.toFloat())
                                                        .coerceIn(0.02f, 0.99f)
                                                },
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
                            OutlinedButton(
                                onClick = actions::onCopyDiagnosticLogs,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = InSituSpacing.minTouchTarget)
                            ) {
                                Text(text = stringResource(R.string.govern_copy_diag_logs))
                            }
                        }
                    }
                }
            }
        }
    }

    byokDialogPresetId?.let { presetId ->
        ByokKeyDialog(
            initialPresetId = presetId,
            state = state,
            onDismiss = { byokDialogPresetId = null },
            actions = actions
        )
    }
}

@Composable
private fun HealthCard(
    health: DiagHealthSnapshot,
    isChecking: Boolean,
    actions: GovernActions
) {
    val checked = health.lastCheckedAtMs != null && health.lastCheckedAtMs > 0L
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(InSituSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
        ) {
            Text(
                text = stringResource(R.string.govern_health_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { heading() }
            )

            HealthRow(
                label = stringResource(R.string.govern_health_db_fts),
                badge = {
                    HealthStatusBadge(
                        ok = health.dbFtsReady,
                        checked = checked,
                        okLabel = stringResource(R.string.govern_status_ok),
                        failLabel = stringResource(R.string.govern_status_not_ready),
                        failIsError = true
                    )
                }
            )

            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                HealthRow(
                    label = stringResource(R.string.govern_health_l0),
                    badge = {
                        HealthStatusBadge(
                            ok = health.l0InboxWritable,
                            checked = checked,
                            okLabel = stringResource(R.string.govern_status_writable),
                            failLabel = stringResource(R.string.govern_status_not_writable)
                        )
                    }
                )
                Text(
                    text = health.l0InboxPath.ifBlank {
                        stringResource(R.string.govern_path_unknown)
                    },
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            HealthRow(
                label = stringResource(R.string.govern_health_l1),
                badge = {
                    HealthStatusBadge(
                        ok = health.hasAllFilesAccess,
                        checked = true,
                        okLabel = stringResource(R.string.govern_status_granted),
                        failLabel = stringResource(R.string.govern_status_not_granted)
                    )
                }
            )

            if (!health.hasAllFilesAccess) {
                OutlinedButton(
                    onClick = actions::onRequestAllFilesPermission,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.govern_grant_all_files))
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                HealthStatCell(
                    value = health.scanSourceCount,
                    label = stringResource(R.string.govern_stat_sources),
                    modifier = Modifier.weight(1f)
                )
                HealthStatCell(
                    value = health.indexedFileCount,
                    label = stringResource(R.string.govern_stat_indexed),
                    modifier = Modifier.weight(1f)
                )
                HealthStatCell(
                    value = health.errorCount,
                    label = stringResource(R.string.govern_stat_errors),
                    modifier = Modifier.weight(1f)
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                Text(
                    text = stringResource(R.string.govern_last_scan_label),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = health.lastScanSummary?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.govern_last_scan_none),
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            if (checked) {
                val lastCheckedText = formatTime(health.lastCheckedAtMs ?: 0L, fullTimeFormatter)
                Text(
                    text = stringResource(R.string.govern_last_check_value, lastCheckedText),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Button(
                onClick = actions::onRunSelfCheck,
                enabled = !isChecking,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = InSituSpacing.minTouchTarget)
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.size(InSituSpacing.sm))
                Text(
                    text = stringResource(
                        if (isChecking) R.string.govern_checking else R.string.govern_run_self_check
                    )
                )
            }
        }
    }
}

@Composable
private fun HealthRow(
    label: String,
    badge: @Composable () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier
                .weight(1f)
                .padding(end = InSituSpacing.sm)
        )
        badge()
    }
}

@Composable
private fun HealthStatCell(
    value: Int,
    label: String,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Text(
            text = remember(value) { NumberFormat.getIntegerInstance(Locale.getDefault()).format(value) },
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun HealthStatusBadge(
    ok: Boolean,
    checked: Boolean,
    okLabel: String,
    failLabel: String,
    failIsError: Boolean = false
) {
    val semantic = InSituTheme.semanticColors
    when {
        ok -> SemanticTokenBadge(
            text = okLabel,
            triple = semantic.localOnly,
            icon = { BadgeIcon(Icons.Default.CheckCircle) }
        )
        !checked -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
        ) {
            Icon(
                imageVector = Icons.Default.Info,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            NeutralTokenBadge(text = stringResource(R.string.govern_status_unchecked))
        }
        else -> SemanticTokenBadge(
            text = failLabel,
            triple = if (failIsError) semantic.irreversible else semantic.modProtection,
            icon = { BadgeIcon(Icons.Default.Warning) }
        )
    }
}

@Composable
private fun BadgeIcon(imageVector: ImageVector) {
    Icon(
        imageVector = imageVector,
        contentDescription = null,
        modifier = Modifier.size(14.dp)
    )
}

@Composable
private fun DiagCenterHeaderCard(
    selectedFilter: DiagFilter,
    actions: GovernActions,
    onClearClick: () -> Unit
) {
    val filterOptions = listOf(
        DiagFilter.ALL to R.string.govern_filter_all,
        DiagFilter.ERRORS to R.string.govern_filter_errors,
        DiagFilter.SCAN to R.string.govern_filter_scan,
        DiagFilter.SHARE to R.string.govern_filter_share,
        DiagFilter.DB to R.string.govern_filter_db
    )

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(InSituSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                Text(
                    text = stringResource(R.string.govern_diag_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() }
                )
                Text(
                    text = stringResource(R.string.govern_diag_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                filterOptions.forEach { (filter, labelRes) ->
                    FilterChip(
                        selected = selectedFilter == filter,
                        onClick = { actions.onFilterChange(filter) },
                        label = { Text(text = stringResource(labelRes)) },
                        modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                Row(horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                    OutlinedButton(
                        onClick = actions::onCopyReport,
                        contentPadding = PaddingValues(
                            horizontal = InSituSpacing.sm,
                            vertical = InSituSpacing.xs
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(
                            text = stringResource(R.string.govern_copy_report),
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(
                        onClick = actions::onShareLogFile,
                        contentPadding = PaddingValues(
                            horizontal = InSituSpacing.sm,
                            vertical = InSituSpacing.xs
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(
                            text = stringResource(R.string.govern_share_log),
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)) {
                    OutlinedButton(
                        onClick = actions::onRefreshLogs,
                        contentPadding = PaddingValues(
                            horizontal = InSituSpacing.sm,
                            vertical = InSituSpacing.xs
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(
                            text = stringResource(R.string.govern_refresh_logs),
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(
                        onClick = onClearClick,
                        contentPadding = PaddingValues(
                            horizontal = InSituSpacing.sm,
                            vertical = InSituSpacing.xs
                        ),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = InSituTheme.semanticColors.irreversible.foreground
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(
                            text = stringResource(R.string.govern_clear_logs),
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DiagLogEmptyCard(
    hasAnyLogs: Boolean,
    onShowAll: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(InSituSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
        ) {
            Icon(
                imageVector = Icons.Default.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(
                    if (hasAnyLogs) R.string.govern_log_filter_empty_title else R.string.govern_log_empty_title
                ),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = stringResource(
                    if (hasAnyLogs) R.string.govern_log_filter_empty_body else R.string.govern_log_empty_body
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (hasAnyLogs) {
                TextButton(
                    onClick = onShowAll,
                    modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.govern_show_all_logs))
                }
            }
        }
    }
}

@Composable
private fun DiagLogRow(item: DiagLogItemUi) {
    var expanded by remember(item.id, item.timestampMs) { mutableStateOf(false) }
    val hasDetail = !item.detail.isNullOrBlank()

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = InSituShapes.card,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .clip(InSituShapes.card)
                .clickable { expanded = !expanded }
                .padding(InSituSpacing.md),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                DiagLevelBadge(level = item.level)
                Text(
                    text = item.tag,
                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = formatTime(item.timestampMs, shortTimeFormatter),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Icon(
                    imageVector = if (expanded) {
                        Icons.Default.KeyboardArrowUp
                    } else {
                        Icons.Default.KeyboardArrowDown
                    },
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Text(
                text = item.message,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = if (expanded) Int.MAX_VALUE else 3,
                overflow = if (expanded) TextOverflow.Visible else TextOverflow.Ellipsis
            )

            if (expanded) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = InSituShapes.tile,
                    color = MaterialTheme.colorScheme.surfaceContainer
                ) {
                    SelectionContainer {
                        Text(
                            text = if (hasDetail) {
                                item.detail.orEmpty()
                            } else {
                                stringResource(R.string.govern_no_detail)
                            },
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace
                            ),
                            modifier = Modifier.padding(InSituSpacing.sm)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DiagLevelBadge(level: DiagLevel) {
    val semantic = InSituTheme.semanticColors
    when (level) {
        DiagLevel.ERROR -> SemanticTokenBadge(
            text = stringResource(R.string.govern_log_level_error),
            triple = semantic.irreversible,
            icon = { BadgeIcon(Icons.Default.Warning) }
        )
        DiagLevel.WARN -> SemanticTokenBadge(
            text = stringResource(R.string.govern_log_level_warn),
            triple = semantic.modProtection,
            icon = { BadgeIcon(Icons.Default.Info) }
        )
        DiagLevel.INFO -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
        ) {
            Icon(
                imageVector = Icons.Default.CheckCircle,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            NeutralTokenBadge(text = stringResource(R.string.govern_log_level_info))
        }
    }
}

private fun matchesDiagFilter(item: DiagLogItemUi, filter: DiagFilter): Boolean {
    return when (filter) {
        DiagFilter.ALL -> true
        DiagFilter.ERRORS -> item.level == DiagLevel.ERROR
        DiagFilter.SCAN -> item.tag.contains("SCAN", ignoreCase = true)
        DiagFilter.SHARE -> item.tag.contains("SHARE", ignoreCase = true) ||
            item.tag.contains("INBOX", ignoreCase = true)
        DiagFilter.DB -> item.tag.contains("DB", ignoreCase = true) ||
            item.tag.contains("FTS", ignoreCase = true)
    }
}

@Composable
internal fun AssistantPolicyControls(
    state: GovernUiState,
    actions: GovernActions
) {
    var prefsExpanded by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)) {
        Text(
            text = stringResource(R.string.govern_assistant_policy_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold
        )

        Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
            Text(
                text = stringResource(R.string.govern_authority_tier_label),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                GovernAuthorityTierUi.entries.forEach { tier ->
                    FilterChip(
                        selected = state.authorityTier == tier,
                        onClick = { actions.onAuthorityTierChange(tier) },
                        label = { Text(text = stringResource(governAuthorityTierLabelRes(tier))) },
                        modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                    )
                }
            }
        }

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(
                    value = state.skipOutboundPreview,
                    role = Role.Switch,
                    onValueChange = { actions.onSkipOutboundPreviewChange(it) }
                ),
            shape = InSituShapes.tile,
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Row(
                modifier = Modifier.padding(InSituSpacing.md),
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.govern_skip_preview_label),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = stringResource(R.string.govern_skip_preview_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = state.skipOutboundPreview,
                    onCheckedChange = null
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
            Text(
                text = stringResource(R.string.govern_dir_policy_label),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                FilterChip(
                    selected = state.directoryPolicy == DirectoryPolicyUi.THEME_ONLY,
                    onClick = { actions.onDirectoryPolicyChange(DirectoryPolicyUi.THEME_ONLY) },
                    label = { Text(text = stringResource(R.string.govern_dir_policy_theme)) },
                    modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                )
                FilterChip(
                    selected = state.directoryPolicy == DirectoryPolicyUi.ALLOW_ALL_SOURCES,
                    onClick = { actions.onDirectoryPolicyChange(DirectoryPolicyUi.ALLOW_ALL_SOURCES) },
                    label = { Text(text = stringResource(R.string.govern_dir_policy_all)) },
                    modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                )
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = InSituShapes.tile,
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { prefsExpanded = !prefsExpanded }
                        .heightIn(min = InSituSpacing.minTouchTarget)
                        .padding(horizontal = InSituSpacing.md),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                ) {
                    Text(
                        text = stringResource(R.string.govern_prefs_title, state.userPreferences.size),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        imageVector = if (prefsExpanded) {
                            Icons.Default.KeyboardArrowUp
                        } else {
                            Icons.Default.KeyboardArrowDown
                        },
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (prefsExpanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = InSituSpacing.md,
                                end = InSituSpacing.md,
                                bottom = InSituSpacing.sm
                            ),
                        verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                    ) {
                        if (state.userPreferences.isEmpty()) {
                            Text(
                                text = stringResource(R.string.govern_prefs_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            state.userPreferences.forEach { pref ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = pref.keyTopic,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium
                                        )
                                        Text(
                                            text = pref.ruleText,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    TextButton(
                                        onClick = { actions.onDeleteUserPreference(pref.prefId) },
                                        modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                                    ) {
                                        Text(text = stringResource(R.string.govern_prefs_forget))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun governAuthorityTierLabelRes(tier: GovernAuthorityTierUi): Int = when (tier) {
    GovernAuthorityTierUi.L1_READ_ONLY -> R.string.govern_authority_tier_l1
    GovernAuthorityTierUi.L2_LOGICAL_AUTONOMOUS -> R.string.govern_authority_tier_l2
    GovernAuthorityTierUi.L3_FULL_ACCESS_AUTO_CONFIRM -> R.string.govern_authority_tier_l3
}

private fun formatTime(timestampMs: Long, formatter: DateTimeFormatter): String {
    if (timestampMs <= 0L) return ""
    return formatter.format(Instant.ofEpochMilli(timestampMs).atZone(ZoneId.systemDefault()))
}
