package com.echelon.isolation.ai

import com.echelon.isolation.model.AppSettings
import com.echelon.isolation.model.QuotaState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiUsageTrackerTest {

    @Test
    fun `cloudAiEnabled is disabled by default to prevent accidental API calls`() {
        val defaults = AppSettings(geminiApiKey = "AIzaTestKey123")
        assertFalse(defaults.cloudAiEnabled)
        assertFalse(defaults.isCloudApiActive)

        val tracker = ApiUsageTracker(context = null)
        val gate = tracker.checkQuotaGate(defaults)
        assertFalse(gate.allowed)
    }

    @Test
    fun `parses usageMetadata and computes Gemini 4 Hydrogen Neon Carbon costs`() {
        val body = """
            {
              "candidates": [],
              "usageMetadata": {
                "promptTokenCount": 1000,
                "candidatesTokenCount": 200,
                "thoughtsTokenCount": 50,
                "totalTokenCount": 1250
              }
            }
        """.trimIndent()

        val parsed = ApiUsageTracker.parseUsageMetadata(body)
        assertNotNull(parsed)
        assertEquals(1000L, parsed!!.promptTokens)
        assertEquals(250L, parsed.candidateTokens)
        assertEquals(1250L, parsed.totalTokens)

        val hydrogenCost = ApiUsageTracker.estimateCostUsd("gemini-4-hydrogen", 1_000_000L, 1_000_000L)
        val neonCost = ApiUsageTracker.estimateCostUsd("gemini-4-neon", 1_000_000L, 1_000_000L)
        val carbonCost = ApiUsageTracker.estimateCostUsd("gemini-4-carbon", 1_000_000L, 1_000_000L)
        assertEquals(9.0, hydrogenCost, 0.001)
        assertEquals(18.0, neonCost, 0.001)
        assertEquals(24.0, carbonCost, 0.001)
    }

    @Test
    fun `enforces RPM and Daily Request quotas and falls back cleanly`() {
        var nowMs = 1_700_000_000_000L
        val tracker = ApiUsageTracker(context = null, clockMs = { nowMs })
        val settings = AppSettings(
            geminiApiKey = "AIzaTestKey123",
            cloudAiEnabled = true,
            apiMaxRpm = 2,
            apiDailyRequestLimit = 3,
            apiDailyBudgetUsd = 0f
        )

        assertTrue(tracker.checkQuotaGate(settings).allowed)
        tracker.recordCall("gemini-4-hydrogen", "Overlap Batch", 200)
        tracker.recordCall("gemini-4-hydrogen", "Overlap Batch", 200)

        // 2 calls in <60s hits RPM=2 cap
        val rpmGate = tracker.checkQuotaGate(settings)
        assertFalse(rpmGate.allowed)
        assertEquals(QuotaState.THROTTLED_RPM, rpmGate.state)

        // Advance >60s -> RPM clears, 3rd call allowed
        nowMs += 65_000L
        assertTrue(tracker.checkQuotaGate(settings).allowed)
        tracker.recordCall("gemini-4-hydrogen", "Overlap Batch", 200)

        // 3 calls hits daily cap of 3
        val dailyGate = tracker.checkQuotaGate(settings)
        assertFalse(dailyGate.allowed)
        assertEquals(QuotaState.DAILY_CAP_REACHED, dailyGate.state)
    }

    @Test
    fun `distinguishes temporary 429 cooldown from paid-model fallback and billing quota exhaustion`() {
        var nowMs = 1_700_000_000_000L
        val tracker = ApiUsageTracker(context = null, clockMs = { nowMs })
        val settings = AppSettings(
            geminiApiKey = "AIzaTestKey123",
            cloudAiEnabled = true,
            apiMaxRpm = 0,
            apiDailyRequestLimit = 0,
            apiDailyBudgetUsd = 0f
        )

        // 1. Paid-only Neon on Free key with free fallback remaining -> MODEL_TIER_RESTRICTED (does NOT latch billing lock)
        val tierClass = tracker.recordCall(
            modelId = "gemini-4-neon",
            purpose = "Overlap Batch",
            httpCode = 429,
            rawResponseBody = """{"error":{"code":429,"message":"Quota exceeded for metric free_tier_requests, limit: 0"}}""",
            hasFreeTierFallbackRemaining = true
        )
        assertEquals(QuotaErrorClassification.MODEL_TIER_RESTRICTED, tierClass)
        assertFalse(tracker.usage.value.isBillingQuotaExhausted)

        // 2. Temporary RPM 429 with Retry-After -> triggers cooldown and recovers after time elapses
        val rpmClass = tracker.recordCall(
            modelId = "gemini-4-hydrogen",
            purpose = "Overlap Batch",
            httpCode = 429,
            rawResponseBody = """{"error":{"code":429,"message":"Resource exhausted: GenerateRequestsPerMinutePerProject"}}""",
            retryAfterSec = 20,
            hasFreeTierFallbackRemaining = false
        )
        assertEquals(QuotaErrorClassification.TEMPORARY_RATE_LIMIT, rpmClass)
        val cooldownGate = tracker.checkQuotaGate(settings)
        assertFalse(cooldownGate.allowed)
        assertEquals(QuotaState.COOLDOWN_429, cooldownGate.state)

        nowMs += 25_000L
        assertTrue(tracker.checkQuotaGate(settings).allowed)

        // 3. Billing quota exhaustion ("exceeded your current quota, please check your plan and billing") -> latches BILLING_EXHAUSTED
        val billingClass = tracker.recordCall(
            modelId = "gemini-4-hydrogen",
            purpose = "Overlap Batch",
            httpCode = 429,
            rawResponseBody = """{"error":{"code":429,"message":"You exceeded your current quota, please check your plan and billing details."}}""",
            hasFreeTierFallbackRemaining = false
        )
        assertEquals(QuotaErrorClassification.BILLING_QUOTA_EXHAUSTED, billingClass)
        val billingGate = tracker.checkQuotaGate(settings)
        assertFalse(billingGate.allowed)
        assertEquals(QuotaState.BILLING_EXHAUSTED, billingGate.state)
        assertTrue(tracker.usage.value.isBillingQuotaExhausted)

        // Clearing quota locks allows retrying after user fixes billing or swaps keys
        tracker.clearQuotaLocks()
        assertFalse(tracker.usage.value.isBillingQuotaExhausted)
        assertTrue(tracker.checkQuotaGate(settings).allowed)
    }
}
