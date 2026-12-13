package com.echelon.isolation.pipeline

import com.echelon.isolation.dsp.PitchAndVoiceprintExtractor
import com.echelon.isolation.model.ConversationThread
import com.echelon.isolation.model.DecodedUtterance
import com.echelon.isolation.model.OverlapSeverity
import kotlin.math.abs

data class SpeakerProfileSnapshot(
    val speakerId: String,
    val displayLabel: String,
    val topicHint: String,
    val meanPitchHz: Float,
    val tailTranscript: String
)

data class BatchSpeakerCandidate(
    val voiceprint: FloatArray,
    val pitchHz: Float,
    val preferredId: String? = null,
    val qualityWeight: Float = 1.0f
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BatchSpeakerCandidate) return false
        return voiceprint.contentEquals(other.voiceprint) &&
            pitchHz == other.pitchHz &&
            preferredId == other.preferredId &&
            qualityWeight == other.qualityWeight
    }

    override fun hashCode(): Int {
        var result = voiceprint.contentHashCode()
        result = 31 * result + pitchHz.hashCode()
        result = 31 * result + (preferredId?.hashCode() ?: 0)
        result = 31 * result + qualityWeight.hashCode()
        return result
    }
}

class SpeakerRegistry {

    private data class MutableSpeakerEntry(
        val speakerId: String,
        val laneNumber: Int,
        var displayLabel: String,
        var topicHint: String,
        val colorIndex: Int,
        val anchorVoiceprint: FloatArray,
        var anchorPitchHz: Float,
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
    private var nextLaneNumber = 1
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
        excludedSpeakerIds: Set<String> = emptySet(),
        similarityThreshold: Float = 0.68f
    ): String {
        if (!preferredId.isNullOrBlank() && preferredId.startsWith("SIM_") && entries.containsKey(preferredId)) {
            return preferredId
        }

        val nowMs = System.currentTimeMillis()
        var bestId: String? = null
        var bestScore = Float.NEGATIVE_INFINITY
        for ((id, entry) in entries) {
            if (id in excludedSpeakerIds) continue
            val score = computeMatchScore(entry, voiceprint, pitchHz, preferredId, nowMs)
            if (score > bestScore) {
                bestScore = score
                bestId = id
            }
        }

        if (bestId != null && bestScore >= similarityThreshold) {
            val existing = entries[bestId]!!
            blendIncomingProfile(existing, voiceprint, pitchHz, alpha = 0.25f)
            return bestId
        }

        val created = createSpeakerEntry(voiceprint, pitchHz, preferredId)
        return created.speakerId
    }

