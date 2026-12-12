package com.echelon.isolation.ai

import android.content.Context
import android.content.SharedPreferences
import com.echelon.isolation.model.ApiUsageSnapshot
import com.echelon.isolation.model.AppSettings
import com.echelon.isolation.model.QuotaState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil

data class ParsedTokenUsage(
    val promptTokens: Long,
    val candidateTokens: Long,
    val totalTokens: Long
)

enum class QuotaErrorClassification {
    NONE,
    TEMPORARY_RATE_LIMIT,
    MODEL_TIER_RESTRICTED,
    DAILY_QUOTA_EXHAUSTED,
    BILLING_QUOTA_EXHAUSTED
}

data class QuotaGateDecision(
    val allowed: Boolean,
    val state: QuotaState,
    val reason: String
)

/**
 * Thread-safe tracker & quota manager for Gemini Cloud API calls:
 * - Tracks rolling 60-second RPM, session/today requests, tokens from `usageMetadata`, and Paid-tier USD cost.
 * - Enforces configurable RPM, Daily Request (RPD), and Daily USD Budget caps.
 * - Classifies Gemini HTTP 402/403/429 error bodies to distinguish:
 *     1) Temporary per-minute rate limits -> exponential cooldown (or Retry-After), auto-recovers.
 *     2) Model-tier restriction (e.g., Neon/Carbon on Free key) -> lets caller try Free-tier fallback models.
 *     3) Server daily quota exhaustion -> latches daily cap until midnight rollover or manual reset.
 *     4) Account/Key billing quota exhaustion -> immediately latches billing lock and stops doomed retries.
 */
