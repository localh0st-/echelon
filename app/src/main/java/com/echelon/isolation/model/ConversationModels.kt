package com.echelon.isolation.model

import kotlinx.serialization.Serializable

@Serializable
enum class StreamRole {
    FOREGROUND,
    BACKGROUND
}

@Serializable
enum class OverlapSeverity {
    NONE,
    LOW,
    MODERATE,
    SEVERE
}

@Serializable
enum class DecoderSource {
    GEMINI_NANO_TENSOR,
    GEMINI_CLOUD_AI,
    ON_DEVICE_LIVE,
    OFFLINE_DSP
}

@Serializable
enum class MicDirectionPreset(val label: String, val subtitle: String) {
    AWAY_FACING_CROWD("Facing Crowd", "Beam toward people in front of phone"),
    TOWARDS_USER("Near Speaker", "Prioritize speaker closest to screen"),
    OMNI("360° Room", "Wide omnidirectional crowd capture")
}

@Serializable
data class DecodedSpan(
    val text: String,
    val confidence: Float,
    val isAiDecoded: Boolean = false
)

data class DecodedUtterance(
    val id: String,
    val speakerId: String,
    val role: StreamRole,
    val timestampMs: Long,
    val durationMs: Long,
    val text: String,
    val spans: List<DecodedSpan>,
    val overallConfidence: Float, // Transcript / word-level confidence (0..1)
    val conversationConfidence: Float = overallConfidence, // Confidence this is a coherent isolated conversation (0..1)
    val acousticClarity: Float,
    val overlapSeverity: OverlapSeverity,
    val snrDb: Float,
    val isolatedWavPath: String?,
    val decoderSource: DecoderSource,
    val detectedLanguage: String? = null,
    val translatedText: String? = null,
    val inverseWaveCleanedDb: Float = 0f,
    val simultaneousVoices: Int = 1
)

data class ConversationThread(
    val speakerId: String,
    val displayLabel: String,
    val topicHint: String,
    val colorIndex: Int,
    val meanPitchHz: Float,
    val signalLevelLabel: String,
    val voiceprint: FloatArray,
    val utterances: List<DecodedUtterance>,
    val conversationConfidence: Float,
    val averageConfidence: Float, // Average word/transcript confidence
    val isPinnedToForeground: Boolean,
    val isMuted: Boolean,
    val lastActiveMs: Long,
    val laneNumber: Int = 1
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ConversationThread) return false
        return speakerId == other.speakerId &&
            displayLabel == other.displayLabel &&
            topicHint == other.topicHint &&
            colorIndex == other.colorIndex &&
            meanPitchHz == other.meanPitchHz &&
            signalLevelLabel == other.signalLevelLabel &&
            voiceprint.contentEquals(other.voiceprint) &&
            utterances == other.utterances &&
            conversationConfidence == other.conversationConfidence &&
            averageConfidence == other.averageConfidence &&
            isPinnedToForeground == other.isPinnedToForeground &&
            isMuted == other.isMuted &&
            lastActiveMs == other.lastActiveMs &&
            laneNumber == other.laneNumber
    }

    override fun hashCode(): Int {
        var result = speakerId.hashCode()
        result = 31 * result + displayLabel.hashCode()
        result = 31 * result + topicHint.hashCode()
        result = 31 * result + colorIndex
        result = 31 * result + meanPitchHz.hashCode()
        result = 31 * result + signalLevelLabel.hashCode()
        result = 31 * result + voiceprint.contentHashCode()
        result = 31 * result + utterances.hashCode()
        result = 31 * result + conversationConfidence.hashCode()
        result = 31 * result + averageConfidence.hashCode()
        result = 31 * result + isPinnedToForeground.hashCode()
        result = 31 * result + isMuted.hashCode()
        result = 31 * result + lastActiveMs.hashCode()
        result = 31 * result + laneNumber
        return result
    }
}

