package com.echelon.isolation.ai

import android.content.Context
import android.icu.util.ULocale
import android.os.Build
import android.view.translation.TranslationContext
import android.view.translation.TranslationManager
import android.view.translation.TranslationRequest
import android.view.translation.TranslationRequestValue
import android.view.translation.TranslationResponse
import android.view.translation.TranslationSpec
import android.view.translation.Translator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class TranslationResult(
    val detectedLanguage: String,
    val translatedText: String?
)

/**
 * On-Device Pixel Live Translate (Android 12+ TranslationManager) + Cloud Gemini fallback.
 * Zero extra native .so libraries -> preserves 16 KB page alignment and compact APK size.
 */
class PixelTranslationEngine(
    private val context: Context,
    private val apiUsageTracker: ApiUsageTracker? = null,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
) {
    private val executor = Executors.newSingleThreadExecutor()

    suspend fun translateIfNeeded(
        text: String,
        detectedLanguageHint: String?,
        targetLanguageCode: String,
        apiKey: String,
        preferredModel: String
    ): TranslationResult {
        val clean = text.trim()
        if (clean.isEmpty()) return TranslationResult(targetLanguageCode, null)

        val sourceLang = detectedLanguageHint?.lowercase()?.takeIf { it.isNotBlank() }
            ?: detectLanguageHeuristic(clean)

        if (sourceLang.equals(targetLanguageCode, ignoreCase = true)) {
            return TranslationResult(sourceLang, null)
        }

        // Tier 1: Pixel native on-device TranslationManager (API 31+, zero network latency)
        val onDevice = translateWithAndroidManager(clean, sourceLang, targetLanguageCode)
        if (!onDevice.isNullOrBlank() && !onDevice.equals(clean, ignoreCase = true)) {
            return TranslationResult(sourceLang, onDevice)
        }

        // Tier 2: Gemini Flash text translation fallback if API key is available
        if (apiKey.isNotBlank()) {
            val cloud = translateWithGeminiText(clean, sourceLang, targetLanguageCode, apiKey, preferredModel)
            if (!cloud.isNullOrBlank() && !cloud.equals(clean, ignoreCase = true)) {
                return TranslationResult(sourceLang, cloud)
            }
        }

        return TranslationResult(sourceLang, null)
    }

    private suspend fun translateWithAndroidManager(
        text: String,
        sourceLang: String,
        targetLang: String
    ): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val manager = runCatching {
            context.getSystemService(TranslationManager::class.java)
        }.getOrNull() ?: return null

        return withTimeoutOrNull(2_500L) {
            val translatorDeferred = CompletableDeferred<Translator?>()
            val translationContext = TranslationContext.Builder(
                TranslationSpec(ULocale(sourceLang), TranslationSpec.DATA_FORMAT_TEXT),
                TranslationSpec(ULocale(targetLang), TranslationSpec.DATA_FORMAT_TEXT)
            ).build()

            runCatching {
                manager.createOnDeviceTranslator(translationContext, executor) { translator ->
                    translatorDeferred.complete(translator)
                }
            }.onFailure { translatorDeferred.complete(null) }

            val translator = translatorDeferred.await() ?: return@withTimeoutOrNull null
            try {
                val respDeferred = CompletableDeferred<String?>()
                val req = TranslationRequest.Builder()
                    .setTranslationRequestValues(listOf(TranslationRequestValue.forText(text)))
                    .build()

                runCatching {
                    translator.translate(req, null, executor) { response ->
                        val translated = runCatching {
                            if (response.translationStatus == TranslationResponse.TRANSLATION_STATUS_SUCCESS &&
                                response.translationResponseValues.size() > 0
                            ) {
                                response.translationResponseValues.get(0)?.text?.toString()?.trim()
                            } else {
                                null
                            }
                        }.getOrNull()
                        if (!respDeferred.isCompleted) {
                            respDeferred.complete(translated)
                        }
                    }
                }.onFailure {
                    if (!respDeferred.isCompleted) respDeferred.complete(null)
                }
                respDeferred.await()
            } finally {
                runCatching { translator.destroy() }
            }
        }
    }

    private suspend fun translateWithGeminiText(
        text: String,
        sourceLang: String,
        targetLang: String,
        apiKey: String,
        preferredModel: String
    ): String? = withContext(Dispatchers.IO) {
        val modelId = if (preferredModel == "auto" || preferredModel.isBlank()) {
            GeminiOverlapDecoder.DEFAULT_CANDIDATE_MODELS.first()
        } else {
            preferredModel
        }
        val targetName = languageDisplayName(targetLang)
        val body = buildJsonObject {
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", buildJsonArray {
                        add(buildJsonObject {
                            put(
                                "text",
                                "Translate this spoken snippet from $sourceLang into natural $targetName. " +
                                    "Return ONLY the translated text without quotes or commentary:\n$text"
                            )
                        })
                    })
                })
            })
            put("generationConfig", buildJsonObject {
                put("temperature", 0.1)
            })
        }.toString()

        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent")
            .header("x-goog-api-key", apiKey.trim())
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        runCatching {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val retryAfterSec = resp.header("Retry-After")?.trim()?.toIntOrNull()
                apiUsageTracker?.recordCall(
                    modelId = modelId,
                    purpose = "Translation",
                    httpCode = resp.code,
                    rawResponseBody = raw,
                    retryAfterSec = retryAfterSec
                )
                if (!resp.isSuccessful) return@use null
                val root = json.parseToJsonElement(raw).jsonObject
                root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("content")?.jsonObject
                    ?.get("parts")?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("text")?.jsonPrimitive?.contentOrNull?.trim()
            }
        }.onFailure { t ->
            apiUsageTracker?.recordCall(
                modelId = modelId,
                purpose = "Translation",
                httpCode = 0,
                errorDetail = t.message
            )
        }.getOrNull()
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        val SUPPORTED_TARGET_LANGUAGES: List<Pair<String, String>> = listOf(
            "en" to "English",
            "es" to "Spanish",
            "fr" to "French",
            "de" to "German",
            "ja" to "Japanese",
            "ko" to "Korean",
            "zh" to "Chinese",
            "pt" to "Portuguese"
        )

        fun languageDisplayName(code: String): String {
            return SUPPORTED_TARGET_LANGUAGES
                .firstOrNull { it.first.equals(code, ignoreCase = true) }
                ?.second ?: code.uppercase()
        }

        /**
         * Fast script & function-word language detector for on-device routing.
         */
        fun detectLanguageHeuristic(text: String): String {
            for (ch in text) {
                val cp = ch.code
                when {
                    cp in 0x3040..0x30FF -> return "ja" // Hiragana / Katakana
                    cp in 0xAC00..0xD7AF -> return "ko" // Hangul
                    cp in 0x4E00..0x9FFF -> return "zh" // CJK Ideographs
                    cp in 0x0600..0x06FF -> return "ar" // Arabic
                    cp in 0x0400..0x04FF -> return "ru" // Cyrillic
                    cp in 0x0900..0x097F -> return "hi" // Devanagari
                }
            }

            val lower = " ${text.lowercase()} "
            val spanishMarkers = listOf(" nuestro ", " puerta ", " antes ", " pero ", " porque ", " donde ", " está ", " para ", " gracias ", " vuelo ", " cuatro ", " salir ")
            if (spanishMarkers.count { lower.contains(it) } >= 2 || lower.contains("¿") || lower.contains("ñ")) {
                return "es"
            }

            val frenchMarkers = listOf(" bonjour ", " merci ", " avec ", " pour ", " nous ", " vous ", " dans ", " est ", " très ", " c'est ")
            if (frenchMarkers.count { lower.contains(it) } >= 2) {
                return "fr"
            }

            val germanMarkers = listOf(" und ", " nicht ", " ich ", " wir ", " das ", " bitte ", " danke ", " sehr ", " ist ")
            if (germanMarkers.count { lower.contains(it) } >= 2 || lower.contains("ß")) {
                return "de"
            }

            return "en"
        }
    }
}
