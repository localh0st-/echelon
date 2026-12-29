package com.echelon.isolation.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import com.echelon.isolation.model.ConversationThread
import com.echelon.isolation.model.DecodedUtterance
import com.echelon.isolation.model.OverlapSeverity
import com.echelon.isolation.ui.theme.AccentTeal
import com.echelon.isolation.ui.theme.CardSurfaceElevated
import com.echelon.isolation.ui.theme.ConfAiViolet
import com.echelon.isolation.ui.theme.HairlineBorder
import com.echelon.isolation.ui.theme.LanePalette
import com.echelon.isolation.ui.theme.TextMuted
import com.echelon.isolation.ui.theme.TextSecondary
import com.echelon.isolation.ui.theme.confidenceColor

@Composable
fun ConversationLaneCard(
    thread: ConversationThread,
    targetLanguageCode: String,
    showOriginalWithTranslation: Boolean,
    playingUtteranceId: String?,
    calmMode: Boolean,
    onPromoteToForeground: () -> Unit,
    onToggleMute: () -> Unit,
    onPlayUtterance: (DecodedUtterance) -> Unit,
    onOpenUtteranceBreakdown: (DecodedUtterance) -> Unit,
    modifier: Modifier = Modifier
) {
    val haptics = LocalHapticFeedback.current
    val laneColor = LanePalette[thread.colorIndex % LanePalette.size]
    val shape = RoundedCornerShape(18.dp)
    val lowConfidenceNotice = calmMode && thread.averageConfidence < 0.45f && !thread.isPinnedToForeground

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .border(
                width = if (thread.isPinnedToForeground) 1.5.dp else 1.dp,
                color = if (thread.isPinnedToForeground) AccentTeal else HairlineBorder,
                shape = shape
            ),
        shape = shape,
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .width(4.dp)
                        .height(34.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(laneColor)
                )
                Spacer(modifier = Modifier.width(10.dp))

                Column(modifier = Modifier.weight(1f)) {
                    val isRecentlyActive = !thread.isPinnedToForeground &&
                        !thread.isMuted &&
                        (System.currentTimeMillis() - thread.lastActiveMs) <= 9_500L
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = thread.displayLabel,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (thread.isPinnedToForeground) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "FOCUSED",
                                style = MaterialTheme.typography.labelSmall,
                                color = AccentTeal,
                                fontWeight = FontWeight.Bold
                            )
                        } else if (isRecentlyActive) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(laneColor.copy(alpha = 0.16f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = "ACTIVE",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = laneColor,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                    val turns = thread.utterances.size
                    Text(
                        text = buildString {
                            append(thread.topicHint)
                            if (thread.meanPitchHz > 0f) {
                                append(" • ~${thread.meanPitchHz.toInt()} Hz")
                            }
                            append(" • ${thread.signalLevelLabel}")
                            append(" • $turns turn${if (turns == 1) "" else "s"}")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }

                val convPct = (thread.conversationConfidence * 100).toInt().coerceIn(5, 99)
                val convColor = confidenceColor(thread.conversationConfidence)
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(convColor.copy(alpha = 0.16f))
                        .padding(horizontal = 9.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "$convPct% conv",
                        style = MaterialTheme.typography.labelMedium,
                        color = convColor,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                IconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onPromoteToForeground()
                    }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CenterFocusStrong,
                        contentDescription = "Focus speaker in foreground",
                        tint = if (thread.isPinnedToForeground) AccentTeal else TextSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }

                IconButton(onClick = onToggleMute) {
                    Icon(
                        imageVector = if (thread.isMuted) {
                            Icons.AutoMirrored.Rounded.VolumeOff
                        } else {
                            Icons.AutoMirrored.Rounded.VolumeUp
                        },
                        contentDescription = if (thread.isMuted) "Unmute lane" else "Mute lane",
                        tint = if (thread.isMuted) TextMuted else TextSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            if (thread.isMuted) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Lane muted (${thread.utterances.size} transcription(s)) • Tap to show text",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextMuted,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggleMute() }
                        .padding(vertical = 4.dp)
                )
            } else {
                if (lowConfidenceNotice) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Heavy overlap detected — lower-confidence words highlighted below",
                        style = MaterialTheme.typography.labelSmall,
                        color = ConfAiViolet
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    thread.utterances.takeLast(6).forEach { utterance ->
                        val isPlaying = playingUtteranceId == utterance.id
                        val uttColor = confidenceColor(
                            utterance.overallConfidence,
                            utterance.spans.any { it.isAiDecoded }
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(CardSurfaceElevated)
                                .clickable { onOpenUtteranceBreakdown(utterance) }
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                if (!utterance.translatedText.isNullOrBlank()) {
                                    Text(
                                        text = "${(utterance.detectedLanguage ?: "AUTO").uppercase()} → ${targetLanguageCode.uppercase()}: ${utterance.translatedText}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = AccentTeal,
                                        fontWeight = FontWeight.Medium
                                    )
                                    if (showOriginalWithTranslation) {
                                        Spacer(modifier = Modifier.height(3.dp))
                                        ConfidenceTextRenderer(
                                            spans = utterance.spans,
                                            fallbackText = utterance.text
                                        )
                                    }
                                } else {
                                    ConfidenceTextRenderer(
                                        spans = utterance.spans,
                                        fallbackText = utterance.text
                                    )
                                }
                                Spacer(modifier = Modifier.height(5.dp))
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    val pct = (utterance.overallConfidence * 100).toInt().coerceIn(5, 99)
                                    Text(
                                        text = "$pct% words",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = uttColor
                                    )
                                    if (utterance.overlapSeverity != OverlapSeverity.NONE || utterance.simultaneousVoices >= 2) {
                                        val voices = maxOf(2, utterance.simultaneousVoices)
                                        Text(
                                            text = "Overlap: ${utterance.overlapSeverity.name.lowercase()} • $voices voices",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (voices >= 3) ConfAiViolet else TextSecondary
                                        )
                                    }
                                    Text(
                                        text = "Tap for breakdown",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = TextMuted
                                    )
                                }
                            }

                            if (!utterance.isolatedWavPath.isNullOrBlank()) {
                                IconButton(
                                    onClick = { onPlayUtterance(utterance) },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(
                                        imageVector = if (isPlaying) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                                        contentDescription = if (isPlaying) "Stop isolated clip" else "Play isolated clip",
                                        tint = if (isPlaying) AccentTeal else laneColor
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
