package me.insitu.files.core.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import me.insitu.files.core.ui.InSituSemanticColors
import me.insitu.files.core.ui.InSituShapes
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.R

private data class ApkStatusVisual(
    val text: String,
    val description: String,
    val icon: ImageVector,
    val containerColor: androidx.compose.ui.graphics.Color,
    val contentColor: androidx.compose.ui.graphics.Color
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ApkCompareCard(
    data: ApkCompareData,
    modifier: Modifier = Modifier,
    onOpenInstaller: () -> Unit = {},
    onSendToCleanPreview: () -> Unit = {},
    onOpenGovernPermission: () -> Unit = {}
) {
    val colors: InSituSemanticColors = InSituTheme.semanticColors
    val separator = stringResource(R.string.insitu_ui_a11y_separator)
    val status = data.effectiveStatus
    val meta = data.meta
    val unknownText = stringResource(R.string.insitu_ui_apk_unknown)
    val metaLabel = meta?.label
    val metaPackage = meta?.packageName
    val metaVersionName = meta?.versionName
    val metaVersionCode = meta?.versionCode
    val metaMinSdk = meta?.minSdk
    val appName = metaLabel?.takeIf { it.isNotBlank() } ?: data.displayName
    val packageName = metaPackage ?: unknownText
    val versionText = when {
        metaVersionName != null && metaVersionCode != null ->
            stringResource(R.string.insitu_ui_apk_version_value, metaVersionName, metaVersionCode)
        metaVersionName != null -> metaVersionName
        metaVersionCode != null -> metaVersionCode.toString()
        else -> unknownText
    }
    val installedText = when {
        data.installedVersionName != null && data.installedVersionCode != null ->
            stringResource(R.string.insitu_ui_apk_version_value, data.installedVersionName, data.installedVersionCode)
        data.installedVersionName != null -> data.installedVersionName
        data.installedVersionCode != null -> data.installedVersionCode.toString()
        else -> unknownText
    }
    val sizeText = formatFileSize(data.sizeBytes)

    val statusVisual = when (status) {
        ApkCompareStatus.NOT_INSTALLED -> ApkStatusVisual(
            text = stringResource(R.string.insitu_ui_apk_status_not_installed),
            description = stringResource(R.string.insitu_ui_apk_status_not_installed_a11y),
            icon = Icons.Default.Info,
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
        )
        ApkCompareStatus.SAME_VERSION -> ApkStatusVisual(
            text = stringResource(R.string.insitu_ui_apk_status_same),
            description = stringResource(R.string.insitu_ui_apk_status_same_a11y, versionText, installedText),
            icon = Icons.Default.CheckCircle,
            containerColor = colors.localOnly.container,
            contentColor = colors.localOnly.onContainer
        )
        ApkCompareStatus.OLD_VERSION -> ApkStatusVisual(
            text = stringResource(R.string.insitu_ui_apk_status_old),
            description = stringResource(R.string.insitu_ui_apk_status_old_a11y, versionText, installedText),
            icon = Icons.Default.Info,
            containerColor = colors.modProtection.container,
            contentColor = colors.modProtection.onContainer
        )
        ApkCompareStatus.NEWER_INSTALLED -> ApkStatusVisual(
            text = stringResource(R.string.insitu_ui_apk_status_newer),
            description = stringResource(R.string.insitu_ui_apk_status_newer_a11y, versionText, installedText),
            icon = Icons.Default.Info,
            containerColor = colors.localOnly.container,
            contentColor = colors.localOnly.onContainer
        )
        ApkCompareStatus.UNKNOWN -> ApkStatusVisual(
            text = stringResource(R.string.insitu_ui_apk_status_unknown),
            description = stringResource(R.string.insitu_ui_apk_status_unknown_a11y),
            icon = Icons.Default.Info,
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
        )
        ApkCompareStatus.PERMISSION_DEGRADED -> ApkStatusVisual(
            text = stringResource(R.string.insitu_ui_apk_status_permission),
            description = stringResource(R.string.insitu_ui_apk_status_permission),
            icon = Icons.Default.Lock,
            containerColor = colors.modProtection.container,
            contentColor = colors.modProtection.onContainer
        )
    }

    val pathDescription = stringResource(R.string.insitu_ui_file_path_a11y, data.physicalPath)
    val boundaryDescription = stringResource(R.string.insitu_ui_apk_boundary_note)
    val summaryDescription = listOf(
        appName,
        statusVisual.description,
        pathDescription,
        boundaryDescription
    ).joinToString(separator)

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = InSituShapes.card,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(InSituSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(44.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.ShoppingCart,
                            contentDescription = null,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .semantics(mergeDescendants = true) { contentDescription = summaryDescription },
                    verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                ) {
                    Text(
                        text = appName,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = packageName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                    ) {
                        InsituBadge(
                            text = statusVisual.text,
                            icon = statusVisual.icon,
                            containerColor = statusVisual.containerColor,
                            contentColor = statusVisual.contentColor,
                            contentDescription = statusVisual.description
                        )
                        if (data.isSplitPackage) {
                            InsituNeutralBadge(
                                text = stringResource(R.string.insitu_ui_apk_split_badge),
                                icon = Icons.Default.Info
                            )
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                ApkMetaRow(label = stringResource(R.string.insitu_ui_apk_package_label), value = packageName)
                ApkMetaRow(label = stringResource(R.string.insitu_ui_apk_version_label), value = versionText)
                if (metaMinSdk != null) {
                    ApkMetaRow(label = stringResource(R.string.insitu_ui_apk_min_sdk_label), value = metaMinSdk.toString())
                }
                data.abi?.takeIf { it.isNotBlank() }?.let { abi ->
                    ApkMetaRow(label = stringResource(R.string.insitu_ui_apk_abi_label), value = abi)
                }
                ApkMetaRow(label = stringResource(R.string.insitu_ui_apk_size_label), value = sizeText)
                if (status != ApkCompareStatus.NOT_INSTALLED &&
                    status != ApkCompareStatus.PERMISSION_DEGRADED &&
                    status != ApkCompareStatus.UNKNOWN
                ) {
                    ApkMetaRow(label = stringResource(R.string.insitu_ui_apk_installed_label), value = installedText)
                }
                if (data.isSplitPackage) {
                    ApkMetaRow(
                        label = stringResource(R.string.insitu_ui_apk_split_badge),
                        value = stringResource(R.string.insitu_ui_apk_base_apk_note)
                    )
                }
            }

            if (status == ApkCompareStatus.PERMISSION_DEGRADED) {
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
                                imageVector = Icons.Default.Lock,
                                contentDescription = null,
                                tint = colors.modProtection.foreground,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = stringResource(R.string.insitu_ui_apk_status_permission),
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.modProtection.onContainer
                            )
                        }
                        TextButton(
                            onClick = onOpenGovernPermission,
                            modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                        ) {
                            Text(text = stringResource(R.string.insitu_ui_apk_action_govern))
                        }
                    }
                }
            }

            if (data.parseFailed) {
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
                        text = stringResource(R.string.insitu_ui_apk_parse_failed_note),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.modProtection.foreground
                    )
                }
            }

            if (data.isSplitPackage) {
                Text(
                    text = stringResource(R.string.insitu_ui_apk_split_note),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
            ) {
                if (!data.isSplitPackage && !data.parseFailed && status != ApkCompareStatus.PERMISSION_DEGRADED) {
                    OutlinedButton(
                        onClick = onOpenInstaller,
                        modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(InSituSpacing.xs))
                        Text(text = stringResource(R.string.insitu_ui_apk_action_install))
                    }
                }
                val canClean = (status == ApkCompareStatus.SAME_VERSION || status == ApkCompareStatus.OLD_VERSION) &&
                    data.canSendToCleanPreview && !data.parseFailed
                if (canClean) {
                    OutlinedButton(
                        onClick = onSendToCleanPreview,
                        modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(InSituSpacing.xs))
                        Text(text = stringResource(R.string.insitu_ui_apk_action_send_clean))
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
                    text = stringResource(R.string.insitu_ui_apk_boundary_note),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ApkMetaRow(label: String, value: String) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
