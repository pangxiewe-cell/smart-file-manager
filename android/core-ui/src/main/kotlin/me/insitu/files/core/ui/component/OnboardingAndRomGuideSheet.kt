package me.insitu.files.core.ui.component

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import me.insitu.files.core.ui.InSituShapes
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.NeutralTokenBadge
import me.insitu.files.core.ui.R

enum class OnboardingGuideSection {
    ONBOARDING,
    RESTRICTED_SETTINGS,
    ROM_WHITELIST
}

enum class ByokPresetOption(
    val presetId: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val isLocalEndpoint: Boolean = false,
    @StringRes val labelRes: Int
) {
    DEEPSEEK("deepseek", "https://api.deepseek.com", "deepseek-chat", labelRes = R.string.insitu_byok_preset_deepseek),
    VOLCANO_ARK("volcano_ark", "https://ark.cn-beijing.volces.com/api/v3", "doubao-seed-1-6", labelRes = R.string.insitu_byok_preset_volcano),
    SILICONFLOW("siliconflow", "https://api.siliconflow.cn/v1", "Qwen/Qwen2.5-7B-Instruct", labelRes = R.string.insitu_byok_preset_siliconflow),
    OPENROUTER("openrouter", "https://openrouter.ai/api/v1", "deepseek/deepseek-chat", labelRes = R.string.insitu_byok_preset_openrouter),
    GEMINI("gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.0-flash", labelRes = R.string.insitu_byok_preset_gemini),
    OLLAMA("ollama", "http://127.0.0.1:11434/v1", "qwen2.5:3b", isLocalEndpoint = true, labelRes = R.string.insitu_byok_preset_ollama),
    CUSTOM("custom", "", "", labelRes = R.string.insitu_byok_preset_custom)
}

enum class RomBrandGuideId(val brandId: String) {
    HYPEROS("hyperos"),
    COLOROS("coloros"),
    ORIGINOS("originos"),
    HARMONYOS("harmonyos"),
    MAGICOS("magicos");

    companion object {
        fun fromBrandId(raw: String?): RomBrandGuideId? {
            val normalized = raw.orEmpty().lowercase()
            return entries.firstOrNull { normalized.contains(it.brandId) }
        }
    }
}

