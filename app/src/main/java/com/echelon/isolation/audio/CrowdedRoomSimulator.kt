package com.echelon.isolation.audio

import com.echelon.isolation.model.DecodedSpan
import com.echelon.isolation.model.OverlapSeverity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

data class SimulatedBatchUtterance(
    val speakerId: String,
    val speakerLabel: String,
    val topicHint: String,
    val pitchHz: Float,
    val proximityLabel: String,
    val spans: List<DecodedSpan>,
    val overlapSeverity: OverlapSeverity
)

class CrowdedRoomSimulator(
    private val sampleRate: Int = 16000,
    private val hopSize: Int = 256
) {
    private var simJob: Job? = null
    private var sampleCounter: Long = 0L
    private var foregroundPhraseIdx = 0
    private var backgroundBatchIdx = 0

    private val foregroundScript = listOf(
        "Hey, thanks for meeting up—did you want to grab a quieter table near the window?",
        "Yeah, the espresso machine is loud right here, let's take the booth by the patio.",
        "Also did Maya send over the design slides for Thursday's product review yet?",
        "Perfect, let's walk through the launch timeline once we sit down over there."
    )

    private val backgroundBatches = listOf(
        listOf(
            SimulatedBatchUtterance(
                speakerId = "SIM_BG_A",
                speakerLabel = "Booth Left (Alto)",
                topicHint = "Flight & gate change",
                pitchHz = 218f,
                proximityLabel = "Mid-field • ~1.8 m",
                overlapSeverity = OverlapSeverity.MODERATE,
                spans = listOf(
                    DecodedSpan("Our flight from Denver got moved", 0.91f, false),
                    DecodedSpan("to gate B14", 0.62f, true),
                    DecodedSpan("so we should leave before four.", 0.86f, false)
                )
            ),
            SimulatedBatchUtterance(
                speakerId = "SIM_BG_B",
                speakerLabel = "Counter Table (Tenor)",
                topicHint = "Coffee order & receipt",
                pitchHz = 166f,
                proximityLabel = "Far-field • ~2.7 m",
                overlapSeverity = OverlapSeverity.SEVERE,
                spans = listOf(
                    DecodedSpan("Can I get two", 0.82f, false),
                    DecodedSpan("iced oat lattes", 0.51f, true),
                    DecodedSpan("and a warm croissant", 0.58f, true),
                    DecodedSpan("for pickup?", 0.85f, false)
                )
            )
        ),
        listOf(
            SimulatedBatchUtterance(
                speakerId = "SIM_BG_A",
                speakerLabel = "Booth Left (Alto)",
                topicHint = "Flight & gate change",
                pitchHz = 221f,
                proximityLabel = "Mid-field • ~1.8 m",
                overlapSeverity = OverlapSeverity.LOW,
                spans = listOf(
                    DecodedSpan("Did you already check in", 0.93f, false),
                    DecodedSpan("for the boarding pass", 0.87f, false),
                    DecodedSpan("on the airline app?", 0.74f, true)
                )
            ),
            SimulatedBatchUtterance(
                speakerId = "SIM_BG_C",
                speakerLabel = "Patio Door (Baritone)",
                topicHint = "Weekend hike meetup",
                pitchHz = 122f,
                proximityLabel = "Far-field • ~3.1 m",
                overlapSeverity = OverlapSeverity.SEVERE,
                spans = listOf(
                    DecodedSpan("Trailhead parking fills up", 0.76f, false),
                    DecodedSpan("around seven thirty", 0.49f, true),
                    DecodedSpan("so let's carpool early.", 0.78f, false)
                )
            )
        ),
        listOf(
            SimulatedBatchUtterance(
                speakerId = "SIM_BG_B",
                speakerLabel = "Counter Table (Tenor)",
                topicHint = "Coffee order & receipt",
                pitchHz = 169f,
                proximityLabel = "Mid-field • ~2.4 m",
                overlapSeverity = OverlapSeverity.MODERATE,
                spans = listOf(
                    DecodedSpan("Thanks, I left the", 0.88f, false),
                    DecodedSpan("receipt by the sugar station", 0.64f, true),
                    DecodedSpan("if you need to expense it.", 0.89f, false)
                )
            ),
            SimulatedBatchUtterance(
                speakerId = "SIM_BG_A",
                speakerLabel = "Booth Left (Alto)",
                topicHint = "Flight & gate change",
                pitchHz = 216f,
                proximityLabel = "Mid-field • ~1.8 m",
                overlapSeverity = OverlapSeverity.MODERATE,
                spans = listOf(
                    DecodedSpan("Got it, my bag is", 0.87f, false),
                    DecodedSpan("under the weight limit", 0.61f, true),
                    DecodedSpan("this time.", 0.90f, false)
                )
            )
        )
    )

    fun start(
        scope: CoroutineScope,
        onHopGenerated: (ShortArray) -> Unit,
        onSimulatedForegroundPhrase: (partialText: String, isFinal: Boolean) -> Unit
    ) {
        stop()
        sampleCounter = 0L
        foregroundPhraseIdx = 0
        backgroundBatchIdx = 0

        simJob = scope.launch(Dispatchers.Default) {
            val rng = Random(42)
            val hop = ShortArray(hopSize)
            val hopMs = (hopSize * 1000L) / sampleRate
            var phraseTick = 0
            var activeWords: List<String> = foregroundScript[0].split(" ")

            while (isActive) {
                val loopStartNs = System.nanoTime()

                for (i in 0 until hopSize) {
                    val t = sampleCounter.toDouble() / sampleRate.toDouble()

                    // Foreground speaker (~136 Hz male voice, syllabic envelope ~3.8 Hz)
                    val fgEnv = (0.55 + 0.45 * sin(2.0 * PI * 3.8 * t)).coerceIn(0.08, 1.0)
                    val fgF0 = 136.0 + 7.0 * sin(2.0 * PI * 0.7 * t)
                    val fgSig = harmonicVoice(t, fgF0, harmonics = 6, rolloff = 0.72) * 0.36 * fgEnv

                    // Overlapping Background Speaker A (~218 Hz alto voice, ~4.5 Hz cadence)
                    val bgAEnv = (0.5 + 0.5 * sin(2.0 * PI * 4.5 * t + 1.3)).coerceIn(0.05, 1.0)
                    val bgAF0 = 218.0 + 9.0 * sin(2.0 * PI * 0.9 * t + 0.5)
                    val bgASig = harmonicVoice(t, bgAF0, harmonics = 5, rolloff = 0.74) * 0.21 * bgAEnv

                    // Overlapping Background Speaker B (~166 Hz tenor voice, intermittent burst)
                    val burstGate = if (sin(2.0 * PI * 0.25 * t) > -0.25) 1.0 else 0.15
                    val bgBEnv = (0.5 + 0.5 * sin(2.0 * PI * 3.2 * t + 2.4)).coerceIn(0.05, 1.0) * burstGate
                    val bgBF0 = 166.0 + 6.0 * sin(2.0 * PI * 0.6 * t + 1.2)
                    val bgBSig = harmonicVoice(t, bgBF0, harmonics = 5, rolloff = 0.75) * 0.15 * bgBEnv

                    // Ambient crowd babble / espresso murmur (-21 dB)
                    val babble = (rng.nextFloat() * 2f - 1f) * 0.045

                    val mixed = (fgSig + bgASig + bgBSig + babble).coerceIn(-0.98, 0.98)
                    hop[i] = (mixed * 32767.0).roundToInt().toShort()
                    sampleCounter++
                }

                onHopGenerated(hop.copyOf())

                // Emit realistic incremental foreground words synced to the audio stream
                phraseTick++
                if (phraseTick % 18 == 0) {
                    val wordCount = (phraseTick / 18).coerceAtMost(activeWords.size)
                    val text = activeWords.take(wordCount).joinToString(" ")
                    val isFinal = wordCount >= activeWords.size
                    onSimulatedForegroundPhrase(text, isFinal)
                    if (isFinal) {
                        phraseTick = 0
                        foregroundPhraseIdx = (foregroundPhraseIdx + 1) % foregroundScript.size
                        activeWords = foregroundScript[foregroundPhraseIdx].split(" ")
                    }
                }

                val elapsedMs = (System.nanoTime() - loopStartNs) / 1_000_000L
                val sleepMs = (hopMs - elapsedMs).coerceAtLeast(1L)
                delay(sleepMs)
            }
        }
    }

    fun nextSimulatedBackgroundBatch(): List<SimulatedBatchUtterance> {
        val batch = backgroundBatches[backgroundBatchIdx % backgroundBatches.size]
        backgroundBatchIdx++
        return batch
    }

    fun stop() {
        simJob?.cancel()
        simJob = null
    }

    private fun harmonicVoice(
        t: Double,
        f0: Double,
        harmonics: Int,
        rolloff: Double
    ): Double {
        var sum = 0.0
        var amp = 1.0
        for (h in 1..harmonics) {
            val freq = f0 * h
            // Gentle vocal tract formant emphasis near 550 Hz & 1650 Hz
            val formantBoost = 1.0 + 0.35 / (1.0 + abs(freq - 580.0) / 180.0)
            sum += amp * formantBoost * sin(2.0 * PI * freq * t)
            amp *= rolloff
        }
        return sum / 2.2
    }
}
