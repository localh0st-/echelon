package com.echelon.isolation.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.echelon.isolation.ai.ApiUsageTracker
import com.echelon.isolation.ai.KeyVerificationResult
import com.echelon.isolation.ai.PixelTranslationEngine
import com.echelon.isolation.model.ApiUsageSnapshot
import com.echelon.isolation.model.AppSettings
import com.echelon.isolation.model.MicDirectionPreset
import com.echelon.isolation.model.PixelHardwareProfile
import com.echelon.isolation.model.QuotaState
import com.echelon.isolation.ui.theme.AccentTeal
import com.echelon.isolation.ui.theme.CardSurfaceElevated
import com.echelon.isolation.ui.theme.ConfHighEmerald
import com.echelon.isolation.ui.theme.ConfLowRose
import com.echelon.isolation.ui.theme.ConfMediumAmber
import com.echelon.isolation.ui.theme.HairlineBorder
import com.echelon.isolation.ui.theme.OledTrueBlack
import com.echelon.isolation.ui.theme.TextSecondary

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsBottomSheet(
    settings: AppSettings,
    hardwareProfile: PixelHardwareProfile,
    apiUsage: ApiUsageSnapshot,
    keyVerification: KeyVerificationResult?,
    isVerifyingKey: Boolean,
    onUpdateSettings: (AppSettings) -> Unit,
    onToggleCloudApi: (Boolean) -> Unit,
    onClearQuotaLocks: () -> Unit,
    onResetUsageCounters: () -> Unit,
    onOpenHelpGuide: () -> Unit,
    onVerifyKey: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var apiKeyDraft by remember(settings.geminiApiKey) { mutableStateOf(settings.geminiApiKey) }
    var showKey by remember { mutableStateOf(false) }

    val (quotaState, quotaDetail) = apiUsage.evaluateQuota(settings)
    val quotaColor = when (quotaState) {
        QuotaState.BILLING_EXHAUSTED,
        QuotaState.DAILY_CAP_REACHED,
        QuotaState.BUDGET_CAP_REACHED -> ConfLowRose
        QuotaState.COOLDOWN_429,
        QuotaState.THROTTLED_RPM,
        QuotaState.APPROACHING -> ConfMediumAmber
        QuotaState.OK -> ConfHighEmerald
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Echelon & Pixel 11 Pro Settings",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f)
                )
            }

            OutlinedButton(
                onClick = onOpenHelpGuide,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.HelpOutline,
                    contentDescription = null,
                    tint = AccentTeal,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Open Field Guide: Explain All Icons & Options")
            }

            HorizontalDivider(color = HairlineBorder)

            Text(
                text = "Gemini Multimodal AI & API Quotas",
                style = MaterialTheme.typography.titleMedium,
                color = AccentTeal
            )

            SettingSwitchRow(
                title = "Enable Cloud Gemini API Calls",
                subtitle = "Disabled by default so zero cloud requests occur until enabled. Keeps your encrypted key saved when paused.",
                checked = settings.cloudAiEnabled,
                onCheckedChange = { wantEnable -> onToggleCloudApi(wantEnable) }
            )

            // Live API Usage, Billing & Quota Metering Card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(CardSurfaceElevated)
                    .border(
                        width = 1.dp,
                        color = if (quotaState == QuotaState.BILLING_EXHAUSTED) ConfLowRose else HairlineBorder,
                        shape = RoundedCornerShape(14.dp)
                    )
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "API Call Usage & Quota Status",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = quotaState.label,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = quotaColor
                    )
                }

                Text(
                    text = "Session: ${apiUsage.sessionRequests} calls (${apiUsage.sessionSuccesses} ok, ${apiUsage.sessionRateLimited} 429s, ${apiUsage.sessionErrors} err) • ${apiUsage.requestsLastMinute} RPM",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                Text(
                    text = "Tokens: ${ApiUsageTracker.formatCompactTokens(apiUsage.sessionInputTokens)} in / ${ApiUsageTracker.formatCompactTokens(apiUsage.sessionOutputTokens)} out • Session est: ${ApiUsageTracker.formatUsd(apiUsage.sessionEstimatedCostUsd)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                Text(
                    text = "Today: ${apiUsage.todayRequests}${if (settings.apiDailyRequestLimit > 0) "/${settings.apiDailyRequestLimit}" else ""} calls • ${ApiUsageTracker.formatCompactTokens(apiUsage.todayTotalTokens)} tok • Est: ${ApiUsageTracker.formatUsd(apiUsage.todayEstimatedCostUsd)}${if (settings.apiDailyBudgetUsd > 0f) "/${ApiUsageTracker.formatUsd(settings.apiDailyBudgetUsd.toDouble())}" else ""}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Last: ${apiUsage.lastStatusText}${if (apiUsage.lastModelUsed.isNotBlank()) " (${apiUsage.lastModelUsed})" else ""}",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary
                )

                if (quotaState != QuotaState.OK) {
                    Text(
                        text = quotaDetail,
                        style = MaterialTheme.typography.labelSmall,
                        color = quotaColor
                    )
                }

                if (settings.apiDailyRequestLimit > 0) {
                    val rawRatio = apiUsage.todayRequests.toFloat() / settings.apiDailyRequestLimit.toFloat()
                    val ratio = if (rawRatio.isFinite()) rawRatio.coerceIn(0f, 1f) else 0f
                    LinearProgressIndicator(
                        progress = { if (apiUsage.isBillingQuotaExhausted) 1f else ratio },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = quotaColor,
                        trackColor = Color(0xFF1A2029)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (apiUsage.isBillingQuotaExhausted || apiUsage.isServerDailyQuotaExhausted || apiUsage.cooldownRemainingSec > 0) {
                        OutlinedButton(
                            onClick = onClearQuotaLocks,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Clear Quota Lock")
                        }
                    }
                    OutlinedButton(
                        onClick = onResetUsageCounters,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Reset Counters")
                    }
                }
            }

            // Quota Guardrail Presets
            Text(
                text = "API Quota Guardrail Presets",
                style = MaterialTheme.typography.labelMedium,
                color = TextSecondary
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = settings.apiMaxRpm == 8 && settings.apiDailyRequestLimit == 200 && settings.apiDailyBudgetUsd == 0f,
                    onClick = {
                        onUpdateSettings(
                            settings.copy(
                                apiMaxRpm = 8,
                                apiDailyRequestLimit = 200,
                                apiDailyBudgetUsd = 0f,
                                apiAutoFallbackOnQuota = true
                            )
                        )
                    },
                    label = { Text("Free Safe (8 RPM / 200d)") }
                )
                FilterChip(
                    selected = settings.apiMaxRpm == 10 && settings.apiDailyRequestLimit == 250 && settings.apiDailyBudgetUsd == 1.0f,
                    onClick = {
                        onUpdateSettings(
                            settings.copy(
                                apiMaxRpm = 10,
                                apiDailyRequestLimit = 250,
                                apiDailyBudgetUsd = 1.0f,
                                apiAutoFallbackOnQuota = true
                            )
                        )
                    },
                    label = { Text("Budget ($1/day)") }
                )
                FilterChip(
                    selected = settings.apiMaxRpm == 25 && settings.apiDailyRequestLimit == 1500 && settings.apiDailyBudgetUsd == 5.0f,
                    onClick = {
                        onUpdateSettings(
                            settings.copy(
                                apiMaxRpm = 25,
                                apiDailyRequestLimit = 1500,
                                apiDailyBudgetUsd = 5.0f,
                                apiAutoFallbackOnQuota = true
                            )
                        )
                    },
                    label = { Text("Heavy ($5/day)") }
                )
                FilterChip(
                    selected = settings.apiMaxRpm == 0 && settings.apiDailyRequestLimit == 0 && settings.apiDailyBudgetUsd == 0f,
                    onClick = {
                        onUpdateSettings(
                            settings.copy(
                                apiMaxRpm = 0,
                                apiDailyRequestLimit = 0,
                                apiDailyBudgetUsd = 0f
                            )
                        )
                    },
                    label = { Text("Unlimited") }
                )
            }

            Column {
                Text(
                    text = "Max Requests / Min (RPM): ${if (settings.apiMaxRpm == 0) "Unlimited" else "${settings.apiMaxRpm}/min"}",
                    style = MaterialTheme.typography.labelMedium
                )
                Slider(
                    value = settings.apiMaxRpm.toFloat().coerceIn(0f, 40f),
                    onValueChange = { onUpdateSettings(settings.copy(apiMaxRpm = it.toInt())) },
                    valueRange = 0f..40f
                )
            }

            Column {
                Text(
                    text = "Daily Call Cap (RPD): ${if (settings.apiDailyRequestLimit == 0) "Unlimited" else "${settings.apiDailyRequestLimit} calls/day"}",
                    style = MaterialTheme.typography.labelMedium
                )
                Slider(
                    value = settings.apiDailyRequestLimit.toFloat().coerceIn(0f, 2000f),
                    onValueChange = {
                        val snapped = ((it.toInt() + 25) / 50) * 50
                        onUpdateSettings(settings.copy(apiDailyRequestLimit = snapped))
                    },
                    valueRange = 0f..2000f
                )
            }

            Column {
                val safeBudget = settings.apiDailyBudgetUsd.takeIf { it.isFinite() }?.coerceIn(0f, 10f) ?: 0f
                Text(
                    text = "Daily Spend Cap (Est. Paid USD): ${if (safeBudget <= 0f) "Unlimited" else ApiUsageTracker.formatUsd(safeBudget.toDouble())}",
                    style = MaterialTheme.typography.labelMedium
                )
                Slider(
                    value = safeBudget,
                    onValueChange = {
                        val rounded = (kotlin.math.round(it * 4f) / 4f)
                        onUpdateSettings(settings.copy(apiDailyBudgetUsd = rounded))
                    },
                    valueRange = 0f..10f
                )
            }

            SettingSwitchRow(
                title = "Auto-Fallback to On-Device on Quota / Billing Hit",
                subtitle = "Automatically switches to Gemini Nano / Speech Pipe ASR whenever RPM, daily cap, spend cap, 429 cooldown, or billing quota is reached",
                checked = settings.apiAutoFallbackOnQuota,
                onCheckedChange = { onUpdateSettings(settings.copy(apiAutoFallbackOnQuota = it)) }
            )

            OutlinedTextField(
                value = apiKeyDraft,
                onValueChange = {
                    apiKeyDraft = it
                    onUpdateSettings(settings.copy(geminiApiKey = it))
                },
                modifier = Modifier.fillMaxWidth(),
                label = {
                    Text(
                        if (hardwareProfile.hasStrongBoxTitanM) {
                            "Gemini API Key (Titan M3 StrongBox encrypted)"
                        } else {
                            "Gemini API Key (AndroidKeyStore encrypted)"
                        }
                    )
                },
                placeholder = { Text("AIza...") },
                singleLine = true,
                visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showKey = !showKey }) {
                        Icon(
                            imageVector = if (showKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                            contentDescription = if (showKey) "Hide key" else "Show key"
                        )
                    }
                }
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = { onVerifyKey(apiKeyDraft) },
                    enabled = !isVerifyingKey && apiKeyDraft.isNotBlank()
                ) {
                    if (isVerifyingKey) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Text("Verify Key & Detect Models")
                }

                if (keyVerification != null) {
                    Text(
                        text = keyVerification.message,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (keyVerification.isValid) ConfHighEmerald else MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            val baseModels = listOf(
                "auto",
                "gemini-4-hydrogen",
                "gemini-4-neon",
                "gemini-4-carbon",
                "gemini-3.8-flash",
                "gemini-3.5-flash-lite"
            )
            val modelChoices = if (keyVerification?.isValid == true) {
                (baseModels + keyVerification.availableModels.take(6)).distinct()
            } else {
                baseModels
            }
            Text(
                text = "Cloud Model (Gemini 4 Hydrogen, Neon, Carbon & Flash)",
                style = MaterialTheme.typography.labelMedium,
                color = TextSecondary
            )
            Text(
                text = "All Gemini 4 models support 1M context & audio. Hydrogen & Flash include a Free rate-limited tier; Neon & Carbon require a paid billing tier (auto-falls back on HTTP 429/403).",
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                modelChoices.forEach { model ->
                    FilterChip(
                        selected = settings.geminiModel == model,
                        onClick = { onUpdateSettings(settings.copy(geminiModel = model)) },
                        label = { Text(if (model == "auto") "Auto (Best Available)" else model) }
                    )
                }
            }

            OutlinedTextField(
                value = if (settings.geminiModel == "auto") "" else settings.geminiModel,
                onValueChange = { typed ->
                    onUpdateSettings(settings.copy(geminiModel = typed.trim().ifBlank { "auto" }))
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Custom Model ID (optional)") },
                placeholder = { Text("e.g. gemini-4-hydrogen, gemini-4-neon, gemini-4-carbon") },
                singleLine = true
            )

            HorizontalDivider(color = HairlineBorder)

            Text(
                text = "Background Batch Interval",
                style = MaterialTheme.typography.titleMedium
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(4, 6, 8, 10).forEach { sec ->
                    FilterChip(
                        selected = settings.batchIntervalSec == sec,
                        onClick = { onUpdateSettings(settings.copy(batchIntervalSec = sec)) },
                        label = { Text("${sec}s") }
                    )
                }
            }

            Column {
                val safeMinConf = settings.minConfidenceFilter.takeIf { it.isFinite() }?.coerceIn(0f, 0.85f) ?: 0f
                Text(
                    text = "Minimum Conversation Confidence: ${(safeMinConf * 100).toInt()}%",
                    style = MaterialTheme.typography.labelMedium
                )
                Slider(
                    value = safeMinConf,
                    onValueChange = { onUpdateSettings(settings.copy(minConfidenceFilter = it)) },
                    valueRange = 0f..0.85f
                )
            }

            HorizontalDivider(color = HairlineBorder)

            Text(
                text = "Optional Audio Enhancements (Off by Default for Max Accuracy)",
                style = MaterialTheme.typography.titleMedium,
                color = AccentTeal
            )
            Text(
                text = "By default, Echelon feeds clean, unmodified conditioned speech to ASR for maximum overlapping voice recall. Turn these on only to experiment with music cancellation or voice peeling.",
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary
            )

            SettingSwitchRow(
                title = "Post-Hoc Song Lookup & Inverse Wave",
                subtitle = "Identify venue music, fetch public reference preview, phase-align & cancel after the fact",
                checked = settings.enableSongLookupAndCancel,
                onCheckedChange = { onUpdateSettings(settings.copy(enableSongLookupAndCancel = it)) }
            )

            SettingSwitchRow(
                title = "ANC Blind Cancellation on Failed Match",
                subtitle = "Use delayed-reference NLMS anti-phase cancellation whenever song lookup has no match",
                checked = settings.enableAncFallback,
                onCheckedChange = { onUpdateSettings(settings.copy(enableAncFallback = it)) }
            )

            SettingSwitchRow(
                title = "Time-Domain Foreground Voice Peel",
                subtitle = "Subtract phase-matched foreground voice from the background batch buffer",
                checked = settings.enableVoicePeel,
                onCheckedChange = { onUpdateSettings(settings.copy(enableVoicePeel = it)) }
            )

            SettingSwitchRow(
                title = "Include Venue Music in Crowd Simulator",
                subtitle = "Adds a room-echoed café soundtrack to benchmark inverse-wave & ANC cancellation",
                checked = settings.simulateVenueMusic,
                onCheckedChange = { onUpdateSettings(settings.copy(simulateVenueMusic = it)) }
            )

            HorizontalDivider(color = HairlineBorder)

            Text(
                text = "Multilingual Translation",
                style = MaterialTheme.typography.titleMedium,
                color = AccentTeal
            )

            SettingSwitchRow(
                title = "Auto-Translate Conversations",
                subtitle = "Uses Gemini multimodal + Pixel Live Translate when other languages are detected",
                checked = settings.enableTranslation,
                onCheckedChange = { onUpdateSettings(settings.copy(enableTranslation = it)) }
            )

            if (settings.enableTranslation) {
                Text(
                    text = "Target Translation Language",
                    style = MaterialTheme.typography.labelMedium,
                    color = TextSecondary
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    PixelTranslationEngine.SUPPORTED_TARGET_LANGUAGES.forEach { (code, name) ->
                        FilterChip(
                            selected = settings.targetLanguageCode.equals(code, ignoreCase = true),
                            onClick = { onUpdateSettings(settings.copy(targetLanguageCode = code)) },
                            label = { Text(name) }
                        )
                    }
                }

                SettingSwitchRow(
                    title = "Show Original Text Under Translation",
                    subtitle = "Display both the translated text and the confidence-scored original words",
                    checked = settings.showOriginalWithTranslation,
                    onCheckedChange = { onUpdateSettings(settings.copy(showOriginalWithTranslation = it)) }
                )
            }

            HorizontalDivider(color = HairlineBorder)

            Text(
                text = "Pixel 11 Pro Hardware Optimizations",
                style = MaterialTheme.typography.titleMedium,
                color = AccentTeal
            )

            Text(
                text = "Microphone Beam Direction",
                style = MaterialTheme.typography.labelMedium,
                color = TextSecondary
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MicDirectionPreset.entries.forEach { preset ->
                    FilterChip(
                        selected = settings.micDirectionPreset == preset,
                        onClick = { onUpdateSettings(settings.copy(micDirectionPreset = preset)) },
                        label = { Text(preset.label) }
                    )
                }
            }

            SettingSwitchRow(
                title = "Gemini Nano v4 (Tensor G6 Pipe)",
                subtitle = "Stream DSP-isolated foreground PCM to on-device AICore without mic contention",
                checked = settings.useGeminiNanoOnDevice,
                onCheckedChange = { onUpdateSettings(settings.copy(useGeminiNanoOnDevice = it)) }
            )

            SettingSwitchRow(
                title = "Unprocessed Mic Audio HAL",
                subtitle = "Bypass stock AGC/noise gating so distant overlapping conversations stay separable",
                checked = settings.preferUnprocessedAudio,
                onCheckedChange = { onUpdateSettings(settings.copy(preferUnprocessedAudio = it)) }
            )

            SettingSwitchRow(
                title = "Super Actua True Black OLED",
                subtitle = "Pure #040608 OLED dark surfaces for outdoor contrast and LTPO battery efficiency",
                checked = settings.superActuaTrueBlack,
                onCheckedChange = { onUpdateSettings(settings.copy(superActuaTrueBlack = it)) }
            )

            SettingSwitchRow(
                title = "Sensory Calm Mode",
                subtitle = "Quiet visual motion and highlight low-confidence overlap spans calmly",
                checked = settings.calmMode,
                onCheckedChange = { onUpdateSettings(settings.copy(calmMode = it)) }
            )

            Spacer(modifier = Modifier.height(6.dp))
            Button(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = AccentTeal,
                    contentColor = OledTrueBlack
                )
            ) {
                Text("Done", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(text = subtitle, style = MaterialTheme.typography.labelSmall, color = TextSecondary)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
