package com.lumi.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Lumi's "hands". Lets her do what normal apps can't: lock, screenshot, power off/restart,
 * flip Quick Settings tiles, tap/scroll/type in any app, press Send in WhatsApp,
 * and read what's on the screen. It only acts when you give Lumi a command.
 */
class LumiAccessibilityService : AccessibilityService() {

    companion object {
        var instance: LumiAccessibilityService? = null
            private set
        val isOn get() = instance != null

        /** Text of the last app you were using (not Lumi), so "what's on my screen" works even while Lumi is open. */
        @Volatile var lastScreenText: String = ""
        @Volatile var lastScreenApp: String = ""

        private val OFF_WORDS = listOf("power off", "shut down", "switch off", "turn off", "power down")
        private val RESTART_WORDS = listOf("restart", "reboot")
    }

    private val handler = Handler(Looper.getMainLooper())
    private var lastSnap = 0L

    override fun onServiceConnected() { instance = this }
    override fun onDestroy() { instance = null; super.onDestroy() }
    override fun onUnbind(intent: android.content.Intent?): Boolean { instance = null; return super.onUnbind(intent) }
    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg == packageName || isSystemUi(pkg)) return
        val now = SystemClock.uptimeMillis()
        if (now - lastSnap < 1500) return
        lastSnap = now
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != pkg) return
        val sb = StringBuilder()
        collectText(root, sb)
        if (sb.isNotBlank()) {
            lastScreenText = sb.toString().take(4000)
            lastScreenApp = try {
                packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
            } catch (_: Exception) { pkg }
        }
    }

    // ---------------- simple global actions ----------------
    fun lockScreen() = performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
    fun screenshot() = performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
    fun powerMenu() = performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
    fun home() = performGlobalAction(GLOBAL_ACTION_HOME)
    fun back() = performGlobalAction(GLOBAL_ACTION_BACK)
    fun recents() = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun notifications() = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    fun quickSettings() = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
    fun splitScreen() = performGlobalAction(GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)

    // ---------------- power ----------------
    /** Opens the power menu, then presses "Power off" or "Restart" (and a confirm step if there is one). */
    fun powerAction(restart: Boolean) {
        powerMenu()
        val words = if (restart) RESTART_WORDS else OFF_WORDS
        repeatUntil(tries = 8, gap = 700, start = 900, maxHits = 2) { pressIn(words, ::isSystemUi) }
    }

    // ---------------- Quick Settings tiles ----------------
    /**
     * Flips a Quick Settings tile like Wi-Fi, Bluetooth, Mobile data, Airplane mode, Hotspot,
     * Location, Do not disturb, Auto-rotate. on = true/false sets it, null just toggles.
     */
    fun setTile(names: List<String>, on: Boolean?, done: (String) -> Unit) {
        quickSettings()
        var finished = false
        repeatUntil(tries = 6, gap = 600, start = 900, maxHits = 1) {
            if (finished) return@repeatUntil true
            val tile = systemRoots().firstNotNullOfOrNull { findNode(it, names) } ?: return@repeatUntil false
            val state = tileState(tile)
            if (on != null && state == on) {
                finished = true; closePanels(); done("already"); return@repeatUntil true
            }
            click(tile)
            finished = true
            handler.postDelayed({ closePanels() }, 900)
            done("changed")
            true
        }
        handler.postDelayed({ if (!finished) { finished = true; closePanels(); done("notfound") } }, 5000)
    }

    private fun tileState(n: AccessibilityNodeInfo): Boolean? {
        if (n.isCheckable) return n.isChecked
        val sd = (if (android.os.Build.VERSION.SDK_INT >= 30) n.stateDescription else null)?.toString()?.lowercase()
        val all = ((n.contentDescription ?: "").toString() + " " + (sd ?: "")).lowercase()
        return when {
            Regex("\\b(on|connected|enabled)\\b").containsMatchIn(all) -> true
            Regex("\\b(off|disabled|not connected)\\b").containsMatchIn(all) -> false
            else -> null
        }
    }

    private fun closePanels() { back(); handler.postDelayed({ back() }, 250) }

    // ---------------- acting inside apps ----------------
    /** Taps the first thing on screen whose text matches, e.g. "tap Subscribe". */
    fun tapText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = findNode(root, listOf(text.lowercase())) ?: return false
        click(node); return true
    }

    fun scroll(down: Boolean): Boolean {
        val m = resources.displayMetrics
        val x = m.widthPixels / 2f
        val (from, to) = if (down) m.heightPixels * 0.75f to m.heightPixels * 0.25f else m.heightPixels * 0.25f to m.heightPixels * 0.75f
        val path = Path().apply { moveTo(x, from); lineTo(x, to) }
        return dispatchGesture(GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 350)).build(), null, null)
    }

    /** Types into the focused (or first) text box of the current app. */
    fun typeText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val box = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findEditable(root) ?: return false
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return box.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** After WhatsApp opens a pre-filled chat, press its Send button. */
    fun pressWhatsAppSend(done: (Boolean) -> Unit) {
        var sent = false
        repeatUntil(tries = 12, gap = 600, start = 1500, maxHits = 1) {
            val root = rootInActiveWindow ?: return@repeatUntil false
            val pkg = root.packageName?.toString() ?: ""
            if (!pkg.startsWith("com.whatsapp")) return@repeatUntil false
            val btn = root.findAccessibilityNodeInfosByViewId("$pkg:id/send").firstOrNull()
                ?: findNode(root, listOf("send"), exact = true)
                ?: return@repeatUntil false
            click(btn); sent = true; true
        }
        handler.postDelayed({ done(sent) }, 9000)
    }

    /** Everything readable on the current screen (or the last app you used, if Lumi is in front). */
    fun readScreen(): Pair<String, String> {
        val root = rootInActiveWindow
        if (root != null && root.packageName?.toString() != packageName) {
            val sb = StringBuilder(); collectText(root, sb)
            val app = root.packageName?.toString() ?: ""
            if (sb.isNotBlank()) return app to sb.toString().take(4000)
        }
        return lastScreenApp to lastScreenText
    }

    // ---------------- helpers ----------------
    private fun repeatUntil(tries: Int, gap: Long, start: Long, maxHits: Int, step: () -> Boolean) {
        var attempt = 0; var hits = 0
        val r = object : Runnable {
            override fun run() {
                attempt++
                if (step()) hits++
                if (attempt < tries && hits < maxHits) handler.postDelayed(this, gap)
            }
        }
        handler.postDelayed(r, start)
    }

    /** Only the phone's own system UI counts for power/tiles, so Lumi never taps a look-alike button inside another app. */
    private fun isSystemUi(pkg: CharSequence?): Boolean {
        val p = pkg?.toString()?.lowercase() ?: return false
        return p == "android" || p.contains("systemui") || p.contains("oplus") ||
            p.contains("coloros") || p.contains("oppo") || p.contains("realme")
    }

    private fun systemRoots(): List<AccessibilityNodeInfo> = buildList {
        try { windows?.forEach { w -> w.root?.let { add(it) } } } catch (_: Exception) {}
        rootInActiveWindow?.let { add(it) }
    }.filter { isSystemUi(it.packageName) }

    private fun pressIn(words: List<String>, allowed: (CharSequence?) -> Boolean): Boolean {
        for (root in systemRoots().filter { allowed(it.packageName) }) {
            val node = findNode(root, words) ?: continue
            val label = (node.text ?: node.contentDescription ?: "").toString().lowercase()
            if (label.contains("slide") || label.contains("swipe")) { swipeDown(node); return true }
            click(node); return true
        }
        return false
    }

    private fun click(node: AccessibilityNodeInfo) {
        var target: AccessibilityNodeInfo? = node
        while (target != null && !target.isClickable) target = target.parent
        if (target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
        tap(node)
    }

    private fun findNode(node: AccessibilityNodeInfo?, words: List<String>, exact: Boolean = false): AccessibilityNodeInfo? {
        if (node == null) return null
        val t = (node.text ?: "").toString().lowercase().trim()
        val d = (node.contentDescription ?: "").toString().lowercase().trim()
        val hit = if (exact) words.any { t == it || d == it } else words.any { t.contains(it) || d.contains(it) }
        if (hit && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) findNode(node.getChild(i), words, exact)?.let { return it }
        return null
    }

    private fun findEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) findEditable(node.getChild(i))?.let { return it }
        return null
    }

    private fun collectText(node: AccessibilityNodeInfo?, sb: StringBuilder) {
        if (node == null || sb.length > 4000) return
        val t = node.text?.toString()?.trim()
        val d = node.contentDescription?.toString()?.trim()
        if (!t.isNullOrEmpty()) sb.append(t).append('\n') else if (!d.isNullOrEmpty()) sb.append(d).append('\n')
        for (i in 0 until node.childCount) collectText(node.getChild(i), sb)
    }

    private fun tap(node: AccessibilityNodeInfo) {
        val r = Rect().also { node.getBoundsInScreen(it) }
        val path = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
        dispatchGesture(GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60)).build(), null, null)
    }

    private fun swipeDown(node: AccessibilityNodeInfo) {
        val r = Rect().also { node.getBoundsInScreen(it) }
        val h = resources.displayMetrics.heightPixels
        val path = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()); lineTo(r.exactCenterX(), (h - 10).toFloat()) }
        dispatchGesture(GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 500)).build(), null, null)
    }
}
