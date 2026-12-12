package com.echelon.isolation.pipeline

import com.echelon.isolation.dsp.PitchAndVoiceprintExtractor
import com.echelon.isolation.model.ConversationThread
import com.echelon.isolation.model.DecodedUtterance
import kotlin.math.abs

data class SpeakerProfileSnapshot(
    val speakerId: String,
    val displayLabel: String,
    val topicHint: String,
    val meanPitchHz: Float,
    val tailTranscript: String
)

class SpeakerRegistry {

    private data class MutableSpeakerEntry(
        val speakerId: String,
        var displayLabel: String,
        var topicHint: String,
        val colorIndex: Int,
        var meanPitchHz: Float,
        var signalLevelLabel: String,
        val voiceprint: FloatArray,
        val utterances: MutableList<DecodedUtterance> = mutableListOf(),
        var isPinnedToForeground: Boolean = false,
        var isMuted: Boolean = false,
        var lastActiveMs: Long = System.currentTimeMillis()
    )

    private val entries = LinkedHashMap<String, MutableSpeakerEntry>()
    private var nextSpeakerSeq = 1
    private var nextColorSeq = 0

    @Synchronized
    fun getSnapshots(): List<SpeakerProfileSnapshot> {
        return entries.values.map { e ->
            SpeakerProfileSnapshot(
                speakerId = e.speakerId,
                displayLabel = e.displayLabel,
                topicHint = e.topicHint,
                meanPitchHz = e.meanPitchHz,
                tailTranscript = e.utterances.lastOrNull()?.text.orEmpty()
            )
        }
    }

    @Synchronized
    fun matchOrCreateByVoiceprint(
        voiceprint: FloatArray,
        pitchHz: Float,
        preferredId: String? = null,
        similarityThreshold: Float = 0.78f
    ): String {
        if (!preferredId.isNullOrBlank() && entries.containsKey(preferredId)) {
            return preferredId
        }

        var bestId: String? = null
        var bestScore = Float.NEGATIVE_INFINITY
        for ((id, entry) in entries) {
            val sim = PitchAndVoiceprintExtractor.cosineSimilarity(voiceprint, entry.voiceprint)
            val pitchDiffPenalty = if (pitchHz > 0f && entry.meanPitchHz > 0f) {
                val rel = abs(pitchHz - entry.meanPitchHz) / maxOf(pitchHz, entry.meanPitchHz)
                if (rel > 0.28f) -0.35f else 0f
            } else {
                0f
            }
            val score = sim + pitchDiffPenalty
            if (score > bestScore) {
                bestScore = score
                bestId = id
            }
        }

        if (bestId != null && bestScore >= similarityThreshold) {
            val existing = entries[bestId]!!
            blendVoiceprint(existing.voiceprint, voiceprint)
            if (pitchHz > 0f) {
                existing.meanPitchHz = if (existing.meanPitchHz <= 0f) pitchHz
                else existing.meanPitchHz * 0.75f + pitchHz * 0.25f
            }
            return bestId
        }

        val assignedId = if (!preferredId.isNullOrBlank() && !entries.containsKey(preferredId)) {
            preferredId
        } else {
            "SPK_${nextSpeakerSeq++}"
        }
        val colorIdx = nextColorSeq++ % PALETTE_SIZE
        val defaultLabel = "Conversation ${entries.size + 1}"
        entries[assignedId] = MutableSpeakerEntry(
            speakerId = assignedId,
            displayLabel = defaultLabel,
            topicHint = "Isolated voice cluster",
            colorIndex = colorIdx,
            meanPitchHz = pitchHz,
            signalLevelLabel = "Mid-level",
            voiceprint = PitchAndVoiceprintExtractor.l2Normalize(voiceprint)
        )
        return assignedId
    }

