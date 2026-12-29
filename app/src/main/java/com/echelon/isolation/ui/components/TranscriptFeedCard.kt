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
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.echelon.isolation.model.DecoderSource
import com.echelon.isolation.model.OverlapSeverity
import com.echelon.isolation.model.TranscriptLogEntry
import com.echelon.isolation.ui.theme.AccentTeal
import com.echelon.isolation.ui.theme.ConfHighEmerald
import com.echelon.isolation.ui.theme.HairlineBorder
import com.echelon.isolation.ui.theme.LanePalette
import com.echelon.isolation.ui.theme.TextMuted
import com.echelon.isolation.ui.theme.TextPrimary
import com.echelon.isolation.ui.theme.TextSecondary
import com.echelon.isolation.ui.theme.confidenceColor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun TranscriptFeedCard(
    entry: TranscriptLogEntry,
    targetLanguageCode: String,
    showOriginalWithTranslation: Boolean,
    isPlaying: Boolean,
    onPlayClip: () -> Unit,
    onOpenBreakdown: () -> Unit,
    modifier: Modifier = Modifier
) {
    val utterance = entry.utterance
    val accent = if (entry.isForeground) {
        AccentTeal
    } else {
        LanePalette[entry.colorIndex % LanePalette.size]
    }
    val confColor = confidenceColor(
        utterance.overallConfidence,
        utterance.spans.any { it.isAiDecoded }
    )
    val timeStr = remember(utterance.timestampMs) {
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(utterance.timestampMs))
    }
    val hasTranslation = !utterance.translatedText.isNullOrBlank()
    val shape = RoundedCornerShape(16.dp)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, HairlineBorder, shape)
            .clickable { onOpenBreakdown() },
        shape = shape,
        color = MaterialTheme.colorScheme.surface
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.Top
        ) {
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(46.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(accent)
            )
            Spacer(modifier = Modifier.width(11.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = entry.speakerLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = accent,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = timeStr,
                            style = MaterialTheme.typography.labelSmall,
                            color = TextMuted
                        )
                    }

                    val convPct = (utterance.conversationConfidence * 100).toInt().coerceIn(5, 99)
                    val wordPct = (utterance.overallConfidence * 100).toInt().coerceIn(5, 99)
                    val convColor = confidenceColor(utterance.conversationConfidence)
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(convColor.copy(alpha = 0.16f))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = "$convPct% conv • $wordPct% words",
                            style = MaterialTheme.typography.labelSmall,
                            color = convColor,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                if (hasTranslation) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Translate,
                            contentDescription = null,
                            tint = AccentTeal,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = "${(utterance.detectedLanguage ?: "AUTO").uppercase()} → ${targetLanguageCode.uppercase()}",
                            style = MaterialTheme.typography.labelSmall,
                            color = AccentTeal,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = utterance.translatedText.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextPrimary,
                        fontWeight = FontWeight.Medium
                    )
                    if (showOriginalWithTranslation) {
                        Spacer(modifier = Modifier.height(4.dp))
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

                Spacer(modifier = Modifier.height(6.dp))

                val decoderShort = when (utterance.decoderSource) {
                    DecoderSource.GEMINI_CLOUD_AI -> "Gemini Cloud AI"
                    DecoderSource.GEMINI_NANO_TENSOR -> "Gemini Nano v4"
                    DecoderSource.ON_DEVICE_LIVE -> "Speech Pipe ASR"
                    DecoderSource.OFFLINE_DSP -> "Venue Sim / DSP"
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = decoderShort,
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                    if (utterance.inverseWaveCleanedDb > 0.5f) {
                        Text(
                            text = "• -${String.format("%.1f", utterance.inverseWaveCleanedDb)} dB cleaned",
                            style = MaterialTheme.typography.labelSmall,
                            color = ConfHighEmerald,
                            fontStyle = FontStyle.Normal
                        )
                    }
                    if (utterance.overlapSeverity != OverlapSeverity.NONE || utterance.simultaneousVoices >= 2) {
                        val voices = maxOf(2, utterance.simultaneousVoices)
                        Text(
                            text = "• Overlap: ${utterance.overlapSeverity.name.lowercase()} • $voices voices",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary
                        )
                    }
                }
            }

            if (!utterance.isolatedWavPath.isNullOrBlank()) {
                Spacer(modifier = Modifier.width(6.dp))
                IconButton(
                    onClick = onPlayClip,
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                        contentDescription = if (isPlaying) "Stop isolated audio" else "Play isolated audio",
                        tint = if (isPlaying) AccentTeal else accent
                    )
                }
            }
        }
    }
}
