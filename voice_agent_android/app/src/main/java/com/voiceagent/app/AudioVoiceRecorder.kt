package com.voiceagent.app

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

object WavEncoder {
    /**
     * Wraps raw 16-bit signed little-endian mono PCM bytes in a standard RIFF/WAVE header.
     */
    fun encodePcm16MonoToWav(pcmData: ByteArray, sampleRate: Int = 16000): ByteArray {
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val dataSize = pcmData.size
        val chunkSize = 36 + dataSize

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(chunkSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM fmt chunk size
            putShort(1) // PCM format = 1
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
        }.array()

        return header + pcmData
    }
}

/**
 * Records voice directly via Android AudioRecord (16kHz 16-bit mono WAV) with
 * automatic silence detection (VAD) and manual stop support.
 * Unlike Android SpeechRecognizer, this works reliably from a foreground overlay
 * service on Android 11-15 and lets Gemini transcribe Persian/English/Finglish directly.
 */
class AudioVoiceRecorder(
    private val onReady: () -> Unit,
    private val onAmplitude: (Float) -> Unit,
    private val onAudioReady: (ByteArray) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "AudioVoiceRecorder"
        private const val SAMPLE_RATE = 16000
        private const val SPEECH_RMS_THRESHOLD = 420.0
        private const val SILENCE_AFTER_SPEECH_MS = 1050L
        private const val INITIAL_SILENCE_TIMEOUT_MS = 4500L
        private const val MAX_RECORDING_MS = 18000L
        private const val MIN_AUDIO_BYTES = 4800 // ~0.15s
    }

    private val isRecording = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private var workerThread: Thread? = null

    fun isActive(): Boolean = isRecording.get()

    @SuppressLint("MissingPermission")
    fun startRecording() {
        if (isRecording.get()) {
            // Second tap stops recording cleanly and submits captured audio
            stopAndSubmit()
            return
        }

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            onError("Microphone initialization failed (invalid buffer size)")
            return
        }

        val bufferSize = maxOf(minBuf * 2, SAMPLE_RATE) // at least ~0.5s buffer
        val recorder = try {
            createBestAudioRecord(bufferSize)
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord creation error", e)
            onError("Microphone error: ${e.message ?: "permission or busy"}")
            return
        }

        if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder?.release()
            onError("Could not open microphone. Make sure no other app is using it.")
            return
        }

        isRecording.set(true)
        cancelRequested.set(false)

        workerThread = Thread {
            val pcmOut = ByteArrayOutputStream()
            val shortBuf = ShortArray(1024)
            var speechDetected = false
            var lastLoudTime = System.currentTimeMillis()
            val startTime = lastLoudTime

            try {
                recorder.startRecording()
                onReady()

                while (isRecording.get()) {
                    val read = recorder.read(shortBuf, 0, shortBuf.size)
                    if (read > 0) {
                        var sumSq = 0.0
                        val byteBuf = ByteBuffer.allocate(read * 2).order(ByteOrder.LITTLE_ENDIAN)
                        for (i in 0 until read) {
                            val sample = shortBuf[i]
                            sumSq += sample.toDouble() * sample.toDouble()
                            byteBuf.putShort(sample)
                        }
                        pcmOut.write(byteBuf.array())

                        val rms = sqrt(sumSq / read)
                        val normalized = (rms / 3500.0).toFloat().coerceIn(0f, 1f)
                        onAmplitude(normalized)

                        val now = System.currentTimeMillis()
                        if (rms >= SPEECH_RMS_THRESHOLD) {
                            speechDetected = true
                            lastLoudTime = now
                        }

                        val elapsed = now - startTime
                        if (elapsed >= MAX_RECORDING_MS) {
                            break
                        }
                        if (speechDetected && (now - lastLoudTime) >= SILENCE_AFTER_SPEECH_MS) {
                            break
                        }
                        if (!speechDetected && elapsed >= INITIAL_SILENCE_TIMEOUT_MS) {
                            break
                        }
                    } else if (read < 0) {
                        Log.w(TAG, "AudioRecord read returned $read")
                        break
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Recording loop error", e)
                isRecording.set(false)
                safeRelease(recorder)
                onError("Recording failed: ${e.message}")
                return@Thread
            } finally {
                isRecording.set(false)
                safeRelease(recorder)
            }

            if (cancelRequested.get()) {
                return@Thread
            }

            val pcmBytes = pcmOut.toByteArray()
            if (pcmBytes.size < MIN_AUDIO_BYTES || !speechDetected) {
                onError("No voice detected. Speak louder or tap and hold closer to mic.")
                return@Thread
            }

            val wavBytes = WavEncoder.encodePcm16MonoToWav(pcmBytes, SAMPLE_RATE)
            onAudioReady(wavBytes)
        }.apply {
            name = "VoiceAgentAudioRecorder"
            start()
        }
    }

    /** Stop recording and process whatever was recorded so far. */
    fun stopAndSubmit() {
        isRecording.set(false)
    }

    /** Cancel recording completely without submitting. */
    fun cancel() {
        cancelRequested.set(true)
        isRecording.set(false)
    }

    @SuppressLint("MissingPermission")
    private fun createBestAudioRecord(bufferSize: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (src in sources) {
            try {
                val rec = AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return rec
                }
                rec.release()
            } catch (e: Exception) {
                Log.w(TAG, "AudioSource $src failed: ${e.message}")
            }
        }
        return null
    }

    private fun safeRelease(recorder: AudioRecord) {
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
