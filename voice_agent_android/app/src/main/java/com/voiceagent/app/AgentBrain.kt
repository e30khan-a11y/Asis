package com.voiceagent.app

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * Pure-JVM testable helpers for parsing Gemini API responses, model discovery, and coordinates.
 */
object GeminiParsers {

    /**
     * Extracts a JSONObject from model text, tolerating markdown ```json fences or leading/trailing prose.
     */
    fun extractJsonObject(rawText: String): JSONObject? {
        val cleaned = rawText.trim()
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        // Fast path
        try {
            return JSONObject(cleaned)
        } catch (_: Exception) {
        }

        // Fallback: extract first balanced {...}
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start >= 0 && end > start) {
            return try {
                JSONObject(cleaned.substring(start, end + 1))
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    /**
     * Parses a human-friendly error message from a non-2xx Gemini HTTP response.
     */
    fun parseApiError(httpCode: Int, responseBody: String): String {
        val apiMsg = try {
            JSONObject(responseBody).optJSONObject("error")?.optString("message", "").orEmpty()
        } catch (_: Exception) {
            ""
        }
        return when (httpCode) {
            400 -> if (apiMsg.contains("API key", ignoreCase = true)) {
                "Invalid Gemini API Key"
            } else {
                "API 400: ${apiMsg.ifBlank { "Bad request" }}"
            }
            401, 403 -> "API key rejected or region blocked (check API key / VPN). ${apiMsg.take(80)}"
            404 -> "Model not found (404): ${apiMsg.take(80)}"
            429 -> "Rate limit / quota exceeded (429). Wait a moment and retry."
            500, 502, 503, 504 -> "Model temporarily overloaded (HTTP $httpCode). ${apiMsg.take(80)}"
            else -> "API error HTTP $httpCode: ${apiMsg.ifBlank { responseBody.take(100) }}"
        }
    }

    fun shouldFallbackOnHttpCode(httpCode: Int): Boolean {
        return httpCode == 404 || httpCode == 429 || httpCode == 500 || httpCode == 502 || httpCode == 503 || httpCode == 504
    }

    /**
     * Returns all active general-purpose Gemini models supporting generateContent, ranked best-first
     * (stable flash & flash-lite prioritized, excluding TTS/Live/Image/Embedding-only models).
     */
    fun rankAvailableModels(listModelsJson: String): List<String> {
        val models = try {
            JSONObject(listModelsJson).optJSONArray("models")
        } catch (_: Exception) {
            null
        } ?: return emptyList()

        val candidates = mutableListOf<String>()
        for (i in 0 until models.length()) {
            val m = models.optJSONObject(i) ?: continue
            val methods = m.optJSONArray("supportedGenerationMethods") ?: continue
            var supportsGenerate = false
            for (j in 0 until methods.length()) {
                if (methods.optString(j) == "generateContent") {
                    supportsGenerate = true
                    break
                }
            }
            if (!supportsGenerate) continue

            val name = m.optString("name", "").removePrefix("models/").trim()
            if (name.isEmpty()) continue
            val lower = name.lowercase()
            if (!lower.contains("gemini")) continue
            if (lower.contains("tts") || lower.contains("live") || lower.contains("image") ||
                lower.contains("embedding") || lower.contains("audio-only") ||
                lower.contains("robotics") || lower.contains("computer-use") ||
                lower.contains("aqa") || lower.contains("vision")
            ) {
                continue
            }
            candidates.add(name)
        }

        return candidates.distinct().sortedWith(
            compareByDescending<String> { if (it.contains("flash")) 1 else 0 }
                .thenByDescending { if (it == "gemini-flash-lite-latest" || it.contains("flash-lite")) 1 else 0 }
                .thenByDescending { if (!it.contains("preview") && !it.contains("exp")) 1 else 0 }
                .thenByDescending { extractMajorMinor(it).first }
                .thenByDescending { extractMajorMinor(it).second }
                .thenBy { if (it.endsWith("-latest")) 1 else 0 }
        )
    }

    /**
     * Picks the best active general-purpose Flash model from a GET /v1beta/models JSON payload.
     */
    fun pickBestFlashModel(listModelsJson: String): String? {
        val ranked = rankAvailableModels(listModelsJson)
        return ranked.firstOrNull { it == "gemini-flash-latest" }
            ?: ranked.firstOrNull { it.contains("flash") }
            ?: ranked.firstOrNull()
    }

    private fun extractMajorMinor(modelId: String): Pair<Int, Int> {
        val match = Regex("gemini-(\\d+)(?:\\.(\\d+))?").find(modelId.lowercase())
        val major = match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val minor = match?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
        return Pair(major, minor)
    }

    /**
     * Converts normalized [0..1000] coordinates (or direct pixel coordinates) into safe screen pixels.
     */
    fun normalizedToPixel(norm: Double, screenDim: Int): Float {
        return ((norm.coerceIn(0.0, 1000.0) / 1000.0) * screenDim).toFloat()
            .coerceIn(2f, (screenDim - 2).toFloat())
    }
}

/**
 * Pure-JVM matcher for instant zero-API local commands (Persian + English).
 */
object LocalCommandMatcher {
    fun matchAction(rawCommand: String): String? {
        val cmd = rawCommand.trim().lowercase()
            .replace(Regex("[.!؟?،,]"), "")
            .replace(Regex("\\s+"), " ")
        return when (cmd) {
            "home", "go home", "هوم", "برو خانه", "صفحه اصلی", "برو صفحه اصلی" -> "home"
            "back", "go back", "برگرد", "عقب", "بک" -> "back"
            "recents", "recent apps", "برنامه های اخیر", "برنامه‌های اخیر" -> "recents"
            "notifications", "open notifications", "اعلان ها", "اعلان‌ها", "نوتیفیکیشن" -> "notifications"
            "scroll down", "برو پایین", "اسکرول پایین", "بیا پایین" -> "scroll_down"
            "scroll up", "برو بالا", "اسکرول بالا" -> "scroll_up"
            else -> null
        }
    }
}

class AgentBrain(
    private val context: Context,
    private val onStatusUpdate: (String) -> Unit,
    private val onSpeak: (String) -> Unit = {}
) {
    companion object {
        private const val TAG = "AgentBrain"
        private const val MAX_STEPS = 18
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
    }

    private val prefs = PrefsManager(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())

    fun isRunning(): Boolean = activeJob?.isActive == true

    fun cancelCurrentTask() {
        activeJob?.cancel()
        activeJob = null
        postStatus("Stopped")
    }

    private data class RawApiResult(
        val text: String? = null,
        val httpCode: Int = 0,
        val errorMessage: String? = null
    ) {
        val isSuccess: Boolean get() = text != null && errorMessage == null
    }

    @Volatile
    private var cachedAvailableModels: List<String> = emptyList()

    /**
     * Fetches available generateContent models for the saved API key (for the Model Picker dialog).
     */
    suspend fun fetchAvailableModels(): Result<List<String>> = withContext(Dispatchers.IO) {
        val apiKey = prefs.apiKey
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Save your Gemini API Key first."))
        }
        val models = discoverRankedModels(apiKey)
        if (models.isEmpty()) {
            Result.failure(IllegalStateException("Could not load models list (check API key / VPN)."))
        } else {
            cachedAvailableModels = models
            Result.success(models)
        }
    }

    /**
     * Tests the saved API key and auto-selects a healthy non-overloaded Gemini model if current hits 503/404/429.
     */
    suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        val apiKey = prefs.apiKey
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Please enter and save your Gemini API Key first."))
        }

