package com.echelon.isolation.ai

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.echelon.isolation.audio.AudioPreviewDecoder
import com.echelon.isolation.dsp.AncFallbackCanceller
import com.echelon.isolation.dsp.InverseWaveCanceller
import com.echelon.isolation.dsp.WavEncoder
import com.echelon.isolation.model.InverseWaveMode
import com.echelon.isolation.model.SongMatchInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

@Serializable
data class GeminiSongLookupDto(
    val songDetected: Boolean = false,
    val title: String = "",
    val artist: String = "",
    val confidence: Float = 0f,
    val estimatedPositionSec: Float = 0f
)

data class PostHocCancellationOutcome(
    val cleanedPcm: ShortArray,
    val modeUsed: InverseWaveMode,
    val cancellationDb: Float,
    val isPhaseLocked: Boolean,
    val alignedOffsetSec: Float,
    val statusDetail: String
)

/**
 * Song Lookup, Public Reference Preview Fetcher, and After-the-Fact (Post-Hoc)
 * Inverse-Wave + ANC Fallback Cancellation Engine.
 *
 * 1. Identifies background songs via Gemini multimodal audio analysis (or built-in simulator track).
 * 2. Fetches clean 30s studio reference previews from the public iTunes Search catalog (no extra API key).
 * 3. Performs after-the-fact (post-hoc) track alignment and two-pass NLMS inverse-wave subtraction
 *    on buffered raw single-mic audio BEFORE multi-speaker separation & transcription.
 * 4. Automatically falls back to ANC-style blind delayed-reference NLMS cancellation whenever
 *    song lookup fails or phase alignment does not lock.
 */