private data class RomGuideContent(
    val brandId: String,
    val title: String,
    val path: String,
    val switches: List<String>,
    val impact: String
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnboardingAndRomGuideSheet(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    initialSection: OnboardingGuideSection = OnboardingGuideSection.ONBOARDING,
    initialOnboardingStep: Int = 0,
    detectedBrandId: String = "",
    androidVersionLabel: String = "",
    hasAllFilesAccess: Boolean = false,
    onOpenAllFilesSettings: () -> Unit = {},
    onOpenAppListSettings: () -> Unit = {},
    onOpenBatterySettings: () -> Unit = {},
    onOpenBackgroundSelfCheck: () -> Unit = {},
    onOpenByokSetup: (String) -> Unit = {},
    onSkipOnboarding: () -> Unit = onDismiss,
    onFinishOnboarding: () -> Unit = onDismiss,
    onSkipRomSetup: () -> Unit = onDismiss
) {
    var section by remember(initialSection) { mutableStateOf(initialSection) }
    var onboardingStep by rememberSaveable { mutableIntStateOf(initialOnboardingStep.coerceIn(0, 2)) }
    var restrictedStep by rememberSaveable { mutableIntStateOf(0) }
    var selectedPreset by rememberSaveable { mutableStateOf(ByokPresetOption.DEEPSEEK.presetId) }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = InSituSpacing.lg)
                .padding(bottom = InSituSpacing.xxl),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.insitu_guide_sheet_title),
                    style = MaterialTheme.typography.titleLarge,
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
                        contentDescription = stringResource(R.string.insitu_ui_close)
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                FilterChip(
                    selected = section == OnboardingGuideSection.ONBOARDING,
                    onClick = { section = OnboardingGuideSection.ONBOARDING },
                    label = { Text(text = stringResource(R.string.insitu_guide_tab_onboarding)) },
                    modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                )
                FilterChip(
                    selected = section == OnboardingGuideSection.RESTRICTED_SETTINGS,
                    onClick = { section = OnboardingGuideSection.RESTRICTED_SETTINGS },
                    label = { Text(text = stringResource(R.string.insitu_guide_tab_restricted)) },
                    modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                )
                FilterChip(
                    selected = section == OnboardingGuideSection.ROM_WHITELIST,
                    onClick = { section = OnboardingGuideSection.ROM_WHITELIST },
                    label = { Text(text = stringResource(R.string.insitu_guide_tab_rom)) },
                    modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                )
            }

            when (section) {
                OnboardingGuideSection.ONBOARDING -> OnboardingPagerContent(
                    step = onboardingStep,
                    onStepChange = { onboardingStep = it.coerceIn(0, 2) },
                    selectedPreset = selectedPreset,
                    onSelectPreset = { selectedPreset = it },
                    hasAllFilesAccess = hasAllFilesAccess,
                    onOpenAllFilesSettings = onOpenAllFilesSettings,
                    onOpenAppListSettings = onOpenAppListSettings,
                    onShowRomGuides = { section = OnboardingGuideSection.ROM_WHITELIST },
                    onOpenByokSetup = { presetId ->
                        onOpenByokSetup(presetId)
                        onFinishOnboarding()
                    },
                    onSkipOnboarding = onSkipOnboarding
                )

                OnboardingGuideSection.RESTRICTED_SETTINGS -> RestrictedSettingsContent(
                    step = restrictedStep,
                    onStepChange = { restrictedStep = it.coerceIn(0, 2) },
                    detectedBrandId = detectedBrandId,
                    androidVersionLabel = androidVersionLabel
                )

                OnboardingGuideSection.ROM_WHITELIST -> RomWhitelistContent(
                    detectedBrandId = detectedBrandId,
                    onOpenBatterySettings = onOpenBatterySettings,
                    onOpenBackgroundSelfCheck = onOpenBackgroundSelfCheck,
                    onSkipRomSetup = onSkipRomSetup
                )
            }
        }
    }
}