        val testPayload = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", "Reply with ONLY the word OK"))
                    })
                })
            })
        }

        val originalModel = prefs.modelName
        val res = callGenerateContentWithFallback(apiKey, testPayload)
        res.map {
            val activeModel = prefs.modelName
            if (activeModel != originalModel) {
                "Connected! Auto-switched to $activeModel (previous was busy/unavailable)"
            } else {
                "Connected! Active model: $activeModel"
            }
        }
    }

    /**
     * Sends recorded WAV audio to Gemini to accurately transcribe Persian / English / mixed voice commands.
     */
    suspend fun transcribeAudio(wavBytes: ByteArray): Result<String> = withContext(Dispatchers.IO) {
        val apiKey = prefs.apiKey
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Gemini API Key is empty. Open Voice Agent AI to set it."))
        }

        val base64Audio = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val prompt = """
Listen carefully to the user's voice command for controlling an Android phone.
The user may speak Persian (Farsi), English, or a mix of both (Finglish / English app names in Persian sentences).
Transcribe the exact command cleanly in the language spoken.
Output ONLY a JSON object:
{"transcript": "the exact spoken command", "has_speech": true}
If there is only silence or background noise with no clear command, output:
{"transcript": "", "has_speech": false}
        """.trimIndent()

        val payload = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", prompt))
                        put(JSONObject().apply {
                            put("inlineData", JSONObject().apply {
                                put("mimeType", "audio/wav")
                                put("data", base64Audio)
                            })
                        })
                    })
                })
            })
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.0)
                put("responseMimeType", "application/json")
            })
        }

        val res = callGenerateContentWithFallback(apiKey, payload)
        res.mapCatching { text ->
            val json = GeminiParsers.extractJsonObject(text)
            val hasSpeech = json?.optBoolean("has_speech", true) ?: true
            val transcript = json?.optString("transcript", "")?.trim().orEmpty()
            if (!hasSpeech || transcript.isBlank()) {
                throw IllegalStateException("Could not hear a clear command. Try again.")
            }
            transcript
        }
    }

    /**
     * Single-shot voice execution: sends WAV audio + current screen nodes together in Step 1.
     * Cuts latency ~2x and halves Gemini API quota usage compared to transcribing in a separate call.
     */
    fun executeAudioGoal(wavBytes: ByteArray) {
        val apiKey = prefs.apiKey
        if (apiKey.isBlank()) {
            postStatus("Error: API Key is empty. Open Voice Agent AI to set it.")
            return
        }
        val service = VoiceAgentAccessibilityService.instance
        if (service == null) {
            postStatus("Error: Accessibility Service is OFF. Enable it in Settings.")
            return
        }

        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                runAgentLoop(apiKey, service, initialGoal = "", initialAudioWav = wavBytes)
            } catch (_: CancellationException) {
                postStatus("Stopped")
            } catch (e: Exception) {
                Log.e(TAG, "Audio agent loop crashed", e)
                postStatus("Error: ${e.message ?: "Unexpected failure"}")
            }
        }
    }

    fun executeGoal(userGoal: String) {
        val apiKey = prefs.apiKey
        val service = VoiceAgentAccessibilityService.instance
        if (service == null) {
            postStatus("Error: Accessibility Service is OFF. Enable it in Settings.")
            return
        }

        // Instant zero-API execution for simple navigation commands
        val instantAction = LocalCommandMatcher.matchAction(userGoal)
        if (instantAction != null) {
            val ok = when (instantAction) {
                "home" -> service.performHome()
                "back" -> service.performBack()
                "recents" -> service.performRecents()
                "notifications" -> service.openNotifications()
                "scroll_down" -> service.scroll(forward = true)
                "scroll_up" -> service.scroll(forward = false)
                else -> false
            }
            postStatus(if (ok) "Done: $instantAction" else "Error: Could not perform $instantAction")
            return
        }

        if (apiKey.isBlank()) {
            postStatus("Error: API Key is empty. Open Voice Agent AI to set it.")
            return
        }

        // Cancel any previous running task before starting a new one
        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                runAgentLoop(apiKey, service, initialGoal = userGoal, initialAudioWav = null)
            } catch (_: CancellationException) {
                postStatus("Stopped")
            } catch (e: Exception) {
                Log.e(TAG, "Agent loop crashed", e)
                postStatus("Error: ${e.message ?: "Unexpected failure"}")
            }
        }
    }

    private suspend fun runAgentLoop(
        apiKey: String,
        service: VoiceAgentAccessibilityService,
        initialGoal: String,
        initialAudioWav: ByteArray?
    ) {
        var resolvedGoal = initialGoal
        var pendingAudio = initialAudioWav
        if (resolvedGoal.isNotBlank()) {
            postStatus("Goal: $resolvedGoal")
        } else {
            postStatus("Understanding & acting...")
        }
        val stepHistory = mutableListOf<String>()

        for (step in 1..MAX_STEPS) {
            val screenDump = service.captureCurrentScreen()

            // Auto-capture screenshot when accessibility tree has almost no interactive nodes
            var autoBitmap: Bitmap? = null
            if (screenDump.interactiveCount <= 2) {
                autoBitmap = service.captureScreenshotSuspend()
            }

            if (step > 1) {
                postStatus("Step $step: Thinking...")
            }

            val decisionResult = queryGeminiDecision(
                apiKey = apiKey,
                goal = resolvedGoal,
                screenDump = screenDump,
                history = stepHistory,
                screenshot = autoBitmap,
                audioWav = pendingAudio
            )
            // Audio is only needed on the first round-trip
            pendingAudio = null
            autoBitmap?.recycle()

            if (decisionResult.isFailure) {
                val err = decisionResult.exceptionOrNull()?.message ?: "AI request failed"
                postStatus("Error: $err")
                break
            }

            val decision = decisionResult.getOrNull()
            if (decision == null) {
                postStatus("Error: AI returned unreadable response")
                break
            }

            // Capture transcript returned by single-shot audio+screen call
            if (resolvedGoal.isBlank()) {
                val heard = decision.optString("transcript", "").trim()
                if (heard.isNotEmpty()) {
                    resolvedGoal = heard
                    AgentLogStore.add("Heard: $heard")
                } else {
                    resolvedGoal = "Voice command"
                }
            }

            val thought = decision.optString("thought", "").trim()
            val action = decision.optString("action", "done").trim().lowercase()
            val reply = decision.optString("reply", "").trim()
            Log.d(TAG, "Step $step [$action]: $thought")

            if (action == "done") {
                val doneMsg = reply.ifBlank { thought.ifBlank { "Done!" } }
                postStatus("Done: $doneMsg")
                if (reply.isNotBlank()) {
                    mainHandler.post { onSpeak(reply) }
                }
                break
            }

            if (action == "speak") {
                val msg = reply.ifBlank { decision.optString("text", thought) }
                postStatus("Done: $msg")
                if (msg.isNotBlank()) {
                    mainHandler.post { onSpeak(msg) }
                }
                break
            }

            postStatus("Step $step: ${thought.ifBlank { action }}")

            val ok = executeAction(service, action, decision, screenDump, apiKey, resolvedGoal, stepHistory)
            val resultTag = if (ok) "OK" else "FAILED"
            stepHistory.add("Step $step: action=$action ($resultTag) - $thought")

            // Snappier settle delays between steps
            val settleDelay = when (action) {
                "launch_app", "open_url", "open_settings", "dial" -> 1150L
                "wait" -> decision.optLong("ms", 1000L).coerceIn(400L, 3500L)
                else -> 650L
            }
            delay(settleDelay)
        }
    }

    private suspend fun executeAction(
        service: VoiceAgentAccessibilityService,
        action: String,
        decision: JSONObject,
        screenDump: ScreenDump,
        apiKey: String,
        userGoal: String,
        stepHistory: List<String>
    ): Boolean {
        return when (action) {
            "click" -> {
                val targetId = decision.optInt("target_id", -1)
                if (targetId >= 0) {
                    service.clickNode(targetId)
                } else {
                    val x = decision.optDouble("x", -1.0)
                    val y = decision.optDouble("y", -1.0)
                    if (x >= 0 && y >= 0) {
                        // Support normalized 0..1000 if <= 1000 and marked normalized, else pixel
                        val isNorm = decision.optBoolean("normalized", false)
                        val px = if (isNorm) GeminiParsers.normalizedToPixel(x, screenDump.screenWidth) else x.toFloat()
                        val py = if (isNorm) GeminiParsers.normalizedToPixel(y, screenDump.screenHeight) else y.toFloat()
                        service.clickCoordinates(px, py)
                    } else false
                }
            }
            "long_click" -> {
                val targetId = decision.optInt("target_id", -1)
                if (targetId >= 0) service.longClickNode(targetId) else false
            }
            "type" -> {
                val targetId = decision.optInt("target_id", -1)
                val text = decision.optString("text", "")
                if (text.isNotEmpty()) service.typeText(targetId, text, pressEnter = false) else false
            }
            "type_and_enter" -> {
                val targetId = decision.optInt("target_id", -1)
                val text = decision.optString("text", "")
                if (text.isNotEmpty()) service.typeText(targetId, text, pressEnter = true) else false
            }
            "launch_app" -> {
                val appName = decision.optString("app_name", "")
                if (appName.isNotEmpty()) service.launchAppByName(appName) else false
            }
            "open_url" -> {
                val url = decision.optString("url", decision.optString("text", ""))
                if (url.isNotEmpty()) service.openUrl(url) else false
            }
            "dial" -> {
                val number = decision.optString("phone", decision.optString("text", ""))
                if (number.isNotEmpty()) service.openDialer(number) else false
            }
            "open_settings" -> {
                val section = decision.optString("section", "")
                service.openSystemSettings(section)
            }
            "back" -> service.performBack()
            "home" -> service.performHome()
            "recents" -> service.performRecents()
            "notifications" -> service.openNotifications()
            "scroll_down" -> service.scroll(forward = true)
            "scroll_up" -> service.scroll(forward = false)
            "swipe" -> {
                val x1 = GeminiParsers.normalizedToPixel(decision.optDouble("x1", 500.0), screenDump.screenWidth)
                val y1 = GeminiParsers.normalizedToPixel(decision.optDouble("y1", 700.0), screenDump.screenHeight)
                val x2 = GeminiParsers.normalizedToPixel(decision.optDouble("x2", 500.0), screenDump.screenWidth)
                val y2 = GeminiParsers.normalizedToPixel(decision.optDouble("y2", 300.0), screenDump.screenHeight)
                service.swipe(x1, y1, x2, y2)
            }
            "wait" -> true
            "screenshot" -> {
                val bmp = service.captureScreenshotSuspend() ?: return false
                try {
                    val visRes = queryGeminiDecision(apiKey, userGoal, screenDump, stepHistory, bmp)
                    val vDec = visRes.getOrNull() ?: return false
                    val vx = vDec.optDouble("x", -1.0)
                    val vy = vDec.optDouble("y", -1.0)
                    if (vx >= 0 && vy >= 0) {
                        val px = GeminiParsers.normalizedToPixel(vx, screenDump.screenWidth)
                        val py = GeminiParsers.normalizedToPixel(vy, screenDump.screenHeight)
                        service.clickCoordinates(px, py)
                    } else {
                        val tid = vDec.optInt("target_id", -1)
                        if (tid >= 0) service.clickNode(tid) else false
                    }
                } finally {
                    bmp.recycle()
                }
            }
            else -> false
        }
    }

    private suspend fun queryGeminiDecision(
        apiKey: String,
        goal: String,
        screenDump: ScreenDump,
        history: List<String>,
        screenshot: Bitmap?,
        audioWav: ByteArray? = null
    ): Result<JSONObject> = withContext(Dispatchers.IO) {
        val goalLine = if (audioWav != null) {
            """User Goal: Listen to the attached voice audio command (Persian/Farsi, English, or mixed Finglish). Include "transcript" in your JSON."""
        } else {
            """User Goal: "$goal""""
        }
        val systemPrompt = """
You are an autonomous Android smartphone voice agent.
$goalLine
Always understand Persian/English intent accurately and respond in the user's language inside "reply".

Foreground App: "${screenDump.packageName.ifBlank { "unknown" }}" | Screen: ${screenDump.screenWidth}x${screenDump.screenHeight}

Actions (STRICT JSON ONLY):
- {"thought":"...","action":"launch_app","app_name":"WhatsApp"}
- {"thought":"...","action":"click","target_id":5}
- {"thought":"...","action":"click","x":500,"y":600,"normalized":true}
- {"thought":"...","action":"long_click","target_id":5}
- {"thought":"...","action":"type","target_id":3,"text":"Hello"}
- {"thought":"...","action":"type_and_enter","target_id":3,"text":"query"}
- {"thought":"...","action":"scroll_down" | "scroll_up" | "back" | "home" | "recents" | "notifications" | "wait" | "screenshot"}
- {"thought":"...","action":"swipe","x1":800,"y1":500,"x2":200,"y2":500}
- {"thought":"...","action":"open_url","url":"https://..."}
- {"thought":"...","action":"dial","phone":"+98912..."}
- {"thought":"...","action":"open_settings","section":"wifi|bluetooth|display|sound|battery|airplane|"}
- {"thought":"...","action":"done","reply":"Short confirmation"}
- {"thought":"...","action":"speak","reply":"Direct answer to a question"}

Rules:
1. If audio is attached and only silence/noise is heard, return {"transcript":"","action":"done","reply":"No clear command heard"}.
2. If you need an app not on screen, use "launch_app" directly.
3. If an action previously FAILED, try another approach (screenshot, scroll, or different target).
4. Once the goal is done, immediately return "done".
        """.trimIndent()

        val historyText = if (history.isEmpty()) "None" else history.takeLast(6).joinToString("\n")
        val promptContent = "Past Actions:\n$historyText\n\nScreen Nodes:\n${screenDump.summaryJson}\n\nNext JSON action:"

        val parts = JSONArray().apply {
            put(JSONObject().put("text", "$systemPrompt\n\n$promptContent"))
            if (audioWav != null) {
                val b64Audio = Base64.encodeToString(audioWav, Base64.NO_WRAP)
                put(JSONObject().apply {
                    put("inlineData", JSONObject().apply {
                        put("mimeType", "audio/wav")
                        put("data", b64Audio)
                    })
                })
            }
            if (screenshot != null) {
                val scaled = scaleBitmapForVision(screenshot, 720)
                val bos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 65, bos)
                if (scaled !== screenshot) scaled.recycle()
                val b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
                put(JSONObject().apply {
                    put("inlineData", JSONObject().apply {
                        put("mimeType", "image/jpeg")
                        put("data", b64)
                    })
                })
            }
        }

        val payload = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply { put("parts", parts) })
            })
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.1)
                put("responseMimeType", "application/json")
            })
        }

        callGenerateContentWithFallback(apiKey, payload).mapCatching { text ->
            GeminiParsers.extractJsonObject(text)
                ?: throw IllegalStateException("AI returned invalid JSON")
        }
    }

    private suspend fun callGenerateContentWithFallback(
        apiKey: String,
        payload: JSONObject
    ): Result<String> {
        val currentModel = prefs.modelName
        val first = callGenerateContentRaw(apiKey, currentModel, payload)
        if (first.isSuccess) return Result.success(first.text!!)

        // If the error is NOT retryable/model-related (e.g., 400 invalid key, 401/403 blocked), return immediately
        if (!GeminiParsers.shouldFallbackOnHttpCode(first.httpCode)) {
            return Result.failure(IllegalStateException(first.errorMessage ?: "API error"))
        }

        // Discover live ranked models from the user's API key (cached after first lookup)
        val liveModels = if (cachedAvailableModels.isNotEmpty()) {
            cachedAvailableModels
        } else {
            discoverRankedModels(apiKey).also { if (it.isNotEmpty()) cachedAvailableModels = it }
        }

        // Build deduplicated fallback queue (try other healthy flash/flash-lite models first)
        val builtInFallbacks = listOf(
            "gemini-flash-lite-latest",
            "gemini-2.5-flash-lite",
            "gemini-2.5-flash",
            "gemini-flash-latest"
        )
        val candidates = (liveModels + builtInFallbacks)
            .distinct()
            .filter { it != currentModel }
            .take(4)

        var lastError = first.errorMessage ?: "Model overloaded (HTTP ${first.httpCode})"

        // Try alternative models right away so user doesn't wait when one model is overloaded (503)
        for (candidate in candidates) {
            delay(150L)
            val attempt = callGenerateContentRaw(apiKey, candidate, payload)
            if (attempt.isSuccess) {
                Log.i(TAG, "Auto-switched Gemini model from $currentModel (HTTP ${first.httpCode}) to $candidate")
                AgentLogStore.add("Switched model -> $candidate (was HTTP ${first.httpCode})")
                prefs.modelName = candidate
                return Result.success(attempt.text!!)
            }
            lastError = attempt.errorMessage ?: lastError
            if (!GeminiParsers.shouldFallbackOnHttpCode(attempt.httpCode)) {
                return Result.failure(IllegalStateException(lastError))
            }
        }

        // Brief final retry on current model for transient 503 spikes
        if (first.httpCode == 503 || first.httpCode == 500) {
            delay(700L)
            val retry = callGenerateContentRaw(apiKey, currentModel, payload)
            if (retry.isSuccess) return Result.success(retry.text!!)
            lastError = retry.errorMessage ?: lastError
        }

        return Result.failure(IllegalStateException(lastError))
    }

    private fun callGenerateContentRaw(
        apiKey: String,
        model: String,
        payload: JSONObject
    ): RawApiResult {
        return try {
            val url = "$BASE_URL/models/$model:generateContent?key=$apiKey"
            val request = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            httpClient.newCall(request).execute().use { response ->
                val resStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val friendly = GeminiParsers.parseApiError(response.code, resStr)
                    Log.e(TAG, "Gemini [$model] HTTP ${response.code}: $friendly")
                    return RawApiResult(httpCode = response.code, errorMessage = friendly)
                }

                val root = JSONObject(resStr)
                val candidates = root.optJSONArray("candidates")
                if (candidates == null || candidates.length() == 0) {
                    val blockReason = root.optJSONObject("promptFeedback")?.optString("blockReason", "").orEmpty()
                    return RawApiResult(
                        httpCode = response.code,
                        errorMessage = "AI returned no candidates${if (blockReason.isNotBlank()) " ($blockReason)" else ""}"
                    )
                }

                val parts = candidates.getJSONObject(0)
                    .optJSONObject("content")
                    ?.optJSONArray("parts")
                val text = buildString {
                    if (parts != null) {
                        for (i in 0 until parts.length()) {
                            append(parts.optJSONObject(i)?.optString("text", "").orEmpty())
                        }
                    }
                }.trim()

                if (text.isEmpty()) {
                    RawApiResult(httpCode = response.code, errorMessage = "AI returned empty text")
                } else {
                    RawApiResult(text = text, httpCode = response.code)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Gemini [$model] request error", e)
            RawApiResult(httpCode = 0, errorMessage = "Network error: ${e.message ?: "check internet/VPN"}")
        }
    }

    private fun discoverRankedModels(apiKey: String): List<String> {
        return try {
            val req = Request.Builder()
                .url("$BASE_URL/models?key=$apiKey")
                .get()
                .build()
            httpClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return emptyList()
                GeminiParsers.rankAvailableModels(res.body?.string().orEmpty())
            }
        } catch (e: Exception) {
            Log.w(TAG, "discoverRankedModels failed", e)
            emptyList()
        }
    }

    private fun scaleBitmapForVision(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width
        val h = src.height
        val longest = maxOf(w, h)
        if (longest <= maxDim) return src
        val ratio = maxDim.toFloat() / longest.toFloat()
        return Bitmap.createScaledBitmap(
            src,
            (w * ratio).toInt().coerceAtLeast(1),
            (h * ratio).toInt().coerceAtLeast(1),
            true
        )
    }

    private fun postStatus(msg: String) {
        AgentLogStore.add(msg)
        mainHandler.post { onStatusUpdate(msg) }
    }
}
