package com.echelon.isolation.ai

import com.echelon.isolation.model.OverlapSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiOverlapDecoderTest {

    @Test
    fun `parseDiscoveredModels allows Gemini 4 Hydrogen Neon Carbon and Flash multimodal models`() {
        val raw = """
            {
              "models": [
                {"name": "models/gemini-4-hydrogen", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-4-neon", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-4-carbon", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-3.8-flash", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-3.8-flash-tts", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/text-embedding-004", "supportedGenerationMethods": ["embedContent"]},
                {"name": "models/gemini-3.6-flash", "supportedGenerationMethods": ["generateContent", "countTokens"]}
              ]
            }
        """.trimIndent()

        val models = GeminiOverlapDecoder.parseDiscoveredModels(raw)
        assertEquals(
            listOf("gemini-4-hydrogen", "gemini-4-neon", "gemini-4-carbon", "gemini-3.8-flash", "gemini-3.6-flash"),
            models
        )
        assertTrue(GeminiOverlapDecoder.DEFAULT_CANDIDATE_MODELS.contains("gemini-4-hydrogen"))
        assertTrue(GeminiOverlapDecoder.DEFAULT_CANDIDATE_MODELS.contains("gemini-4-neon"))
        assertTrue(GeminiOverlapDecoder.DEFAULT_CANDIDATE_MODELS.contains("gemini-4-carbon"))
    }

    @Test
    fun `extractBatchResponseFromApiBody parses fenced JSON conversationConfidence and AI decoded spans`() {
        val apiJson = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      {
                        "text": "```json\n{\"ambientSummary\":\"2 conversations\",\"utterances\":[{\"speakerId\":\"SPK_1\",\"speakerDescriptor\":\"Alto Voice • Flight Update\",\"role\":\"BACKGROUND\",\"startOffsetMs\":200,\"endOffsetMs\":2900,\"transcript\":\"Our flight moved to gate B14\",\"conversationConfidence\":0.89,\"overallConfidence\":0.78,\"acousticClarity\":0.65,\"overlapSeverity\":\"MODERATE\",\"spans\":[{\"text\":\"Our flight moved\",\"confidence\":0.91,\"isAiDecoded\":false},{\"text\":\"to gate B14\",\"confidence\":0.58,\"isAiDecoded\":true}]}]}\n```"
                      }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val parsed = GeminiOverlapDecoder.extractBatchResponseFromApiBody(apiJson)
        assertNotNull(parsed)
        assertEquals(1, parsed!!.utterances.size)
        val utt = parsed.utterances.first()
        assertEquals("SPK_1", utt.speakerId)
        assertEquals(0.89f, utt.conversationConfidence ?: 0f, 0.001f)
        assertEquals(0.78f, utt.overallConfidence, 0.001f)
        assertEquals(2, utt.spans.size)
        assertTrue(utt.spans[1].isAiDecoded)
        assertEquals(OverlapSeverity.MODERATE, GeminiOverlapDecoder.parseOverlapSeverity(utt.overlapSeverity, OverlapSeverity.LOW))
    }

    @Test
    fun `calibrateConfidence and deduplicateOverlapPrefix work accurately`() {
        val calibrated = GeminiOverlapDecoder.calibrateConfidence(0.80f, 0.60f)
        assertEquals(0.75f, calibrated, 0.001f)
        assertEquals(0.99f, GeminiOverlapDecoder.calibrateConfidence(1.4f, 1.2f), 0.001f)

        val deduped = GeminiOverlapDecoder.deduplicateOverlapPrefix(
            previousTail = "we should leave before four",
            newTranscript = "Before four, check your boarding pass."
        )
        assertEquals("check your boarding pass.", deduped)

        assertNull(GeminiOverlapDecoder.parseGeminiBatchJson("{invalid json"))
    }
}
