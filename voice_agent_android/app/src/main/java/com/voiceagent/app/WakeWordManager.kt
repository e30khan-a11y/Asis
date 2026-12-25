package com.voiceagent.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

/**
 * Pure-JVM testable matcher & grammar builder for offline Vosk wake word detection.
 */
object WakeWordMatcher {

    /**
     * Builds a small grammar JSON list so Vosk uses minimal CPU and avoids false triggers.
     */
    fun buildGrammarJson(rawPhrase: String): String {
        val phrase = normalize(rawPhrase).ifBlank { PrefsManager.DEFAULT_WAKE_PHRASE }
        val entries = linkedSetOf(phrase)
        if (phrase == "hey agent") {
            entries.add("ok agent")
            entries.add("hi agent")
            entries.add("hey a gent")
        } else if (phrase == "hey aura") {
            entries.add("ok aura")
            entries.add("hi aura")
            entries.add("hey ora")
        }
        entries.add("[unk]")
        return JSONArray(entries.toList()).toString()
    }

    /**
     * Returns true if a Vosk partial or final JSON result contains the wake phrase.
     */
    fun matchesResultJson(voskJson: String, rawPhrase: String): Boolean {
        val text = try {
            val obj = JSONObject(voskJson)
            obj.optString("text", obj.optString("partial", "")).trim()
        } catch (_: Exception) {
            return false
        }
        if (text.isBlank()) return false

        val normText = normalize(text)
        val normPhrase = normalize(rawPhrase).ifBlank { PrefsManager.DEFAULT_WAKE_PHRASE }

        if (normText.contains(normPhrase)) return true
        if (normPhrase == "hey agent") {
            return normText.contains("ok agent") ||
                normText.contains("hi agent") ||
                normText.contains("hey a gent")
        }
        if (normPhrase == "hey aura") {
            return normText.contains("ok aura") ||
                normText.contains("hi aura") ||
                normText.contains("hey ora")
        }
        return false
    }

    fun normalize(input: String): String {
        return input.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}

/**
 * Downloads and unpacks the ~40MB offline Vosk small English model once (no Google Play Services needed).
 */
object WakeWordModelStore {
    const val MODEL_URL = "https://alphacephei.com/kaldi/models/vosk-model-small-en-us-0.15.zip"
    private const val MODEL_DIR_NAME = "vosk-wake-model"

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun getModelDir(context: Context): File = File(context.filesDir, MODEL_DIR_NAME)

    fun isModelReady(context: Context): Boolean {
        val dir = getModelDir(context)
        return dir.exists() && File(dir, "am").exists() && File(dir, "conf").exists()
    }

    suspend fun downloadModel(
        context: Context,
        onProgress: (percent: Int) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val targetDir = getModelDir(context)
        val zipFile = File(context.cacheDir, "vosk-model-small-en-us.zip")
        val tmpExtractDir = File(context.cacheDir, "vosk-extract-tmp")

        try {
            val req = Request.Builder()
                .url(MODEL_URL)
                .header("User-Agent", "VoiceAgent-WakeWord")
                .get()
                .build()

            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("Model download failed (HTTP ${res.code}). Check internet/VPN.")
                    )
                }
                val body = res.body ?: return@withContext Result.failure(
                    IllegalStateException("Empty model response.")
                )
                val total = body.contentLength().coerceAtLeast(1L)
                var downloaded = 0L

