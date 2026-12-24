package com.voiceagent.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * Secondary optional speech engine using Android's built-in SpeechRecognizer.
 * Properly sets EXTRA_CALLING_PACKAGE, language hint, and reports clear errors.
 */
class SpeechManager(
    private val context: Context,
    private val onResult: (String) -> Unit,
    private val onPartial: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val onReady: () -> Unit
) {
    private var recognizer: SpeechRecognizer? = null
    private var isListening = false

    fun isActive(): Boolean = isListening

    fun startListening(languageTag: String = "fa-IR") {
        stopListening()

        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            onError("Android Speech Service not available on this phone. Switch to Gemini Voice mode.")
            return
        }

        try {
            recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        isListening = true
                        onReady()
                    }

                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        isListening = false
                    }

                    override fun onError(error: Int) {
                        isListening = false
                        val msg = when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH -> "No speech recognized"
                            SpeechRecognizer.ERROR_NETWORK,
                            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech network error"
                            SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard (timeout)"
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mic permission denied"
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Recognizer busy, try again"
                            SpeechRecognizer.ERROR_CLIENT -> "Speech client error (try Gemini Voice mode)"
                            else -> "Speech error #$error (try Gemini Voice mode)"
                        }
                        Log.w("SpeechManager", msg)
                        onError(msg)
                    }

                    override fun onResults(results: Bundle?) {
                        isListening = false
                        val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        if (!list.isNullOrEmpty() && list[0].isNotBlank()) {
                            onResult(list[0].trim())
                        } else {
                            onError("Empty speech result")
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = list?.firstOrNull()?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            onPartial(text)
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                if (languageTag.isNotBlank() && languageTag != "auto") {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
                }
            }

            isListening = true
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            isListening = false
            Log.e("SpeechManager", "Failed to start Android SpeechRecognizer", e)
            onError("Speech start failed: ${e.message}")
        }
    }

    fun stopListening() {
        isListening = false
        try {
            recognizer?.stopListening()
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null
    }
}
