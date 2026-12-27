package me.insitu.files.core.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import me.insitu.files.core.domain.model.ConfidenceBand
import me.insitu.files.core.domain.model.ModEvidence
import me.insitu.files.core.domain.model.VirtualCategory
import me.insitu.files.core.ui.InSituRadius
import me.insitu.files.core.ui.InSituSemanticColors
import me.insitu.files.core.ui.InSituShapes
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.R

private enum class EvidenceMode { NORMAL, CORRECT, UNLOCK }

@Composable
fun ModEvidenceDialog(
    displayName: String,
    physicalPath: String,
    evidence: ModEvidence,
    onDismiss: () -> Unit,
    onCorrectCategory: (VirtualCategory) -> Unit,
    onUnlockConfirmed: () -> Unit,
    modifier: Modifier = Modifier,
    fileId: String = physicalPath,
    sensitive: Boolean = false
) {
    val colors: InSituSemanticColors = InSituTheme.semanticColors
    val separator = stringResource(R.string.insitu_ui_a11y_separator)
    var mode by remember(fileId) { mutableStateOf(EvidenceMode.NORMAL) }
    var selectedTarget by remember(fileId) { mutableStateOf<VirtualCategory?>(null) }
    var unlockChecked by remember(fileId) { mutableStateOf(false) }

    val confidence = ConfidenceBand.fromScore(evidence.confidence)
    val confidenceText = when (confidence) {
        ConfidenceBand.HIGH -> stringResource(R.string.insitu_ui_mod_confidence_high)
        ConfidenceBand.MEDIUM -> stringResource(R.string.insitu_ui_mod_confidence_medium)
        ConfidenceBand.LOW -> stringResource(R.string.insitu_ui_mod_confidence_low)
    }
    val confidenceDescription = stringResource(R.string.insitu_ui_mod_confidence_a11y, confidenceText)
    val confidenceTriple = when (confidence) {
        ConfidenceBand.HIGH -> colors.localOnly
        ConfidenceBand.MEDIUM, ConfidenceBand.LOW -> colors.modProtection
    }
    val confidenceIcon = when (confidence) {
        ConfidenceBand.HIGH -> Icons.Default.CheckCircle
        ConfidenceBand.MEDIUM -> Icons.Default.Info
        ConfidenceBand.LOW -> Icons.Default.Warning
    }
    val unlockStateText = if (unlockChecked) {
        stringResource(R.string.insitu_pa_selected)
    } else {
        stringResource(R.string.insitu_pa_not_selected)
    }
    val unlockLabel = stringResource(R.string.insitu_ui_mod_unlock_checkbox)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = modifier
                .fillMaxWidth()
                .padding(InSituSpacing.lg)
                .heightIn(max = 640.dp),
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
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                ) {
                    Text(
                        text = when (mode) {
                            EvidenceMode.NORMAL -> stringResource(R.string.insitu_ui_mod_title)
                            EvidenceMode.CORRECT -> stringResource(R.string.insitu_ui_mod_correct_title)
                            EvidenceMode.UNLOCK -> stringResource(R.string.insitu_ui_mod_unlock_title)
                        },
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .weight(1f)
                            .semantics { heading() }
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(InSituSpacing.minTouchTarget)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.insitu_ui_mod_close)
                        )
                    }
                }

                when (mode) {
                    EvidenceMode.NORMAL -> {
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
                                    text = displayName,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                MonoPathText(path = physicalPath, modifier = Modifier.fillMaxWidth())
                                Text(
                                    text = stringResource(R.string.insitu_ui_mod_virtual_category_line),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                        ) {
                            Text(
                                text = stringResource(R.string.insitu_ui_mod_confidence),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            InsituBadge(
                                text = confidenceText,
                                icon = confidenceIcon,
                                containerColor = confidenceTriple.container,
                                contentColor = confidenceTriple.onContainer,
                                contentDescription = confidenceDescription
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                            Text(
                                text = stringResource(R.string.insitu_ui_mod_suspected_host),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = evidence.hostApp
                                    ?: stringResource(R.string.insitu_ui_mod_host_unknown),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                            Text(
                                text = stringResource(R.string.insitu_ui_mod_evidence_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            if (evidence.evidenceItems.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.insitu_ui_mod_no_evidence),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                evidence.evidenceItems.forEach { item ->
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
                                            text = item,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                            if (evidence.matchedRuleIds.isNotEmpty()) {
                                Text(
                                    text = stringResource(
                                        R.string.insitu_ui_mod_rules_title,
                                        evidence.matchedRuleIds.joinToString(separator)
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        Surface(
                            shape = InSituShapes.card,
                            color = colors.modProtection.container,
                            contentColor = colors.modProtection.onContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(InSituSpacing.md),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    tint = colors.modProtection.foreground,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = stringResource(R.string.insitu_ui_mod_lock_explain),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.modProtection.onContainer
                                )
                            }
                        }

                        if (sensitive) {
                            InsituBadge(
                                text = stringResource(R.string.insitu_ui_mod_local_only_note),
                                icon = Icons.Default.Lock,
                                containerColor = colors.localOnly.container,
                                contentColor = colors.localOnly.onContainer
                            )
                        }

                        Button(
                            onClick = { mode = EvidenceMode.CORRECT },
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                        ) {
                            Text(text = stringResource(R.string.insitu_ui_mod_correct_action))
                        }
                        OutlinedButton(
                            onClick = { mode = EvidenceMode.UNLOCK },
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = colors.irreversible.foreground
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                        ) {
                            Text(text = stringResource(R.string.insitu_ui_mod_unlock_action))
                        }
                        TextButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                        ) {
                            Text(text = stringResource(R.string.insitu_ui_mod_close))
                        }
                    }

                    EvidenceMode.CORRECT -> {
                        Text(
                            text = stringResource(R.string.insitu_ui_mod_correct_note),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val targets = VirtualCategory.entries.filter { it != VirtualCategory.MOD_RESOURCE }
                        targets.forEach { category ->
                            val selected = selectedTarget == category
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                                    .clip(InSituShapes.card)
                                    .background(
                                        if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer
                                    )
                                    .clickable(role = Role.RadioButton) { selectedTarget = category }
                                    .padding(horizontal = InSituSpacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                            ) {
                                RadioButton(
                                    selected = selected,
                                    onClick = null
                                )
                                Text(
                                    text = categoryLabel(category),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                        ) {
                            OutlinedButton(
                                onClick = { mode = EvidenceMode.NORMAL },
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                            ) {
                                Text(text = stringResource(R.string.insitu_ui_mod_back))
                            }
                            Button(
                                onClick = {
                                    selectedTarget?.let { onCorrectCategory(it) }
                                },
                                enabled = selectedTarget != null,
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                            ) {
                                Text(text = stringResource(R.string.insitu_ui_mod_correct_confirm))
                            }
                        }
                    }

                    EvidenceMode.UNLOCK -> {
                        Surface(
                            shape = InSituShapes.card,
                            color = colors.irreversible.container,
                            contentColor = colors.irreversible.onContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(InSituSpacing.md),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = colors.irreversible.foreground,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = stringResource(R.string.insitu_ui_mod_unlock_risk),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.irreversible.onContainer
                                )
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(InSituShapes.card)
                                .background(MaterialTheme.colorScheme.surfaceContainer)
                                .toggleable(
                                    value = unlockChecked,
                                    role = Role.Checkbox,
                                    onValueChange = { unlockChecked = it }
                                )
                                .padding(InSituSpacing.sm)
                                .semantics {
                                    contentDescription = "$unlockLabel$separator$unlockStateText"
                                    stateDescription = unlockStateText
                                }
                                .defaultMinSize(minHeight = InSituSpacing.minTouchTarget),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                        ) {
                            Checkbox(checked = unlockChecked, onCheckedChange = null)
                            Text(
                                text = unlockLabel,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Text(
                            text = stringResource(R.string.insitu_ui_mod_unlock_audit),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                        ) {
                            OutlinedButton(
                                onClick = { mode = EvidenceMode.NORMAL },
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                            ) {
                                Text(text = stringResource(R.string.insitu_ui_mod_back))
                            }
                            Button(
                                onClick = onUnlockConfirmed,
                                enabled = unlockChecked,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colors.irreversible.foreground,
                                    contentColor = MaterialTheme.colorScheme.surface
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                            ) {
                                Text(text = stringResource(R.string.insitu_ui_mod_unlock_confirm))
                            }
                        }
                    }
                }
            }
        }
    }
}
