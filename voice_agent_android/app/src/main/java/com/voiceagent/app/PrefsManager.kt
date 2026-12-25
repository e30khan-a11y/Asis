package com.voiceagent.app

import android.content.Context
import android.content.SharedPreferences

class PrefsManager(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("voice_agent_prefs", Context.MODE_PRIVATE)

    var apiKey: String
        get() = prefs.getString("gemini_api_key", "")?.trim() ?: ""
        set(value) = prefs.edit().putString("gemini_api_key", value.trim()).apply()

    var modelName: String
        get() = prefs.getString("gemini_model", DEFAULT_MODEL)?.trim().orEmpty()
            .ifBlank { DEFAULT_MODEL }
        set(value) = prefs.edit().putString("gemini_model", value.trim()).apply()

    /**
     * "gemini_audio" (recommended - works on all devices, auto Persian/English)
     * or "android_speech" (Android SpeechRecognizer)
     */
    var voiceMode: String
        get() = prefs.getString("voice_mode", VOICE_MODE_GEMINI_AUDIO) ?: VOICE_MODE_GEMINI_AUDIO
        set(value) = prefs.edit().putString("voice_mode", value).apply()

    /**
     * Language hint for Android SpeechRecognizer: "auto", "fa-IR", "en-US"
     */
    var speechLanguage: String
        get() = prefs.getString("speech_language", "fa-IR") ?: "fa-IR"
        set(value) = prefs.edit().putString("speech_language", value).apply()

    var ttsEnabled: Boolean
        get() = prefs.getBoolean("tts_enabled", true)
        set(value) = prefs.edit().putBoolean("tts_enabled", value).apply()

    var autoListenOnOpen: Boolean
        get() = prefs.getBoolean("auto_listen_on_open", false)
        set(value) = prefs.edit().putBoolean("auto_listen_on_open", value).apply()

    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean("wake_word_enabled", false)
        set(value) = prefs.edit().putBoolean("wake_word_enabled", value).apply()

    var wakeWordPhrase: String
        get() = prefs.getString("wake_word_phrase", DEFAULT_WAKE_PHRASE)?.trim().orEmpty()
            .ifBlank { DEFAULT_WAKE_PHRASE }
        set(value) = prefs.edit().putString("wake_word_phrase", value.trim().lowercase()).apply()

    var userEmail: String
        get() = prefs.getString("user_email", "")?.trim() ?: ""
        set(value) = prefs.edit().putString("user_email", value.trim()).apply()

    var vipUnlocked: Boolean
        get() = prefs.getBoolean("vip_unlocked", false)
        set(value) = prefs.edit().putBoolean("vip_unlocked", value).apply()

    companion object {
        const val DEFAULT_MODEL = "gemini-flash-latest"
        const val DEFAULT_WAKE_PHRASE = "hey aura"
        const val VOICE_MODE_GEMINI_AUDIO = "gemini_audio"
        const val VOICE_MODE_ANDROID_SPEECH = "android_speech"
    }
}