    @Synchronized
    fun recordUtterance(
        speakerId: String,
        displayLabel: String?,
        topicHint: String?,
        signalLevelLabel: String?,
        pitchHz: Float,
        voiceprint: FloatArray?,
        utterance: DecodedUtterance
    ) {
        val existing = entries[speakerId]
        val entry = if (existing != null) {
            if (!displayLabel.isNullOrBlank() &&
                (existing.displayLabel.startsWith("Conversation ") || existing.displayLabel.startsWith("Voice Group ") || existing.displayLabel.startsWith("Speaker "))
            ) {
                existing.displayLabel = displayLabel
            } else if (!displayLabel.isNullOrBlank() && speakerId.startsWith("SIM_")) {
                existing.displayLabel = displayLabel
            }
            if (!topicHint.isNullOrBlank()) {
                existing.topicHint = topicHint
            }
            if (!signalLevelLabel.isNullOrBlank()) {
                existing.signalLevelLabel = signalLevelLabel
            }
            if (pitchHz > 0f) {
                existing.meanPitchHz = if (existing.meanPitchHz <= 0f) pitchHz
                else existing.meanPitchHz * 0.7f + pitchHz * 0.3f
            }
            if (voiceprint != null) {
                blendVoiceprint(existing.voiceprint, voiceprint)
            }
            existing
        } else {
            val colorIdx = nextColorSeq++ % PALETTE_SIZE
            val created = MutableSpeakerEntry(
                speakerId = speakerId,
                displayLabel = displayLabel?.takeIf { it.isNotBlank() } ?: "Conversation ${entries.size + 1}",
                topicHint = topicHint?.takeIf { it.isNotBlank() } ?: "Isolated voice cluster",
                colorIndex = colorIdx,
                meanPitchHz = pitchHz,
                signalLevelLabel = signalLevelLabel?.takeIf { it.isNotBlank() } ?: "Mid-level",
                voiceprint = voiceprint?.let { PitchAndVoiceprintExtractor.l2Normalize(it) } ?: FloatArray(16)
            )
            entries[speakerId] = created
            created
        }

        entry.utterances.add(utterance)
        if (entry.utterances.size > MAX_UTTERANCES_PER_THREAD) {
            entry.utterances.removeAt(0)
        }
        entry.lastActiveMs = utterance.timestampMs
    }

    @Synchronized
    fun toggleMute(speakerId: String) {
        entries[speakerId]?.let { it.isMuted = !it.isMuted }
    }

    @Synchronized
    fun setPinnedSpeaker(speakerId: String?): ConversationThread? {
        var pinnedThread: ConversationThread? = null
        for ((id, entry) in entries) {
            entry.isPinnedToForeground = (id == speakerId)
            if (entry.isPinnedToForeground) {
                pinnedThread = toImmutable(entry)
            }
        }
        return pinnedThread
    }

    @Synchronized
    fun getTailTranscript(speakerId: String): String {
        return entries[speakerId]?.utterances?.lastOrNull()?.text.orEmpty()
    }

    @Synchronized
    fun getThreads(): List<ConversationThread> {
        return entries.values
            .map { toImmutable(it) }
            .sortedWith(
                compareByDescending<ConversationThread> { it.isPinnedToForeground }
                    .thenBy { it.isMuted }
                    .thenByDescending { it.conversationConfidence }
                    .thenByDescending { it.lastActiveMs }
            )
    }

    @Synchronized
    fun clear() {
        entries.clear()
        nextSpeakerSeq = 1
        nextColorSeq = 0
    }

    private fun toImmutable(entry: MutableSpeakerEntry): ConversationThread {
        val avgWordConf = if (entry.utterances.isEmpty()) {
            0f
        } else {
            entry.utterances.map { it.overallConfidence }.average().toFloat()
        }
        val baseConvConf = if (entry.utterances.isEmpty()) {
            0f
        } else {
            entry.utterances.map { it.conversationConfidence }.average().toFloat()
        }
        // Multi-turn tracking continuity increases confidence that this is a real sustained conversation
        val continuityBoost = ((entry.utterances.size - 1) * 0.03f).coerceIn(0f, 0.09f)
        val finalConvConf = if (entry.utterances.isEmpty()) 0f else (baseConvConf + continuityBoost).coerceIn(0.10f, 0.99f)

        return ConversationThread(
            speakerId = entry.speakerId,
            displayLabel = entry.displayLabel,
            topicHint = entry.topicHint,
            colorIndex = entry.colorIndex,
            meanPitchHz = entry.meanPitchHz,
            signalLevelLabel = entry.signalLevelLabel,
            voiceprint = entry.voiceprint.copyOf(),
            utterances = entry.utterances.toList(),
            conversationConfidence = finalConvConf,
            averageConfidence = avgWordConf,
            isPinnedToForeground = entry.isPinnedToForeground,
            isMuted = entry.isMuted,
            lastActiveMs = entry.lastActiveMs
        )
    }

    private fun blendVoiceprint(target: FloatArray, incoming: FloatArray) {
        if (target.size != incoming.size) return
        for (i in target.indices) {
            target[i] = target[i] * 0.72f + incoming[i] * 0.28f
        }
        val norm = PitchAndVoiceprintExtractor.l2Normalize(target)
        System.arraycopy(norm, 0, target, 0, target.size)
    }

    companion object {
        private const val PALETTE_SIZE = 5
        private const val MAX_UTTERANCES_PER_THREAD = 24
    }
}