class SongLookupAndReferenceEngine(
    private val context: Context,
    private val apiUsageTracker: ApiUsageTracker? = null,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
) {
    private val refsDir = File(context.cacheDir, "song_refs").apply { mkdirs() }
    private val cachedReferences = LinkedHashMap<String, ShortArray>()

    @Volatile
    private var activeSongInfo: SongMatchInfo? = null

    @Volatile
    private var activeReferencePcm: ShortArray? = null

    fun getActiveSongInfo(): SongMatchInfo? = activeSongInfo

    fun getActiveReferencePcm(): ShortArray? = activeReferencePcm

    fun registerReferencePcm(info: SongMatchInfo, referencePcm: ShortArray) {
        activeSongInfo = info.copy(isReferenceLoaded = true)
        activeReferencePcm = referencePcm
        cachedReferences["${info.title.lowercase()}|${info.artist.lowercase()}"] = referencePcm
    }

    fun clearActiveSong() {
        activeSongInfo = null
        activeReferencePcm = null
    }

    /**
     * Identifies any background song playing in [samplePcm] using Gemini multimodal audio
     * and resolves a clean studio reference preview track from the public iTunes catalog.
     */
    suspend fun identifyAndFetchReference(
        samplePcm: ShortArray,
        apiKey: String,
        preferredModel: String,
        sampleRate: Int = 16000
    ): SongMatchInfo? = withContext(Dispatchers.IO) {
        if (apiKey.isBlank() || samplePcm.size < sampleRate) return@withContext null

        val wavBytes = WavEncoder.encodeToBytes(samplePcm, sampleRate = sampleRate, channels = 1)
        val detected = queryGeminiForSong(wavBytes, apiKey, preferredModel)
            ?: return@withContext null

        if (!detected.songDetected || detected.title.isBlank() || detected.confidence < 0.45f) {
            return@withContext null
        }

        resolveCatalogPreviewAndLoad(
            title = detected.title,
            artist = detected.artist,
            matchConfidence = detected.confidence,
            estimatedOffsetSec = detected.estimatedPositionSec,
            matchSource = "Gemini Audio ID"
        )
    }

    /**
     * Resolves a song title/artist via the free public iTunes Search API, downloads the 30s
     * preview audio, decodes it to 16 kHz mono PCM, and caches it for inverse-wave alignment.
     */
    suspend fun resolveCatalogPreviewAndLoad(
        title: String,
        artist: String,
        matchConfidence: Float,
        estimatedOffsetSec: Float = 0f,
        matchSource: String = "Gemini + Catalog"
    ): SongMatchInfo? = withContext(Dispatchers.IO) {
        val cacheKey = "${title.lowercase().trim()}|${artist.lowercase().trim()}"
        val cached = cachedReferences[cacheKey]
        if (cached != null && cached.isNotEmpty()) {
            val info = SongMatchInfo(
                title = title,
                artist = artist,
                matchConfidence = matchConfidence,
                matchSource = matchSource,
                isReferenceLoaded = true,
                estimatedOffsetSec = estimatedOffsetSec
            )
            activeSongInfo = info
            activeReferencePcm = cached
            return@withContext info
        }

        val catalogEntry = searchItunesCatalog(title, artist)
        val previewUrl = catalogEntry?.previewUrl
        if (previewUrl.isNullOrBlank()) {
            val partialInfo = SongMatchInfo(
                title = catalogEntry?.title ?: title,
                artist = catalogEntry?.artist ?: artist,
                album = catalogEntry?.album.orEmpty(),
                previewUrl = null,
                matchConfidence = matchConfidence,
                matchSource = matchSource,
                isReferenceLoaded = false,
                estimatedOffsetSec = estimatedOffsetSec
            )
            activeSongInfo = partialInfo
            activeReferencePcm = null
            return@withContext partialInfo
        }

        val refFile = File(refsDir, "ref_${cacheKey.hashCode()}.m4a")
        val downloaded = downloadFile(previewUrl, refFile)
        val decodedPcm = if (downloaded) {
            AudioPreviewDecoder.decodeToMono16kPcm(refFile, targetSampleRate = 16000, maxDurationSec = 30)
        } else {
            null
        }

        val info = SongMatchInfo(
            title = catalogEntry.title,
            artist = catalogEntry.artist,
            album = catalogEntry.album,
            previewUrl = previewUrl,
            matchConfidence = matchConfidence,
            matchSource = matchSource,
            isReferenceLoaded = decodedPcm != null && decodedPcm.isNotEmpty(),
            estimatedOffsetSec = estimatedOffsetSec
        )
        activeSongInfo = info
        if (decodedPcm != null && decodedPcm.isNotEmpty()) {
            activeReferencePcm = decodedPcm
            cachedReferences[cacheKey] = decodedPcm
        } else {
            activeReferencePcm = null
        }
        info
    }

    /**
     * Post-hoc (after-the-fact) inverse-wave batch cleaning:
     * 1. If a clean reference track is loaded, searches for the exact sample phase lag in
     *    the buffered batch and runs a TWO-PASS adaptive NLMS room-impulse inverse wave
     *    subtraction (pass 1 converges room echo/EQ weights; pass 2 cleanly cancels the
     *    entire batch from sample 0!).
     * 2. If song lookup failed, no preview is loaded, or alignment fails to lock, falls back
     *    to ANC-style blind delayed-reference NLMS cancellation (two-pass ALE) when enabled.
     */
    fun applyPostHocCancellation(
        rawBatchPcm: ShortArray,
        sampleRate: Int = 16000,
        enableSongReference: Boolean = true,
        enableAncFallback: Boolean = true
    ): PostHocCancellationOutcome {
        val ref = if (enableSongReference) activeReferencePcm else null
        if (ref != null && ref.size >= rawBatchPcm.size && rawBatchPcm.size >= 1024) {
            val canceller = InverseWaveCanceller(numTaps = 64, stepSize = 0.28f)
            canceller.loadReferenceTrack(ref)
            val alignment = canceller.alignToMicBuffer(rawBatchPcm, minLockCorrelation = 0.18f)
            if (alignment.isLocked) {
                // Two-pass post-hoc NLMS: pass 1 converges room impulse response; pass 2 subtracts cleanly from sample 0
                canceller.setPhaseLockedCursor(alignment.bestLagSamples)
                canceller.processHop(rawBatchPcm)

                canceller.setPhaseLockedCursor(alignment.bestLagSamples)
                val secondPass = canceller.processHop(rawBatchPcm)

                val offsetSec = alignment.bestLagSamples.toFloat() / sampleRate.toFloat()
                activeSongInfo = activeSongInfo?.copy(
                    isPhaseLocked = true,
                    estimatedOffsetSec = offsetSec
                )
                return PostHocCancellationOutcome(
                    cleanedPcm = secondPass.cleanedPcm,
                    modeUsed = InverseWaveMode.MATCHED_SONG_REFERENCE,
                    cancellationDb = secondPass.cancellationDb,
                    isPhaseLocked = true,
                    alignedOffsetSec = offsetSec,
                    statusDetail = "Post-hoc locked @ ${String.format("%.1f", offsetSec)}s • -${
                        String.format("%.1f", secondPass.cancellationDb)
                    } dB music removed"
                )
            }
        }

        // Failed song match or alignment miss -> engage ANC-style blind anti-phase ONLY if continuous bed exists
        if (enableAncFallback && rawBatchPcm.size >= 512) {
            if (!AncFallbackCanceller.hasContinuousBackgroundBed(rawBatchPcm, sampleRate)) {
                return PostHocCancellationOutcome(
                    cleanedPcm = rawBatchPcm.copyOf(),
                    modeUsed = InverseWaveMode.OFF,
                    cancellationDb = 0f,
                    isPhaseLocked = false,
                    alignedOffsetSec = 0f,
                    statusDetail = "Clean speech floor — ANC standby (no continuous music bed)"
                )
            }
            val anc = AncFallbackCanceller()
            // Warm up predictor weights on first pass, then subtract cleanly across the batch
            anc.processHop(rawBatchPcm, aggressiveness = 0.92f)
            val secondPass = anc.processHop(rawBatchPcm, aggressiveness = 0.96f)
            val reason = if (activeSongInfo == null) {
                "No song match"
            } else if (activeReferencePcm == null) {
                "No catalog preview"
            } else {
                "Phase unlocked"
            }
            return PostHocCancellationOutcome(
                cleanedPcm = secondPass.cleanedPcm,
                modeUsed = InverseWaveMode.ANC_BLIND_FALLBACK,
                cancellationDb = secondPass.suppressionDb,
                isPhaseLocked = false,
                alignedOffsetSec = 0f,
                statusDetail = "$reason • ANC anti-phase active (-${
                    String.format("%.1f", secondPass.suppressionDb)
                } dB)"
            )
        }

        return PostHocCancellationOutcome(
            cleanedPcm = rawBatchPcm.copyOf(),
            modeUsed = InverseWaveMode.OFF,
            cancellationDb = 0f,
            isPhaseLocked = false,
            alignedOffsetSec = 0f,
            statusDetail = "Inverse wave inactive"
        )
    }

    private fun queryGeminiForSong(
        wavBytes: ByteArray,
        apiKey: String,
        preferredModel: String
    ): GeminiSongLookupDto? {
        val modelId = if (preferredModel == "auto" || preferredModel.isBlank()) {
            GeminiOverlapDecoder.DEFAULT_CANDIDATE_MODELS.first()
        } else {
            preferredModel
        }
        val audioBase64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val payload = buildJsonObject {
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", buildJsonArray {
                        add(buildJsonObject {
                            put("inlineData", buildJsonObject {
                                put("mimeType", "audio/wav")
                                put("data", audioBase64)
                            })
                        })
                        add(buildJsonObject {
                            put(
                                "text",
                                "Identify any background song or music track playing in this crowded room audio clip. " +
                                    "If no recognizable song is playing, set songDetected=false."
                            )
                        })
                    })
                })
            })
            put("generationConfig", buildJsonObject {
                put("temperature", 0.1)
                put("responseMimeType", "application/json")
                put("responseSchema", buildJsonObject {
                    put("type", "OBJECT")
                    put("properties", buildJsonObject {
                        put("songDetected", buildJsonObject { put("type", "BOOLEAN") })
                        put("title", buildJsonObject { put("type", "STRING") })
                        put("artist", buildJsonObject { put("type", "STRING") })
                        put("confidence", buildJsonObject { put("type", "NUMBER") })
                        put("estimatedPositionSec", buildJsonObject { put("type", "NUMBER") })
                    })
                    put("required", JsonArray(listOf(JsonPrimitive("songDetected"))))
                })
            })
        }.toString()

        val candidates = (listOf(modelId) + GeminiOverlapDecoder.DEFAULT_CANDIDATE_MODELS).distinct()
        val mediaType = "application/json; charset=utf-8".toMediaType()
        for (i in candidates.indices) {
            val cand = candidates[i]
            val hasFreeFallback = candidates.drop(i + 1).any { next ->
                val lower = next.lowercase()
                lower.contains("hydrogen") || lower.contains("flash")
            }
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/$cand:generateContent")
                .header("x-goog-api-key", apiKey.trim())
                .post(payload.toRequestBody(mediaType))
                .build()
            var shouldStopLoop = false
            val parsed = runCatching {
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    val retryAfterSec = resp.header("Retry-After")?.trim()?.toIntOrNull()
                    val classification = apiUsageTracker?.recordCall(
                        modelId = cand,
                        purpose = "Song ID",
                        httpCode = resp.code,
                        rawResponseBody = body,
                        retryAfterSec = retryAfterSec,
                        hasFreeTierFallbackRemaining = hasFreeFallback
                    ) ?: QuotaErrorClassification.NONE
                    if (classification == QuotaErrorClassification.BILLING_QUOTA_EXHAUSTED ||
                        classification == QuotaErrorClassification.DAILY_QUOTA_EXHAUSTED
                    ) {
                        shouldStopLoop = true
                    }
                    if (!resp.isSuccessful) return@use null
                    parseSongLookupApiBody(body)
                }
            }.onFailure { t ->
                apiUsageTracker?.recordCall(
                    modelId = cand,
                    purpose = "Song ID",
                    httpCode = 0,
                    errorDetail = t.message
                )
            }.getOrNull()
            if (parsed != null) return parsed
            if (shouldStopLoop) return null
        }
        return null
    }

    private fun searchItunesCatalog(title: String, artist: String): CatalogTrackResult? {
        val term = Uri.encode("$title $artist".trim())
        val url = "https://itunes.apple.com/search?term=$term&media=music&entity=song&limit=3"
        val req = Request.Builder().url(url).get().build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                parseItunesSearchJson(resp.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    private fun downloadFile(url: String, dest: File): Boolean {
        val req = Request.Builder().url(url).get().build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val bytes = resp.body?.bytes() ?: return@use false
                dest.parentFile?.mkdirs()
                dest.writeBytes(bytes)
                true
            }
        }.getOrDefault(false)
    }

    data class CatalogTrackResult(
        val title: String,
        val artist: String,
        val album: String,
        val previewUrl: String?
    )

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }

        fun parseSongLookupApiBody(apiBody: String): GeminiSongLookupDto? {
            return runCatching {
                val root = json.parseToJsonElement(apiBody).jsonObject
                val text = root["candidates"]?.jsonArray
                    ?.firstOrNull()?.jsonObject
                    ?.get("content")?.jsonObject
                    ?.get("parts")?.jsonArray
                    ?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                    ?.joinToString("\n")
                    ?.trim()
                    ?.removePrefix("```json")
                    ?.removePrefix("```")
                    ?.removeSuffix("```")
                    ?.trim()
                    ?: return@runCatching null
                json.decodeFromString(GeminiSongLookupDto.serializer(), text)
            }.getOrNull()
        }

        fun parseItunesSearchJson(rawBody: String): CatalogTrackResult? {
            return runCatching {
                val root = json.parseToJsonElement(rawBody).jsonObject
                val first = root["results"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?: return@runCatching null
                val track = first["trackName"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val artist = first["artistName"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val album = first["collectionName"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val preview = first["previewUrl"]?.jsonPrimitive?.contentOrNull
                if (track.isBlank()) return@runCatching null
                CatalogTrackResult(track, artist, album, preview)
            }.getOrNull()
        }
    }
}
