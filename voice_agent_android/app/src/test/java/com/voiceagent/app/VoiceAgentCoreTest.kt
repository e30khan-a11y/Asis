package com.voiceagent.app

import com.voiceagent.app.update.VersionComparator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VoiceAgentCoreTest {

    @Test
    fun extractJsonObject_handlesRawAndFencedAndWrappedText() {
        val raw = """{"thought":"Open settings","action":"launch_app","app_name":"settings"}"""
        val obj1 = GeminiParsers.extractJsonObject(raw)
        assertNotNull(obj1)
        assertEquals("launch_app", obj1?.getString("action"))

        val fenced = "```json\n$raw\n```"
        val obj2 = GeminiParsers.extractJsonObject(fenced)
        assertNotNull(obj2)
        assertEquals("settings", obj2?.getString("app_name"))

        val withProse = "Sure! Here is the next action:\n$raw\nHope that helps."
        val obj3 = GeminiParsers.extractJsonObject(withProse)
        assertNotNull(obj3)
        assertEquals("Open settings", obj3?.getString("thought"))
    }

    @Test
    fun pickBestFlashModel_prefersLatestAndExcludesSpecializedModels() {
        val payload = """
            {
              "models": [
                {"name": "models/gemini-2.5-flash-tts", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-3.8-live", "supportedGenerationMethods": ["bidiGenerateContent"]},
                {"name": "models/gemini-3.1-flash-lite", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-3.5-flash", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-flash-latest", "supportedGenerationMethods": ["generateContent"]}
              ]
            }
        """.trimIndent()
        assertEquals("gemini-flash-latest", GeminiParsers.pickBestFlashModel(payload))

        val payloadWithoutAlias = """
            {
              "models": [
                {"name": "models/gemini-3.1-flash-lite", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-3.5-flash-preview", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-3.5-flash", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-3.8-flash-image", "supportedGenerationMethods": ["generateContent"]}
              ]
            }
        """.trimIndent()
        assertEquals("gemini-3.1-flash-lite", GeminiParsers.pickBestFlashModel(payloadWithoutAlias))
    }

    @Test
    fun parseApiError_producesReadableMessages() {
        val err400 = GeminiParsers.parseApiError(
            400,
            """{"error":{"message":"API key not valid. Please pass a valid API key."}}"""
        )
        assertTrue(err400.contains("Invalid Gemini API Key"))

        val err404 = GeminiParsers.parseApiError(
            404,
            """{"error":{"message":"models/gemini-2.0-flash is not found"}}"""
        )
        assertTrue(err404.contains("404"))

        val err429 = GeminiParsers.parseApiError(429, "{}")
        assertTrue(err429.contains("429"))

        val err503 = GeminiParsers.parseApiError(
            503,
            """{"error":{"message":"The model is overloaded. Please try again later."}}"""
        )
        assertTrue(err503.contains("503"))
        assertTrue(err503.contains("overloaded", ignoreCase = true))

        assertTrue(GeminiParsers.shouldFallbackOnHttpCode(503))
        assertTrue(GeminiParsers.shouldFallbackOnHttpCode(404))
        assertTrue(GeminiParsers.shouldFallbackOnHttpCode(429))
        assertFalse(GeminiParsers.shouldFallbackOnHttpCode(401))
        assertFalse(GeminiParsers.shouldFallbackOnHttpCode(400))
    }

    @Test
    fun rankAvailableModels_returnsMultipleFallbackCandidates() {
        val payload = """
            {
              "models": [
                {"name": "models/gemini-2.5-flash-tts", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-3.5-flash", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-3.5-flash-lite", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-2.5-flash-lite", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-flash-latest", "supportedGenerationMethods": ["generateContent"]}
              ]
            }
        """.trimIndent()
        val ranked = GeminiParsers.rankAvailableModels(payload)
        assertEquals(4, ranked.size)
        assertTrue(ranked.first().contains("flash-lite"))
        assertTrue(ranked.contains("gemini-3.5-flash"))
        assertFalse(ranked.any { it.contains("tts") })
    }

    @Test
    fun normalizedToPixel_mapsAndClampsCorrectly() {
        assertEquals(540f, GeminiParsers.normalizedToPixel(500.0, 1080), 0.5f)
        assertEquals(2f, GeminiParsers.normalizedToPixel(-50.0, 1080), 0.01f)
        assertEquals(1078f, GeminiParsers.normalizedToPixel(1500.0, 1080), 0.01f)
    }

    @Test
    fun wavEncoder_writesValidRiffWaveHeader() {
        val pcm = ByteArray(320) { (it % 127).toByte() }
        val wav = WavEncoder.encodePcm16MonoToWav(pcm, 16000)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

        val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcm.size, bb.getInt(4))
        assertEquals(16000, bb.getInt(24))
        assertEquals(pcm.size, bb.getInt(40))
    }

    @Test
    fun versionComparator_handlesSemverProperly() {
        assertTrue(VersionComparator.isNewer("3.0.1", "3.0.0"))
        assertTrue(VersionComparator.isNewer("3.1.0", "3.0.9"))
        assertTrue(VersionComparator.isNewer("v4.0.0", "3.9.9"))
        assertFalse(VersionComparator.isNewer("3.0.0", "3.0.0"))
        assertFalse(VersionComparator.isNewer("2.9.9", "3.0.0"))
    }

    @Test
    fun wakeWordMatcher_buildsGrammarAndMatchesVariants() {
        val grammar = WakeWordMatcher.buildGrammarJson("Hey Agent")
        assertTrue(grammar.contains("hey agent"))
        assertTrue(grammar.contains("ok agent"))
        assertTrue(grammar.contains("[unk]"))

        assertTrue(WakeWordMatcher.matchesResultJson("""{"partial":"hey agent"}""", "hey agent"))
        assertTrue(WakeWordMatcher.matchesResultJson("""{"text":"ok agent"}""", "hey agent"))
        assertTrue(WakeWordMatcher.matchesResultJson("""{"partial":"hey jarvis"}""", "Hey Jarvis"))
        assertFalse(WakeWordMatcher.matchesResultJson("""{"partial":"[unk]"}""", "hey agent"))
        assertFalse(WakeWordMatcher.matchesResultJson("""{"text":""}""", "hey agent"))
    }

    @Test
    fun localCommandMatcher_matchesInstantPersianAndEnglishCommands() {
        assertEquals("home", LocalCommandMatcher.matchAction("home"))
        assertEquals("home", LocalCommandMatcher.matchAction("برو خانه"))
        assertEquals("back", LocalCommandMatcher.matchAction("برگرد!"))
        assertEquals("scroll_down", LocalCommandMatcher.matchAction("اسکرول پایین"))
        assertEquals("notifications", LocalCommandMatcher.matchAction("Notifications"))
        assertEquals(null, LocalCommandMatcher.matchAction("open whatsapp and message ali"))
    }
}
