package com.echelon.isolation.ui.theme

import androidx.compose.ui.graphics.Color

// Super Actua True Black OLED Palette (Pixel 11 Pro)
val OledTrueBlack = Color(0xFF040608)
val ObsidianBg = Color(0xFF0B0F14)
val CardSurfaceOled = Color(0xFF0E141B)
val CardSurfaceSoft = Color(0xFF131A22)
val CardSurfaceElevated = Color(0xFF17212C)
val HairlineBorder = Color(0xFF233242)

val TextPrimary = Color(0xFFF1F5F9)
val TextSecondary = Color(0xFF94A3B8)
val TextMuted = Color(0xFF64748B)

// Primary Teal (Foreground Focus)
val AccentTeal = Color(0xFF2DD4BF)
val AccentTealDim = Color(0xFF115E59)

// Confidence Tiers
val ConfHighEmerald = Color(0xFF10B981)
val ConfMediumAmber = Color(0xFFF59E0B)
val ConfMediumText = Color(0xFFFDE68A)
val ConfAiViolet = Color(0xFFA78BFA)
val ConfAiText = Color(0xFFDDD6FE)
val ConfAiHighlightBg = Color(0xFF2B1F48)
val ConfLowRose = Color(0xFFF43F5E)

// Distinct Calm Conversation Lane Colors
val LanePalette = listOf(
    Color(0xFF2DD4BF), // Calm Teal
    Color(0xFFF59E0B), // Warm Amber
    Color(0xFF818CF8), // Soft Periwinkle
    Color(0xFFF472B6), // Muted Rose
    Color(0xFF34D399)  // Mint Sage
)

fun confidenceColor(confidence: Float, isAiDecoded: Boolean = false): Color {
    return when {
        isAiDecoded && confidence < 0.78f -> ConfAiViolet
        confidence >= 0.80f -> ConfHighEmerald
        confidence >= 0.55f -> ConfMediumAmber
        else -> ConfAiViolet
    }
}