data class PixelHardwareProfile(
    val manufacturer: String,
    val model: String,
    val socModel: String,
    val isPixelDevice: Boolean,
    val isPixel11ProOrTensorG6: Boolean,
    val supportsUnprocessedAudio: Boolean,
    val hasStrongBoxTitanM: Boolean,
    val geminiNanoStatusLabel: String,
    val isGeminiNanoAvailable: Boolean,
    val connectedOutputLabel: String?,
    val isHeadphoneConnected: Boolean,
    val isLeAudioConnected: Boolean,
    val thermalStatusLabel: String,
    val thermalHeadroom: Float,
    val effectiveBatchIntervalSec: Int
)

data class ForegroundLiveState(
    val liveText: String = "",
    val finalizedLines: List<DecodedUtterance> = emptyList(),
    val liveConfidence: Float = 0f,
    val acousticSnrDb: Float = 0f,
    val levelDb: Float = -60f,
    val dominantPitchHz: Float = 0f,
    val secondaryPitchHz: Float = 0f,
    val overlapDetected: Boolean = false,
    val simultaneousVoiceCount: Int = 0,
    val activeVoicePitchesHz: List<Float> = emptyList(),
    val lastAttributedLaneLabel: String? = null,
    val isVoiceLocked: Boolean = false,
    val lockedSpeakerLabel: String? = null,
    val activeDecoderLabel: String = "Standby"
)

data class AppSettings(
    val geminiApiKey: String = "",
    val cloudAiEnabled: Boolean = false,
    val geminiModel: String = "auto",
    val apiMaxRpm: Int = 10,
    val apiDailyRequestLimit: Int = 250,
    val apiDailyBudgetUsd: Float = 1.00f,
    val apiAutoFallbackOnQuota: Boolean = true,
    val batchIntervalSec: Int = 6,
    val minConfidenceFilter: Float = 0.0f,
    val calmMode: Boolean = true,
    val liveHeadphoneSolo: Boolean = false,
    val superActuaTrueBlack: Boolean = true,
    val preferUnprocessedAudio: Boolean = true,
    val useGeminiNanoOnDevice: Boolean = true,
    val micDirectionPreset: MicDirectionPreset = MicDirectionPreset.AWAY_FACING_CROWD,
    val enableSongLookupAndCancel: Boolean = false,
    val enableAncFallback: Boolean = false,
    val enableVoicePeel: Boolean = false,
    val simulateVenueMusic: Boolean = false,
    val simulateUnmatchedSong: Boolean = false,
    val enableTranslation: Boolean = false,
    val targetLanguageCode: String = "en",
    val showOriginalWithTranslation: Boolean = true
) {
    val isCloudApiActive: Boolean
        get() = cloudAiEnabled && geminiApiKey.isNotBlank()
}

enum class QuotaState(val label: String) {
    OK("Within Quota"),
    APPROACHING("Near Quota"),
    THROTTLED_RPM("RPM Limit"),
    COOLDOWN_429("429 Cooldown"),
    DAILY_CAP_REACHED("Daily Cap"),
    BUDGET_CAP_REACHED("Budget Cap"),
    BILLING_EXHAUSTED("Billing Quota Hit")
}

