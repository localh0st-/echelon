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
    val inverseWaveCleanedDb: Float = 0f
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
    val lastActiveMs: Long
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
            lastActiveMs == other.lastActiveMs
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
    val overlapDetected: Boolean = false,
    val isVoiceLocked: Boolean = false,
    val lockedSpeakerLabel: String? = null,
    val activeDecoderLabel: String = "Standby"
)

data class AppSettings(
    val geminiApiKey: String = "",
    val geminiModel: String = "auto",
    val batchIntervalSec: Int = 6,
    val minConfidenceFilter: Float = 0.0f,
    val calmMode: Boolean = true,
    val liveHeadphoneSolo: Boolean = false,
    val superActuaTrueBlack: Boolean = true,
    val preferUnprocessedAudio: Boolean = true,
    val useGeminiNanoOnDevice: Boolean = true,
    val micDirectionPreset: MicDirectionPreset = MicDirectionPreset.AWAY_FACING_CROWD,
    val enableSongLookupAndCancel: Boolean = true,
    val enableAncFallback: Boolean = true,
    val enableVoicePeel: Boolean = true,
    val simulateVenueMusic: Boolean = true,
    val simulateUnmatchedSong: Boolean = false,
    val enableTranslation: Boolean = true,
    val targetLanguageCode: String = "en",
    val showOriginalWithTranslation: Boolean = true
)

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