@Composable
private fun OnboardingPagerContent(
    step: Int,
    onStepChange: (Int) -> Unit,
    selectedPreset: String,
    onSelectPreset: (String) -> Unit,
    hasAllFilesAccess: Boolean,
    onOpenAllFilesSettings: () -> Unit,
    onOpenAppListSettings: () -> Unit,
    onShowRomGuides: () -> Unit,
    onOpenByokSetup: (String) -> Unit,
    onSkipOnboarding: () -> Unit
) {
    val stepTitleRes = when (step) {
        0 -> R.string.insitu_onboard_step1_title
        1 -> R.string.insitu_onboard_step2_title
        else -> R.string.insitu_onboard_step3_title
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.insitu_onboard_progress_full, step + 1, stringResource(stepTitleRes)),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f)
        )
        TextButton(
            onClick = onSkipOnboarding,
            modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
        ) {
            Text(text = stringResource(R.string.insitu_onboard_skip))
        }
    }

    when (step) {
        0 -> {
            Text(
                text = stringResource(R.string.insitu_onboard_slogan),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = stringResource(R.string.insitu_onboard_brand_subtitle),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            BulletCard(
                bullets = listOf(
                    stringResource(R.string.insitu_onboard_s1_b1),
                    stringResource(R.string.insitu_onboard_s1_b2),
                    stringResource(R.string.insitu_onboard_s1_b3)
                )
            )
            Button(
                onClick = { onStepChange(1) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = InSituSpacing.minTouchTarget)
            ) {
                Text(text = stringResource(R.string.insitu_onboard_start))
            }
        }

        1 -> {
            Text(
                text = stringResource(R.string.insitu_onboard_s2_intro),
                style = MaterialTheme.typography.bodyMedium
            )
            PermissionChoiceCard(
                title = stringResource(R.string.insitu_onboard_l0_title),
                body = stringResource(R.string.insitu_onboard_l0_body),
                statusLabel = stringResource(R.string.insitu_onboard_l0_ready)
            )
            PermissionChoiceCard(
                title = stringResource(R.string.insitu_onboard_l1_title),
                body = stringResource(R.string.insitu_onboard_l1_body),
                statusLabel = if (hasAllFilesAccess) {
                    stringResource(R.string.insitu_onboard_granted)
                } else {
                    stringResource(R.string.insitu_onboard_optional)
                },
                actionLabel = stringResource(R.string.insitu_onboard_go_settings),
                onAction = onOpenAllFilesSettings
            )
            PermissionChoiceCard(
                title = stringResource(R.string.insitu_onboard_pkg_title),
                body = stringResource(R.string.insitu_onboard_pkg_body),
                statusLabel = stringResource(R.string.insitu_onboard_optional),
                actionLabel = stringResource(R.string.insitu_onboard_go_settings),
                onAction = onOpenAppListSettings
            )
            Text(
                text = stringResource(R.string.insitu_onboard_refuse_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = onShowRomGuides,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = InSituSpacing.minTouchTarget)
            ) {
                Text(text = stringResource(R.string.insitu_onboard_by_brand_guide))
            }
            PagerButtons(step = 1, onPrev = { onStepChange(0) }, onNext = { onStepChange(2) })
        }

        else -> {
            Text(
                text = stringResource(R.string.insitu_onboard_s3_lead),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
            BulletCard(
                bullets = listOf(
                    stringResource(R.string.insitu_onboard_s3_b1),
                    stringResource(R.string.insitu_onboard_s3_b2),
                    stringResource(R.string.insitu_onboard_s3_b3)
                )
            )
            Text(
                text = stringResource(R.string.insitu_onboard_preset_label),
                style = MaterialTheme.typography.labelLarge
            )
            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                ByokPresetOption.entries.chunked(3).forEach { rowPresets ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                    ) {
                        rowPresets.forEach { preset ->
                            FilterChip(
                                selected = selectedPreset == preset.presetId,
                                onClick = { onSelectPreset(preset.presetId) },
                                label = { Text(text = stringResource(preset.labelRes)) },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = InSituSpacing.minTouchTarget)
                            )
                        }
                    }
                }
            }
            Button(
                onClick = { onOpenByokSetup(selectedPreset) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = InSituSpacing.minTouchTarget)
            ) {
                Text(text = stringResource(R.string.insitu_onboard_setup_byok))
            }
            OutlinedButton(
                onClick = onSkipOnboarding,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = InSituSpacing.minTouchTarget)
            ) {
                Text(text = stringResource(R.string.insitu_onboard_skip_local))
            }
            TextButton(
                onClick = { onStepChange(1) },
                modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
            ) {
                Text(text = stringResource(R.string.insitu_guide_prev_step))
            }
        }
    }
}

