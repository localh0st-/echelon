package com.echelon.isolation.audio

import com.echelon.isolation.model.DecodedSpan
import com.echelon.isolation.model.OverlapSeverity
import com.echelon.isolation.model.SongMatchInfo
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
    val signalLevelLabel: String,
    val conversationConfidence: Float,
    val spans: List<DecodedSpan>,
    val overlapSeverity: OverlapSeverity,
    val detectedLanguage: String = "en",
    val translatedTextEn: String? = null
)

class CrowdedRoomSimulator(
    private val sampleRate: Int = 16000,
    private val hopSize: Int = 256
) {
    private var simJob: Job? = null
    private var sampleCounter: Long = 0L
    private var foregroundPhraseIdx = 0
    private var backgroundBatchIdx = 0

    // Pre-synthesized 20-second clean venue music reference track (112 BPM café lo-fi chords + bass)
    private val venueMusicReferencePcm: ShortArray by lazy {
        synthesizeVenueMusicTrack(durationSec = 20, sampleRate = sampleRate)
    }

    private val foregroundScript = listOf(
        "Hey, thanks for meeting up—did you want to review the project schedule before lunch?",
        "Yeah, the venue music and crowd are loud right here, let's focus on our timeline.",
        "Also did Maya send over the design slides for Thursday's product review yet?",
        "Perfect, let's walk through the launch milestones together."
    )

    private val backgroundBatches = listOf(
        listOf(
            SimulatedBatchUtterance(
                speakerId = "SIM_BG_A",
                speakerLabel = "Voice Group A • Alto (Spanish)",
                topicHint = "Flight & gate change",
                pitchHz = 218f,
                signalLevelLabel = "Mid-level • +7 dB",
                conversationConfidence = 0.89f,
                overlapSeverity = OverlapSeverity.MODERATE,
                detectedLanguage = "es",
                translatedTextEn = "Our flight from Denver moved to gate B14 so we should leave before four.",
                spans = listOf(
                    DecodedSpan("Nuestro vuelo de Denver cambió", 0.91f, false),
                    DecodedSpan("a la puerta B14", 0.64f, true),
                    DecodedSpan("así que salgamos antes de las cuatro.", 0.87f, false)
                )
            ),
            SimulatedBatchUtterance(
                speakerId = "SIM_BG_B",
                speakerLabel = "Voice Group B • Tenor",
                topicHint = "Coffee order & receipt",
                pitchHz = 166f,
                signalLevelLabel = "Faint • +2 dB",
                conversationConfidence = 0.74f,
                overlapSeverity = OverlapSeverity.SEVERE,
                detectedLanguage = "en",
                spans = listOf(
                    DecodedSpan("Can I get two", 0.84f, false),
                    DecodedSpan("iced oat lattes", 0.54f, true),
                    DecodedSpan("and a warm croissant", 0.61f, true),
                    DecodedSpan("for pickup?", 0.86f, false)
                )
            )
        ),
        listOf(
            SimulatedBatchUtterance(
                speakerId = "SIM_BG_A",
                speakerLabel = "Voice Group A • Alto (Spanish)",
                topicHint = "Flight & gate change",
                pitchHz = 221f,
                signalLevelLabel = "Mid-level • +8 dB",
                conversationConfidence = 0.92f,
                overlapSeverity = OverlapSeverity.LOW,
                detectedLanguage = "es",
                translatedTextEn = "Did you already download the boarding pass in the airline app?",
                spans = listOf(
                    DecodedSpan("¿Ya descargaste", 0.93f, false),
                    DecodedSpan("el pase de abordar", 0.88f, false),
                    DecodedSpan("en la aplicación?", 0.76f, true)
                )
            ),
            SimulatedBatchUtterance(
                speakerId = "SIM_BG_C",
                speakerLabel = "Voice Group C • Baritone (French)",
                topicHint = "Weekend hike meetup",
                pitchHz = 124f,
                signalLevelLabel = "Faint • +3 dB",
                conversationConfidence = 0.68f,
                overlapSeverity = OverlapSeverity.SEVERE,
                detectedLanguage = "fr",
                translatedTextEn = "Parking fills up around seven thirty so let's carpool early tomorrow.",
                spans = listOf(
                    DecodedSpan("Le parking est plein", 0.79f, false),
                    DecodedSpan("vers sept heures trente", 0.52f, true),
                    DecodedSpan("alors faisons du covoiturage demain.", 0.81f, false)
                )
            )
        ),
        listOf(
            SimulatedBatchUtterance(
                speakerId = "SIM_BG_B",
                speakerLabel = "Voice Group B • Tenor",
                topicHint = "Coffee order & receipt",
                pitchHz = 169f,
                signalLevelLabel = "Mid-level • +5 dB",
                conversationConfidence = 0.81f,
                overlapSeverity = OverlapSeverity.MODERATE,
                detectedLanguage = "en",
                spans = listOf(
                    DecodedSpan("Thanks, I left the", 0.89f, false),
                    DecodedSpan("receipt by the sugar station", 0.67f, true),
                    DecodedSpan("if you need to expense it.", 0.90f, false)
                )
            ),
            SimulatedBatchUtterance(
                speakerId = "SIM_BG_A",
                speakerLabel = "Voice Group A • Alto (Spanish)",
                topicHint = "Flight & gate change",
                pitchHz = 216f,
                signalLevelLabel = "Mid-level • +7 dB",
                conversationConfidence = 0.91f,
                overlapSeverity = OverlapSeverity.MODERATE,
                detectedLanguage = "es",
                translatedTextEn = "Perfect, my suitcase is under the weight limit this time.",
                spans = listOf(
                    DecodedSpan("Perfecto, mi maleta está", 0.88f, false),
                    DecodedSpan("bajo el límite de peso", 0.63f, true),
                    DecodedSpan("esta vez.", 0.91f, false)
                )
            )
        )
    )

    fun getSimulatedSongMatchInfo(): SongMatchInfo = SongMatchInfo(
        title = "Midnight Espresso Groove",
        artist = "Echelon Café Ensemble",
        album = "Simulated Venue Reference",
        previewUrl = "local://simulated-venue-track",
        matchConfidence = 0.94f,
        matchSource = "Venue Simulator ID",
        isReferenceLoaded = true
    )

    fun getSimulatedVenueReferenceTrack(): ShortArray = venueMusicReferencePcm

    fun start(
        scope: CoroutineScope,
        includeVenueMusicProvider: () -> Boolean,
        onHopGenerated: (ShortArray) -> Unit,
        onSimulatedForegroundPhrase: (partialText: String, isFinal: Boolean) -> Unit
    ) {
        stop()
        sampleCounter = 0L
        foregroundPhraseIdx = 0
        backgroundBatchIdx = 0

        val musicRef = venueMusicReferencePcm
        val refLen = musicRef.size

        simJob = scope.launch(Dispatchers.Default) {
            val rng = Random(42)
            val hop = ShortArray(hopSize)
            val hopMs = (hopSize * 1000L) / sampleRate
            var phraseTick = 0
            var activeWords: List<String> = foregroundScript[0].split(" ")

            while (isActive) {
                val loopStartNs = System.nanoTime()
                val includeMusic = includeVenueMusicProvider()

                for (i in 0 until hopSize) {
                    val t = sampleCounter.toDouble() / sampleRate.toDouble()

                    // Foreground speaker (~136 Hz male voice, syllabic envelope ~3.8 Hz)
                    val fgEnv = (0.55 + 0.45 * sin(2.0 * PI * 3.8 * t)).coerceIn(0.08, 1.0)
                    val fgF0 = 136.0 + 7.0 * sin(2.0 * PI * 0.7 * t)
                    val fgSig = harmonicVoice(t, fgF0, harmonics = 6, rolloff = 0.72) * 0.30 * fgEnv

                    // Overlapping Background Speaker A (~218 Hz Spanish alto voice)
                    val bgAEnv = (0.5 + 0.5 * sin(2.0 * PI * 4.5 * t + 1.3)).coerceIn(0.05, 1.0)
                    val bgAF0 = 218.0 + 9.0 * sin(2.0 * PI * 0.9 * t + 0.5)
                    val bgASig = harmonicVoice(t, bgAF0, harmonics = 5, rolloff = 0.74) * 0.17 * bgAEnv

                    // Overlapping Background Speaker B (~166 Hz tenor voice)
                    val burstGate = if (sin(2.0 * PI * 0.25 * t) > -0.25) 1.0 else 0.15
                    val bgBEnv = (0.5 + 0.5 * sin(2.0 * PI * 3.2 * t + 2.4)).coerceIn(0.05, 1.0) * burstGate
                    val bgBF0 = 166.0 + 6.0 * sin(2.0 * PI * 0.6 * t + 1.2)
                    val bgBSig = harmonicVoice(t, bgBF0, harmonics = 5, rolloff = 0.75) * 0.13 * bgBEnv

                    // Loud café background music played through simulated room impulse response (3-tap echo)
                    val venueMusic = if (includeMusic) {
                        val idx0 = ((sampleCounter + 3200L) % refLen).toInt() // offset into track
                        val idx1 = (idx0 - 11 + refLen) % refLen
                        val idx2 = (idx0 - 27 + refLen) % refLen
                        val m0 = musicRef[idx0] / 32768.0
                        val m1 = musicRef[idx1] / 32768.0
                        val m2 = musicRef[idx2] / 32768.0
                        (0.32 * m0 + 0.11 * m1 - 0.06 * m2)
                    } else {
                        0.0
                    }

                    // Ambient crowd babble / espresso murmur
                    val babble = (rng.nextFloat() * 2f - 1f) * 0.032

                    val mixed = (fgSig + bgASig + bgBSig + venueMusic + babble).coerceIn(-0.98, 0.98)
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
            val formantBoost = 1.0 + 0.35 / (1.0 + abs(freq - 580.0) / 180.0)
            sum += amp * formantBoost * sin(2.0 * PI * freq * t)
            amp *= rolloff
        }
        return sum / 2.2
    }

    companion object {
        fun synthesizeVenueMusicTrack(durationSec: Int = 20, sampleRate: Int = 16000): ShortArray {
            val total = durationSec * sampleRate
            // Four-bar jazzy café chord progression (Dm9 -> G13 -> Cmaj9 -> A7alt)
            val chords = arrayOf(
                doubleArrayOf(146.83, 261.63, 329.63, 440.00),
                doubleArrayOf(196.00, 293.66, 369.99, 493.88),
                doubleArrayOf(130.81, 246.94, 293.66, 392.00),
                doubleArrayOf(110.00, 220.00, 277.18, 392.00)
            )
            return ShortArray(total) { i ->
                val t = i.toDouble() / sampleRate.toDouble()
                val bar = ((t / 2.14).toInt()) % chords.size
                val chord = chords[bar]
                val beatPhase = (t * (112.0 / 60.0)) % 1.0
                val padEnv = 0.65 + 0.35 * sin(2.0 * PI * 0.93 * t)
                val bassPulse = if (beatPhase < 0.35) 1.0 - beatPhase * 2.2 else 0.25

                var sig = 0.0
                for ((idx, freq) in chord.withIndex()) {
                    val weight = if (idx == 0) 0.36 * bassPulse else 0.18 * padEnv
                    sig += weight * sin(2.0 * PI * freq * t)
                    sig += (weight * 0.28) * sin(2.0 * PI * freq * 2.0 * t)
                }
                (sig.coerceIn(-0.95, 0.95) * 32767.0).roundToInt().toShort()
            }
        }
    }
}
