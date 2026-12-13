package com.echelon.isolation.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.echelon.isolation.model.ForegroundLiveState
import com.echelon.isolation.pipeline.CaptureMode
import com.echelon.isolation.ui.theme.AccentTeal
import com.echelon.isolation.ui.theme.AccentTealDim
import com.echelon.isolation.ui.theme.CardSurfaceElevated
import com.echelon.isolation.ui.theme.ConfMediumAmber
import com.echelon.isolation.ui.theme.HairlineBorder
import com.echelon.isolation.ui.theme.TextMuted
import com.echelon.isolation.ui.theme.TextPrimary
import com.echelon.isolation.ui.theme.TextSecondary
import com.echelon.isolation.ui.theme.confidenceColor

@Composable
fun ForegroundLiveCard(
    state: ForegroundLiveState,
    captureMode: CaptureMode,
    isHeadphoneSoloActive: Boolean,
    isHeadphoneConnected: Boolean,
    onToggleVoiceLock: () -> Unit,
    onToggleHeadphoneSolo: () -> Unit,
    modifier: Modifier = Modifier
) {
    val haptics = LocalHapticFeedback.current
    val shape = RoundedCornerShape(20.dp)
    val isActive = captureMode != CaptureMode.STOPPED

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .border(
                width = 1.dp,
                color = if (state.isVoiceLocked) AccentTeal.copy(alpha = 0.65f) else HairlineBorder,
                shape = shape
            ),
        shape = shape,
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(if (isActive) AccentTeal else TextMuted)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (state.isVoiceLocked) {
                                "FOREGROUND LOCKED • ${state.lockedSpeakerLabel ?: "Primary"}"
                            } else {
                                "LIVE FOREGROUND STREAM"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = AccentTeal,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = buildString {
                            append(state.activeDecoderLabel)
                            if (isActive && state.dominantPitchHz > 0f) {
                                append(" • ~${state.dominantPitchHz.toInt()} Hz")
                            }
                            if (isActive) {
                                append(" • SNR ${state.acousticSnrDb.toInt()} dB")
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                }

                if (isActive) {
                    val pct = (state.liveConfidence * 100).toInt().coerceIn(5, 99)
                    val badgeColor = confidenceColor(state.liveConfidence)
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(badgeColor.copy(alpha = 0.16f))
                            .border(1.dp, badgeColor.copy(alpha = 0.55f), RoundedCornerShape(999.dp))
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = "$pct% conf",
                            style = MaterialTheme.typography.labelMedium,
                            color = badgeColor,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            if (isActive) {
                Spacer(modifier = Modifier.height(10.dp))
                val safeLevelDb = if (state.levelDb.isFinite()) state.levelDb else -58f
                val normalizedLevel = ((safeLevelDb + 58f) / 52f).coerceIn(0.03f, 1f)
                LinearProgressIndicator(
                    progress = { normalizedLevel },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(999.dp)),
                    color = if (state.overlapDetected) ConfMediumAmber else AccentTeal,
                    trackColor = CardSurfaceElevated
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            val recentLines = state.finalizedLines.takeLast(5)
            if (recentLines.isEmpty() && state.liveText.isBlank()) {
                Text(
                    text = if (isActive) {
                        "Listening for foreground speech… words appear here live as you or the person facing you speaks."
                    } else {
                        "Tap Start Live Mic, Simulate Crowd, or Import WAV below to isolate and transcribe simultaneous conversations."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    recentLines.forEach { line ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(CardSurfaceElevated)
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Top
                        ) {
                            ConfidenceTextRenderer(
                                spans = line.spans,
                                fallbackText = line.text,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            val linePct = (line.overallConfidence * 100).toInt().coerceIn(5, 99)
                            Text(
                                text = "$linePct%",
                                style = MaterialTheme.typography.labelSmall,
                                color = confidenceColor(line.overallConfidence),
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    if (state.liveText.isNotBlank()) {
                        Text(
                            text = state.liveText,
                            style = MaterialTheme.typography.bodyLarge,
                            color = TextPrimary,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(
                    selected = state.isVoiceLocked,
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onToggleVoiceLock()
                    },
                    label = {
                        Text(
                            text = if (state.isVoiceLocked) "Voice Locked" else "Lock Voice",
                            style = MaterialTheme.typography.labelMedium
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = if (state.isVoiceLocked) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = AccentTealDim.copy(alpha = 0.5f),
                        selectedLabelColor = AccentTeal,
                        selectedLeadingIconColor = AccentTeal
                    )
                )

                FilterChip(
                    selected = isHeadphoneSoloActive,
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onToggleHeadphoneSolo()
                    },
                    label = {
                        Text(
                            text = if (isHeadphoneSoloActive) {
                                "Solo Active"
                            } else if (isHeadphoneConnected) {
                                "Solo in Earbuds"
                            } else {
                                "Earbuds Required"
                            },
                            style = MaterialTheme.typography.labelMedium
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Headphones,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = AccentTealDim.copy(alpha = 0.5f),
                        selectedLabelColor = AccentTeal,
                        selectedLeadingIconColor = AccentTeal
                    )
                )
            }
        }
    }
}
