package com.voiceagent.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * Transparent entry point for Android Default Assistant (ASSIST),
 * hardware/Bluetooth VOICE_COMMAND, long-press search, and app shortcuts.
 * Starts the floating mic and immediately begins listening without covering the current app.
 */
class VoiceCommandActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = PrefsManager(this)
        val hasAccessibility = VoiceAgentAccessibilityService.instance != null
        val hasOverlay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(this)
        } else true
        val hasMic = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val hasKey = prefs.apiKey.isNotBlank()

        if (!hasAccessibility || !hasOverlay || !hasMic || !hasKey) {
            val missing = when {
                !hasKey -> "Set your Gemini API Key first"
                !hasAccessibility -> "Enable Accessibility Service first"
                !hasOverlay -> "Grant Overlay permission first"
                else -> "Grant Microphone permission first"
            }
            Toast.makeText(this, "AuraVoiceAssist: $missing", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            )
            finish()
            overridePendingTransition(0, 0)
            return
        }

        val triggerIntent = Intent(this, FloatingOverlayService::class.java).apply {
            action = FloatingOverlayService.ACTION_TRIGGER_LISTEN
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(triggerIntent)
            } else {
                startService(triggerIntent)
            }
        } catch (e: Exception) {
            AgentLogStore.add("Assistant trigger failed: ${e.message}")
            Toast.makeText(this, "Could not start voice listener: ${e.message}", Toast.LENGTH_LONG).show()
        }

        finish()
        overridePendingTransition(0, 0)
    }
}
