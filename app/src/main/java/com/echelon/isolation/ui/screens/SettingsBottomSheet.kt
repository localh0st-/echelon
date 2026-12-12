package com.echelon.isolation.ui.screens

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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.echelon.isolation.ai.KeyVerificationResult
import com.echelon.isolation.ai.PixelTranslationEngine
import com.echelon.isolation.model.AppSettings
import com.echelon.isolation.model.MicDirectionPreset
import com.echelon.isolation.model.PixelHardwareProfile
import com.echelon.isolation.ui.theme.AccentTeal
import com.echelon.isolation.ui.theme.ConfHighEmerald
import com.echelon.isolation.ui.theme.HairlineBorder
import com.echelon.isolation.ui.theme.OledTrueBlack
import com.echelon.isolation.ui.theme.TextSecondary

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsBottomSheet(
    settings: AppSettings,
    hardwareProfile: PixelHardwareProfile,
    keyVerification: KeyVerificationResult?,
    isVerifyingKey: Boolean,
    onUpdateSettings: (AppSettings) -> Unit,
    onVerifyKey: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var apiKeyDraft by remember(settings.geminiApiKey) { mutableStateOf(settings.geminiApiKey) }
    var showKey by remember { mutableStateOf(false) }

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
            Text(
                text = "Echelon & Pixel 11 Pro Settings",
                style = MaterialTheme.typography.titleLarge
            )

            Text(
                text = "Gemini Multimodal AI Overlap Decoder",
                style = MaterialTheme.typography.titleMedium,
                color = AccentTeal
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
                Text(
                    text = "Minimum Conversation Confidence: ${(settings.minConfidenceFilter * 100).toInt()}%",
                    style = MaterialTheme.typography.labelMedium
                )
                Slider(
                    value = settings.minConfidenceFilter,
                    onValueChange = { onUpdateSettings(settings.copy(minConfidenceFilter = it)) },
                    valueRange = 0f..0.85f
                )
            }

            HorizontalDivider(color = HairlineBorder)

            Text(
                text = "Song Lookup & Inverse Wave Isolation",
                style = MaterialTheme.typography.titleMedium,
                color = AccentTeal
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
