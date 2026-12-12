package com.echelon.isolation.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SongLookupAndTranslationTest {

    @Test
    fun `itunes catalog json parser extracts track metadata and preview url`() {
        val raw = """
            {
              "resultCount": 1,
              "results": [
                {
                  "trackName": "Midnight City",
                  "artistName": "M83",
                  "collectionName": "Hurry Up, We're Dreaming",
                  "previewUrl": "https://audio-ssl.itunes.apple.com/example.m4a"
                }
              ]
            }
        """.trimIndent()

        val parsed = SongLookupAndReferenceEngine.parseItunesSearchJson(raw)
        assertNotNull(parsed)
        assertEquals("Midnight City", parsed!!.title)
        assertEquals("M83", parsed.artist)
        assertEquals("https://audio-ssl.itunes.apple.com/example.m4a", parsed.previewUrl)
    }

    @Test
    fun `gemini batch response parses backgroundSong and multilingual translation fields`() {
        val apiBody = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      {
                        "text": "{\"ambientSummary\":\"Café with music\",\"backgroundSong\":{\"songDetected\":true,\"title\":\"Dreams\",\"artist\":\"Fleetwood Mac\",\"confidence\":0.91,\"estimatedPositionSec\":42.5},\"utterances\":[{\"speakerId\":\"SPK_1\",\"speakerDescriptor\":\"Alto Voice • Travel Plans\",\"role\":\"BACKGROUND\",\"startOffsetMs\":0,\"endOffsetMs\":2400,\"transcript\":\"Nuestro vuelo cambió a la puerta B14\",\"detectedLanguage\":\"es\",\"translatedText\":\"Our flight changed to gate B14\",\"conversationConfidence\":0.92,\"overallConfidence\":0.84,\"acousticClarity\":0.71,\"overlapSeverity\":\"MODERATE\",\"spans\":[{\"text\":\"Nuestro vuelo cambió\",\"confidence\":0.90,\"isAiDecoded\":false},{\"text\":\"a la puerta B14\",\"confidence\":0.68,\"isAiDecoded\":true}]}]}"
                      }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val parsed = GeminiOverlapDecoder.extractBatchResponseFromApiBody(apiBody)
        assertNotNull(parsed)
        assertTrue(parsed!!.backgroundSong?.songDetected == true)
        assertEquals("Dreams", parsed.backgroundSong?.title)
        val utt = parsed.utterances.first()
        assertEquals("es", utt.detectedLanguage)
        assertEquals("Our flight changed to gate B14", utt.translatedText)
        assertEquals(0.92f, utt.conversationConfidence ?: 0f, 0.001f)
    }

    @Test
    fun `language heuristic identifies spanish french german japanese korean and english`() {
        assertEquals("es", PixelTranslationEngine.detectLanguageHeuristic("Nuestro vuelo de Denver cambió a la puerta B14 antes de las cuatro"))
        assertEquals("fr", PixelTranslationEngine.detectLanguageHeuristic("Bonjour merci avec nous dans le café"))
        assertEquals("de", PixelTranslationEngine.detectLanguageHeuristic("Danke bitte wir sind nicht hier und das ist gut"))
        assertEquals("ja", PixelTranslationEngine.detectLanguageHeuristic("こんにちは、駅はどこですか"))
        assertEquals("ko", PixelTranslationEngine.detectLanguageHeuristic("안녕하세요 커피 두 잔 주세요"))
        assertEquals("en", PixelTranslationEngine.detectLanguageHeuristic("Let's grab a quieter booth near the window"))
    }
}
