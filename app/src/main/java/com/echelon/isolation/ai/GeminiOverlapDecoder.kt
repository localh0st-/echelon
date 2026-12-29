package com.echelon.isolation.ai

import android.util.Base64
import com.echelon.isolation.dsp.SeparatedSpeakerCluster
import com.echelon.isolation.model.DecodedSpan
import com.echelon.isolation.model.OverlapSeverity
import com.echelon.isolation.pipeline.SpeakerProfileSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
import java.util.concurrent.TimeUnit

@Serializable
data class GeminiBatchResponse(
    val ambientSummary: String = "",
    val backgroundSong: GeminiSongLookupDto? = null,
    val utterances: List<GeminiUtteranceDto> = emptyList()
)

@Serializable
data class GeminiUtteranceDto(
    val speakerId: String,
    val speakerDescriptor: String = "",
    val role: String = "BACKGROUND",
    val startOffsetMs: Long = 0L,
    val endOffsetMs: Long = 0L,
    val transcript: String = "",
    val detectedLanguage: String = "",
    val translatedText: String = "",
    val conversationConfidence: Float = 0.72f,
    val overallConfidence: Float = 0.5f,
    val acousticClarity: Float = 0.6f,
    val overlapSeverity: String = "MODERATE",
    val spans: List<DecodedSpan> = emptyList()
)

data class KeyVerificationResult(
    val isValid: Boolean,
    val recommendedModel: String?,
    val availableModels: List<String>,
    val message: String
)

sealed class GeminiDecodeResult {
    data class Success(
        val modelUsed: String,
        val response: GeminiBatchResponse
    ) : GeminiDecodeResult()

    data class Failure(
        val reason: String,
        val isAuthError: Boolean = false,
        val isBillingOrQuotaExhausted: Boolean = false
    ) : GeminiDecodeResult()
}

