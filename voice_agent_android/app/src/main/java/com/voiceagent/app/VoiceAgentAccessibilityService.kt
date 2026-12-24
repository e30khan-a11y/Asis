package com.voiceagent.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.provider.Telephony
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class VoiceAgentAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "VoiceAgentService"
        @Volatile
        var instance: VoiceAgentAccessibilityService? = null
            private set
    }

    private var currentScreenDump: ScreenDump? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Accessibility Service Connected")
        AgentLogStore.add("Accessibility Service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Screen is queried on demand during agent execution
    }

    override fun onInterrupt() {
        Log.w(TAG, "Accessibility Service Interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance == this) {
            instance = null
        }
    }

    private fun getScreenSize(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return Pair(dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1))
    }

    /**
     * Find the active foreground app root node, intentionally skipping our own overlay window.
     */
    private fun findBestActiveRoot(): Pair<AccessibilityNodeInfo?, String> {
        try {
            val allWindows = windows
            if (!allWindows.isNullOrEmpty()) {
                // Prefer focused application window that is NOT our own floating overlay
                val focusedApp = allWindows.firstOrNull { w ->
                    w.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                        w.isFocused &&
                        w.root != null &&
                        w.root?.packageName?.toString() != packageName
                }
                if (focusedApp?.root != null) {
                    val r = focusedApp.root!!
                    return Pair(r, r.packageName?.toString().orEmpty())
                }

                // Fallback: any active application window (excluding our own overlay if another exists)
                val otherApp = allWindows.firstOrNull { w ->
                    w.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                        w.root != null &&
                        w.root?.packageName?.toString() != packageName
                }
                if (otherApp?.root != null) {
                    val r = otherApp.root!!
                    return Pair(r, r.packageName?.toString().orEmpty())
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error inspecting windows list, falling back to rootInActiveWindow", e)
        }

        val root = rootInActiveWindow
        return Pair(root, root?.packageName?.toString().orEmpty())
    }

    fun captureCurrentScreen(): ScreenDump {
        val (w, h) = getScreenSize()
        val (root, pkg) = findBestActiveRoot()
        val dump = AccessibilityTreeParser.parse(
            root = root,
            packageName = pkg,
            screenWidth = w,
            screenHeight = h,
            excludePackage = packageName
        )
        currentScreenDump = dump
        return dump
    }

    fun clickNode(nodeId: Int): Boolean {
        val node = currentScreenDump?.nodeMap?.get(nodeId) ?: return false
        val ref = node.nodeRef

        // 1. Try native ACTION_CLICK on node
        if (ref.isClickable && ref.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }

        // 2. Try clickable ancestor
        var parent = ref.parent
        var depth = 0
        while (parent != null && depth < 6) {
            if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            parent = parent.parent
            depth++
        }

        // 3. Fallback: tap center coordinates using dispatchGesture
        val bounds = node.bounds
        return clickCoordinates(bounds.centerX().toFloat(), bounds.centerY().toFloat())
    }

    fun longClickNode(nodeId: Int): Boolean {
        val node = currentScreenDump?.nodeMap?.get(nodeId) ?: return false
        if (node.nodeRef.isLongClickable &&
            node.nodeRef.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
        ) {
            return true
        }
        val bounds = node.bounds
        return dispatchTap(bounds.centerX().toFloat(), bounds.centerY().toFloat(), 650L)
    }

    fun clickCoordinates(x: Float, y: Float): Boolean {
        return dispatchTap(x, y, 90L)
    }

    private fun dispatchTap(x: Float, y: Float, durationMs: Long): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val (w, h) = getScreenSize()
        val safeX = x.coerceIn(2f, (w - 2).toFloat())
        val safeY = y.coerceIn(2f, (h - 2).toFloat())
        val path = Path().apply { moveTo(safeX, safeY) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun swipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long = 320L): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val (w, h) = getScreenSize()
        val path = Path().apply {
            moveTo(startX.coerceIn(2f, (w - 2).toFloat()), startY.coerceIn(2f, (h - 2).toFloat()))
            lineTo(endX.coerceIn(2f, (w - 2).toFloat()), endY.coerceIn(2f, (h - 2).toFloat()))
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun typeText(nodeId: Int, text: String, pressEnter: Boolean = false): Boolean {
        val entry = currentScreenDump?.nodeMap?.get(nodeId)
        val targetNode = findEditableNode(entry?.nodeRef) ?: findFocusedEditableNode()
        if (targetNode == null) {
            // If we have bounds, tap first then try focused editable
            if (entry != null) {
                clickCoordinates(entry.bounds.centerX().toFloat(), entry.bounds.centerY().toFloat())
                Thread.sleep(250)
                val focused = findFocusedEditableNode()
                if (focused != null) {
                    return applyTextToNode(focused, text, pressEnter)
                }
            }
            return false
        }

        // Click & focus before typing
        targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        Thread.sleep(150)

        return applyTextToNode(targetNode, text, pressEnter)
    }

    private fun applyTextToNode(node: AccessibilityNodeInfo, text: String, pressEnter: Boolean): Boolean {
        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)

        // Fallback: clipboard paste (works in WebViews / Compose / Telegram / WhatsApp when SET_TEXT fails)
        if (!ok) {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("voice_agent", text))
                ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } catch (e: Exception) {
                Log.w(TAG, "Clipboard paste fallback failed", e)
            }
        }

        if (ok && pressEnter && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Thread.sleep(120)
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return ok
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) return node
        // Check descendants
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(node)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (cur.isEditable) return cur
            for (i in 0 until cur.childCount) {
                cur.getChild(i)?.let { queue.add(it) }
            }
        }
        // Check parent
        var p = node.parent
        var depth = 0
        while (p != null && depth < 4) {
            if (p.isEditable) return p
            p = p.parent
            depth++
        }
        return null
    }

    private fun findFocusedEditableNode(): AccessibilityNodeInfo? {
        val (root, _) = findBestActiveRoot()
        return root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
    }

    /**
     * Scrolls down (forward=true) or up (forward=false) using a real swipe gesture,
     * which works across native views, Compose, WebViews, Flutter, and launchers.
     */
    fun scroll(forward: Boolean): Boolean {
        val (w, h) = getScreenSize()
        val cx = w * 0.5f
        val startY = if (forward) h * 0.74f else h * 0.28f
        val endY = if (forward) h * 0.26f else h * 0.76f
        if (swipe(cx, startY, cx, endY, 340L)) {
            return true
        }
        // Fallback: find an actual scrollable descendant
        val (root, _) = findBestActiveRoot()
        val scrollable = findScrollableNode(root) ?: return false
        val action = if (forward) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        return scrollable.performAction(action)
    }

    private fun findScrollableNode(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.isScrollable && node.isVisibleToUser) return node
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    fun performBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun performHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun performRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun openNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    fun openQuickSettings(): Boolean = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)

    fun openUrl(rawUrl: String): Boolean {
        val url = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) {
            rawUrl
        } else {
            "https://$rawUrl"
        }
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "openUrl failed: $url", e)
            false
        }
    }

    fun openDialer(phoneNumber: String): Boolean {
        val clean = phoneNumber.replace(Regex("[^+0-9*#]"), "")
        return try {
            val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$clean")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "openDialer failed", e)
            false
        }
    }

    fun openSystemSettings(section: String = ""): Boolean {
        val action = when (section.lowercase().trim()) {
            "wifi", "wi-fi", "وای فای" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth", "بلوتوث" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display", "brightness", "صفحه نمایش" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound", "volume", "صدا" -> Settings.ACTION_SOUND_SETTINGS
            "battery", "باتری" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "airplane", "پرواز" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return try {
            val intent = Intent(action).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            startActivity(intent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "openSystemSettings failed", e)
            false
        }
    }

    fun launchAppByName(nameQuery: String): Boolean {
        val pm = packageManager
        val query = nameQuery.trim().lowercase()
        if (query.isEmpty()) return false

        // 1. Direct special intents / aliases
        if (query in listOf("sms", "message", "messages", "messaging", "پیامک", "پیام", "اس ام اس")) {
            val smsPkg = Telephony.Sms.getDefaultSmsPackage(this)
            if (launchPackage(pm, smsPkg)) return true
        }
        if (query in listOf("settings", "تنظیمات")) {
            return openSystemSettings()
        }
        if (query in listOf("phone", "dialer", "call", "تلفن", "تماس")) {
            val intent = Intent(Intent.ACTION_DIAL).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            return try { startActivity(intent); true } catch (_: Exception) { false }
        }

        val aliasPackages: List<String> = when {
            query.contains("whatsapp") || query.contains("واتساپ") || query.contains("واتس‌اپ") ->
                listOf("com.whatsapp", "com.whatsapp.w4b")
            query.contains("telegram") || query.contains("تلگرام") ->
                listOf("org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram")
            query.contains("instagram") || query.contains("اینستا") ->
                listOf("com.instagram.android")
            query.contains("youtube music") || query.contains("موزیک") || query.contains("آهنگ") ->
                listOf("com.google.android.apps.youtube.music", "com.spotify.music", "com.sec.android.app.music")
            query.contains("youtube") || query.contains("یوتیوب") ->
                listOf("com.google.android.youtube")
            query.contains("spotify") || query.contains("اسپاتیفای") ->
                listOf("com.spotify.music")
            query.contains("chrome") || query.contains("کروم") || query.contains("browser") || query.contains("مرورگر") ->
                listOf("com.android.chrome", "org.mozilla.firefox", "com.sec.android.app.sbrowser")
            query.contains("gmail") || query.contains("جیمیل") || query.contains("email") || query.contains("ایمیل") ->
                listOf("com.google.android.gm")
            query.contains("maps") || query.contains("map") || query.contains("نقشه") || query.contains("گوگل مپ") ->
                listOf("com.google.android.apps.maps")
            query.contains("neshan") || query.contains("نشان") ->
                listOf("org.neshan.maps")
            query.contains("balad") || query.contains("بلد") ->
                listOf("ir.balad.maps")
            query.contains("camera") || query.contains("دوربین") ->
                listOf("com.google.android.GoogleCamera", "com.sec.android.app.camera", "com.android.camera")
            query.contains("gallery") || query.contains("گالری") || query.contains("photos") || query.contains("عکس") ->
                listOf("com.google.android.apps.photos", "com.sec.android.gallery3d", "com.miui.gallery")
            query.contains("calculator") || query.contains("ماشین حساب") ->
                listOf("com.google.android.calculator", "com.sec.android.app.popupcalculator", "com.miui.calculator")
            query.contains("clock") || query.contains("alarm") || query.contains("ساعت") || query.contains("آلارم") ->
                listOf("com.google.android.deskclock", "com.sec.android.app.clockpackage", "com.android.deskclock")
            query.contains("contacts") || query.contains("مخاطبین") ->
                listOf("com.google.android.contacts", "com.samsung.android.app.contacts", "com.android.contacts")
            query.contains("play store") || query.contains("گوگل پلی") || query.contains("پلی استور") ->
                listOf("com.android.vending")
            query.contains("rubika") || query.contains("روبیکا") ->
                listOf("ir.resaneh1.iptv")
            query.contains("eitaa") || query.contains("ایتا") ->
                listOf("ir.eitaa.messenger")
            query.contains("bale") || query.contains("بله") ->
                listOf("ir.nasim")
            query.contains("snapp") || query.contains("اسنپ") ->
                listOf("cab.snapp.passenger")
            query.contains("digikala") || query.contains("دیجی") ->
                listOf("com.digikala")
            else -> emptyList()
        }

        for (pkg in aliasPackages) {
            if (launchPackage(pm, pkg)) return true
        }

        // 2. Fuzzy search across all launchable apps (fast & accurate)
        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = pm.queryIntentActivities(launcherIntent, 0)
        // Exact label match first
        for (ri in resolveInfos) {
            val label = ri.loadLabel(pm).toString().trim().lowercase()
            if (label == query) {
                if (launchPackage(pm, ri.activityInfo.packageName)) return true
            }
        }
        // Substring match on label or package name
        for (ri in resolveInfos) {
            val label = ri.loadLabel(pm).toString().trim().lowercase()
            val pkg = ri.activityInfo.packageName.lowercase()
            if (label.contains(query) || query.contains(label) && label.length >= 3 || pkg.contains(query)) {
                if (launchPackage(pm, ri.activityInfo.packageName)) return true
            }
        }
        return false
    }

    private fun launchPackage(pm: PackageManager, packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val intent = pm.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            startActivity(intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to launch $packageName", e)
            false
        }
    }

    suspend fun captureScreenshotSuspend(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return withTimeoutOrNull(4000L) {
            suspendCancellableCoroutine { cont ->
                try {
                    takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        applicationContext.mainExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(screenshotResult: ScreenshotResult) {
                                val hwBuffer = screenshotResult.hardwareBuffer
                                val colorSpace = screenshotResult.colorSpace
                                val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                                hwBuffer.close()
                                val soft = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                                hwBitmap?.recycle()
                                if (cont.isActive) cont.resume(soft)
                            }

                            override fun onFailure(errorCode: Int) {
                                Log.e(TAG, "Screenshot failed code=$errorCode")
                                if (cont.isActive) cont.resume(null)
                            }
                        }
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Screenshot exception", e)
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }
}
