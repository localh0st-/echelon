package com.echelon.isolation.ui.components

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.NoiseAware
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.echelon.isolation.model.AppSettings
import com.echelon.isolation.model.InverseCancellationState
import com.echelon.isolation.model.InverseWaveMode
import com.echelon.isolation.pipeline.CaptureMode
import com.echelon.isolation.ui.theme.AccentTeal
import com.echelon.isolation.ui.theme.AccentTealDim
import com.echelon.isolation.ui.theme.ConfAiViolet
import com.echelon.isolation.ui.theme.ConfHighEmerald
import com.echelon.isolation.ui.theme.ConfMediumAmber
import com.echelon.isolation.ui.theme.HairlineBorder
import com.echelon.isolation.ui.theme.TextSecondary

@Composable
fun SongAndInverseWaveCard(
    state: InverseCancellationState,
    settings: AppSettings,
    captureMode: CaptureMode,
    onIdentifyAndReClean: () -> Unit,
    onToggleAncFallback: () -> Unit,
    onToggleVoicePeel: () -> Unit,
    onToggleSimulatedUnmatched: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(18.dp)
    val modeColor = when (state.activeMode) {
        InverseWaveMode.MATCHED_SONG_REFERENCE -> ConfHighEmerald
        InverseWaveMode.ANC_BLIND_FALLBACK -> ConfAiViolet
        InverseWaveMode.VOICE_PEEL_ONLY -> AccentTeal
        InverseWaveMode.OFF -> TextSecondary
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, modeColor.copy(alpha = 0.45f), shape),
        shape = shape,
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = when (state.activeMode) {
                            InverseWaveMode.MATCHED_SONG_REFERENCE -> Icons.Rounded.MusicNote
                            InverseWaveMode.ANC_BLIND_FALLBACK -> Icons.Rounded.NoiseAware
                            else -> Icons.Rounded.GraphicEq
                        },
                        contentDescription = null,
                        tint = modeColor,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                        Text(
                            text = when {
                                state.songMatch != null && state.activeMode == InverseWaveMode.MATCHED_SONG_REFERENCE ->
                                    "${state.songMatch.title} — ${state.songMatch.artist}"
                                state.activeMode == InverseWaveMode.ANC_BLIND_FALLBACK ->
                                    "ANC Blind Anti-Phase Active"
                                else -> "Song Lookup & Post-Hoc Inverse Wave"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1
                        )
                        Text(
                            text = state.statusDetail,
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary,
                            maxLines = 2
                        )
                    }
                }

                val activeDb = when (state.activeMode) {
                    InverseWaveMode.MATCHED_SONG_REFERENCE -> state.musicCancellationDb
                    InverseWaveMode.ANC_BLIND_FALLBACK -> state.ancSuppressionDb
                    InverseWaveMode.VOICE_PEEL_ONLY -> state.voicePeelDb
                    InverseWaveMode.OFF -> 0f
                }
                if (activeDb > 0.3f) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(modeColor.copy(alpha = 0.16f))
                            .border(1.dp, modeColor.copy(alpha = 0.55f), RoundedCornerShape(999.dp))
                            .padding(horizontal = 9.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = "-${String.format("%.1f", activeDb)} dB",
                            style = MaterialTheme.typography.labelMedium,
                            color = modeColor,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            if (state.voicePeelDb > 0.4f && state.activeMode != InverseWaveMode.VOICE_PEEL_ONLY) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Voice Peel: -${String.format("%.1f", state.voicePeelDb)} dB foreground subtracted from background buffer",
                    style = MaterialTheme.typography.labelSmall,
                    color = AccentTeal
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(
                    selected = state.isLookingUpSong,
                    onClick = onIdentifyAndReClean,
                    enabled = !state.isLookingUpSong && captureMode != CaptureMode.STOPPED,
                    label = {
                        Text(
                            if (state.isLookingUpSong) "Aligning…" else "Identify Song & Re-Clean",
                            style = MaterialTheme.typography.labelMedium
                        )
                    },
                    leadingIcon = {
                        if (state.isLookingUpSong) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Search,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = AccentTealDim.copy(alpha = 0.5f),
                        selectedLabelColor = AccentTeal
                    )
                )

                FilterChip(
                    selected = settings.enableAncFallback,
                    onClick = onToggleAncFallback,
                    label = {
                        Text(
                            if (settings.enableAncFallback) "ANC Fallback: On" else "ANC Fallback: Off",
                            style = MaterialTheme.typography.labelMedium
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = ConfAiViolet.copy(alpha = 0.22f),
                        selectedLabelColor = ConfAiViolet
                    )
                )

                FilterChip(
                    selected = settings.enableVoicePeel,
                    onClick = onToggleVoicePeel,
                    label = {
                        Text(
                            if (settings.enableVoicePeel) "Voice Peel: On" else "Voice Peel: Off",
                            style = MaterialTheme.typography.labelMedium
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = AccentTealDim.copy(alpha = 0.5f),
                        selectedLabelColor = AccentTeal
                    )
                )

                if (captureMode == CaptureMode.CROWD_SIMULATOR) {
                    FilterChip(
                        selected = settings.simulateUnmatchedSong,
                        onClick = onToggleSimulatedUnmatched,
                        label = {
                            Text(
                                if (settings.simulateUnmatchedSong) "Sim: Failed Match (ANC)" else "Sim: Matched Song",
                                style = MaterialTheme.typography.labelMedium
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = ConfMediumAmber.copy(alpha = 0.22f),
                            selectedLabelColor = ConfMediumAmber
                        )
                    )
                }
            }
        }
    }
}
