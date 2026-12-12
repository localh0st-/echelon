package com.echelon.isolation.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.MicExternalOn
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.echelon.isolation.model.MicDirectionPreset
import com.echelon.isolation.model.PixelHardwareProfile
import com.echelon.isolation.ui.theme.AccentTeal
import com.echelon.isolation.ui.theme.CardSurfaceElevated
import com.echelon.isolation.ui.theme.ConfAiViolet
import com.echelon.isolation.ui.theme.ConfHighEmerald
import com.echelon.isolation.ui.theme.ConfMediumAmber
import com.echelon.isolation.ui.theme.HairlineBorder
import com.echelon.isolation.ui.theme.TextSecondary

@Composable
fun PixelHardwareStatusStrip(
    profile: PixelHardwareProfile,
    micDirectionPreset: MicDirectionPreset,
    preferUnprocessed: Boolean,
    onCycleMicDirection: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val deviceBadge = when {
            profile.isPixel11ProOrTensorG6 -> "Pixel 11 Pro • Tensor G6"
            profile.isPixelDevice -> "${profile.model} • Tensor"
            else -> profile.model
        }
        StatusChip(
            icon = Icons.Rounded.Memory,
            label = deviceBadge,
            tint = if (profile.isPixelDevice) AccentTeal else TextSecondary
        )

        StatusChip(
            icon = Icons.Rounded.MicExternalOn,
            label = "Beam: ${micDirectionPreset.label}",
            tint = AccentTeal,
            onClick = onCycleMicDirection
        )

        StatusChip(
            icon = Icons.Rounded.GraphicEq,
            label = if (profile.supportsUnprocessedAudio && preferUnprocessed) {
                "HAL: Unprocessed"
            } else {
                "HAL: Voice Rec"
            },
            tint = if (profile.supportsUnprocessedAudio && preferUnprocessed) ConfHighEmerald else TextSecondary
        )

        StatusChip(
            icon = Icons.Rounded.Memory,
            label = profile.geminiNanoStatusLabel,
            tint = if (profile.isGeminiNanoAvailable) ConfAiViolet else TextSecondary
        )

        if (profile.isHeadphoneConnected) {
            StatusChip(
                icon = if (profile.isLeAudioConnected) Icons.Rounded.BluetoothAudio else Icons.Rounded.Headphones,
                label = profile.connectedOutputLabel ?: "Earbuds Ready",
                tint = ConfHighEmerald
            )
        }

        if (profile.hasStrongBoxTitanM) {
            StatusChip(
                icon = Icons.Rounded.Security,
                label = "Titan M3",
                tint = ConfHighEmerald
            )
        }

        val thermalTint = when (profile.thermalStatusLabel) {
            "Cool", "Warm" -> TextSecondary
            "Moderate" -> ConfMediumAmber
            else -> Color(0xFFF87171)
        }
        StatusChip(
            icon = Icons.Rounded.Thermostat,
            label = "${profile.thermalStatusLabel} (${profile.effectiveBatchIntervalSec}s)",
            tint = thermalTint
        )
    }
}

@Composable
private fun StatusChip(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: (() -> Unit)? = null
) {
    val shape = RoundedCornerShape(999.dp)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(CardSurfaceElevated)
            .border(1.dp, if (onClick != null) tint.copy(alpha = 0.45f) else HairlineBorder, shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(13.dp)
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            maxLines = 1
        )
    }
}
