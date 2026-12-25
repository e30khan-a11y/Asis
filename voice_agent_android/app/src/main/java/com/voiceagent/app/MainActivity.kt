package com.voiceagent.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.voiceagent.app.update.AppUpdater
import com.voiceagent.app.update.InstallOutcome
import com.voiceagent.app.update.UpdateInfo
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: PrefsManager

    private lateinit var tvVersion: TextView
    private lateinit var apiKeyEditText: EditText
    private lateinit var btnSaveKey: Button
    private lateinit var btnTestApi: Button
    private lateinit var btnSelectModel: Button
    private lateinit var tvApiStatus: TextView
    private lateinit var switchGeminiVoice: Switch
    private lateinit var switchTtsReply: Switch
    private lateinit var switchAutoListen: Switch
    private lateinit var btnDefaultAssistant: Button
    private lateinit var switchWakeWord: Switch
    private lateinit var etWakePhrase: EditText
    private lateinit var btnSaveWakePhrase: Button
    private lateinit var progressWakeModel: ProgressBar
    private lateinit var tvWakeStatus: TextView
    private lateinit var btnAccessibility: Button
    private lateinit var btnOverlay: Button
    private lateinit var btnMicPermission: Button
    private lateinit var btnToggleService: Button
    private lateinit var statusSummary: TextView
    private lateinit var etTestCommand: EditText
    private lateinit var btnRunTestCommand: Button
    private lateinit var btnCheckUpdate: Button
    private lateinit var progressUpdate: ProgressBar
    private lateinit var tvUpdateStatus: TextView
    private lateinit var tvActivityLog: TextView
    private lateinit var btnClearLog: Button

    private var didAutoCheckUpdate = false
    private var lastBackPressMs = 0L
    private var billingManager: com.voiceagent.app.billing.PlayBillingManager? = null
    private var onBillingUpdated: (() -> Unit)? = null
    private var onGoogleAccountPicked: ((String) -> Unit)? = null

    private val googleAccountPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == RESULT_OK) {
            val email = res.data?.getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_NAME)?.trim().orEmpty()
            if (email.isNotEmpty()) {
                prefs.userEmail = email
                onGoogleAccountPicked?.invoke(email)
                Toast.makeText(this, "Signed in with $email", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        updatePermissionStatus()
        if (!granted) {
            Toast.makeText(this, "Microphone permission is required for voice commands.", Toast.LENGTH_LONG).show()
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Optional on Android 13+ so foreground notification is shown cleanly
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = PrefsManager(this)

        bindViews()
        loadSavedSettings()
        setupListeners()
        observeLogs()
        requestPostNotificationsIfNeeded()

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs <= 2000L) {
                    finishAndRemoveTask()
                } else {
                    lastBackPressMs = now
                    Toast.makeText(this@MainActivity, "Press Back again to exit", Toast.LENGTH_SHORT).show()
                }
            }
        })
    }

    override fun onDestroy() {
        billingManager?.endConnection()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStatus()
        // If user just granted "Install unknown apps", immediately resume pending APK install!
        if (AppUpdater.tryResumePendingInstall(this)) {
            tvUpdateStatus.text = "Launching installer for downloaded update..."
        }
        if (!didAutoCheckUpdate) {
            didAutoCheckUpdate = true
            if (prefs.autoListenOnOpen && hasAllPermissions() && prefs.apiKey.isNotBlank()) {
                val trigger = Intent(this, FloatingOverlayService::class.java).apply {
                    action = FloatingOverlayService.ACTION_TRIGGER_LISTEN
                }
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(trigger)
                    } else {
                        startService(trigger)
                    }
                    moveTaskToBack(true)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun updateWakeStatusText() {
        val ready = WakeWordModelStore.isModelReady(this)
        tvWakeStatus.text = when {
            prefs.wakeWordEnabled && ready ->
                "ON • Listening offline for \"${prefs.wakeWordPhrase}\" when assistant is running."
            ready ->
                "OFF • Offline model ready (toggle ON anytime)."
            else ->
                "OFF • 100% offline (downloads ~40MB once when enabled)."
        }
    }

    private fun downloadWakeModelAndEnable() {
        switchWakeWord.isEnabled = false
        progressWakeModel.visibility = View.VISIBLE
        progressWakeModel.isIndeterminate = false
        progressWakeModel.max = 100
        progressWakeModel.progress = 0
        tvWakeStatus.text = "Downloading offline wake-word model (~40MB)... 0%"

        lifecycleScope.launch {
            val res = WakeWordModelStore.downloadModel(this@MainActivity) { pct ->
                runOnUiThread {
                    progressWakeModel.progress = pct
                    tvWakeStatus.text = if (pct < 92) {
                        "Downloading offline wake-word model... $pct%"
                    } else {
                        "Unpacking model... $pct%"
                    }
                }
            }
            switchWakeWord.isEnabled = true
            progressWakeModel.visibility = View.GONE
            res.onSuccess {
                prefs.wakeWordEnabled = true
                updateWakeStatusText()
                notifyWakeWordService()
                AgentLogStore.add("Offline wake-word model ready")
                Toast.makeText(this@MainActivity, "Wake word enabled! Say \"${prefs.wakeWordPhrase}\"", Toast.LENGTH_LONG).show()
            }.onFailure { err ->
                prefs.wakeWordEnabled = false
                switchWakeWord.isChecked = false
                val msg = err.message ?: "Model download failed."
                tvWakeStatus.text = "❌ $msg"
                AgentLogStore.add("Wake model download failed: $msg")
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun notifyWakeWordService() {
        if (!FloatingOverlayService.isRunning) return
        val intent = Intent(this, FloatingOverlayService::class.java).apply {
            action = FloatingOverlayService.ACTION_REFRESH_WAKE_WORD
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (_: Exception) {
        }
    }

    private fun openDefaultAssistantSettings() {
        val intents = listOf(
            Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (i in intents) {
            try {
                startActivity(i)
                Toast.makeText(
                    this,
                    "Select 'Aura VoiceAgent' as your Default Digital Assistant app",
                    Toast.LENGTH_LONG
                ).show()
                return
            } catch (_: Exception) {
            }
        }
    }

    private fun bindViews() {
        tvVersion = findViewById(R.id.tvVersion)
        apiKeyEditText = findViewById(R.id.etApiKey)
        btnSaveKey = findViewById(R.id.btnSaveApiKey)
        btnTestApi = findViewById(R.id.btnTestApi)
        btnSelectModel = findViewById(R.id.btnSelectModel)
        tvApiStatus = findViewById(R.id.tvApiStatus)
        switchGeminiVoice = findViewById(R.id.switchGeminiVoice)
        switchTtsReply = findViewById(R.id.switchTtsReply)
        switchAutoListen = findViewById(R.id.switchAutoListen)
        btnDefaultAssistant = findViewById(R.id.btnDefaultAssistant)
        switchWakeWord = findViewById(R.id.switchWakeWord)
        etWakePhrase = findViewById(R.id.etWakePhrase)
        btnSaveWakePhrase = findViewById(R.id.btnSaveWakePhrase)
        progressWakeModel = findViewById(R.id.progressWakeModel)
        tvWakeStatus = findViewById(R.id.tvWakeStatus)
        btnAccessibility = findViewById(R.id.btnAccessibility)
        btnOverlay = findViewById(R.id.btnOverlay)
        btnMicPermission = findViewById(R.id.btnMicPermission)
        btnToggleService = findViewById(R.id.btnToggleService)
        statusSummary = findViewById(R.id.tvStatusSummary)
        etTestCommand = findViewById(R.id.etTestCommand)
        btnRunTestCommand = findViewById(R.id.btnRunTestCommand)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)
        progressUpdate = findViewById(R.id.progressUpdate)
        tvUpdateStatus = findViewById(R.id.tvUpdateStatus)
        tvActivityLog = findViewById(R.id.tvActivityLog)
        btnClearLog = findViewById(R.id.btnClearLog)

        tvVersion.text = "v${currentVersionName()} • Hands-Free AI Voice Control"
        findViewById<Button>(R.id.btnGetFreeKey)?.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
            } catch (_: Exception) {
                Toast.makeText(this, "Visit aistudio.google.com/apikey to get a free key", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun loadSavedSettings() {
        apiKeyEditText.setText(prefs.apiKey)
        tvApiStatus.text = "Model: ${prefs.modelName}"
        switchGeminiVoice.isChecked = prefs.voiceMode == PrefsManager.VOICE_MODE_GEMINI_AUDIO
        switchTtsReply.isChecked = prefs.ttsEnabled
        switchAutoListen.isChecked = prefs.autoListenOnOpen
        switchWakeWord.isChecked = prefs.wakeWordEnabled
        etWakePhrase.setText(prefs.wakeWordPhrase)
        updateWakeStatusText()
    }

    private fun setupListeners() {
        btnSaveKey.setOnClickListener {
            val key = apiKeyEditText.text.toString().trim()
            if (key.isNotEmpty()) {
                prefs.apiKey = key
                Toast.makeText(this, "Gemini API Key saved!", Toast.LENGTH_SHORT).show()
                updatePermissionStatus()
            } else {
                Toast.makeText(this, "Please enter your Gemini API Key", Toast.LENGTH_SHORT).show()
            }
        }

        btnTestApi.setOnClickListener {
            val typedKey = apiKeyEditText.text.toString().trim()
            if (typedKey.isNotEmpty()) {
                prefs.apiKey = typedKey
            }
            tvApiStatus.text = "Testing Gemini API (auto-switching if 503)..."
            btnTestApi.isEnabled = false
            lifecycleScope.launch {
                val brain = AgentBrain(this@MainActivity, {})
                val res = brain.testConnection()
                btnTestApi.isEnabled = true
                res.onSuccess { msg ->
                    tvApiStatus.text = "✅ $msg"
                    AgentLogStore.add("API test OK: $msg")
                }.onFailure { err ->
                    val errText = err.message ?: "Connection failed"
                    tvApiStatus.text = "❌ $errText"
                    AgentLogStore.add("API test failed: $errText")
                }
            }
        }

        btnSelectModel.setOnClickListener {
            val typedKey = apiKeyEditText.text.toString().trim()
            if (typedKey.isNotEmpty()) {
                prefs.apiKey = typedKey
            }
            tvApiStatus.text = "Loading available models..."
            btnSelectModel.isEnabled = false
            lifecycleScope.launch {
                val brain = AgentBrain(this@MainActivity, {})
                val res = brain.fetchAvailableModels()
                btnSelectModel.isEnabled = true
                res.onSuccess { models ->
                    val arr = models.toTypedArray()
                    val currentIdx = models.indexOf(prefs.modelName).coerceAtLeast(0)
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Select Gemini Model")
                        .setSingleChoiceItems(arr, currentIdx) { dialog, which ->
                            val chosen = arr[which]
                            prefs.modelName = chosen
                            tvApiStatus.text = "Selected: $chosen"
                            AgentLogStore.add("Model switched to $chosen")
                            dialog.dismiss()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }.onFailure { err ->
                    tvApiStatus.text = "❌ ${err.message}"
                }
            }
        }

        switchGeminiVoice.setOnCheckedChangeListener { _, isChecked ->
            prefs.voiceMode = if (isChecked) {
                PrefsManager.VOICE_MODE_GEMINI_AUDIO
            } else {
                PrefsManager.VOICE_MODE_ANDROID_SPEECH
            }
        }

        switchTtsReply.setOnCheckedChangeListener { _, isChecked ->
            prefs.ttsEnabled = isChecked
        }

        switchAutoListen.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoListenOnOpen = isChecked
        }

        btnDefaultAssistant.setOnClickListener {
            openDefaultAssistantSettings()
        }

        switchWakeWord.setOnCheckedChangeListener { _, isChecked ->
            if (!isChecked) {
                prefs.wakeWordEnabled = false
                updateWakeStatusText()
                notifyWakeWordService()
                return@setOnCheckedChangeListener
            }

            if (WakeWordModelStore.isModelReady(this)) {
                prefs.wakeWordEnabled = true
                updateWakeStatusText()
                notifyWakeWordService()
            } else {
                downloadWakeModelAndEnable()
            }
        }

        btnSaveWakePhrase.setOnClickListener {
            val phrase = etWakePhrase.text.toString().trim().lowercase()
            if (phrase.isNotEmpty()) {
                prefs.wakeWordPhrase = phrase
                etWakePhrase.setText(prefs.wakeWordPhrase)
                Toast.makeText(this, "Wake phrase saved: \"${prefs.wakeWordPhrase}\"", Toast.LENGTH_SHORT).show()
                updateWakeStatusText()
                if (prefs.wakeWordEnabled) {
                    notifyWakeWordService()
                }
            }
        }

        btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this, "Find 'Aura VoiceAgent' under Installed Apps and turn it ON", Toast.LENGTH_LONG).show()
        }

        btnOverlay.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } else {
                Toast.makeText(this, "Overlay permission already granted", Toast.LENGTH_SHORT).show()
            }
        }

        btnMicPermission.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                Toast.makeText(this, "Microphone permission already granted", Toast.LENGTH_SHORT).show()
            }
        }

        btnToggleService.setOnClickListener {
            toggleFloatingService()
        }

        btnRunTestCommand.setOnClickListener {
            val cmd = etTestCommand.text.toString().trim()
            if (cmd.isEmpty()) {
                Toast.makeText(this, "Type a command first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (prefs.apiKey.isBlank()) {
                Toast.makeText(this, "Save your Gemini API Key first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (VoiceAgentAccessibilityService.instance == null) {
                Toast.makeText(this, "Enable Accessibility Service first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!FloatingOverlayService.isRunning && hasAllPermissions()) {
                startFloatingServiceSafe()
            }
            val intent = Intent(this, FloatingOverlayService::class.java).apply {
                action = FloatingOverlayService.ACTION_RUN_TEXT_COMMAND
                putExtra(FloatingOverlayService.EXTRA_COMMAND_TEXT, cmd)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
                moveTaskToBack(true)
            } catch (e: Exception) {
                Toast.makeText(this, "Failed to run command: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }

        btnCheckUpdate.setOnClickListener {
            checkAppUpdate(manual = true)
        }

        val btnVaSignIn = findViewById<Button>(R.id.btnVaSignIn)
        val btnVaSignOut = findViewById<Button>(R.id.btnVaSignOut)
        val tvVaPlanStatus = findViewById<TextView>(R.id.tvVaPlanStatus)
        val btnVaSubscribe = findViewById<Button>(R.id.btnVaSubscribe)
        val etVaPromoCode = findViewById<EditText>(R.id.etVaPromoCode)
        val btnVaRedeem = findViewById<Button>(R.id.btnVaRedeem)

        fun syncVaAccountUI() {
            val hasEmail = prefs.userEmail.isNotBlank()
            btnVaSignIn?.text = if (hasEmail) "Google: ${prefs.userEmail}" else "Continue with Google (Gmail)"
            btnVaSignOut?.visibility = if (hasEmail) View.VISIBLE else View.GONE
            if (prefs.vipUnlocked) {
                tvVaPlanStatus?.text = "👑 VIP Unlimited Active — All Pro features unlocked!"
                btnVaSubscribe?.text = "👑 Pro Plan Active"
            } else {
                tvVaPlanStatus?.text = "🎁 1 Month Free Trial • Then $10/year (BYOK Free Gemini API)"
                btnVaSubscribe?.text = "Start 1-Month Free Trial ($10/year)"
            }
        }
        onGoogleAccountPicked = { syncVaAccountUI() }
        onBillingUpdated = { syncVaAccountUI() }
        syncVaAccountUI()

        billingManager = com.voiceagent.app.billing.PlayBillingManager(this) { isSub, msg ->
            runOnUiThread {
                if (isSub) {
                    prefs.vipUnlocked = true
                    onBillingUpdated?.invoke()
                }
                if (!msg.isNullOrBlank()) {
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        }.also { it.connect() }

        btnVaSignIn?.setOnClickListener {
            try {
                val intent = android.accounts.AccountManager.newChooseAccountIntent(
                    null, null, arrayOf("com.google"), null, null, null, null
                )
                googleAccountPickerLauncher.launch(intent)
            } catch (_: Exception) {
                Toast.makeText(this, "No Google account picker available on this device.", Toast.LENGTH_LONG).show()
            }
        }

        btnVaSignOut?.setOnClickListener {
            prefs.userEmail = ""
            syncVaAccountUI()
            Toast.makeText(this, "Signed out.", Toast.LENGTH_SHORT).show()
        }

        btnVaSubscribe?.setOnClickListener {
            if (prefs.vipUnlocked) {
                Toast.makeText(this, "Aura VoiceAgent Pro is already active!", Toast.LENGTH_SHORT).show()
            } else {
                billingManager?.launchSubscription(this)
            }
        }

        btnVaRedeem?.setOnClickListener {
            val code = etVaPromoCode?.text?.toString()?.trim()?.lowercase().orEmpty()
            when (code) {
                "ehsunny" -> {
                    prefs.vipUnlocked = true
                    etVaPromoCode?.setText("")
                    syncVaAccountUI()
                    Toast.makeText(this, "👑 VIP Unlimited unlocked!", Toast.LENGTH_SHORT).show()
                }
                "nosub" -> {
                    prefs.vipUnlocked = false
                    etVaPromoCode?.setText("")
                    syncVaAccountUI()
                    Toast.makeText(this, "🔒 Subscription closed (Preview Mode).", Toast.LENGTH_SHORT).show()
                }
                else -> Toast.makeText(this, "Invalid access code.", Toast.LENGTH_SHORT).show()
            }
        }

        btnClearLog.setOnClickListener {
            AgentLogStore.clear()
        }
    }

    private fun observeLogs() {
        lifecycleScope.launch {
            AgentLogStore.logs.collectLatest { lines ->
                tvActivityLog.text = if (lines.isEmpty()) {
                    "No activity yet."
                } else {
                    lines.takeLast(14).joinToString("\n")
                }
            }
        }
    }

    private fun hasAllPermissions(): Boolean {
        val hasAccessibility = VoiceAgentAccessibilityService.instance != null
        val hasOverlay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(this) else true
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        return hasAccessibility && hasOverlay && hasMic
    }

    private fun updatePermissionStatus() {
        val hasAccessibility = VoiceAgentAccessibilityService.instance != null
        val hasOverlay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(this) else true
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val hasKey = prefs.apiKey.isNotBlank()

        btnAccessibility.text = if (hasAccessibility) "1. Accessibility Service: Active ✅" else "1. Enable Accessibility Service ⚠️"
        btnOverlay.text = if (hasOverlay) "2. Display Over Other Apps: Granted ✅" else "2. Grant Overlay Permission ⚠️"
        btnMicPermission.text = if (hasMic) "3. Microphone: Granted ✅" else "3. Grant Microphone Permission ⚠️"

        val allPerms = hasAccessibility && hasOverlay && hasMic
        btnToggleService.isEnabled = allPerms || FloatingOverlayService.isRunning

        if (FloatingOverlayService.isRunning) {
            btnToggleService.text = "Stop Floating Assistant ⏹️"
        } else {
            btnToggleService.text = "Start Floating Assistant 🚀"
        }

        statusSummary.text = when {
            !allPerms -> "Enable all 3 permissions above to control your phone by voice."
            !hasKey -> "Permissions ready! Now enter & save your Gemini API Key above."
            FloatingOverlayService.isRunning -> "Floating mic is active! Tap it anywhere to speak."
            else -> "All ready! Tap Start to show the floating mic button."
        }
    }

    private fun toggleFloatingService() {
        val serviceIntent = Intent(this, FloatingOverlayService::class.java)
        if (FloatingOverlayService.isRunning) {
            stopService(serviceIntent)
            btnToggleService.text = "Start Floating Assistant 🚀"
            updatePermissionStatus()
        } else {
            if (prefs.apiKey.isBlank()) {
                Toast.makeText(this, "Please enter and save your Gemini API Key first!", Toast.LENGTH_LONG).show()
                return
            }
            if (startFloatingServiceSafe()) {
                btnToggleService.text = "Stop Floating Assistant ⏹️"
                Toast.makeText(this, "Floating mic is active! Tap it to speak.", Toast.LENGTH_SHORT).show()
                moveTaskToBack(true)
            }
        }
    }

    private fun startFloatingServiceSafe(): Boolean {
        val serviceIntent = Intent(this, FloatingOverlayService::class.java)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            true
        } catch (e: Exception) {
            AgentLogStore.add("Failed to start service: ${e.message}")
            Toast.makeText(this, "Could not start service: ${e.message}", Toast.LENGTH_LONG).show()
            false
        }
    }

    private fun requestPostNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun currentVersionName(): String {
        return try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "3.0.0"
        } catch (_: Exception) {
            "3.0.0"
        }
    }

    private fun checkAppUpdate(manual: Boolean) {
        val current = currentVersionName()
        if (manual) {
            progressUpdate.visibility = View.VISIBLE
            progressUpdate.isIndeterminate = true
            tvUpdateStatus.text = "Checking for updates (current v$current)..."
        }
        lifecycleScope.launch {
            val res = AppUpdater.checkForUpdate(current)
            if (manual) {
                progressUpdate.visibility = View.GONE
            }
            res.onSuccess { info ->
                if (info == null) {
                    if (manual) {
                        tvUpdateStatus.text = "You are on the latest version (v$current)."
                        Toast.makeText(this@MainActivity, "Already up to date (v$current)", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    tvUpdateStatus.text = "Update available: v${info.versionName}"
                    showUpdateDialog(info, current)
                }
            }.onFailure { err ->
                if (manual) {
                    val msg = err.message ?: "Update check failed."
                    tvUpdateStatus.text = msg
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showUpdateDialog(info: UpdateInfo, current: String) {
        AlertDialog.Builder(this)
            .setTitle("Update Available: v${info.versionName}")
            .setMessage(
                "Current: v$current\nNew: v${info.versionName}\n\n" +
                    info.notes.ifBlank { "Bug fixes and improvements." }
            )
            .setPositiveButton("Download & Install") { _, _ ->
                progressUpdate.visibility = View.VISIBLE
                progressUpdate.isIndeterminate = false
                progressUpdate.max = 100
                progressUpdate.progress = 0
                tvUpdateStatus.text = "Downloading v${info.versionName}... 0%"
                lifecycleScope.launch {
                    val dl = AppUpdater.downloadAndInstall(this@MainActivity, info) { pct ->
                        runOnUiThread {
                            progressUpdate.progress = pct
                            tvUpdateStatus.text = "Downloading v${info.versionName}... $pct%"
                        }
                    }
                    progressUpdate.visibility = View.GONE
                    dl.onSuccess { outcome ->
                        tvUpdateStatus.text = when (outcome) {
                            InstallOutcome.INSTALLER_LAUNCHED ->
                                "Update downloaded! Tap Install on screen."
                            InstallOutcome.NEED_INSTALL_PERMISSION ->
                                "Allow 'Install unknown apps' for Aura VoiceAgent, then return here."
                        }
                    }.onFailure { err ->
                        tvUpdateStatus.text = err.message ?: "Download failed."
                        Toast.makeText(this@MainActivity, tvUpdateStatus.text, Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("Later", null)
            .show()
    }
}