data class ApiUsageSnapshot(
    val sessionRequests: Int = 0,
    val sessionSuccesses: Int = 0,
    val sessionRateLimited: Int = 0,
    val sessionErrors: Int = 0,
    val requestsLastMinute: Int = 0,
    val sessionInputTokens: Long = 0L,
    val sessionOutputTokens: Long = 0L,
    val sessionEstimatedCostUsd: Double = 0.0,
    val todayRequests: Int = 0,
    val todayTotalTokens: Long = 0L,
    val todayEstimatedCostUsd: Double = 0.0,
    val lastModelUsed: String = "",
    val lastCallPurpose: String = "",
    val lastStatusText: String = "Idle",
    val lastCallTimestampMs: Long = 0L,
    val cooldownUntilMs: Long = 0L,
    val cooldownRemainingSec: Int = 0,
    val consecutive429Count: Int = 0,
    val isBillingQuotaExhausted: Boolean = false,
    val billingQuotaMessage: String = "",
    val isServerDailyQuotaExhausted: Boolean = false
) {
    val sessionTotalTokens: Long
        get() = sessionInputTokens + sessionOutputTokens

    fun evaluateQuota(settings: AppSettings): Pair<QuotaState, String> {
        if (isBillingQuotaExhausted) {
            val detail = billingQuotaMessage.ifBlank {
                "API key billing/quota exhausted — switched to on-device mode"
            }
            return QuotaState.BILLING_EXHAUSTED to detail
        }
        if (isServerDailyQuotaExhausted) {
            return QuotaState.DAILY_CAP_REACHED to
                "API daily quota exhausted (resets midnight PT) — on-device fallback"
        }
        if (cooldownRemainingSec > 0) {
            return QuotaState.COOLDOWN_429 to "HTTP 429 cooldown (${cooldownRemainingSec}s) — on-device fallback"
        }
        if (settings.apiDailyRequestLimit > 0 && todayRequests >= settings.apiDailyRequestLimit) {
            return QuotaState.DAILY_CAP_REACHED to
                "Daily call cap reached ($todayRequests/${settings.apiDailyRequestLimit}) — on-device fallback"
        }
        if (settings.apiDailyBudgetUsd > 0f && todayEstimatedCostUsd >= settings.apiDailyBudgetUsd.toDouble()) {
            return QuotaState.BUDGET_CAP_REACHED to
                "Daily spend cap reached (\$${String.format(java.util.Locale.US, "%.2f", settings.apiDailyBudgetUsd)})"
        }
        if (settings.apiMaxRpm > 0 && requestsLastMinute >= settings.apiMaxRpm) {
            return QuotaState.THROTTLED_RPM to
                "RPM cap ($requestsLastMinute/${settings.apiMaxRpm}/min) — pacing on-device"
        }
        val rpdRatio = if (settings.apiDailyRequestLimit > 0) {
            todayRequests.toFloat() / settings.apiDailyRequestLimit.toFloat()
        } else 0f
        val budgetRatio = if (settings.apiDailyBudgetUsd > 0f) {
            (todayEstimatedCostUsd / settings.apiDailyBudgetUsd.toDouble()).toFloat()
        } else 0f
        if (rpdRatio >= 0.80f || budgetRatio >= 0.80f) {
            val pct = (maxOf(rpdRatio, budgetRatio) * 100f).toInt().coerceIn(80, 99)
            return QuotaState.APPROACHING to "$pct% of daily quota used"
        }
        return QuotaState.OK to "Within quota"
    }
}

enum class ThreadFilterMode(val label: String) {
    ALL("All"),
    HIGH_CONFIDENCE("≥70% Conf"),
    FOCUSED("Focused")
}

enum class DashboardTab(val label: String) {
    LANES("Conversation Lanes"),
    TRANSCRIPTS("All Transcriptions")
}

enum class InverseWaveMode(val label: String) {
    OFF("Off"),
    MATCHED_SONG_REFERENCE("Post-Hoc Song Inverse Wave"),
    ANC_BLIND_FALLBACK("ANC Blind Anti-Phase"),
    VOICE_PEEL_ONLY("Voice Peel Active")
}

data class SongMatchInfo(
    val title: String,
    val artist: String,
    val album: String = "",
    val previewUrl: String? = null,
    val matchConfidence: Float = 0f,
    val matchSource: String = "Catalog",
    val isReferenceLoaded: Boolean = false,
    val isPhaseLocked: Boolean = false,
    val estimatedOffsetSec: Float = 0f
)

data class InverseCancellationState(
    val activeMode: InverseWaveMode = InverseWaveMode.OFF,
    val songMatch: SongMatchInfo? = null,
    val musicCancellationDb: Float = 0f,
    val ancSuppressionDb: Float = 0f,
    val voicePeelDb: Float = 0f,
    val postHocReCleanCount: Int = 0,
    val isLookingUpSong: Boolean = false,
    val statusDetail: String = "Ready — post-hoc song inverse wave + ANC fallback"
)

data class TranscriptLogEntry(
    val utterance: DecodedUtterance,
    val speakerLabel: String,
    val topicHint: String,
    val colorIndex: Int,
    val isForeground: Boolean
)