class GeminiOverlapDecoder(
    private val apiUsageTracker: ApiUsageTracker? = null,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(28, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()
) {
    @Volatile
    private var cachedAutoModel: String? = null

    suspend fun verifyKeyAndDiscoverModels(apiKey: String): KeyVerificationResult =
        withContext(Dispatchers.IO) {
            val trimmed = apiKey.trim()
            if (trimmed.isBlank()) {
                return@withContext KeyVerificationResult(
                    isValid = false,
                    recommendedModel = null,
                    availableModels = emptyList(),
                    message = "Enter a Gemini API key first."
                )
            }

            val request = Request.Builder()
                .url("$BASE_URL/models")
                .header("x-goog-api-key", trimmed)
                .get()
                .build()

            try {
                client.newCall(request).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    apiUsageTracker?.recordCall(
                        modelId = "models.list",
                        purpose = "Key Verify",
                        httpCode = resp.code,
                        rawResponseBody = null
                    )
                    if (!resp.isSuccessful) {
                        val msg = if (resp.code == 401 || resp.code == 403) {
                            "API key rejected (HTTP ${resp.code}). Verify key permissions in Google AI Studio."
                        } else {
                            "Model discovery failed (HTTP ${resp.code})."
                        }
                        return@withContext KeyVerificationResult(false, null, emptyList(), msg)
                    }

                    val discovered = parseDiscoveredModels(body)
                    val recommended = DEFAULT_CANDIDATE_MODELS.firstOrNull { cand ->
                        discovered.any { it.equals(cand, ignoreCase = true) }
                    } ?: discovered.firstOrNull()

                    if (recommended != null) {
                        cachedAutoModel = recommended
                    }

                    KeyVerificationResult(
                        isValid = true,
                        recommendedModel = recommended,
                        availableModels = discovered,
                        message = if (recommended != null) {
                            "Key verified • Using $recommended"
                        } else {
                            "Key verified (${discovered.size} models)"
                        }
                    )
                }
            } catch (t: Throwable) {
                apiUsageTracker?.recordCall(
                    modelId = "models.list",
                    purpose = "Key Verify",
                    httpCode = 0,
                    errorDetail = t.message
                )
                KeyVerificationResult(
                    isValid = false,
                    recommendedModel = null,
                    availableModels = emptyList(),
                    message = "Network error: ${t.message ?: "unable to reach Gemini API"}"
                )
            }
        }

    suspend fun decodeBatch(
        apiKey: String,
        preferredModel: String,
        batchWavBytes: ByteArray,
        activeSpeakers: List<SpeakerProfileSnapshot>,
        clusters: List<SeparatedSpeakerCluster>,
        nanoDraftHints: Map<String, String>,
        recentForegroundText: String,
        enableTranslation: Boolean = false,
        targetLanguageCode: String = "en",
        enableSongLookup: Boolean = false,
        overallOverlapRatio: Float = 0f
    ): GeminiDecodeResult = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isBlank()) {
            return@withContext GeminiDecodeResult.Failure("No Gemini API key configured")
        }

        val candidates = resolveCandidateModels(preferredModel)
        val audioBase64 = Base64.encodeToString(batchWavBytes, Base64.NO_WRAP)
        val contextPrompt = buildContextPrompt(
            activeSpeakers = activeSpeakers,
            clusters = clusters,
            nanoDraftHints = nanoDraftHints,
            recentForegroundText = recentForegroundText,
            enableTranslation = enableTranslation,
            targetLanguageCode = targetLanguageCode,
            enableSongLookup = enableSongLookup,
            overallOverlapRatio = overallOverlapRatio
        )
        val requestJson = buildGenerateContentPayload(
            audioBase64 = audioBase64,
            textPrompt = contextPrompt,
            enableTranslation = enableTranslation,
            targetLanguageCode = targetLanguageCode,
            enableSongLookup = enableSongLookup
        )
        val mediaType = "application/json; charset=utf-8".toMediaType()

        var lastError = "Unable to decode audio batch"
        var billingOrDailyExhausted = false
        val triedModels = mutableSetOf<String>()

        suspend fun tryModel(modelId: String, hasFreeTierFallbackRemaining: Boolean): GeminiDecodeResult? {
            if (!triedModels.add(modelId)) return null
            val url = "$BASE_URL/models/$modelId:generateContent"
            val request = Request.Builder()
                .url(url)
                .header("x-goog-api-key", trimmedKey)
                .post(requestJson.toRequestBody(mediaType))
                .build()

            try {
                client.newCall(request).execute().use { resp ->
                    val rawBody = resp.body?.string().orEmpty()
                    val retryAfterSec = resp.header("Retry-After")?.trim()?.toIntOrNull()
                    val classification = apiUsageTracker?.recordCall(
                        modelId = modelId,
                        purpose = "Overlap Batch",
                        httpCode = resp.code,
                        rawResponseBody = rawBody,
                        retryAfterSec = retryAfterSec,
                        hasFreeTierFallbackRemaining = hasFreeTierFallbackRemaining
                    ) ?: QuotaErrorClassification.NONE

                    when {
                        resp.isSuccessful -> {
                            val parsed = extractBatchResponseFromApiBody(rawBody)
                            if (parsed != null) {
                                if (preferredModel == "auto") {
                                    cachedAutoModel = modelId
                                }
                                return GeminiDecodeResult.Success(modelId, parsed)
                            } else {
                                lastError = "Gemini returned unparseable JSON payload"
                            }
                        }
                        classification == QuotaErrorClassification.BILLING_QUOTA_EXHAUSTED -> {
                            billingOrDailyExhausted = true
                            val detail = ApiUsageTracker.extractApiErrorMessage(rawBody)
                            lastError = if (!detail.isNullOrBlank()) {
                                "Billing quota hit: ${detail.take(90)}"
                            } else {
                                "API key billing quota exhausted (HTTP ${resp.code})"
                            }
                            return GeminiDecodeResult.Failure(lastError, isAuthError = false, isBillingOrQuotaExhausted = true)
                        }
                        classification == QuotaErrorClassification.DAILY_QUOTA_EXHAUSTED -> {
                            billingOrDailyExhausted = true
                            lastError = "Daily API quota exhausted (HTTP 429) — using on-device mode"
                            return GeminiDecodeResult.Failure(lastError, isAuthError = false, isBillingOrQuotaExhausted = true)
                        }
                        resp.code == 404 -> {
                            lastError = "Model $modelId unavailable (HTTP 404)"
                        }
                        resp.code == 429 -> {
                            lastError = "Rate limit reached on $modelId (HTTP 429) — falling back"
                        }
                        resp.code == 401 || resp.code == 403 -> {
                            lastError = "Access denied on $modelId (HTTP ${resp.code})"
                        }
                        else -> {
                            lastError = "Gemini HTTP ${resp.code}"
                        }
                    }
                }
            } catch (t: Throwable) {
                apiUsageTracker?.recordCall(
                    modelId = modelId,
                    purpose = "Overlap Batch",
                    httpCode = 0,
                    errorDetail = t.message
                )
                lastError = "Network error: ${t.message ?: "request failed"}"
            }
            return null
        }

        for (i in candidates.indices) {
            val modelId = candidates[i]
            val hasFreeFallback = candidates.drop(i + 1).any { next ->
                val lower = next.lowercase()
                lower.contains("hydrogen") || lower.contains("flash")
            }
            tryModel(modelId, hasFreeTierFallbackRemaining = hasFreeFallback)?.let { return@withContext it }
            if (billingOrDailyExhausted) break
        }

        // Dynamic /v1beta/models discovery fallback if hardcoded IDs were not found (skip if billing/quota hit)
        if (!billingOrDailyExhausted) {
            val discovery = verifyKeyAndDiscoverModels(trimmedKey)
            if (discovery.isValid) {
                val extra = discovery.availableModels.take(3)
                for (j in extra.indices) {
                    tryModel(extra[j], hasFreeTierFallbackRemaining = j < extra.lastIndex)
                        ?.let { return@withContext it }
                    if (billingOrDailyExhausted) break
                }
            }
        }

        GeminiDecodeResult.Failure(lastError, isBillingOrQuotaExhausted = billingOrDailyExhausted)
    }

    private fun resolveCandidateModels(preferredModel: String): List<String> {
        if (preferredModel != "auto" && preferredModel.isNotBlank()) {
            return (listOf(preferredModel.trim()) + DEFAULT_CANDIDATE_MODELS).distinct()
        }
        val cached = cachedAutoModel
        return if (cached != null) {
            (listOf(cached) + DEFAULT_CANDIDATE_MODELS).distinct()
        } else {
            DEFAULT_CANDIDATE_MODELS
        }
    }

    private fun buildContextPrompt(
        activeSpeakers: List<SpeakerProfileSnapshot>,
        clusters: List<SeparatedSpeakerCluster>,
        nanoDraftHints: Map<String, String>,
        recentForegroundText: String,
        enableTranslation: Boolean,
        targetLanguageCode: String,
        enableSongLookup: Boolean,
        overallOverlapRatio: Float
    ): String {
        val payload = buildJsonObject {
            put("overallOverlapRatio", overallOverlapRatio)
            put("recentForegroundContext", recentForegroundText.takeLast(240))
            put("translationEnabled", enableTranslation)
            put("targetLanguageCode", targetLanguageCode)
            put("identifyBackgroundSong", enableSongLookup)
            put("trackedSpeakers", buildJsonArray {
                activeSpeakers.forEach { spk ->
                    add(buildJsonObject {
                        put("speakerId", spk.speakerId)
                        put("label", spk.displayLabel)
                        put("topicHint", spk.topicHint)
                        put("meanPitchHz", spk.meanPitchHz.toInt())
                        put("previousTailTranscript", spk.tailTranscript.takeLast(140))
                    })
                }
            })
            put("onDeviceDspClusters", buildJsonArray {
                clusters.forEach { c ->
                    add(buildJsonObject {
                        put("clusterId", c.localClusterId)
                        put("meanPitchHz", c.meanPitchHz.toInt())
                        put("snrDb", c.snrDb)
                        put("overlapRatio", c.overlapRatio)
                        put("acousticClarity", c.acousticClarity)
                        put("startOffsetMs", c.startOffsetMs)
                        put("endOffsetMs", c.endOffsetMs)
                        val draft = nanoDraftHints[c.localClusterId]
                        if (!draft.isNullOrBlank()) {
                            put("onDeviceNanoStemDraft", draft)
                        }
                    })
                }
            })
        }
        return "Analyze this clean single-microphone WAV clip with simultaneous or alternating overlapping speakers. " +
            "Transcribe EVERY audible voice accurately verbatim — do not drop quieter overlapping speech or merge speakers:\n$payload"
    }

    private fun buildGenerateContentPayload(
        audioBase64: String,
        textPrompt: String,
        enableTranslation: Boolean,
        targetLanguageCode: String,
        enableSongLookup: Boolean
    ): String {
        val targetLangName = PixelTranslationEngine.languageDisplayName(targetLanguageCode)
        val translationRule = if (enableTranslation) {
            "6. Set `detectedLanguage` to the ISO 639-1 code (e.g. `en`, `es`, `fr`, `ja`, `zh`). Whenever `detectedLanguage` differs from `$targetLanguageCode` ($targetLangName), populate `translatedText` with a natural $targetLangName translation; otherwise leave `translatedText` empty."
        } else {
            "6. Set `detectedLanguage` to the ISO 639-1 code and leave `translatedText` empty."
        }
        val songRule = if (enableSongLookup) {
            "7. If a recognizable background song/music track is audible, populate `backgroundSong` (`songDetected=true`, `title`, `artist`, `confidence`, `estimatedPositionSec`); otherwise set `songDetected=false`."
        } else {
            "7. Skip song identification and always set `backgroundSong.songDetected=false`."
        }

        val root = buildJsonObject {
            put("systemInstruction", buildJsonObject {
                put("parts", buildJsonArray {
                    add(buildJsonObject {
                        put(
                            "text",
                            """
                            You are an expert multi-speaker overlapping speech-to-text transcriber and acoustic scene analyzer.
                            The input is a clean, unmodified single-microphone audio clip that may contain multiple simultaneous overlapping voices.
                            Primary goal: MAXIMUM VERBATIM TRANSCRIPTION RECALL across ALL simultaneous speakers.
                            Rules:
                            1. Listen carefully underneath louder voices during overlapping segments (especially where `overallOverlapRatio` or `onDeviceDspClusters` indicate simultaneous speech). Transcribe EVERY distinct intelligible speaker into their own separate utterance object (`FOREGROUND` for the dominant speaker, `BACKGROUND` for every other simultaneous or alternating speaker). NEVER skip quieter overlapping voices or merge two people's words into one transcript.
                            2. Reuse existing `speakerId` values from `trackedSpeakers` whenever pitch, timbre, and topic match; otherwise create `SPK_1`, `SPK_2`, etc.
                            3. Provide a concise, non-spatial `speakerDescriptor` based ONLY on vocal register and topic (e.g., "Alto Voice • Travel Plans" or "Baritone Voice • Coffee Order"). NEVER guess physical locations or directions like "Booth Left", "By the Door", or distances in meters because this is a single-microphone mono recording.
                            4. Transcribe each speaker's exact words verbatim in their spoken language, including short interjections or overlapping phrases. Do NOT repeat words already present at the end of `previousTailTranscript` across the overlap boundary.
                            5. Score TWO distinct confidences honestly (0.0-1.0):
                               - `conversationConfidence`: How confident you are that this is a real, coherent, properly isolated speaker turn (not merged speakers or noise).
                               - `overallConfidence`: Word-level transcription accuracy for what was said.
                               Break each utterance into word/phrase `spans` where `isAiDecoded = true` marks words you contextually inferred through heavy overlap rather than heard cleanly.
                            $translationRule
                            $songRule
                            """.trimIndent()
                        )
                    })
                })
            })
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
                            put("text", textPrompt)
                        })
                    })
                })
            })
            put("generationConfig", buildJsonObject {
                put("temperature", 0.15)
                put("responseMimeType", "application/json")
                put("responseSchema", buildResponseSchema())
            })
        }
        return root.toString()
    }

    private fun buildResponseSchema(): JsonObject = buildJsonObject {
        put("type", "OBJECT")
        put("properties", buildJsonObject {
            put("ambientSummary", buildJsonObject { put("type", "STRING") })
            put("backgroundSong", buildJsonObject {
                put("type", "OBJECT")
                put("properties", buildJsonObject {
                    put("songDetected", buildJsonObject { put("type", "BOOLEAN") })
                    put("title", buildJsonObject { put("type", "STRING") })
                    put("artist", buildJsonObject { put("type", "STRING") })
                    put("confidence", buildJsonObject { put("type", "NUMBER") })
                    put("estimatedPositionSec", buildJsonObject { put("type", "NUMBER") })
                })
            })
            put("utterances", buildJsonObject {
                put("type", "ARRAY")
                put("items", buildJsonObject {
                    put("type", "OBJECT")
                    put("properties", buildJsonObject {
                        put("speakerId", buildJsonObject { put("type", "STRING") })
                        put("speakerDescriptor", buildJsonObject { put("type", "STRING") })
                        put("role", buildJsonObject {
                            put("type", "STRING")
                            put("enum", JsonArray(listOf(JsonPrimitive("FOREGROUND"), JsonPrimitive("BACKGROUND"))))
                        })
                        put("startOffsetMs", buildJsonObject { put("type", "INTEGER") })
                        put("endOffsetMs", buildJsonObject { put("type", "INTEGER") })
                        put("transcript", buildJsonObject { put("type", "STRING") })
                        put("detectedLanguage", buildJsonObject { put("type", "STRING") })
                        put("translatedText", buildJsonObject { put("type", "STRING") })
                        put("conversationConfidence", buildJsonObject { put("type", "NUMBER") })
                        put("overallConfidence", buildJsonObject { put("type", "NUMBER") })
                        put("acousticClarity", buildJsonObject { put("type", "NUMBER") })
                        put("overlapSeverity", buildJsonObject {
                            put("type", "STRING")
                            put("enum", JsonArray(listOf("NONE", "LOW", "MODERATE", "SEVERE").map { JsonPrimitive(it) }))
                        })
                        put("spans", buildJsonObject {
                            put("type", "ARRAY")
                            put("items", buildJsonObject {
                                put("type", "OBJECT")
                                put("properties", buildJsonObject {
                                    put("text", buildJsonObject { put("type", "STRING") })
                                    put("confidence", buildJsonObject { put("type", "NUMBER") })
                                    put("isAiDecoded", buildJsonObject { put("type", "BOOLEAN") })
                                })
                                put("required", JsonArray(listOf("text", "confidence", "isAiDecoded").map { JsonPrimitive(it) }))
                            })
                        })
                    })
                    put(
                        "required",
                        JsonArray(
                            listOf("speakerId", "role", "transcript", "conversationConfidence", "overallConfidence", "overlapSeverity")
                                .map { JsonPrimitive(it) }
                        )
                    )
                })
            })
        })
        put("required", JsonArray(listOf(JsonPrimitive("utterances"))))
    }

    companion object {
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        val DEFAULT_CANDIDATE_MODELS = listOf(
            "gemini-4-hydrogen",
            "gemini-3.8-flash",
            "gemini-4-neon",
            "gemini-4-carbon",
            "gemini-3.6-flash",
            "gemini-3.5-flash-lite",
            "gemini-2.5-flash"
        )

        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }

        fun parseDiscoveredModels(rawBody: String): List<String> {
            return runCatching {
                val root = json.parseToJsonElement(rawBody).jsonObject
                val models = root["models"]?.jsonArray ?: return@runCatching emptyList()
                models.mapNotNull { elem ->
                    val obj = elem.jsonObject
                    val fullName = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val shortName = fullName.removePrefix("models/")
                    val methods = obj["supportedGenerationMethods"]?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                        ?: emptyList()
                    val supportsGenerate = "generateContent" in methods
                    val isMultimodalGemini = shortName.contains("gemini", ignoreCase = true) &&
                        !shortName.contains("tts", ignoreCase = true) &&
                        !shortName.contains("embedding", ignoreCase = true) &&
                        !shortName.contains("imagen", ignoreCase = true) &&
                        !shortName.contains("veo", ignoreCase = true)
                    if (supportsGenerate && isMultimodalGemini) shortName else null
                }
            }.getOrDefault(emptyList())
        }

        fun extractBatchResponseFromApiBody(apiBody: String): GeminiBatchResponse? {
            return runCatching {
                val root = json.parseToJsonElement(apiBody).jsonObject
                val candidates = root["candidates"]?.jsonArray ?: return@runCatching null
                val first = candidates.firstOrNull()?.jsonObject ?: return@runCatching null
                val parts = first["content"]?.jsonObject?.get("parts")?.jsonArray ?: return@runCatching null
                val text = parts.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                    .joinToString("\n")
                parseGeminiBatchJson(text)
            }.getOrNull()
        }

        fun parseGeminiBatchJson(rawText: String): GeminiBatchResponse? {
            val trimmed = rawText.trim()
            if (trimmed.isEmpty()) return null
            val cleaned = trimmed
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            return runCatching {
                json.decodeFromString(GeminiBatchResponse.serializer(), cleaned)
            }.getOrNull()
        }

        fun calibrateConfidence(
            geminiConfidence: Float,
            clusterAcousticClarity: Float
        ): Float {
            val g = geminiConfidence.coerceIn(0f, 1f)
            val a = clusterAcousticClarity.coerceIn(0f, 1f)
            return (0.75f * g + 0.25f * a).coerceIn(0.05f, 0.99f)
        }

        fun parseOverlapSeverity(raw: String, fallback: OverlapSeverity): OverlapSeverity {
            return runCatching {
                OverlapSeverity.valueOf(raw.trim().uppercase())
            }.getOrDefault(fallback)
        }

        fun deduplicateOverlapPrefix(
            previousTail: String,
            newTranscript: String
        ): String {
            val cleanNew = newTranscript.trim()
            if (cleanNew.isEmpty() || previousTail.isBlank()) return cleanNew

            val prevWords = previousTail.trim().split(Regex("\\s+"))
            val newWords = cleanNew.split(Regex("\\s+"))
            val maxK = minOf(prevWords.size, newWords.size, 10)

            for (k in maxK downTo 2) {
                val tailSlice = prevWords.takeLast(k).map { normalizeToken(it) }
                val headSlice = newWords.take(k).map { normalizeToken(it) }
                if (tailSlice == headSlice) {
                    val remainder = newWords.drop(k).joinToString(" ").trim()
                    return remainder
                }
            }
            return cleanNew
        }

        private fun normalizeToken(token: String): String {
            return token.lowercase().replace(Regex("[^a-z0-9']"), "")
        }
    }
}
