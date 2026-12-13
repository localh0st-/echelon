package com.echelon.isolation.ui.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.echelon.isolation.model.ThreadFilterMode
import com.echelon.isolation.pipeline.CaptureMode
import com.echelon.isolation.ui.theme.AccentTeal
import com.echelon.isolation.ui.theme.AccentTealDim
import com.echelon.isolation.ui.theme.CardSurfaceElevated
import com.echelon.isolation.ui.theme.TextSecondary

@Composable
fun BatchCountdownHeader(
    captureMode: CaptureMode,
    batchProgress: Float,
    secondsRemaining: Float,
    effectiveIntervalSec: Int,
    ambientSummary: String,
    activeBatchEngineLabel: String,
    filterMode: ThreadFilterMode,
    onSelectFilter: (ThreadFilterMode) -> Unit,
    onClearThreads: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                if (captureMode != CaptureMode.STOPPED) {
                    val safeProgress = if (batchProgress.isFinite()) batchProgress.coerceIn(0f, 1f) else 0f
                    CircularProgressIndicator(
                        progress = { safeProgress },
                        modifier = Modifier.size(22.dp),
                        color = AccentTeal,
                        trackColor = CardSurfaceElevated,
                        strokeWidth = 2.5.dp
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                }
                Column {
                    val headerTitle = if (captureMode == CaptureMode.STOPPED) {
                        "Background Conversations (${effectiveIntervalSec}s interval)"
                    } else {
                        "Background Batch • Next in ${String.format("%.1f", secondsRemaining)}s (${effectiveIntervalSec}s)"
                    }
                    Text(
                        text = headerTitle,
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "$ambientSummary • $activeBatchEngineLabel",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary,
                        maxLines = 1
                    )
                }
            }

            IconButton(onClick = onClearThreads) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = "Clear conversation lanes",
                    tint = TextSecondary
                )
            }
        }

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ThreadFilterMode.entries.forEach { mode ->
                FilterChip(
                    selected = filterMode == mode,
                    onClick = { onSelectFilter(mode) },
                    label = {
                        Text(
                            text = mode.label,
                            style = MaterialTheme.typography.labelMedium
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = AccentTealDim.copy(alpha = 0.45f),
                        selectedLabelColor = AccentTeal
                    )
                )
            }
        }
    }
}
