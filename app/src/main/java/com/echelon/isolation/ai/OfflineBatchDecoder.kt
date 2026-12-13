package com.echelon.isolation.ai

import com.echelon.isolation.audio.CrowdedRoomSimulator
import com.echelon.isolation.audio.PlatformPcmSpeechTranscriber
import com.echelon.isolation.dsp.AudioGainNormalizer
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
    val signalLevelLabel: String,
    val role: StreamRole,
    val transcript: String,
    val spans: List<DecodedSpan>,
    val conversationConfidence: Float,
    val overallConfidence: Float,
    val acousticClarity: Float,
    val overlapSeverity: OverlapSeverity,
    val snrDb: Float,
    val meanPitchHz: Float,
    val voiceprint: FloatArray,
    val isolatedWavPath: String?,
    val startOffsetMs: Long,
    val endOffsetMs: Long,
    val decoderSource: DecoderSource,
    val detectedLanguage: String? = null,
    val translatedText: String? = null
)

class OfflineBatchDecoder(
    private val nanoSpeechEngine: GeminiNanoSpeechEngine,
    private val platformPcmTranscriber: PlatformPcmSpeechTranscriber,
    private val translationEngine: PixelTranslationEngine,
    private val simulator: CrowdedRoomSimulator
) {
    suspend fun decodeOfflineBatch(
        separation: BatchSeparationResult,
        normalizedStemsByCluster: Map<String, ShortArray>,
        stemFilesByCluster: Map<String, File>,
        isSimulationMode: Boolean,
        useGeminiNano: Boolean,
        enableTranslation: Boolean,
        targetLanguageCode: String,
        apiKey: String,
        preferredModel: String
    ): List<OfflineDecodedCluster> {
        if (isSimulationMode) {
            return decodeSimulatedBatch(
                separation = separation,
                stemFilesByCluster = stemFilesByCluster,
                enableTranslation = enableTranslation,
                targetLanguageCode = targetLanguageCode
            )
        }

        val results = mutableListOf<OfflineDecodedCluster>()
        for (cluster in separation.clusters.take(2)) {
            val stemFile = stemFilesByCluster[cluster.localClusterId]
            val normalizedPcm = normalizedStemsByCluster[cluster.localClusterId]
                ?: AudioGainNormalizer.normalizeSpeechStem(cluster.stemPcm)

            // Tier 1: Tensor G6 AICore Gemini Nano v4
            val nanoText = if (useGeminiNano && nanoSpeechEngine.isAvailable.value) {
                nanoSpeechEngine.transcribeStemPcm(normalizedPcm, stemFile)?.trim()
            } else {
                null
            }

            if (!nanoText.isNullOrBlank()) {
                val words = nanoText.split(Regex("\\s+")).filter { it.isNotBlank() }
                val spanList = buildHeuristicConfidenceSpans(words, cluster)
                val wordConf = (cluster.acousticClarity * 0.45f + 0.45f).coerceIn(0.30f, 0.95f)
                val convConf = (cluster.conversationIsolationConfidence * 0.75f + 0.20f).coerceIn(0.25f, 0.97f)
                val tr = if (enableTranslation) {
                    translationEngine.translateIfNeeded(
                        text = nanoText,
                        detectedLanguageHint = null,
                        targetLanguageCode = targetLanguageCode,
                        apiKey = apiKey,
                        preferredModel = preferredModel
                    )
                } else {
                    TranslationResult(PixelTranslationEngine.detectLanguageHeuristic(nanoText), null)
                }

                results.add(
                    OfflineDecodedCluster(
                        speakerKey = cluster.localClusterId,
                        displayLabel = vocalRegisterLabel(cluster.meanPitchHz),
                        topicHint = "Gemini Nano v4 Stem",
                        signalLevelLabel = estimateSignalLevelLabel(cluster.snrDb),
                        role = StreamRole.BACKGROUND,
                        transcript = nanoText,
                        spans = spanList,
                        conversationConfidence = convConf,
                        overallConfidence = wordConf,
                        acousticClarity = cluster.acousticClarity,
                        overlapSeverity = cluster.overlapSeverity,
                        snrDb = cluster.snrDb,
                        meanPitchHz = cluster.meanPitchHz,
                        voiceprint = cluster.voiceprint,
                        isolatedWavPath = stemFile?.absolutePath,
                        startOffsetMs = cluster.startOffsetMs,
                        endOffsetMs = cluster.endOffsetMs,
                        decoderSource = DecoderSource.GEMINI_NANO_TENSOR,
                        detectedLanguage = tr.detectedLanguage,
                        translatedText = tr.translatedText
                    )
                )
                continue
            }

            // Tier 2: Android SpeechRecognizer EXTRA_AUDIO_SOURCE PCM pipe
            val platformResult = platformPcmTranscriber.transcribeStemPcm(normalizedPcm)
            if (platformResult != null && platformResult.text.isNotBlank()) {
                val wordConf = GeminiOverlapDecoder.calibrateConfidence(
                    geminiConfidence = platformResult.confidence,
                    clusterAcousticClarity = cluster.acousticClarity
                )
                val convConf = (cluster.conversationIsolationConfidence * 0.72f + platformResult.confidence * 0.25f)
                    .coerceIn(0.22f, 0.96f)
                val tr = if (enableTranslation) {
                    translationEngine.translateIfNeeded(
                        text = platformResult.text,
                        detectedLanguageHint = null,
                        targetLanguageCode = targetLanguageCode,
                        apiKey = apiKey,
                        preferredModel = preferredModel
                    )
                } else {
                    TranslationResult(PixelTranslationEngine.detectLanguageHeuristic(platformResult.text), null)
                }

                results.add(
                    OfflineDecodedCluster(
                        speakerKey = cluster.localClusterId,
                        displayLabel = vocalRegisterLabel(cluster.meanPitchHz),
                        topicHint = if (platformResult.usedOfflineEngine) {
                            "On-Device ASR Stem"
                        } else {
                            "Speech Services Stem"
                        },
                        signalLevelLabel = estimateSignalLevelLabel(cluster.snrDb),
                        role = StreamRole.BACKGROUND,
                        transcript = platformResult.text,
                        spans = platformResult.spans,
                        conversationConfidence = convConf,
                        overallConfidence = wordConf,
                        acousticClarity = cluster.acousticClarity,
                        overlapSeverity = cluster.overlapSeverity,
                        snrDb = cluster.snrDb,
                        meanPitchHz = cluster.meanPitchHz,
                        voiceprint = cluster.voiceprint,
                        isolatedWavPath = stemFile?.absolutePath,
                        startOffsetMs = cluster.startOffsetMs,
                        endOffsetMs = cluster.endOffsetMs,
                        decoderSource = DecoderSource.ON_DEVICE_LIVE,
                        detectedLanguage = tr.detectedLanguage,
                        translatedText = tr.translatedText
                    )
                )
            }
        }
        return results
    }

    private fun decodeSimulatedBatch(
        separation: BatchSeparationResult,
        stemFilesByCluster: Map<String, File>,
        enableTranslation: Boolean,
        targetLanguageCode: String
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
            val wordConf = GeminiOverlapDecoder.calibrateConfidence(avgSpanConf, clarity)
            val convConf = matchedCluster?.let {
                (0.65f * sim.conversationConfidence + 0.35f * it.conversationIsolationConfidence).coerceIn(0.20f, 0.98f)
            } ?: sim.conversationConfidence

            val transcript = sim.spans.joinToString(" ") { it.text }
            val translated = if (enableTranslation &&
                !sim.detectedLanguage.equals(targetLanguageCode, ignoreCase = true)
            ) {
                sim.translatedTextEn
            } else {
                null
            }

            OfflineDecodedCluster(
                speakerKey = sim.speakerId,
                displayLabel = sim.speakerLabel,
                topicHint = sim.topicHint,
                signalLevelLabel = sim.signalLevelLabel,
                role = StreamRole.BACKGROUND,
                transcript = transcript,
                spans = sim.spans,
                conversationConfidence = convConf,
                overallConfidence = wordConf,
                acousticClarity = clarity,
                overlapSeverity = sim.overlapSeverity,
                snrDb = snr,
                meanPitchHz = matchedCluster?.meanPitchHz?.takeIf { it > 0f } ?: sim.pitchHz,
                voiceprint = matchedCluster?.voiceprint ?: FloatArray(16) { 0.25f },
                isolatedWavPath = stemFile?.absolutePath,
                startOffsetMs = matchedCluster?.startOffsetMs ?: (idx * 350L),
                endOffsetMs = matchedCluster?.endOffsetMs ?: ((idx + 1) * 2600L),
                decoderSource = DecoderSource.OFFLINE_DSP,
                detectedLanguage = sim.detectedLanguage,
                translatedText = translated
            )
        }
    }

    private fun buildHeuristicConfidenceSpans(
        words: List<String>,
        cluster: SeparatedSpeakerCluster
    ): List<DecodedSpan> {
        if (words.isEmpty()) return emptyList()
        val base = (0.48f + 0.44f * cluster.acousticClarity).coerceIn(0.32f, 0.95f)
        return listOf(
            DecodedSpan(
                text = words.joinToString(" "),
                confidence = base,
                isAiDecoded = false
            )
        )
    }

    private fun vocalRegisterLabel(pitchHz: Float): String = when {
        pitchHz >= 210f -> "Alto Voice (~${pitchHz.toInt()} Hz)"
        pitchHz >= 155f -> "Tenor Voice (~${pitchHz.toInt()} Hz)"
        pitchHz >= 80f -> "Baritone Voice (~${pitchHz.toInt()} Hz)"
        else -> "Voice Group"
    }

    private fun estimateSignalLevelLabel(snrDb: Float): String = when {
        snrDb >= 10f -> "Dominant (+${snrDb.toInt()} dB)"
        snrDb >= 3f -> "Mid-level (+${snrDb.toInt()} dB)"
        else -> "Faint (${snrDb.toInt()} dB)"
    }
}