                body.byteStream().use { input ->
                    zipFile.outputStream().use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val r = input.read(buf)
                            if (r == -1) break
                            output.write(buf, 0, r)
                            downloaded += r
                            onProgress(((downloaded * 90) / total).toInt().coerceIn(0, 90))
                        }
                    }
                }
            }

            if (tmpExtractDir.exists()) tmpExtractDir.deleteRecursively()
            tmpExtractDir.mkdirs()

            // Safe zip extraction
            val canonicalBase = tmpExtractDir.canonicalPath + File.separator
            ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
                val buf = ByteArray(16 * 1024)
                var entry = zis.nextEntry
                while (entry != null) {
                    val outFile = File(tmpExtractDir, entry.name)
                    if (!outFile.canonicalPath.startsWith(canonicalBase)) {
                        throw SecurityException("Blocked unsafe zip entry: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        outFile.outputStream().use { fos ->
                            while (true) {
                                val n = zis.read(buf)
                                if (n == -1) break
                                fos.write(buf, 0, n)
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            onProgress(95)

            // Locate the extracted folder containing "am" and "conf"
            val extractedRoot = tmpExtractDir.listFiles()
                ?.firstOrNull { it.isDirectory && File(it, "am").exists() }
                ?: tmpExtractDir

            if (targetDir.exists()) targetDir.deleteRecursively()
            if (!extractedRoot.renameTo(targetDir)) {
                extractedRoot.copyRecursively(targetDir, overwrite = true)
            }

            zipFile.delete()
            tmpExtractDir.deleteRecursively()

            if (!isModelReady(context)) {
                return@withContext Result.failure(
                    IllegalStateException("Model extracted but files are incomplete.")
                )
            }

            onProgress(100)
            Result.success(Unit)
        } catch (e: Exception) {
            zipFile.delete()
            tmpExtractDir.deleteRecursively()
            Result.failure(e)
        }
    }
}

/**
 * Lightweight offline wake-word detector powered by Vosk grammar mode.
 * Releases AudioRecord immediately on wake detection so Gemini AudioVoiceRecorder can take over cleanly.
 */
class WakeWordManager(
    private val context: Context,
    private val onWakeDetected: () -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "WakeWordManager"
        private const val SAMPLE_RATE = 16000
    }

    private var voskModel: Model? = null
    private var workerThread: Thread? = null
    private val running = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)

    fun isRunning(): Boolean = running.get()

    @SuppressLint("MissingPermission")
    fun start(wakePhrase: String) {
        if (running.get()) return
        if (!WakeWordModelStore.isModelReady(context)) {
            onError("Wake word model not downloaded yet.")
            return
        }

        stopped.set(false)
        running.set(true)

        workerThread = Thread {
            var recorder: AudioRecord? = null
            var recognizer: Recognizer? = null
            try {
                val model = voskModel ?: Model(WakeWordModelStore.getModelDir(context).absolutePath).also {
                    voskModel = it
                }
                val grammar = WakeWordMatcher.buildGrammarJson(wakePhrase)
                recognizer = Recognizer(model, SAMPLE_RATE.toFloat(), grammar)

                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val bufSize = maxOf(minBuf * 2, SAMPLE_RATE)

                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    recorder.release()
                    recorder = AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize
                    )
                }

                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    onError("Could not open mic for wake word.")
                    return@Thread
                }

                recorder.startRecording()
                Log.i(TAG, "Offline wake word listening for '$wakePhrase'")
                AgentLogStore.add("Wake word active: \"$wakePhrase\"")

                val audioBuf = ByteArray(4096)
                var triggered = false

                while (running.get() && !stopped.get()) {
                    val read = recorder.read(audioBuf, 0, audioBuf.size)
                    if (read > 0) {
                        val isFinal = recognizer.acceptWaveForm(audioBuf, read)
                        val json = if (isFinal) recognizer.result else recognizer.partialResult
                        if (WakeWordMatcher.matchesResultJson(json, wakePhrase)) {
                            triggered = true
                            Log.i(TAG, "Wake word detected! raw=$json")
                            break
                        }
                    } else if (read < 0) {
                        Log.w(TAG, "AudioRecord read error: $read")
                        break
                    }
                }

                // Always release mic BEFORE notifying listener so command recorder gets exclusive mic access
                safeReleaseRecorder(recorder)
                recorder = null
                recognizer.close()
                recognizer = null
                running.set(false)

                if (triggered && !stopped.get()) {
                    onWakeDetected()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Wake word loop error", e)
                if (!stopped.get()) {
                    onError("Wake word error: ${e.message ?: "unknown"}")
                }
            } finally {
                running.set(false)
                safeReleaseRecorder(recorder)
                try { recognizer?.close() } catch (_: Exception) {}
            }
        }.apply {
            name = "VoiceAgentWakeWord"
            isDaemon = true
            start()
        }
    }

    /** Stops the mic loop quickly while keeping the Vosk model loaded in memory for fast resume. */
    fun pause() {
        stopped.set(true)
        running.set(false)
        try {
            workerThread?.join(600L)
        } catch (_: InterruptedException) {
        }
        workerThread = null
    }

    /** Fully stops and releases the Vosk model from memory. */
    fun release() {
        pause()
        try {
            voskModel?.close()
        } catch (_: Exception) {
        }
        voskModel = null
    }

    private fun safeReleaseRecorder(recorder: AudioRecord?) {
        if (recorder == null) return
        try {
            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                recorder.stop()
            }
        } catch (_: Exception) {
        }
        try {
            recorder.release()
        } catch (_: Exception) {
        }
    }
}
