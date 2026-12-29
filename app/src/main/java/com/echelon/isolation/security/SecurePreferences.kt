package com.echelon.isolation.security

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.echelon.isolation.model.AppSettings
import com.echelon.isolation.model.MicDirectionPreset
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecurePreferences(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadSettings(): AppSettings = runCatching {
        val decryptedKey = decryptApiKey(prefs.getString(KEY_API_CIPHERTEXT, null))
        val presetName = prefs.getString(KEY_MIC_DIRECTION, MicDirectionPreset.AWAY_FACING_CROWD.name)
        val preset = runCatching { MicDirectionPreset.valueOf(presetName ?: "") }
            .getOrDefault(MicDirectionPreset.AWAY_FACING_CROWD)

        val rawBudget = prefs.getFloat(KEY_API_DAILY_BUDGET, 1.00f)
        val safeBudget = if (rawBudget.isFinite()) rawBudget.coerceIn(0f, 100f) else 1.00f
        val rawMinConf = prefs.getFloat(KEY_MIN_CONFIDENCE, 0.0f)
        val safeMinConf = if (rawMinConf.isFinite()) rawMinConf.coerceIn(0f, 0.85f) else 0.0f

        AppSettings(
            geminiApiKey = decryptedKey,
            cloudAiEnabled = prefs.getBoolean(KEY_CLOUD_AI_ENABLED, false),
            geminiModel = prefs.getString(KEY_MODEL, "auto") ?: "auto",
            apiMaxRpm = prefs.getInt(KEY_API_MAX_RPM, 10).coerceIn(0, 120),
            apiDailyRequestLimit = prefs.getInt(KEY_API_DAILY_LIMIT, 250).coerceIn(0, 50_000),
            apiDailyBudgetUsd = safeBudget,
            apiAutoFallbackOnQuota = prefs.getBoolean(KEY_API_AUTO_FALLBACK, true),
            batchIntervalSec = prefs.getInt(KEY_BATCH_INTERVAL_SEC, 6).coerceIn(4, 10),
            minConfidenceFilter = safeMinConf,
            calmMode = prefs.getBoolean(KEY_CALM_MODE, true),
            liveHeadphoneSolo = prefs.getBoolean(KEY_HEADPHONE_SOLO, false),
            superActuaTrueBlack = prefs.getBoolean(KEY_TRUE_BLACK, true),
            preferUnprocessedAudio = prefs.getBoolean(KEY_UNPROCESSED_AUDIO, true),
            useGeminiNanoOnDevice = prefs.getBoolean(KEY_USE_GEMINI_NANO, true),
            micDirectionPreset = preset,
            enableSongLookupAndCancel = prefs.getBoolean(KEY_SONG_CANCEL, false),
            enableAncFallback = prefs.getBoolean(KEY_ANC_FALLBACK, false),
            enableVoicePeel = prefs.getBoolean(KEY_VOICE_PEEL, false),
            simulateVenueMusic = prefs.getBoolean(KEY_SIM_MUSIC, false),
            simulateUnmatchedSong = prefs.getBoolean(KEY_SIM_UNMATCHED, false),
            enableTranslation = prefs.getBoolean(KEY_TRANSLATION, false),
            targetLanguageCode = prefs.getString(KEY_TARGET_LANG, "en") ?: "en",
            showOriginalWithTranslation = prefs.getBoolean(KEY_SHOW_ORIGINAL, true)
        )
    }.getOrDefault(AppSettings())

    fun saveSettings(settings: AppSettings) {
        runCatching {
            val encrypted = if (settings.geminiApiKey.isBlank()) {
                null
            } else {
                encryptApiKey(settings.geminiApiKey.trim())
            }
            val safeBudget = settings.apiDailyBudgetUsd.takeIf { it.isFinite() }?.coerceIn(0f, 100f) ?: 1.00f
            val safeMinConf = settings.minConfidenceFilter.takeIf { it.isFinite() }?.coerceIn(0f, 0.85f) ?: 0.0f
            prefs.edit()
                .putString(KEY_API_CIPHERTEXT, encrypted)
                .putBoolean(KEY_CLOUD_AI_ENABLED, settings.cloudAiEnabled)
                .putString(KEY_MODEL, settings.geminiModel)
                .putInt(KEY_API_MAX_RPM, settings.apiMaxRpm.coerceIn(0, 120))
                .putInt(KEY_API_DAILY_LIMIT, settings.apiDailyRequestLimit.coerceIn(0, 50_000))
                .putFloat(KEY_API_DAILY_BUDGET, safeBudget)
                .putBoolean(KEY_API_AUTO_FALLBACK, settings.apiAutoFallbackOnQuota)
                .putInt(KEY_BATCH_INTERVAL_SEC, settings.batchIntervalSec.coerceIn(4, 10))
                .putFloat(KEY_MIN_CONFIDENCE, safeMinConf)
                .putBoolean(KEY_CALM_MODE, settings.calmMode)
                .putBoolean(KEY_HEADPHONE_SOLO, settings.liveHeadphoneSolo)
                .putBoolean(KEY_TRUE_BLACK, settings.superActuaTrueBlack)
                .putBoolean(KEY_UNPROCESSED_AUDIO, settings.preferUnprocessedAudio)
                .putBoolean(KEY_USE_GEMINI_NANO, settings.useGeminiNanoOnDevice)
                .putString(KEY_MIC_DIRECTION, settings.micDirectionPreset.name)
                .putBoolean(KEY_SONG_CANCEL, settings.enableSongLookupAndCancel)
                .putBoolean(KEY_ANC_FALLBACK, settings.enableAncFallback)
                .putBoolean(KEY_VOICE_PEEL, settings.enableVoicePeel)
                .putBoolean(KEY_SIM_MUSIC, settings.simulateVenueMusic)
                .putBoolean(KEY_SIM_UNMATCHED, settings.simulateUnmatchedSong)
                .putBoolean(KEY_TRANSLATION, settings.enableTranslation)
                .putString(KEY_TARGET_LANG, settings.targetLanguageCode)
                .putBoolean(KEY_SHOW_ORIGINAL, settings.showOriginalWithTranslation)
                .apply()
        }
    }

    private fun getOrCreateMasterKey(): SecretKey? {
        return runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return@runCatching existing

            val keyGenerator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                ANDROID_KEYSTORE
            )
            val useStrongBox = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)

            try {
                keyGenerator.init(buildKeyGenSpec(useStrongBox))
                keyGenerator.generateKey()
            } catch (_: Throwable) {
                keyGenerator.init(buildKeyGenSpec(false))
                keyGenerator.generateKey()
            }
        }.getOrNull()
    }

    private fun buildKeyGenSpec(useStrongBox: Boolean): KeyGenParameterSpec {
        val builder = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)

        if (useStrongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.setIsStrongBoxBacked(true)
        }
        return builder.build()
    }

    private fun encryptApiKey(plainText: String): String? {
        val key = getOrCreateMasterKey() ?: return null
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
            val packed = ByteBuffer.allocate(4 + iv.size + ciphertext.size)
                .putInt(iv.size)
                .put(iv)
                .put(ciphertext)
                .array()
            Base64.encodeToString(packed, Base64.NO_WRAP)
        }.getOrNull()
    }

    private fun decryptApiKey(encoded: String?): String {
        if (encoded.isNullOrBlank()) return ""
        val key = getOrCreateMasterKey() ?: return ""
        return runCatching {
            val packed = Base64.decode(encoded, Base64.NO_WRAP)
            val buffer = ByteBuffer.wrap(packed)
            val ivLen = buffer.int
            if (ivLen <= 0 || ivLen > 32) return@runCatching ""
            val iv = ByteArray(ivLen)
            buffer.get(iv)
            val ciphertext = ByteArray(buffer.remaining())
            buffer.get(ciphertext)

            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.getOrDefault("")
    }

    companion object {
        private const val PREFS_NAME = "echelon_secure_settings"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "echelon_api_key_master"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        private const val KEY_API_CIPHERTEXT = "api_key_enc"
        private const val KEY_CLOUD_AI_ENABLED = "cloud_ai_enabled"
        private const val KEY_MODEL = "gemini_model"
        private const val KEY_API_MAX_RPM = "api_max_rpm"
        private const val KEY_API_DAILY_LIMIT = "api_daily_limit"
        private const val KEY_API_DAILY_BUDGET = "api_daily_budget_usd"
        private const val KEY_API_AUTO_FALLBACK = "api_auto_fallback_quota"
        private const val KEY_BATCH_INTERVAL_SEC = "batch_interval_sec"
        private const val KEY_MIN_CONFIDENCE = "min_confidence"
        private const val KEY_CALM_MODE = "calm_mode"
        private const val KEY_HEADPHONE_SOLO = "headphone_solo"
        private const val KEY_TRUE_BLACK = "super_actua_true_black"
        private const val KEY_UNPROCESSED_AUDIO = "prefer_unprocessed_audio"
        private const val KEY_USE_GEMINI_NANO = "use_gemini_nano"
        private const val KEY_MIC_DIRECTION = "mic_direction"
        private const val KEY_SONG_CANCEL = "v06_enable_song_cancel"
        private const val KEY_ANC_FALLBACK = "v06_enable_anc_fallback"
        private const val KEY_VOICE_PEEL = "v06_enable_voice_peel"
        private const val KEY_SIM_MUSIC = "v06_simulate_venue_music"
        private const val KEY_SIM_UNMATCHED = "simulate_unmatched_song"
        private const val KEY_TRANSLATION = "v06_enable_translation"
        private const val KEY_TARGET_LANG = "target_language_code"
        private const val KEY_SHOW_ORIGINAL = "show_original_with_translation"
    }
}
