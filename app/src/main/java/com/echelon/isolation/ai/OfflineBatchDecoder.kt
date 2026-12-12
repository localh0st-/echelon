package com.echelon.isolation.ai

import com.echelon.isolation.audio.CrowdedRoomSimulator
import com.echelon.isolation.dsp.BatchSeparationResult
import com.echelon.isolation.dsp.SeparatedSpeakerCluster
import com.echelon.isolation.model.DecodedSpan
import com.echelon.isolation.model.DecoderSource
import com.echelon.isolation.model.OverlapSeverity
import com.echelon.isolation.model.StreamRole
import java.io.File

data class OfflineDecodedCluster(
    val speakerKey: String,
    val displayLabel: String,
    val topicHint: String,
    val proximityLabel: String,
    val role: StreamRole,
    val transcript: String,
    val spans: List<DecodedSpan>,
    val overallConfidence: Float,
    val acousticClarity: Float,
    val overlapSeverity: OverlapSeverity,
    val snrDb: Float,
    val meanPitchHz: Float,
    val voiceprint: FloatArray,
    val isolatedWavPath: String?,
    val startOffsetMs: Long,
    val endOffsetMs: Long,
    val decoderSource: DecoderSource
)

class OfflineBatchDecoder(
    private val nanoSpeechEngine: GeminiNanoSpeechEngine,
    private val simulator: CrowdedRoomSimulator
) {
    suspend fun decodeOfflineBatch(
        separation: BatchSeparationResult,
        stemFilesByCluster: Map<String, File>,
        isSimulationMode: Boolean,
        useGeminiNano: Boolean
    ): List<OfflineDecodedCluster> {
        if (isSimulationMode) {
            return decodeSimulatedBatch(separation, stemFilesByCluster)
        }

        val results = mutableListOf<OfflineDecodedCluster>()
        for (cluster in separation.clusters) {
            val stemFile = stemFilesByCluster[cluster.localClusterId]
            val nanoText = if (useGeminiNano && nanoSpeechEngine.isAvailable.value && stemFile != null) {
                nanoSpeechEngine.transcribeStemFile(stemFile)?.trim()
            } else {
                null
            }

            val (spans, transcript, source, conf) = if (!nanoText.isNullOrBlank()) {
                val words = nanoText.split(Regex("\\s+")).filter { it.isNotBlank() }
                val spanList = buildHeuristicConfidenceSpans(words, cluster)
                val blendedConf = (cluster.acousticClarity * 0.55f + 0.35f).coerceIn(0.25f, 0.94f)
                Quadruple(spanList, nanoText, DecoderSource.GEMINI_NANO_TENSOR, blendedConf)
            } else {
                val summary = "Voice activity isolated (~${cluster.meanPitchHz.toInt()} Hz, ${cluster.snrDb.toInt()} dB SNR)"
                val span = DecodedSpan(
                    text = summary,
                    confidence = cluster.acousticClarity,
                    isAiDecoded = false
                )
                Quadruple(listOf(span), summary, DecoderSource.OFFLINE_DSP, cluster.acousticClarity)
            }

            results.add(
                OfflineDecodedCluster(
                    speakerKey = cluster.localClusterId,
                    displayLabel = "Speaker (~${cluster.meanPitchHz.toInt()} Hz)",
                    topicHint = if (source == DecoderSource.GEMINI_NANO_TENSOR) "Tensor G6 Nano Stem" else "Acoustic Stem Isolated",
                    proximityLabel = estimateProximityLabel(cluster.snrDb),
                    role = StreamRole.BACKGROUND,
                    transcript = transcript,
                    spans = spans,
                    overallConfidence = conf,
                    acousticClarity = cluster.acousticClarity,
                    overlapSeverity = cluster.overlapSeverity,
                    snrDb = cluster.snrDb,
                    meanPitchHz = cluster.meanPitchHz,
                    voiceprint = cluster.voiceprint,
                    isolatedWavPath = stemFile?.absolutePath,
                    startOffsetMs = cluster.startOffsetMs,
                    endOffsetMs = cluster.endOffsetMs,
                    decoderSource = source
                )
            )
        }
        return results
    }

    private fun decodeSimulatedBatch(
        separation: BatchSeparationResult,
        stemFilesByCluster: Map<String, File>
    ): List<OfflineDecodedCluster> {
        val simUtterances = simulator.nextSimulatedBackgroundBatch()
        val clusters = separation.clusters

        return simUtterances.mapIndexed { idx, sim ->
            val matchedCluster = clusters.getOrNull(idx)
            val stemFile = matchedCluster?.let { stemFilesByCluster[it.localClusterId] }
                ?: stemFilesByCluster.values.elementAtOrNull(idx)

            val clarity = matchedCluster?.acousticClarity ?: when (sim.overlapSeverity) {
                OverlapSeverity.NONE -> 0.92f
                OverlapSeverity.LOW -> 0.84f
                OverlapSeverity.MODERATE -> 0.69f
                OverlapSeverity.SEVERE -> 0.53f
            }
            val snr = matchedCluster?.snrDb ?: when (sim.overlapSeverity) {
                OverlapSeverity.NONE -> 14.5f
                OverlapSeverity.LOW -> 10.2f
                OverlapSeverity.MODERATE -> 5.8f
                OverlapSeverity.SEVERE -> 1.9f
            }
            val avgSpanConf = sim.spans.map { it.confidence }.average().toFloat()
            val overallConf = GeminiOverlapDecoder.calibrateConfidence(avgSpanConf, clarity)
            val transcript = sim.spans.joinToString(" ") { it.text }

            OfflineDecodedCluster(
                speakerKey = sim.speakerId,
                displayLabel = sim.speakerLabel,
                topicHint = sim.topicHint,
                proximityLabel = sim.proximityLabel,
                role = StreamRole.BACKGROUND,
                transcript = transcript,
                spans = sim.spans,
                overallConfidence = overallConf,
                acousticClarity = clarity,
                overlapSeverity = sim.overlapSeverity,
                snrDb = snr,
                meanPitchHz = matchedCluster?.meanPitchHz?.takeIf { it > 0f } ?: sim.pitchHz,
                voiceprint = matchedCluster?.voiceprint ?: FloatArray(16) { 0.25f },
                isolatedWavPath = stemFile?.absolutePath,
                startOffsetMs = matchedCluster?.startOffsetMs ?: (idx * 350L),
                endOffsetMs = matchedCluster?.endOffsetMs ?: ((idx + 1) * 2600L),
                decoderSource = DecoderSource.OFFLINE_DSP
            )
        }
    }

    private fun buildHeuristicConfidenceSpans(
        words: List<String>,
        cluster: SeparatedSpeakerCluster
    ): List<DecodedSpan> {
        if (words.isEmpty()) return emptyList()
        val base = (0.45f + 0.45f * cluster.acousticClarity).coerceIn(0.30f, 0.95f)
        return listOf(
            DecodedSpan(
                text = words.joinToString(" "),
                confidence = base,
                isAiDecoded = false
            )
        )
    }

    private fun estimateProximityLabel(snrDb: Float): String = when {
        snrDb >= 10f -> "Near-field"
        snrDb >= 3f -> "Mid-field"
        else -> "Far-field"
    }

    private data class Quadruple<A, B, C, D>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D
    )
}