    @Synchronized
    fun assignBatchSpeakers(
        candidates: List<BatchSpeakerCandidate>,
        similarityThreshold: Float = 0.68f
    ): List<String> {
        if (candidates.isEmpty()) return emptyList()
        val nowMs = System.currentTimeMillis()
        val result = arrayOfNulls<String>(candidates.size)
        val claimedEntries = mutableSetOf<String>()
        val unassignedIndices = mutableListOf<Int>()

        // 1. Deterministic simulation lanes always map directly to their fixed IDs
        for (i in candidates.indices) {
            val pref = candidates[i].preferredId
            if (!pref.isNullOrBlank() && pref.startsWith("SIM_")) {
                val assigned = matchOrCreateByVoiceprint(
                    voiceprint = candidates[i].voiceprint,
                    pitchHz = candidates[i].pitchHz,
                    preferredId = pref,
                    similarityThreshold = similarityThreshold
                )
                result[i] = assigned
                claimedEntries.add(assigned)
            } else {
                unassignedIndices.add(i)
            }
        }

        // 2. Bipartite greedy best-pair matching ensures two simultaneous batch clusters cannot collide
        while (unassignedIndices.isNotEmpty()) {
            var bestCandPos = -1
            var bestEntryId: String? = null
            var bestScore = Float.NEGATIVE_INFINITY

            for (pos in unassignedIndices.indices) {
                val cIdx = unassignedIndices[pos]
                val cand = candidates[cIdx]
                for ((id, entry) in entries) {
                    if (id in claimedEntries) continue
                    val score = computeMatchScore(entry, cand.voiceprint, cand.pitchHz, cand.preferredId, nowMs)
                    if (score > bestScore) {
                        bestScore = score
                        bestCandPos = pos
                        bestEntryId = id
                    }
                }
            }

            if (bestCandPos >= 0 && bestEntryId != null && bestScore >= similarityThreshold) {
                val cIdx = unassignedIndices.removeAt(bestCandPos)
                val cand = candidates[cIdx]
                val entry = entries[bestEntryId]!!
                blendIncomingProfile(
                    entry = entry,
                    voiceprint = cand.voiceprint,
                    pitchHz = cand.pitchHz,
                    alpha = (0.25f * cand.qualityWeight.coerceIn(0.3f, 1.0f))
                )
                result[cIdx] = bestEntryId
                claimedEntries.add(bestEntryId)
            } else {
                break
            }
        }

        // 3. Allocate remaining speakers, recycling stale 1-turn fragments or respecting max lane cap
        for (cIdx in unassignedIndices) {
            val cand = candidates[cIdx]
            if (entries.size >= MAX_ACTIVE_SPEAKER_LANES) {
                var bestUnclaimedId: String? = null
                var bestRelaxedScore = Float.NEGATIVE_INFINITY
                for ((id, entry) in entries) {
                    if (id in claimedEntries) continue
                    val score = computeMatchScore(entry, cand.voiceprint, cand.pitchHz, cand.preferredId, nowMs)
                    if (score > bestRelaxedScore) {
                        bestRelaxedScore = score
                        bestUnclaimedId = id
                    }
                }

                val staleFragmentId = entries.entries
                    .filter { (id, e) ->
                        id !in claimedEntries &&
                            !e.isPinnedToForeground &&
                            !e.isMuted &&
                            (nowMs - e.lastActiveMs) > 40_000L &&
                            e.utterances.size <= 1
                    }
                    .minByOrNull { it.value.lastActiveMs }
                    ?.key

                if (staleFragmentId != null && (bestUnclaimedId == null || bestRelaxedScore < 0.62f)) {
                    entries.remove(staleFragmentId)
                    val created = createSpeakerEntry(cand.voiceprint, cand.pitchHz, cand.preferredId)
                    result[cIdx] = created.speakerId
                    claimedEntries.add(created.speakerId)
                } else if (bestUnclaimedId != null) {
                    val entry = entries[bestUnclaimedId]!!
                    blendIncomingProfile(entry, cand.voiceprint, cand.pitchHz, alpha = 0.20f)
                    result[cIdx] = bestUnclaimedId
                    claimedEntries.add(bestUnclaimedId)
                } else {
                    val created = createSpeakerEntry(cand.voiceprint, cand.pitchHz, cand.preferredId)
                    result[cIdx] = created.speakerId
                    claimedEntries.add(created.speakerId)
                }
            } else {
                val created = createSpeakerEntry(cand.voiceprint, cand.pitchHz, cand.preferredId)
                result[cIdx] = created.speakerId
                claimedEntries.add(created.speakerId)
            }
        }

        return result.map { it!! }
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
            if (speakerId.startsWith("SIM_")) {
                if (!displayLabel.isNullOrBlank()) {
                    existing.displayLabel = displayLabel
                }
            } else {
                val incomingClean = cleanDescriptor(displayLabel)
                val currentClean = cleanDescriptor(existing.displayLabel)
                val isGenericCurrent = currentClean.isBlank() ||
                    currentClean == "Voice" ||
                    currentClean == "Voice Group" ||
                    currentClean.startsWith("Isolated voice") ||
                    existing.displayLabel.startsWith("Conversation ") ||
                    existing.displayLabel.startsWith("Speaker ")
                val isRegisterOnlyCurrent = currentClean in listOf("Alto Voice", "Tenor Voice", "Baritone Voice")
                val isIncomingRegisterOnly = incomingClean in listOf("Voice", "Voice Group", "Alto Voice", "Tenor Voice", "Baritone Voice")
                if (incomingClean.isNotBlank() && (isGenericCurrent || (isRegisterOnlyCurrent && !isIncomingRegisterOnly))) {
                    existing.displayLabel = formatLaneLabel(existing.laneNumber, incomingClean)
                }
            }
            if (!topicHint.isNullOrBlank()) {
                existing.topicHint = topicHint
            }
            if (!signalLevelLabel.isNullOrBlank()) {
                existing.signalLevelLabel = signalLevelLabel
            }

            val alpha = (0.12f + 0.18f * utterance.acousticClarity *
                (if (utterance.overlapSeverity == OverlapSeverity.SEVERE) 0.45f else 1.0f))
                .coerceIn(0.08f, 0.30f)
            val updateAnchor = utterance.conversationConfidence >= 0.65f &&
                utterance.overlapSeverity != OverlapSeverity.SEVERE

            if (pitchHz > 0f) {
                existing.meanPitchHz = if (existing.meanPitchHz <= 0f) {
                    pitchHz
                } else {
                    existing.meanPitchHz * (1f - alpha) + pitchHz * alpha
                }
                if (updateAnchor) {
                    existing.anchorPitchHz = if (existing.anchorPitchHz <= 0f) {
                        pitchHz
                    } else {
                        existing.anchorPitchHz * 0.90f + pitchHz * 0.10f
                    }
                }
            }
            if (voiceprint != null && voiceprint.any { abs(it) > 1e-5f }) {
                if (existing.voiceprint.none { abs(it) > 1e-5f }) {
                    val norm = PitchAndVoiceprintExtractor.l2Normalize(voiceprint)
                    System.arraycopy(norm, 0, existing.voiceprint, 0, minOf(norm.size, existing.voiceprint.size))
                    System.arraycopy(norm, 0, existing.anchorVoiceprint, 0, minOf(norm.size, existing.anchorVoiceprint.size))
                } else {
                    blendVoiceprint(existing.voiceprint, voiceprint, alpha)
                    if (updateAnchor) {
                        blendVoiceprint(existing.anchorVoiceprint, voiceprint, 0.10f)
                    }
                }
            }
            existing
        } else {
            val laneNum = nextLaneNumber++
            val colorIdx = nextColorSeq++ % PALETTE_SIZE
            val normVp = if (voiceprint != null && voiceprint.any { abs(it) > 1e-5f }) {
                PitchAndVoiceprintExtractor.l2Normalize(voiceprint)
            } else {
                FloatArray(16)
            }
            val label = if (speakerId.startsWith("SIM_")) {
                displayLabel?.takeIf { it.isNotBlank() } ?: "Speaker $laneNum"
            } else {
                formatLaneLabel(laneNum, displayLabel)
            }
            val created = MutableSpeakerEntry(
                speakerId = speakerId,
                laneNumber = laneNum,
                displayLabel = label,
                topicHint = topicHint?.takeIf { it.isNotBlank() } ?: "Isolated voice cluster",
                colorIndex = colorIdx,
                anchorVoiceprint = normVp.copyOf(),
                anchorPitchHz = pitchHz,
                meanPitchHz = pitchHz,
                signalLevelLabel = signalLevelLabel?.takeIf { it.isNotBlank() } ?: "Mid-level",
                voiceprint = normVp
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
    fun getPinnedSpeakerId(): String? {
        return entries.values.firstOrNull { it.isPinnedToForeground }?.speakerId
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
                    .thenBy { it.laneNumber }
            )
    }

    @Synchronized
    fun clear() {
        entries.clear()
        nextSpeakerSeq = 1
        nextLaneNumber = 1
        nextColorSeq = 0
    }

    private fun computeMatchScore(
        entry: MutableSpeakerEntry,
        voiceprint: FloatArray,
        pitchHz: Float,
        preferredId: String?,
        nowMs: Long
    ): Float {
        val incomingValid = voiceprint.any { abs(it) > 1e-5f }
        val entryValid = entry.voiceprint.any { abs(it) > 1e-5f }
        val sim = if (incomingValid && entryValid) {
            val anchorValid = entry.anchorVoiceprint.any { abs(it) > 1e-5f }
            val currentSim = PitchAndVoiceprintExtractor.cosineSimilarity(voiceprint, entry.voiceprint)
            if (anchorValid) {
                val anchorSim = PitchAndVoiceprintExtractor.cosineSimilarity(voiceprint, entry.anchorVoiceprint)
                maxOf(currentSim, 0.97f * anchorSim)
            } else {
                currentSim
            }
        } else {
            0.62f
        }
        val refPitch = if (entry.anchorPitchHz > 0f && entry.meanPitchHz > 0f) {
            0.5f * (entry.anchorPitchHz + entry.meanPitchHz)
        } else {
            maxOf(entry.meanPitchHz, entry.anchorPitchHz)
        }
        val pitchCompat = PitchAndVoiceprintExtractor.semitonePitchCompatibility(pitchHz, refPitch)
        val recencyBonus = if (nowMs - entry.lastActiveMs <= 25_000L) 0.04f else 0f
        val preferredBonus = if (
            !preferredId.isNullOrBlank() &&
            preferredId == entry.speakerId &&
            pitchCompat > -0.18f &&
            sim >= 0.45f
        ) {
            0.16f
        } else {
            0f
        }
        return sim + pitchCompat + recencyBonus + preferredBonus
    }

    private fun blendIncomingProfile(
        entry: MutableSpeakerEntry,
        voiceprint: FloatArray,
        pitchHz: Float,
        alpha: Float
    ) {
        val safeAlpha = alpha.coerceIn(0.05f, 0.35f)
        if (voiceprint.any { abs(it) > 1e-5f }) {
            if (entry.voiceprint.none { abs(it) > 1e-5f }) {
                val norm = PitchAndVoiceprintExtractor.l2Normalize(voiceprint)
                System.arraycopy(norm, 0, entry.voiceprint, 0, minOf(norm.size, entry.voiceprint.size))
                System.arraycopy(norm, 0, entry.anchorVoiceprint, 0, minOf(norm.size, entry.anchorVoiceprint.size))
            } else {
                blendVoiceprint(entry.voiceprint, voiceprint, safeAlpha)
            }
        }
        if (pitchHz > 0f) {
            entry.meanPitchHz = if (entry.meanPitchHz <= 0f) {
                pitchHz
            } else {
                entry.meanPitchHz * (1f - safeAlpha) + pitchHz * safeAlpha
            }
            if (entry.anchorPitchHz <= 0f) {
                entry.anchorPitchHz = pitchHz
            }
        }
    }

    private fun createSpeakerEntry(
        voiceprint: FloatArray,
        pitchHz: Float,
        preferredId: String?
    ): MutableSpeakerEntry {
        val assignedId = if (!preferredId.isNullOrBlank() && !entries.containsKey(preferredId)) {
            preferredId
        } else {
            var candidate: String
            do {
                candidate = "SPK_${nextSpeakerSeq++}"
            } while (entries.containsKey(candidate))
            candidate
        }
        val laneNum = nextLaneNumber++
        val colorIdx = nextColorSeq++ % PALETTE_SIZE
        val normVp = if (voiceprint.any { abs(it) > 1e-5f }) {
            PitchAndVoiceprintExtractor.l2Normalize(voiceprint)
        } else {
            FloatArray(16)
        }
        val label = if (assignedId.startsWith("SIM_")) {
            "Speaker $laneNum"
        } else {
            formatLaneLabel(laneNum, null)
        }
        val created = MutableSpeakerEntry(
            speakerId = assignedId,
            laneNumber = laneNum,
            displayLabel = label,
            topicHint = "Isolated voice cluster",
            colorIndex = colorIdx,
            anchorVoiceprint = normVp.copyOf(),
            anchorPitchHz = pitchHz,
            meanPitchHz = pitchHz,
            signalLevelLabel = "Mid-level",
            voiceprint = normVp
        )
        entries[assignedId] = created
        return created
    }

    private fun cleanDescriptor(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw
            .replace(Regex("^Lane\\s+\\d+\\s*[•:-]\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*\\(~\\d+\\s*Hz\\)"), "")
            .trim()
    }

    private fun formatLaneLabel(laneNumber: Int, rawDescriptor: String?): String {
        val cleaned = cleanDescriptor(rawDescriptor)
            .takeUnless { it.isBlank() }
            ?: "Voice"
        return "Lane $laneNumber • $cleaned"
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
            lastActiveMs = entry.lastActiveMs,
            laneNumber = entry.laneNumber
        )
    }

    private fun blendVoiceprint(target: FloatArray, incoming: FloatArray, alpha: Float = 0.25f) {
        if (target.size != incoming.size) return
        val a = alpha.coerceIn(0.05f, 0.40f)
        for (i in target.indices) {
            target[i] = target[i] * (1f - a) + incoming[i] * a
        }
        val norm = PitchAndVoiceprintExtractor.l2Normalize(target)
        System.arraycopy(norm, 0, target, 0, target.size)
    }

    companion object {
        private const val PALETTE_SIZE = 5
        private const val MAX_UTTERANCES_PER_THREAD = 24
        private const val MAX_ACTIVE_SPEAKER_LANES = 6
    }
}
