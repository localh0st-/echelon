package com.echelon.isolation.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Speaker
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.Waves
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.echelon.isolation.ui.theme.AccentTeal
import com.echelon.isolation.ui.theme.CardSurfaceElevated
import com.echelon.isolation.ui.theme.ConfAiViolet
import com.echelon.isolation.ui.theme.ConfHighEmerald
import com.echelon.isolation.ui.theme.ConfLowRose
import com.echelon.isolation.ui.theme.ConfMediumAmber
import com.echelon.isolation.ui.theme.HairlineBorder
import com.echelon.isolation.ui.theme.OledTrueBlack
import com.echelon.isolation.ui.theme.TextSecondary

private enum class GuideSection(val label: String) {
    ALL("All"),
    ICONS("Icons"),
    CONFIDENCE("Confidence & Badges"),
    QUOTAS("API Quotas & Options")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HelpAndGuideSheet(
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    var selectedSection by remember { mutableStateOf(GuideSection.ALL) }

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
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Echelon Field Guide: Icons & Options",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Quick reference for every button, icon, confidence score, quota guardrail, and isolation setting.",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary
            )

            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                GuideSection.entries.forEach { section ->
                    FilterChip(
                        selected = selectedSection == section,
                        onClick = { selectedSection = section },
                        label = { Text(section.label) }
                    )
                }
            }

            if (selectedSection == GuideSection.ALL || selectedSection == GuideSection.ICONS) {
                GuideSectionTitle("Top & Bottom Bar Icons")

                GuideIconRow(
                    icon = Icons.Rounded.Mic,
                    tint = AccentTeal,
                    title = "Start Live Mic / Stop Mic",
                    description = "Starts single-microphone capture (Pixel UNPROCESSED audio HAL) for real-time foreground speech and batched background conversations."
                )
                GuideIconRow(
                    icon = Icons.Rounded.GraphicEq,
                    tint = ConfAiViolet,
                    title = "Sim Crowd / Stop Sim",
                    description = "Runs the built-in multi-speaker café simulator (overlapping English/Spanish/French voices + café music) with zero API calls."
                )
                GuideIconRow(
                    icon = Icons.Rounded.AudioFile,
                    tint = AccentTeal,
                    title = "Import Audio File (.WAV)",
                    description = "Pick any recorded audio/WAV clip from your Pixel to cancel music, separate speakers, and transcribe offline or with Cloud AI."
                )
                GuideIconRow(
                    icon = Icons.Rounded.Speaker,
                    tint = ConfHighEmerald,
                    title = "External Speaker Test",
                    description = "Streams a bundled spoken multi-conversation + café music test WAV to a paired Bluetooth or USB speaker so you can test the live mic acoustically in a real room."
                )
                GuideIconRow(
                    icon = Icons.Rounded.ContentCopy,
                    tint = AccentTeal,
                    title = "Copy All Transcriptions",
                    description = "Copies all visible transcriptions, speaker labels, and translations to your clipboard."
                )
                GuideIconRow(
                    icon = Icons.AutoMirrored.Rounded.HelpOutline,
                    tint = AccentTeal,
                    title = "Field Guide (?)",
                    description = "Opens this reference explaining every icon, badge, quota rule, and setting."
                )
                GuideIconRow(
                    icon = Icons.Rounded.Settings,
                    tint = TextSecondary,
                    title = "Settings",
                    description = "Configure your encrypted Gemini API key, Cloud API quotas, Gemini 4 model choice, batch timing, translation language, and Pixel 11 Pro hardware options."
                )

                HorizontalDivider(color = HairlineBorder)
                GuideSectionTitle("Dashboard, Card & Audio Icons")

                GuideIconRow(
                    icon = Icons.Rounded.Cloud,
                    tint = ConfHighEmerald,
                    title = "Cloud API Switch (ON / OFF)",
                    description = "Disabled by default so no cloud requests happen unexpectedly. Flip ON to use Gemini Cloud AI for dense overlaps; flip OFF anytime to run 100% on-device while keeping your key saved."
                )
                GuideIconRow(
                    icon = Icons.Rounded.CloudOff,
                    tint = TextSecondary,
                    title = "On-Device Only Mode",
                    description = "Uses Tensor G6 Gemini Nano v4, Pixel Zero-Conflict Speech Pipe ASR, Pixel Live Translate, and Blind ANC with zero cloud traffic."
                )
                GuideIconRow(
                    icon = Icons.Rounded.WarningAmber,
                    tint = ConfLowRose,
                    title = "Quota / Billing Lock Indicator",
                    description = "Appears if your RPM cap, daily call limit, daily budget, HTTP 429 cooldown, or API key billing quota is hit. Echelon automatically falls back to on-device mode instead of spamming failed requests."
                )
                GuideIconRow(
                    icon = Icons.Rounded.CenterFocusStrong,
                    tint = AccentTeal,
                    title = "Pin / Focus Voiceprint",
                    description = "Locks the real-time foreground isolator onto that speaker's voice characteristics so their speech stays prioritized."
                )
                GuideIconRow(
                    icon = Icons.AutoMirrored.Rounded.VolumeOff,
                    tint = TextSecondary,
                    title = "Mute / Collapse Lane",
                    description = "Collapses a distracting conversation thread to reduce visual clutter (tap again to unmute; nothing is deleted)."
                )
                GuideIconRow(
                    icon = Icons.Rounded.PlayArrow,
                    tint = AccentTeal,
                    title = "Play / Stop Isolated Stem",
                    description = "Plays back the DSP-isolated audio clip for that specific background utterance."
                )
                GuideIconRow(
                    icon = Icons.Rounded.Headphones,
                    tint = ConfHighEmerald,
                    title = "Earbuds Live Solo Monitor",
                    description = "Streams low-latency isolated foreground voice straight to connected Bluetooth LE Audio / USB headphones. Disabled on phone speakers to prevent feedback."
                )
                GuideIconRow(
                    icon = Icons.Rounded.MusicNote,
                    tint = ConfMediumAmber,
                    title = "Identify Song & Re-Clean (Post-Hoc Inverse Wave)",
                    description = "Identifies background music from the 24-second buffer, fetches a clean public catalog preview, phase-aligns it after the fact, and subtracts the music wave before re-transcribing."
                )
                GuideIconRow(
                    icon = Icons.Rounded.Waves,
                    tint = ConfAiViolet,
                    title = "ANC Blind Anti-Phase Fallback",
                    description = "Automatically engages a delayed-reference NLMS adaptive anti-phase filter whenever song lookup fails, has no catalog match, or Cloud API is OFF."
                )
                GuideIconRow(
                    icon = Icons.Rounded.Translate,
                    tint = AccentTeal,
                    title = "Multilingual Auto-Translation",
                    description = "Detects non-target spoken languages and shows LANG → TARGET translations via Pixel native Live Translate or Gemini."
                )
                GuideIconRow(
                    icon = Icons.Rounded.SwapVert,
                    tint = AccentTeal,
                    title = "Mic Beam Preset (Hardware Strip)",
                    description = "Cycles Pixel 11 Pro MicrophoneDirection between Away-Facing Crowd, Near-Field, and Omnidirectional."
                )
            }

            if (selectedSection == GuideSection.ALL || selectedSection == GuideSection.CONFIDENCE) {
                HorizontalDivider(color = HairlineBorder)
                GuideSectionTitle("Confidence Scores & Acoustic Badges")

                GuideBadgeCard(
                    badge = "XX% conv",
                    badgeColor = ConfHighEmerald,
                    title = "Conversation Confidence (Primary)",
                    description = "Measures how certain Echelon is that this lane is a real, coherent isolated conversation thread (versus background bleed, noise, or fragmented overlap). Controls the Minimum Conversation Confidence filter and lane sorting."
                )
                GuideBadgeCard(
                    badge = "XX% words",
                    badgeColor = AccentTeal,
                    title = "Word / Transcript Confidence",
                    description = "Measures word-level speech recognition certainty. Tap any utterance to inspect Conversation Confidence, Word Confidence, Stem SNR, and per-span certainty."
                )
                GuideBadgeCard(
                    badge = "✦AI",
                    badgeColor = ConfAiViolet,
                    title = "AI-Reconstructed Words",
                    description = "Violet-highlighted phrases were partially masked by overlapping speech and decoded using contextual AI inference."
                )
                GuideBadgeCard(
                    badge = "Dominant / Mid-level / Faint",
                    badgeColor = ConfMediumAmber,
                    title = "Honest Single-Mic Signal Levels",
                    description = "A single microphone cannot know exact room coordinates (like 'by the door'). Lanes are labeled by vocal register, topic, and relative loudness instead."
                )
                GuideBadgeCard(
                    badge = "Colors: Green • Amber • Rose",
                    badgeColor = ConfHighEmerald,
                    title = "Confidence Color Scale",
                    description = "Emerald ≥ 80% (high certainty), Amber 55%–79% (moderate overlap), Rose < 55% (heavy overlap or faint voice)."
                )
            }

            if (selectedSection == GuideSection.ALL || selectedSection == GuideSection.QUOTAS) {
                HorizontalDivider(color = HairlineBorder)
                GuideSectionTitle("API Quotas, Billing Protection & Settings")

                GuideOptionCard(
                    title = "Cloud API Disabled by Default",
                    description = "Echelon starts with Cloud API OFF so you never burn API quota or incur billing unexpectedly. Toggle it ON from the dashboard bar or Settings only when you want cloud multimodal separation."
                )
                GuideOptionCard(
                    title = "Quota Guardrails (RPM, Daily Calls, Daily Budget)",
                    description = "Pick a preset (Free Tier Safe, \$1/day, \$5/day, Unlimited) or tune Max Calls/Min (RPM), Daily Call Cap (RPD), and Daily Spend Cap (USD). When a cap is reached, Echelon seamlessly falls back to on-device mode."
                )
                GuideOptionCard(
                    title = "Billing Quota & HTTP 429 Handling",
                    description = "• Temporary per-minute 429 rate limits trigger an automatic cooldown timer (respecting Retry-After or 15s→180s backoff) and auto-resume.\n• Paid-only models (Neon/Carbon) on a Free key automatically fall back to Free-tier Hydrogen/Flash.\n• Account billing exhaustion (HTTP 402, spending cap, billing disabled, or 'exceeded your current quota') immediately latches a Billing Lock, stops all cloud retries, switches to On-Device mode, and clears automatically if you update your key, change models, or tap Clear Lock."
                )
                GuideOptionCard(
                    title = "Gemini 4 Models (Hydrogen, Neon, Carbon)",
                    description = "All Gemini 4 models support audio with a 1M-token context window and 65k output. Hydrogen & Flash offer rate-limited Free + Paid tiers; Neon (\$3/\$15) and Carbon (\$4/\$20) are Paid-tier models. You can also enter any Custom Model ID."
                )
                GuideOptionCard(
                    title = "Background Batch Interval & Thermal Governor",
                    description = "Controls how often background conversations post (4s–10s). Longer intervals reduce API call frequency and save battery; Pixel 11 Pro thermal headroom automatically stretches intervals if the phone warms up."
                )
                GuideOptionCard(
                    title = "Voice Peel, Post-Hoc Inverse Wave & ANC",
                    description = "Voice Peel subtracts the foreground speaker from the background mix; Post-Hoc Inverse Wave cancels matched venue music after the fact; ANC Blind Fallback cancels steady music/noise even without a song match."
                )
                GuideOptionCard(
                    title = "Calm Mode & Super Actua True-Black OLED",
                    description = "Calm Mode reduces visual motion and softens low-confidence lanes to prevent sensory overload. True-Black (#040608) saves LTPO OLED battery on Pixel 11 Pro."
                )
            }

            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = {
                        onDismiss()
                        onOpenSettings()
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CardSurfaceElevated,
                        contentColor = AccentTeal
                    )
                ) {
                    Text("Open Settings")
                }
                Button(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AccentTeal,
                        contentColor = OledTrueBlack
                    )
                ) {
                    Text("Got It")
                }
            }
        }
    }
}

@Composable
private fun GuideSectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = AccentTeal
    )
}

@Composable
private fun GuideIconRow(
    icon: ImageVector,
    tint: Color,
    title: String,
    description: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CardSurfaceElevated)
            .border(1.dp, HairlineBorder, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(tint.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(19.dp)
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary
            )
        }
    }
}

@Composable
private fun GuideBadgeCard(
    badge: String,
    badgeColor: Color,
    title: String,
    description: String
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CardSurfaceElevated)
            .border(1.dp, HairlineBorder, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = badge,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = badgeColor,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(badgeColor.copy(alpha = 0.16f))
                    .padding(horizontal = 7.dp, vertical = 3.dp)
            )
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )
        }
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary
        )
    }
}

@Composable
private fun GuideOptionCard(
    title: String,
    description: String
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CardSurfaceElevated)
            .border(1.dp, HairlineBorder, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary
        )
    }
}
