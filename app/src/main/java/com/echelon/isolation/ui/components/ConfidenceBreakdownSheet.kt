package com.echelon.isolation.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.echelon.isolation.model.ConversationThread
import com.echelon.isolation.model.DecodedUtterance
import com.echelon.isolation.model.DecoderSource
import com.echelon.isolation.ui.theme.AccentTeal
import com.echelon.isolation.ui.theme.CardSurfaceElevated
import com.echelon.isolation.ui.theme.ConfAiHighlightBg
import com.echelon.isolation.ui.theme.ConfAiText
import com.echelon.isolation.ui.theme.ConfAiViolet
import com.echelon.isolation.ui.theme.HairlineBorder
import com.echelon.isolation.ui.theme.OledTrueBlack
import com.echelon.isolation.ui.theme.TextSecondary
import com.echelon.isolation.ui.theme.confidenceColor

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ConfidenceBreakdownSheet(
    thread: ConversationThread,
    utterance: DecodedUtterance,
    isPlaying: Boolean,
    onPlayToggle: () -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "Confidence & Separation Breakdown",
                style = MaterialTheme.typography.titleLarge
            )
            Text(
                text = "${thread.displayLabel} • ${thread.topicHint}",
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MetricTile(
                    title = "Conv Confidence",
                    value = "${(utterance.conversationConfidence * 100).toInt()}%",
                    accent = confidenceColor(utterance.conversationConfidence),
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    title = "Word Confidence",
                    value = "${(utterance.overallConfidence * 100).toInt()}%",
                    accent = confidenceColor(utterance.overallConfidence),
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    title = "Stem SNR",
                    value = "${utterance.snrDb.toInt()} dB",
                    accent = AccentTeal,
                    modifier = Modifier.weight(1f)
                )
            }

            val sourceLabel = when (utterance.decoderSource) {
                DecoderSource.GEMINI_CLOUD_AI -> "Gemini Cloud Multimodal Overlap Decoder"
                DecoderSource.GEMINI_NANO_TENSOR -> "Pixel Tensor G6 Gemini Nano v4"
                DecoderSource.ON_DEVICE_LIVE -> "On-Device Streaming ASR"
                DecoderSource.OFFLINE_DSP -> "On-Device DSP Separation"
            }
            Text(
                text = "Decoder: $sourceLabel • Overlap Severity: ${utterance.overlapSeverity.name}",
                style = MaterialTheme.typography.labelMedium,
                color = TextSecondary
            )

            Text(
                text = "Phrase / Span Confidence",
                style = MaterialTheme.typography.titleMedium
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                utterance.spans.forEach { span ->
                    val pct = (span.confidence * 100).toInt().coerceIn(5, 99)
                    val color = confidenceColor(span.confidence, span.isAiDecoded)
                    val bg = if (span.isAiDecoded) ConfAiHighlightBg else CardSurfaceElevated
                    Column(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(bg)
                            .border(1.dp, color.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                    ) {
                        Text(
                            text = span.text,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (span.isAiDecoded) ConfAiText else MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = if (span.isAiDecoded) "$pct% • ✦AI reconstructed" else "$pct% • acoustic",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (span.isAiDecoded) ConfAiViolet else color
                        )
                    }
                }
            }

            if (!utterance.isolatedWavPath.isNullOrBlank()) {
                Button(
                    onClick = onPlayToggle,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AccentTeal,
                        contentColor = OledTrueBlack
                    )
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                        contentDescription = null
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (isPlaying) "Stop Isolated Audio Stem" else "Play Isolated Speaker Stem",
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricTile(
    title: String,
    value: String,
    accent: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.border(1.dp, HairlineBorder, RoundedCornerShape(12.dp)),
        shape = RoundedCornerShape(12.dp),
        color = CardSurfaceElevated
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            horizontalAlignment = Alignment.Start
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary
            )
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                color = accent,
                fontWeight = FontWeight.Bold
            )
        }
    }
}