class ApiUsageTracker(
    context: Context? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val prefs: SharedPreferences? =
        context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val recentCallTimestamps = ArrayDeque<Long>()

    private var currentDayKey: String = formatDayKey(clockMs())
    private var todayRequests: Int = 0
    private var todayTotalTokens: Long = 0L
    private var todayEstimatedCostUsd: Double = 0.0

    private var sessionRequests: Int = 0
    private var sessionSuccesses: Int = 0
    private var sessionRateLimited: Int = 0
    private var sessionErrors: Int = 0
    private var sessionInputTokens: Long = 0L
    private var sessionOutputTokens: Long = 0L
    private var sessionEstimatedCostUsd: Double = 0.0

    private var lastModelUsed: String = ""
    private var lastCallPurpose: String = ""
    private var lastStatusText: String = "Idle"
    private var lastCallTimestampMs: Long = 0L

    private var cooldownUntilMs: Long = 0L
    private var consecutive429Count: Int = 0
    private var isBillingQuotaExhausted: Boolean = false
    private var billingQuotaMessage: String = ""
    private var isServerDailyQuotaExhausted: Boolean = false

    private val _usage = MutableStateFlow(ApiUsageSnapshot())
    val usage: StateFlow<ApiUsageSnapshot> = _usage.asStateFlow()

    init {
        synchronized(lock) {
            loadTodayFromPrefsLocked()
            emitSnapshotLocked(clockMs())
        }
    }

    /**
     * Checks whether a Cloud Gemini API call is permitted under current user quotas,
     * active 429 cooldowns, and latched billing/daily exhaustion flags.
     */
    fun checkQuotaGate(settings: AppSettings): QuotaGateDecision {
        synchronized(lock) {
            val now = clockMs()
            rolloverDayIfNeededLocked(now)
            pruneRollingWindowLocked(now)
            emitSnapshotLocked(now)

            if (!settings.cloudAiEnabled) {
                return QuotaGateDecision(false, QuotaState.OK, "Cloud API paused by user")
            }
            if (settings.geminiApiKey.isBlank()) {
                return QuotaGateDecision(false, QuotaState.OK, "No Gemini API key configured")
            }

            val snapshot = _usage.value
            val (state, detail) = snapshot.evaluateQuota(settings)
            val blocked = when (state) {
                QuotaState.BILLING_EXHAUSTED -> true
                QuotaState.DAILY_CAP_REACHED -> settings.apiAutoFallbackOnQuota || snapshot.isServerDailyQuotaExhausted
                QuotaState.BUDGET_CAP_REACHED -> settings.apiAutoFallbackOnQuota
                QuotaState.COOLDOWN_429 -> true
                QuotaState.THROTTLED_RPM -> settings.apiAutoFallbackOnQuota
                QuotaState.OK, QuotaState.APPROACHING -> false
            }
            return QuotaGateDecision(
                allowed = !blocked,
                state = state,
                reason = detail
            )
        }
    }

    /**
     * Records an HTTP call result, parses `usageMetadata`, and classifies quota/billing errors.
     * Returns the classified [QuotaErrorClassification] so callers know whether to try a
     * lighter fallback model or immediately halt the request chain.
     */
    fun recordCall(
        modelId: String,
        purpose: String,
        httpCode: Int,
        rawResponseBody: String? = null,
        retryAfterSec: Int? = null,
        errorDetail: String? = null,
        hasFreeTierFallbackRemaining: Boolean = false
    ): QuotaErrorClassification {
        synchronized(lock) {
            val now = clockMs()
            rolloverDayIfNeededLocked(now)

            sessionRequests++
            todayRequests++
            recentCallTimestamps.addLast(now)
            pruneRollingWindowLocked(now)

            val isSuccess = httpCode in 200..299
            val classification = if (isSuccess) {
                QuotaErrorClassification.NONE
            } else {
                classifyQuotaError(
                    httpCode = httpCode,
                    rawErrorBody = rawResponseBody,
                    modelId = modelId,
                    hasFreeTierFallbackRemaining = hasFreeTierFallbackRemaining
                )
            }

            when {
                isSuccess -> {
                    sessionSuccesses++
                    consecutive429Count = 0
                    cooldownUntilMs = 0L
                    isBillingQuotaExhausted = false
                    billingQuotaMessage = ""
                    isServerDailyQuotaExhausted = false
                }
                classification == QuotaErrorClassification.TEMPORARY_RATE_LIMIT || httpCode == 429 -> {
                    sessionRateLimited++
                    applyQuotaErrorActionLocked(
                        classification = classification,
                        now = now,
                        retryAfterSec = retryAfterSec,
                        rawErrorBody = rawResponseBody,
                        modelId = modelId
                    )
                }
                else -> {
                    sessionErrors++
                    applyQuotaErrorActionLocked(
                        classification = classification,
                        now = now,
                        retryAfterSec = retryAfterSec,
                        rawErrorBody = rawResponseBody,
                        modelId = modelId
                    )
                }
            }

            if (isSuccess && !rawResponseBody.isNullOrBlank()) {
                val parsed = parseUsageMetadata(rawResponseBody)
                if (parsed != null) {
                    sessionInputTokens += parsed.promptTokens
                    sessionOutputTokens += parsed.candidateTokens
                    todayTotalTokens += parsed.totalTokens

                    val deltaCost = estimateCostUsd(
                        modelId = modelId,
                        inputTokens = parsed.promptTokens,
                        outputTokens = parsed.candidateTokens
                    )
                    sessionEstimatedCostUsd += deltaCost
                    todayEstimatedCostUsd += deltaCost
                }
            }

            lastModelUsed = modelId
            lastCallPurpose = purpose
            lastCallTimestampMs = now
            lastStatusText = when {
                isSuccess -> "OK ($httpCode)"
                classification == QuotaErrorClassification.BILLING_QUOTA_EXHAUSTED ->
                    "Billing quota hit ($httpCode)"
                classification == QuotaErrorClassification.DAILY_QUOTA_EXHAUSTED ->
                    "Daily API quota hit ($httpCode)"
                classification == QuotaErrorClassification.MODEL_TIER_RESTRICTED ->
                    "Paid tier required for $modelId ($httpCode)"
                classification == QuotaErrorClassification.TEMPORARY_RATE_LIMIT ->
                    "Rate-limited (429) • cooldown"
                httpCode == 401 || httpCode == 403 -> "Key/Access denied ($httpCode)"
                httpCode == 404 -> "Model unavailable (404)"
                httpCode <= 0 -> errorDetail?.take(40) ?: "Network error"
                else -> "HTTP $httpCode"
            }

            persistTodayToPrefsLocked()
            emitSnapshotLocked(now)
            return classification
        }
    }

    private fun applyQuotaErrorActionLocked(
        classification: QuotaErrorClassification,
        now: Long,
        retryAfterSec: Int?,
        rawErrorBody: String?,
        modelId: String
    ) {
        when (classification) {
            QuotaErrorClassification.BILLING_QUOTA_EXHAUSTED -> {
                isBillingQuotaExhausted = true
                val apiMsg = extractApiErrorMessage(rawErrorBody)
                billingQuotaMessage = if (!apiMsg.isNullOrBlank()) {
                    "Billing/quota limit hit: ${apiMsg.take(110)}"
                } else {
                    "API key billing quota exhausted on $modelId — switched to on-device mode"
                }
            }
            QuotaErrorClassification.DAILY_QUOTA_EXHAUSTED -> {
                isServerDailyQuotaExhausted = true
            }
            QuotaErrorClassification.TEMPORARY_RATE_LIMIT -> {
                consecutive429Count = (consecutive429Count + 1).coerceAtMost(6)
                val backoffSec = retryAfterSec?.coerceIn(5, 300) ?: when (consecutive429Count) {
                    1 -> 15
                    2 -> 30
                    3 -> 60
                    4 -> 120
                    else -> 180
                }
                cooldownUntilMs = maxOf(cooldownUntilMs, now + backoffSec * 1000L)
            }
            QuotaErrorClassification.MODEL_TIER_RESTRICTED,
            QuotaErrorClassification.NONE -> Unit
        }
    }

    /**
     * Latches a billing quota exhaustion explicitly if an entire fallback chain ended in
     * billing/quota errors across all candidate models.
     */
    fun latchBillingQuotaExhausted(message: String) {
        synchronized(lock) {
            val now = clockMs()
            isBillingQuotaExhausted = true
            billingQuotaMessage = message.take(130)
            lastStatusText = "Billing quota hit"
            persistTodayToPrefsLocked()
            emitSnapshotLocked(now)
        }
    }

    /**
     * Clears any active HTTP 429 cooldown, billing quota lock, or server daily lock
     * (e.g., after swapping API keys, changing models, or topping up billing).
     */
    fun clearQuotaLocks() {
        synchronized(lock) {
            val now = clockMs()
            cooldownUntilMs = 0L
            consecutive429Count = 0
            isBillingQuotaExhausted = false
            billingQuotaMessage = ""
            isServerDailyQuotaExhausted = false
            if (lastStatusText.contains("quota", ignoreCase = true) ||
                lastStatusText.contains("429", ignoreCase = true)
            ) {
                lastStatusText = "Quota lock cleared"
            }
            persistTodayToPrefsLocked()
            emitSnapshotLocked(now)
        }
    }

    fun refreshRollingWindow() {
        synchronized(lock) {
            val now = clockMs()
            val prevCount = recentCallTimestamps.size
            val prevCooldown = _usage.value.cooldownRemainingSec
            val dayChanged = rolloverDayIfNeededLocked(now)
            pruneRollingWindowLocked(now)
            val newCooldown = computeCooldownRemainingSecLocked(now)
            if (dayChanged || recentCallTimestamps.size != prevCount || newCooldown != prevCooldown) {
                emitSnapshotLocked(now)
            }
        }
    }

    fun resetCounters() {
        synchronized(lock) {
            val now = clockMs()
            currentDayKey = formatDayKey(now)
            recentCallTimestamps.clear()
            sessionRequests = 0
            sessionSuccesses = 0
            sessionRateLimited = 0
            sessionErrors = 0
            sessionInputTokens = 0L
            sessionOutputTokens = 0L
            sessionEstimatedCostUsd = 0.0
            todayRequests = 0
            todayTotalTokens = 0L
            todayEstimatedCostUsd = 0.0
            cooldownUntilMs = 0L
            consecutive429Count = 0
            isBillingQuotaExhausted = false
            billingQuotaMessage = ""
            isServerDailyQuotaExhausted = false
            lastStatusText = "Counters reset"
            persistTodayToPrefsLocked()
            emitSnapshotLocked(now)
        }
    }

    private fun computeCooldownRemainingSecLocked(nowMs: Long): Int {
        val remMs = cooldownUntilMs - nowMs
        if (remMs <= 0L) {
            cooldownUntilMs = 0L
            return 0
        }
        return ceil(remMs / 1000.0).toInt().coerceAtLeast(1)
    }

    private fun pruneRollingWindowLocked(nowMs: Long) {
        val cutoff = nowMs - 60_000L
        while (recentCallTimestamps.isNotEmpty() && recentCallTimestamps.first() < cutoff) {
            recentCallTimestamps.removeFirst()
        }
    }

    private fun rolloverDayIfNeededLocked(nowMs: Long): Boolean {
        val dayKey = formatDayKey(nowMs)
        if (dayKey != currentDayKey) {
            currentDayKey = dayKey
            todayRequests = 0
            todayTotalTokens = 0L
            todayEstimatedCostUsd = 0.0
            isServerDailyQuotaExhausted = false
            persistTodayToPrefsLocked()
            return true
        }
        return false
    }

    private fun loadTodayFromPrefsLocked() {
        val p = prefs ?: return
        val savedDay = p.getString(KEY_DAY, "") ?: ""
        if (savedDay == currentDayKey) {
            todayRequests = p.getInt(KEY_TODAY_REQUESTS, 0).coerceAtLeast(0)
            todayTotalTokens = p.getLong(KEY_TODAY_TOKENS, 0L).coerceAtLeast(0L)
            todayEstimatedCostUsd = java.lang.Double.longBitsToDouble(
                p.getLong(KEY_TODAY_COST_BITS, java.lang.Double.doubleToRawLongBits(0.0))
            ).coerceAtLeast(0.0)
            isServerDailyQuotaExhausted = p.getBoolean(KEY_SERVER_DAILY_EXHAUSTED, false)
            isBillingQuotaExhausted = p.getBoolean(KEY_BILLING_EXHAUSTED, false)
            billingQuotaMessage = p.getString(KEY_BILLING_MSG, "") ?: ""
        } else {
            todayRequests = 0
            todayTotalTokens = 0L
            todayEstimatedCostUsd = 0.0
            isServerDailyQuotaExhausted = false
            isBillingQuotaExhausted = p.getBoolean(KEY_BILLING_EXHAUSTED, false)
            billingQuotaMessage = p.getString(KEY_BILLING_MSG, "") ?: ""
            persistTodayToPrefsLocked()
        }
    }

    private fun persistTodayToPrefsLocked() {
        val p = prefs ?: return
        p.edit()
            .putString(KEY_DAY, currentDayKey)
            .putInt(KEY_TODAY_REQUESTS, todayRequests)
            .putLong(KEY_TODAY_TOKENS, todayTotalTokens)
            .putLong(KEY_TODAY_COST_BITS, java.lang.Double.doubleToRawLongBits(todayEstimatedCostUsd))
            .putBoolean(KEY_SERVER_DAILY_EXHAUSTED, isServerDailyQuotaExhausted)
            .putBoolean(KEY_BILLING_EXHAUSTED, isBillingQuotaExhausted)
            .putString(KEY_BILLING_MSG, billingQuotaMessage)
            .apply()
    }

    private fun emitSnapshotLocked(nowMs: Long) {
        pruneRollingWindowLocked(nowMs)
        _usage.value = ApiUsageSnapshot(
            sessionRequests = sessionRequests,
            sessionSuccesses = sessionSuccesses,
            sessionRateLimited = sessionRateLimited,
            sessionErrors = sessionErrors,
            requestsLastMinute = recentCallTimestamps.size,
            sessionInputTokens = sessionInputTokens,
            sessionOutputTokens = sessionOutputTokens,
            sessionEstimatedCostUsd = sessionEstimatedCostUsd,
            todayRequests = todayRequests,
            todayTotalTokens = todayTotalTokens,
            todayEstimatedCostUsd = todayEstimatedCostUsd,
            lastModelUsed = lastModelUsed,
            lastCallPurpose = lastCallPurpose,
            lastStatusText = lastStatusText,
            lastCallTimestampMs = lastCallTimestampMs,
            cooldownUntilMs = cooldownUntilMs,
            cooldownRemainingSec = computeCooldownRemainingSecLocked(nowMs),
            consecutive429Count = consecutive429Count,
            isBillingQuotaExhausted = isBillingQuotaExhausted,
            billingQuotaMessage = billingQuotaMessage,
            isServerDailyQuotaExhausted = isServerDailyQuotaExhausted
        )
    }

    companion object {
        private const val PREFS_NAME = "echelon_api_usage_metrics"
        private const val KEY_DAY = "usage_day_key"
        private const val KEY_TODAY_REQUESTS = "today_requests"
        private const val KEY_TODAY_TOKENS = "today_tokens"
        private const val KEY_TODAY_COST_BITS = "today_cost_bits"
        private const val KEY_SERVER_DAILY_EXHAUSTED = "server_daily_exhausted"
        private const val KEY_BILLING_EXHAUSTED = "billing_exhausted"
        private const val KEY_BILLING_MSG = "billing_exhausted_msg"

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        private fun formatDayKey(epochMs: Long): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            return fmt.format(Date(epochMs))
        }

        fun extractApiErrorMessage(rawBody: String?): String? {
            if (rawBody.isNullOrBlank()) return null
            return runCatching {
                val root = json.parseToJsonElement(rawBody).jsonObject
                root["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull?.trim()
            }.getOrNull()
        }

        /**
         * Classifies HTTP errors from Gemini into billing exhaustion, daily quota exhaustion,
         * paid-tier model restriction, or temporary RPM/TPM rate limit.
         */
        fun classifyQuotaError(
            httpCode: Int,
            rawErrorBody: String?,
            modelId: String,
            hasFreeTierFallbackRemaining: Boolean = false
        ): QuotaErrorClassification {
            val lowerBody = (rawErrorBody ?: "").lowercase(Locale.US)
            val lowerModel = modelId.lowercase(Locale.US)
            val isPaidOnlyModel = lowerModel.contains("neon") ||
                lowerModel.contains("carbon") ||
                lowerModel.contains("argon")

            // Direct HTTP 402 Payment Required is always billing quota exhaustion
            if (httpCode == 402) {
                return QuotaErrorClassification.BILLING_QUOTA_EXHAUSTED
            }

            // Explicit account-level billing disablement / spending cap / credit exhaustion
            val hasHardBillingSignal = lowerBody.contains("billing_disabled") ||
                lowerBody.contains("billing account") ||
                lowerBody.contains("spending limit") ||
                lowerBody.contains("spending cap") ||
                lowerBody.contains("budget exceeded") ||
                lowerBody.contains("payment required") ||
                lowerBody.contains("out of credits") ||
                lowerBody.contains("account has been disabled") ||
                lowerBody.contains("check your plan and billing") ||
                lowerBody.contains("exceeded your current quota")

            // Paid-only model with limit: 0 on a Free-tier key -> let caller fall back to Hydrogen/Flash
            val hasZeroModelLimit = lowerBody.contains("limit: 0") ||
                lowerBody.contains("free_tier") ||
                lowerBody.contains("free tier")

            if (isPaidOnlyModel && hasFreeTierFallbackRemaining &&
                (httpCode == 403 || (httpCode == 429 && (hasZeroModelLimit || hasHardBillingSignal)))
            ) {
                return QuotaErrorClassification.MODEL_TIER_RESTRICTED
            }

            if (hasHardBillingSignal) {
                return QuotaErrorClassification.BILLING_QUOTA_EXHAUSTED
            }

            if (httpCode == 403 && lowerBody.contains("billing")) {
                return QuotaErrorClassification.BILLING_QUOTA_EXHAUSTED
            }

            if (httpCode == 429) {
                val isDaily = lowerBody.contains("perday") ||
                    lowerBody.contains("per_day") ||
                    lowerBody.contains("requests per day") ||
                    lowerBody.contains("daily quota") ||
                    lowerBody.contains("rpd")
                if (isDaily) {
                    return if (hasFreeTierFallbackRemaining) {
                        QuotaErrorClassification.MODEL_TIER_RESTRICTED
                    } else {
                        QuotaErrorClassification.DAILY_QUOTA_EXHAUSTED
                    }
                }
                if (hasZeroModelLimit && !hasFreeTierFallbackRemaining) {
                    return QuotaErrorClassification.BILLING_QUOTA_EXHAUSTED
                }
                return QuotaErrorClassification.TEMPORARY_RATE_LIMIT
            }

            return QuotaErrorClassification.NONE
        }

        fun parseUsageMetadata(rawBody: String): ParsedTokenUsage? {
            if (rawBody.isBlank()) return null
            return runCatching {
                val root = json.parseToJsonElement(rawBody).jsonObject
                val meta = root["usageMetadata"]?.jsonObject ?: return@runCatching null
                val prompt = meta["promptTokenCount"]?.jsonPrimitive?.longOrNull ?: 0L
                val candidates = meta["candidatesTokenCount"]?.jsonPrimitive?.longOrNull ?: 0L
                val thoughts = meta["thoughtsTokenCount"]?.jsonPrimitive?.longOrNull ?: 0L
                val total = meta["totalTokenCount"]?.jsonPrimitive?.longOrNull
                    ?: (prompt + candidates + thoughts)
                ParsedTokenUsage(
                    promptTokens = prompt.coerceAtLeast(0L),
                    candidateTokens = (candidates + thoughts).coerceAtLeast(0L),
                    totalTokens = total.coerceAtLeast(0L)
                )
            }.getOrNull()
        }

        /**
         * Estimates standard Paid-tier USD cost for a single call based on published
         * Google AI Studio pricing (per 1M tokens).
         */
        fun estimateCostUsd(modelId: String, inputTokens: Long, outputTokens: Long): Double {
            val lower = modelId.lowercase(Locale.US)
            val (inPer1M, outPer1M) = when {
                lower.contains("carbon") || lower.contains("argon") -> 4.00 to 20.00
                lower.contains("neon") -> 3.00 to 15.00
                lower.contains("hydrogen") -> 1.50 to 7.50
                lower.contains("flash-lite") -> 0.30 to 1.20
                lower.contains("flash") -> 0.75 to 3.00
                else -> 1.50 to 7.50
            }
            return (inputTokens.coerceAtLeast(0L) / 1_000_000.0) * inPer1M +
                (outputTokens.coerceAtLeast(0L) / 1_000_000.0) * outPer1M
        }

        fun formatCompactTokens(tokens: Long): String = when {
            tokens >= 1_000_000L -> String.format(Locale.US, "%.2fM", tokens / 1_000_000.0)
            tokens >= 1_000L -> String.format(Locale.US, "%.1fk", tokens / 1_000.0)
            else -> tokens.toString()
        }

        fun formatUsd(costUsd: Double): String = when {
            costUsd <= 0.0 -> "$0.00"
            costUsd < 0.01 -> String.format(Locale.US, "$%.4f", costUsd)
            else -> String.format(Locale.US, "$%.3f", costUsd)
        }
    }
}