@Composable
private fun RestrictedSettingsContent(
    step: Int,
    onStepChange: (Int) -> Unit,
    detectedBrandId: String,
    androidVersionLabel: String
) {
    Text(
        text = stringResource(R.string.insitu_restricted_title, step + 1),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold
    )
    val tagText = stringResource(
        R.string.insitu_guide_tag_format,
        detectedBrandId.ifBlank { stringResource(R.string.insitu_guide_brand_generic) },
        androidVersionLabel.ifBlank { stringResource(R.string.insitu_guide_android_13_label) }
    )
    NeutralTokenBadge(text = tagText)

    val highlightLabels = listOf(
        stringResource(R.string.insitu_restricted_hl_1),
        stringResource(R.string.insitu_restricted_hl_2),
        stringResource(R.string.insitu_restricted_hl_3)
    )
    val captions = listOf(
        stringResource(R.string.insitu_restricted_cap_1),
        stringResource(R.string.insitu_restricted_cap_2),
        stringResource(R.string.insitu_restricted_cap_3)
    )

    RestrictedWireframe(
        stepIndex = step,
        highlightLabel = highlightLabels[step],
        caption = captions[step]
    )

    Text(
        text = stringResource(R.string.insitu_restricted_general_path),
        style = MaterialTheme.typography.bodyMedium
    )
    Text(
        text = stringResource(R.string.insitu_restricted_path_varies),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = InSituShapes.chip,
        color = InSituTheme.semanticColors.localOnly.container,
        contentColor = InSituTheme.semanticColors.localOnly.onContainer
    ) {
        Row(
            modifier = Modifier.padding(InSituSpacing.md),
            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
        ) {
            Icon(
                imageVector = Icons.Default.Info,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = stringResource(R.string.insitu_restricted_fallback),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }

    PagerButtons(step = step, onPrev = { onStepChange(step - 1) }, onNext = { onStepChange(step + 1) })
}

@Composable
private fun RestrictedWireframe(stepIndex: Int, highlightLabel: String, caption: String) {
    val wireDescription = stringResource(R.string.insitu_restricted_wire_a11y, stepIndex + 1, caption)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 200.dp)
            .semantics(mergeDescendants = true) { contentDescription = wireDescription },
        shape = InSituShapes.tile,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(InSituSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
        ) {
            Text(
                text = stringResource(R.string.insitu_restricted_mock_header),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            repeat(3) { rowIndex ->
                if (rowIndex == stepIndex) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = InSituShapes.chip,
                        color = InSituTheme.semanticColors.localOnly.container,
                        border = BorderStroke(3.dp, MaterialTheme.colorScheme.primary)
                    ) {
                        Row(
                            modifier = Modifier.padding(InSituSpacing.md),
                            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(28.dp)
                            ) {
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = stringResource(R.string.insitu_restricted_step_num, stepIndex + 1),
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                            Text(
                                text = highlightLabel,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                } else {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = InSituShapes.chip,
                        color = MaterialTheme.colorScheme.surfaceContainer
                    ) {
                        Text(
                            text = stringResource(R.string.insitu_restricted_dimmed_row),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                            modifier = Modifier.padding(InSituSpacing.md)
                        )
                    }
                }
            }
            Text(
                text = caption,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun RomWhitelistContent(
    detectedBrandId: String,
    onOpenBatterySettings: () -> Unit,
    onOpenBackgroundSelfCheck: () -> Unit,
    onSkipRomSetup: () -> Unit
) {
    val cards = listOf(
        RomGuideContent(
            brandId = RomBrandGuideId.HYPEROS.brandId,
            title = stringResource(R.string.insitu_rom_hyperos_title),
            path = stringResource(R.string.insitu_rom_hyperos_path),
            switches = listOf(
                stringResource(R.string.insitu_rom_hyperos_sw1),
                stringResource(R.string.insitu_rom_hyperos_sw2),
                stringResource(R.string.insitu_rom_hyperos_sw3)
            ),
            impact = stringResource(R.string.insitu_rom_hyperos_impact)
        ),
        RomGuideContent(
            brandId = RomBrandGuideId.COLOROS.brandId,
            title = stringResource(R.string.insitu_rom_coloros_title),
            path = stringResource(R.string.insitu_rom_coloros_path),
            switches = listOf(
                stringResource(R.string.insitu_rom_coloros_sw1),
                stringResource(R.string.insitu_rom_coloros_sw2),
                stringResource(R.string.insitu_rom_coloros_sw3)
            ),
            impact = stringResource(R.string.insitu_rom_coloros_impact)
        ),
        RomGuideContent(
            brandId = RomBrandGuideId.ORIGINOS.brandId,
            title = stringResource(R.string.insitu_rom_originos_title),
            path = stringResource(R.string.insitu_rom_originos_path),
            switches = listOf(
                stringResource(R.string.insitu_rom_originos_sw1),
                stringResource(R.string.insitu_rom_originos_sw2)
            ),
            impact = stringResource(R.string.insitu_rom_originos_impact)
        ),
        RomGuideContent(
            brandId = RomBrandGuideId.HARMONYOS.brandId,
            title = stringResource(R.string.insitu_rom_harmony_title),
            path = stringResource(R.string.insitu_rom_harmony_path),
            switches = listOf(
                stringResource(R.string.insitu_rom_harmony_sw1),
                stringResource(R.string.insitu_rom_harmony_sw2),
                stringResource(R.string.insitu_rom_harmony_sw3)
            ),
            impact = stringResource(R.string.insitu_rom_harmony_impact)
        ),
        RomGuideContent(
            brandId = RomBrandGuideId.MAGICOS.brandId,
            title = stringResource(R.string.insitu_rom_magicos_title),
            path = stringResource(R.string.insitu_rom_magicos_path),
            switches = listOf(
                stringResource(R.string.insitu_rom_magicos_sw1),
                stringResource(R.string.insitu_rom_magicos_sw2)
            ),
            impact = stringResource(R.string.insitu_rom_magicos_impact)
        )
    )
    val normalizedDetected = RomBrandGuideId.fromBrandId(detectedBrandId)?.brandId

    Text(
        text = stringResource(R.string.insitu_rom_section_intro),
        style = MaterialTheme.typography.bodyMedium
    )
    Text(
        text = stringResource(R.string.insitu_rom_version_disclaimer),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    cards.forEach { card ->
        val isDetected = card.brandId == normalizedDetected
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = InSituShapes.card,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(
                if (isDetected) 2.dp else 1.dp,
                if (isDetected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
            )
        ) {
            Column(
                modifier = Modifier.padding(InSituSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                ) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = card.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    if (isDetected) {
                        NeutralTokenBadge(text = stringResource(R.string.insitu_rom_detected_badge))
                    }
                }
                Text(
                    text = stringResource(R.string.insitu_rom_path_label, card.path),
                    style = MaterialTheme.typography.bodyMedium
                )
                Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                    card.switches.forEach { switchLabel ->
                        Text(
                            text = stringResource(R.string.insitu_rom_switch_item, switchLabel),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                Text(
                    text = card.impact,
                    style = MaterialTheme.typography.bodySmall,
                    color = InSituTheme.semanticColors.localOnly.foreground
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                ) {
                    OutlinedButton(
                        onClick = onOpenBatterySettings,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.insitu_rom_open_battery))
                    }
                    OutlinedButton(
                        onClick = onOpenBackgroundSelfCheck,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.insitu_rom_self_check))
                    }
                }
            }
        }
    }

    TextButton(
        onClick = onSkipRomSetup,
        modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
    ) {
        Text(text = stringResource(R.string.insitu_rom_skip))
    }
}

@Composable
private fun BulletCard(bullets: List<String>) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = InSituShapes.card,
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier.padding(InSituSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
        ) {
            bullets.forEach { bullet ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = InSituTheme.semanticColors.localOnly.foreground
                    )
                    Text(
                        text = bullet,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionChoiceCard(
    title: String,
    body: String,
    statusLabel: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = InSituShapes.card,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(InSituSpacing.md),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f)
                )
                NeutralTokenBadge(text = statusLabel)
            }
            Text(text = body, style = MaterialTheme.typography.bodyMedium)
            if (actionLabel != null && onAction != null) {
                OutlinedButton(
                    onClick = onAction,
                    modifier = Modifier.heightIn(min = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = actionLabel)
                }
            }
        }
    }
}

@Composable
private fun PagerButtons(step: Int, onPrev: () -> Unit, onNext: () -> Unit, lastStep: Int = 2) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
    ) {
        OutlinedButton(
            onClick = onPrev,
            enabled = step > 0,
            modifier = Modifier
                .weight(1f)
                .heightIn(min = InSituSpacing.minTouchTarget)
        ) {
            Text(text = stringResource(R.string.insitu_guide_prev_step))
        }
        Button(
            onClick = onNext,
            enabled = step < lastStep,
            modifier = Modifier
                .weight(1f)
                .heightIn(min = InSituSpacing.minTouchTarget)
        ) {
            Text(text = stringResource(R.string.insitu_guide_next_step))
        }
    }
}
