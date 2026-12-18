package com.lumi.assistant

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.app.SearchManager
import android.content.ComponentName
import android.media.AudioManager
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.view.KeyEvent
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Understands everyday phone commands and carries them out instantly, offline.
 * Returns what Lumi should say, or null if this isn't a phone command
 * (then the Brain gets a turn).
 */
class CommandProcessor(private val ctx: Context, private val prefs: Prefs) {

    /** Actions that wait for a spoken "yes" (power off, sending a message…). */
    private var pending: (() -> String)? = null

    /** Lumi says this later, e.g. when a tile couldn't be found. Set by MainActivity. */
    var speakLater: (String) -> Unit = {}

    /** True when the last command acts on another app's screen, so Lumi should step aside. */
    var needsBackground = false
        private set

    /** Marker: the answer needs the Brain to look at screen text. */
    companion object {
        const val SCREEN_PREFIX = "\u0000SCREEN\u0000"
        const val SPOTIFY = "com.spotify.music"
    }

    private fun confirm(question: String, action: () -> String): String {
        pending = action; return question
    }

    private val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    fun handle(input: String): String? {
        needsBackground = false
        var t = clean(input)
        // "open Spotify and play Straight Up by Karan Aujla" -> "play Straight Up by Karan Aujla on spotify"
        Regex("^(open|launch|start|go to) (spotify|youtube music|youtube)( app)? and (then )?play (.+)").find(t)?.let { m ->
            t = "play ${m.groupValues[5]} on ${m.groupValues[2]}"
        }
        if (t.isEmpty()) return "I'm here! What can I do for you?"

        pending?.let { action ->
            pending = null
            return if (Regex("^(yes|yeah|yep|yup|haan|ha|sure|do it|ok|okay|confirm|go ahead|send it|send)\\b").containsMatchIn(t)) action()
                   else "Okay, cancelled."
        }

        // ---------- power & system ----------
        if (Regex("\\b(restart|reboot)\\b").containsMatchIn(t) && !t.contains("app") && tileFor(t) == null) {
            return confirm("Do you want me to restart your phone? Say yes to confirm.") { runPower(restart = true) }
        }
        if (tileFor(t) == null && Regex("\\b(power off|shut ?down|switch off|turn off)\\b").containsMatchIn(t) &&
            Regex("\\b(phone|mobile|device)\\b|^(power off|shut ?down|switch off)$").containsMatchIn(t)) {
            return confirm("Are you sure you want me to switch off your phone? Say yes to confirm.") { runPower(restart = false) }
        }
        if (t.contains("power menu")) return withHands { it.powerMenu(); "Here's the power menu." }
        if (Regex("\\block (the |my )?(phone|screen|mobile)").containsMatchIn(t)) return withHands { it.lockScreen(); "Locked. See you soon!" }
        if (t.contains("screenshot") || t.contains("screen shot")) return withHands { it.screenshot(); "Snap! Screenshot taken." }
        if (Regex("^go (home|to home)|home screen").containsMatchIn(t)) return withHands { it.home(); "Home sweet home." }
        if (Regex("^go back$|^back$").containsMatchIn(t)) return withHands { it.back(); "Going back." }
        if (t.contains("recent apps")) return withHands { it.recents(); "Here are your recent apps." }
        if (t.contains("notification")) return withHands { it.notifications(); "Here are your notifications." }
        if (t.contains("quick settings")) return withHands { it.quickSettings(); "Quick settings, open." }

        // ---------- quick settings switches ----------
        tileFor(t)?.let { (label, names) ->
            val on = when {
                Regex("\\b(on|enable|start|activate|connect)\\b").containsMatchIn(t) -> true
                Regex("\\b(off|disable|stop|deactivate|disconnect)\\b").containsMatchIn(t) -> false
                else -> null
            }
            if (on != null || t.startsWith("toggle")) {
                return withHands { hands ->
                    hands.setTile(names, on) { result ->
                        when (result) {
                            "already" -> speakLater("$label is already ${if (on == true) "on" else "off"}.")
                            "notfound" -> speakLater("I couldn't find the $label switch. Add the $label tile to your quick settings and try again.")
                        }
                    }
                    "Turning ${if (on == null) "" else if (on) "on " else "off "}$label.".replace("Turning $label", "Switching $label")
                }
            }
        }

        // ---------- brightness ----------
        if (t.contains("brightness") && Regex("\\b(up|down|increase|decrease|max|full|min|low|high|\\d+)\\b").containsMatchIn(t)) {
            if (!Settings.System.canWrite(ctx)) {
                launch(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + ctx.packageName)))
                return "I need permission to change brightness. Turn on Lumi on the screen I just opened, then ask again."
            }
            val cr = ctx.contentResolver
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            val cur = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128)
            val v = when {
                Regex("\\b(max|full|high)\\b").containsMatchIn(t) -> 255
                Regex("\\b(min|low|lowest)\\b").containsMatchIn(t) -> 10
                Regex("\\b(up|increase)\\b").containsMatchIn(t) -> (cur + 50).coerceAtMost(255)
                Regex("\\b(down|decrease)\\b").containsMatchIn(t) -> (cur - 50).coerceAtLeast(5)
                else -> (Regex("(\\d+)").find(t)!!.value.toInt().coerceIn(1, 100) * 255 / 100)
            }
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, v)
            return "Brightness set to ${v * 100 / 255} percent."
        }

        // ---------- notifications ----------
        Regex("\\bread (out )?(my |the )?(latest |new |recent )?(notifications|messages|whatsapp messages|whatsapp|texts|sms)").find(t)?.let { m ->
            if (!LumiNotificationListener.connected) {
                launch(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                return "I need notification access first. Turn on Lumi on the screen I just opened."
            }
            val filter = when {
                m.value.contains("whatsapp") -> "whatsapp"
                m.value.contains("sms") || m.value.contains("texts") -> "messag"
                else -> null
            }
            val notes = LumiNotificationListener.latest(filter, 5)
            if (notes.isEmpty()) return "You have no new ${if (filter == "whatsapp") "WhatsApp messages" else "notifications"}."
            return "Here's what's new. " + notes.joinToString(" ") { n ->
                val who = if (n.title.isNotBlank()) n.title else n.app
                if (filter == null) "From ${n.app}, $who: ${n.text}." else "$who says: ${n.text}."
            }
        }
        if (Regex("clear (my )?notifications").containsMatchIn(t)) { LumiNotificationListener.clear(); return "Okay, I've cleared my list." }

        // ---------- the screen: read, explain, tap, scroll, type ----------
        if (Regex("(what's|what is|read|explain|summari[sz]e|translate).*(on )?(my |the |this )?screen|read this( page)?$|what am i looking at").containsMatchIn(t)) {
            val hands = LumiAccessibilityService.instance ?: return withHands { "" }
            val (app, text) = hands.readScreen()
            if (text.isBlank()) return "I can't see anything on the screen right now."
            return SCREEN_PREFIX + "The user is looking at the app \"$app\". Screen text:\n$text\n\nUser asked: $input"
        }
        Regex("^(tap|click|press|select)( on)?\\s+(.+)").find(t)?.let { m ->
            needsBackground = true
            val what = m.groupValues[3].removePrefix("the ").removeSuffix(" button")
            return withHands { h -> Handler(Looper.getMainLooper()).postDelayed({
                if (!h.tapText(what)) speakLater("I couldn't find $what on the screen.") }, 900); "Tapping $what." }
        }
        Regex("^scroll (down|up)").find(t)?.let { m ->
            needsBackground = true
            return withHands { h -> Handler(Looper.getMainLooper()).postDelayed({ h.scroll(m.groupValues[1] == "down") }, 900); "Scrolling ${m.groupValues[1]}." }
        }
        Regex("^(type|write|enter)\\s+(.+)").find(t)?.let { m ->
            needsBackground = true
            val text = Regex("^(type|write|enter)\\s+(.+)", RegexOption.IGNORE_CASE).find(input.trim())?.groupValues?.get(2) ?: m.groupValues[2]
            return withHands { h -> Handler(Looper.getMainLooper()).postDelayed({
                if (!h.typeText(text)) speakLater("I couldn't find a text box to type in.") }, 900); "Typing it." }
        }
        if (Regex("split screen").containsMatchIn(t)) return withHands { it.splitScreen(); "Split screen." }

        // ---------- personal memory ----------
        Regex("^(remember|note|don't forget)( that)?\\s+(.+)").find(t)?.let { m ->
            val fact = m.groupValues[3].trim()
            prefs.memories = (prefs.memories + "\n" + fact).trim().lines().takeLast(50).joinToString("\n")
            return "Got it, I'll remember that $fact."
        }
        if (Regex("^forget (everything|all|it all)").containsMatchIn(t)) { prefs.memories = ""; return "Okay, I've forgotten everything you told me to remember." }
        if (Regex("what (do you|did i ask you to) remember|what do you know about me").containsMatchIn(t)) {
            val m = prefs.memories.lines().filter { it.isNotBlank() }
            return if (m.isEmpty()) "Nothing yet! Say remember, then anything, and I'll keep it."
                   else "You asked me to remember: " + m.joinToString(". ") + "."
        }
        if (Regex("^(wake up|are you there|you there)$").containsMatchIn(t)) return "I'm awake! What can I do for you?"

        // ---------- info ----------
        if (Regex("\\b(what('s| is) the time|time is it|tell me the time|current time)\\b").containsMatchIn(t) || t == "time")
            return "It's " + SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date()) + "."
        if (Regex("\\b(what('s| is) (the )?(date|day)|today's date|which day|what day)\\b").containsMatchIn(t))
            return "Today is " + SimpleDateFormat("EEEE, d MMMM yyyy", Locale.getDefault()).format(Date()) + "."
        if (t.contains("battery")) {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val charging = bm.isCharging
            return "Your battery is at $level percent" + (if (charging) " and charging." else ".") +
                (if (level < 20 && !charging) " Maybe plug me in soon?" else "")
        }
        if (Regex("\\b(who are you|your name|what are you)\\b").containsMatchIn(t))
            return "I'm Lumi, your little light inside this phone. I can open apps, make calls, set alarms, play music, and chat about anything!"
        if (Regex("^(hi|hello|hey|good (morning|afternoon|evening))\\b").containsMatchIn(t) && t.split(" ").size <= 3) {
            val n = prefs.userName
            return "Hey${if (n.isNotBlank()) " $n" else ""}! What can I do for you?"
        }
        if (Regex("^(thanks|thank you)").containsMatchIn(t)) return "Anytime! That's what I'm here for."

        // ---------- flashlight ----------
        if (t.contains("flashlight") || t.contains("torch") || t.contains("flash light")) {
            val on = !Regex("\\b(off|stop|disable)\\b").containsMatchIn(t)
            return if (setTorch(on)) (if (on) "Flashlight on." else "Flashlight off.")
                   else "I couldn't reach the flashlight, sorry."
        }

        // ---------- volume ----------
        if (Regex("\\b(unmute)\\b").containsMatchIn(t)) {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
            return "Sound is back on."
        }
        if (Regex("\\b(mute|silence)\\b").containsMatchIn(t)) {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
            return "Muted."
        }
        if (t.contains("volume")) {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            val newVol = when {
                Regex("\\b(max|full|maximum)\\b").containsMatchIn(t) -> max
                Regex("\\b(up|increase|louder|raise)\\b").containsMatchIn(t) -> (cur + max / 5).coerceAtMost(max)
                Regex("\\b(down|decrease|lower|reduce)\\b").containsMatchIn(t) -> (cur - max / 5).coerceAtLeast(0)
                else -> Regex("(\\d+)").find(t)?.value?.toIntOrNull()?.let { (it.coerceIn(0, 100) * max / 100) } ?: cur
            }
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, newVol, AudioManager.FLAG_SHOW_UI)
            return "Volume set to ${newVol * 100 / max.coerceAtLeast(1)} percent."
        }
        if (Regex("\\b(louder)\\b").containsMatchIn(t)) { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI); return "Louder!" }
        if (Regex("\\b(quieter|softer)\\b").containsMatchIn(t)) { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI); return "A bit quieter." }

        // ---------- alarms & timers ----------
        if (t.contains("alarm") && Regex("\\b(set|wake|create|make)\\b").containsMatchIn(t) || t.startsWith("wake me")) {
            val time = parseTime(t) ?: return "What time should I set the alarm for?"
            val i = Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, time.first)
                .putExtra(AlarmClock.EXTRA_MINUTES, time.second)
                .putExtra(AlarmClock.EXTRA_MESSAGE, "Lumi alarm")
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            return if (launch(i)) "Alarm set for ${fmt(time)}." else "I couldn't open your clock app."
        }
        if (t.contains("timer")) {
            val n = Regex("(\\d+)\\s*(second|sec|minute|min|hour|hr)").find(t)
                ?: return "How long should the timer be?"
            val amount = n.groupValues[1].toInt()
            val unit = n.groupValues[2]
            val secs = when { unit.startsWith("h") -> amount * 3600; unit.startsWith("m") -> amount * 60; else -> amount }
            val i = Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, secs)
                .putExtra(AlarmClock.EXTRA_MESSAGE, "Lumi timer")
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            return if (launch(i)) "Timer started for $amount ${unit.trimEnd('s')}${if (amount != 1) "s" else ""}." else "I couldn't open your clock app."
        }

        // ---------- calls & messages ----------
        Regex("^(call|phone|dial|ring)\\s+(.+)").find(t)?.let { m -> return call(m.groupValues[2]) }
        Regex("^(whatsapp)\\s+(.+?)\\s+(saying|that|say|message)\\s+(.+)").find(t)?.let { m ->
            return whatsapp(m.groupValues[2], m.groupValues[4])
        }
        Regex("^(text|message|sms|send a message to|send message to)\\s+(.+?)\\s+(saying|that|say)\\s+(.+)").find(t)?.let { m ->
            return sms(m.groupValues[2], m.groupValues[4])
        }

        // ---------- music controls ----------
        when {
            Regex("^(pause|stop)( the)?( music| song| it| playing)?$").containsMatchIn(t) -> return media(KeyEvent.KEYCODE_MEDIA_PAUSE, "Paused.")
            Regex("^(resume|continue|unpause)( the)?( music| song)?$|^play( the)? music$").containsMatchIn(t) -> return media(KeyEvent.KEYCODE_MEDIA_PLAY, "Playing.")
            Regex("^(next|skip)( song| track| this)?$|^play (the )?next( song)?$").containsMatchIn(t) -> return media(KeyEvent.KEYCODE_MEDIA_NEXT, "Next song.")
            Regex("^(previous|last|go back to the previous)( song| track)?$|^play (the )?previous( song)?$").containsMatchIn(t) -> return media(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Previous song.")
            Regex("what('s| is) (this|the) song|which song is (this|playing)").containsMatchIn(t) -> return nowPlaying()
        }

        // ---------- media, maps, web, camera ----------
        Regex("^play\\s+(.+?)(\\s+(on|in)\\s+(youtube music|youtube|spotify))?$").find(t)?.let { m ->
            return play(m.groupValues[1], m.groupValues[4])
        }
        Regex("^(navigate to|directions to|take me to|show me the way to)\\s+(.+)").find(t)?.let { m ->
            val ok = launch(Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(m.groupValues[2]))))
                || launch(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(m.groupValues[2]))))
            return if (ok) "Let's go! Starting directions to ${m.groupValues[2]}." else "I couldn't open maps."
        }
        Regex("^(search|google|look up|search for)\\s+(.+)").find(t)?.let { m ->
            val i = Intent(Intent.ACTION_WEB_SEARCH).putExtra("query", m.groupValues[2])
            return if (launch(i) || launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(m.groupValues[2])))))
                "Here's what I found for ${m.groupValues[2]}." else "I couldn't open the browser."
        }
        if (Regex("\\b(take|click) (a )?(photo|picture|pic|selfie)|open (the )?camera").containsMatchIn(t)) {
            return if (launch(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))) "Say cheese!" else "I couldn't open the camera."
        }

        // ---------- settings panels ----------
        if (Regex("\\b(wifi|wi-fi|wi fi)\\b").containsMatchIn(t))
            return if (launch(Intent(Settings.Panel.ACTION_WIFI))) "Here's your Wi-Fi." else null
        if (t.contains("bluetooth"))
            return if (launch(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))) "Opening Bluetooth." else null
        if (Regex("\\b(mobile data|internet)\\b").containsMatchIn(t) && !t.startsWith("search"))
            return if (launch(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY))) "Here are your internet settings." else null
        if (t.contains("brightness") || t.contains("display settings"))
            return if (launch(Intent(Settings.ACTION_DISPLAY_SETTINGS))) "Opening display settings." else null
        if (Regex("^open (the )?settings$").containsMatchIn(t))
            return if (launch(Intent(Settings.ACTION_SETTINGS))) "Opening settings." else null

        // ---------- open any app ----------
        Regex("^(open|launch|start|run)\\s+(the\\s+)?(.+?)( app)?$").find(t)?.let { m ->
            // "open camera and take a selfie" etc. is a multi-step request: let the Brain plan it.
            if (m.groupValues[3].contains(" and ")) return null
            return openApp(m.groupValues[3])
        }

        return null
    }

    // ================= helpers =================

    /** Which Quick Settings tile a sentence is about, with the names that tile might have. */
    private fun tileFor(t: String): Pair<String, List<String>>? = when {
        Regex("\\b(wifi|wi-fi|wi fi|wlan)\\b").containsMatchIn(t) -> "Wi-Fi" to listOf("wi-fi", "wifi", "wlan")
        t.contains("bluetooth") -> "Bluetooth" to listOf("bluetooth")
        Regex("mobile data|cellular data|\\bdata\\b").containsMatchIn(t) -> "mobile data" to listOf("mobile data", "cellular data", "data")
        Regex("airplane|aeroplane|flight mode").containsMatchIn(t) -> "airplane mode" to listOf("airplane", "aeroplane", "flight mode")
        t.contains("hotspot") -> "hotspot" to listOf("hotspot")
        Regex("\\b(location|gps)\\b").containsMatchIn(t) -> "location" to listOf("location")
        Regex("do not disturb|\\bdnd\\b").containsMatchIn(t) -> "Do not disturb" to listOf("do not disturb", "dnd")
        Regex("auto.?rotat|rotation").containsMatchIn(t) -> "auto-rotate" to listOf("auto-rotate", "auto rotate", "rotation")
        t.contains("dark mode") -> "dark mode" to listOf("dark mode")
        Regex("battery saver|power sav").containsMatchIn(t) -> "battery saver" to listOf("battery saver", "power saving", "power saver")
        Regex("\\bnfc\\b").containsMatchIn(t) -> "NFC" to listOf("nfc")
        else -> null
    }

    private fun clean(s: String): String = s.lowercase(Locale.getDefault())
        .replace(Regex("[?!.,]"), " ")
        .replace(Regex("^\\s*(hey |hi |ok |okay )?(lumi|loomy|lumy|loomi|lumee)\\b"), "")
        .replace(Regex("\\b(please|can you|could you|would you|for me)\\b"), "")
        .replace(Regex("\\s+"), " ").trim()

    private fun launch(i: Intent): Boolean = try {
        ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
    } catch (e: ActivityNotFoundException) { false } catch (e: SecurityException) { false }

    private fun withHands(block: (LumiAccessibilityService) -> String): String {
        val s = LumiAccessibilityService.instance
            ?: run {
                launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                return "I need permission for that first. Turn on Lumi in the accessibility settings I just opened."
            }
        return block(s)
    }

    private fun runPower(restart: Boolean): String = withHands {
        it.powerAction(restart)
        if (restart) "Restarting now. See you in a moment!" else "Goodnight! Switching off."
    }

    private fun setTorch(on: Boolean): Boolean = try {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.first { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
        cm.setTorchMode(id, on); true
    } catch (e: Exception) { false }

    private fun openApp(name: String): String {
        val wanted = name.replace(" ", "")
        val pm = ctx.packageManager
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val best = apps.map { it to it.loadLabel(pm).toString() }
            .map { (ri, label) -> Triple(ri, label, score(label.lowercase().replace(" ", ""), wanted)) }
            .filter { it.third > 0 }
            .maxByOrNull { it.third }
            ?: return "I couldn't find an app called $name."
        val intent = pm.getLaunchIntentForPackage(best.first.activityInfo.packageName) ?: return "I couldn't open ${best.second}."
        launch(intent)
        return "Opening ${best.second}."
    }

    private fun score(label: String, wanted: String): Int = when {
        label == wanted -> 100
        label.startsWith(wanted) -> 80
        label.contains(wanted) -> 60
        wanted.contains(label) && label.length >= 3 -> 40
        else -> 0
    }

    /** Returns (displayName, number) for a spoken name or number. */
    private fun findNumber(who: String): Pair<String, String>? {
        val digits = who.replace(Regex("[^0-9+]"), "")
        if (digits.length >= 3) return who to digits
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val uri = Uri.withAppendedPath(ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, Uri.encode(who))
        ctx.contentResolver.query(uri, arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0) to c.getString(1)
        }
        return null
    }

    private fun call(who: String): String {
        val found = findNumber(who) ?: return noContact(who)
        val canCall = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val i = Intent(if (canCall) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(found.second)))
        return if (launch(i)) "Calling ${found.first}." else "I couldn't start the call."
    }

    private fun sms(who: String, text: String): String {
        val found = findNumber(who) ?: return noContact(who)
        val canSend = ContextCompat.checkSelfPermission(ctx, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
        if (!canSend) {
            val i = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(found.second))).putExtra("sms_body", text)
            return if (launch(i)) "Your message to ${found.first} is ready. Tap send, or allow SMS permission so I can send it myself." else "I couldn't open messages."
        }
        val send = {
            try {
                @Suppress("DEPRECATION")
                val sm = if (android.os.Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java) else SmsManager.getDefault()
                sm.sendMultipartTextMessage(found.second, null, sm.divideMessage(text), null, null)
                "Sent to ${found.first}!"
            } catch (e: Exception) { "Sorry, the message didn't go through." }
        }
        return if (prefs.confirmSend) confirm("Send \"$text\" to ${found.first}? Say yes to send.", send) else send()
    }

    private fun whatsapp(who: String, text: String): String {
        val found = findNumber(who) ?: return noContact(who)
        var num = found.second.replace(Regex("[^0-9+]"), "")
        if (!num.startsWith("+") && num.length == 10) num = "91$num" // assume India for 10-digit numbers
        num = num.removePrefix("+")
        val go = {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$num?text=" + Uri.encode(text)))
            if (!launch(i)) "I couldn't open WhatsApp."
            else {
                val hands = LumiAccessibilityService.instance
                if (hands == null) "WhatsApp message to ${found.first} is ready. Tap send. Turn on phone control and I'll send them myself."
                else {
                    needsBackground = true
                    hands.pressWhatsAppSend { ok -> if (!ok) speakLater("I couldn't press send in WhatsApp, please tap it.") }
                    "Sending to ${found.first} on WhatsApp."
                }
            }
        }
        return if (prefs.confirmSend) confirm("WhatsApp \"$text\" to ${found.first}? Say yes to send.", go) else go()
    }

    private fun noContact(who: String): String =
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED)
            "I need permission to see your contacts first. Open me and allow contacts."
        else "I couldn't find $who in your contacts."

    private fun installed(pkg: String) = try { ctx.packageManager.getPackageInfo(pkg, 0); true } catch (_: Exception) { false }

    /** Spotify if you have it (or asked for it), otherwise YouTube. "any song" just starts some music. */
    private fun play(what0: String, where0: String): String {
        val anySong = Regex("^(any|some|a|random)( good)? (song|music|songs)$|^(something|music|songs|anything)$").containsMatchIn(what0)
        val what = if (anySong) "" else what0
        val where = where0.ifBlank { if (installed(SPOTIFY)) "spotify" else "youtube" }
        if (where == "spotify") {
            // 1) Through Spotify's media controls: works even when the phone is locked.
            if (playFromSearchViaSession(SPOTIFY, what)) return if (anySong) "Playing some music on Spotify." else "Playing $what on Spotify."
            // 2) Open Spotify and ask it to play the top result.
            val i = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
                .setPackage(SPOTIFY)
                .putExtra(SearchManager.QUERY, what)
                .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            if (launch(i)) return if (anySong) "Playing some music on Spotify." else "Playing $what on Spotify."
            if (launch(Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:" + Uri.encode(what))))) return "Here's $what on Spotify."
        }
        if (where == "youtube music" && launch(Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
                .setPackage("com.google.android.apps.youtube.music").putExtra(SearchManager.QUERY, what))) return "Playing $what on YouTube Music."
        val q = what.ifBlank { "trending songs" }
        val yt = Intent(Intent.ACTION_SEARCH).setPackage("com.google.android.youtube").putExtra(SearchManager.QUERY, q)
        if (launch(yt)) return "Finding $q on YouTube."
        return if (launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q)))))
            "Finding $q on YouTube." else "I couldn't open YouTube."
    }

    private fun sessions() = try {
        val msm = ctx.getSystemService(MediaSessionManager::class.java)
        msm.getActiveSessions(ComponentName(ctx, LumiNotificationListener::class.java))
    } catch (_: Exception) { emptyList() }   // needs notification access

    private fun playFromSearchViaSession(pkg: String, query: String): Boolean {
        val c = sessions().firstOrNull { it.packageName == pkg } ?: return false
        val actions = c.playbackState?.actions ?: 0L
        if (actions and PlaybackState.ACTION_PLAY_FROM_SEARCH == 0L) return false
        c.transportControls.playFromSearch(query, Bundle())
        return true
    }

    private fun media(key: Int, say: String): String {
        val c = sessions().firstOrNull()
        if (c != null) {
            val tc = c.transportControls
            when (key) {
                KeyEvent.KEYCODE_MEDIA_PAUSE -> tc.pause()
                KeyEvent.KEYCODE_MEDIA_PLAY -> tc.play()
                KeyEvent.KEYCODE_MEDIA_NEXT -> tc.skipToNext()
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> tc.skipToPrevious()
            }
        } else {
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        }
        return say
    }

    private fun nowPlaying(): String {
        val md = sessions().firstOrNull()?.metadata ?: return "Nothing seems to be playing right now."
        val title = md.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) ?: return "I can't tell what's playing."
        val artist = md.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST)
        return "This is $title" + (if (!artist.isNullOrBlank()) " by $artist." else ".")
    }

    /** Understands "6", "6:30", "6 30 pm", "7 pm", "half past 6", "18:45". */
    private fun parseTime(t: String): Pair<Int, Int>? {
        val s = t.replace("a.m", "am").replace("p.m", "pm").replace("o'clock", "").replace("oclock", "")
        Regex("half past (\\d{1,2})").find(s)?.let { return adjust(it.groupValues[1].toInt(), 30, s) }
        Regex("quarter past (\\d{1,2})").find(s)?.let { return adjust(it.groupValues[1].toInt(), 15, s) }
        val m = Regex("(\\d{1,2})(?:[:. ](\\d{2}))?\\s*(am|pm)?").findAll(s).lastOrNull { it.groupValues[1].isNotEmpty() } ?: return null
        val h = m.groupValues[1].toInt()
        val min = m.groupValues[2].toIntOrNull() ?: 0
        if (h > 23 || min > 59) return null
        return adjust(h, min, s, m.groupValues[3])
    }

    private fun adjust(h0: Int, min: Int, s: String, ampm: String = ""): Pair<Int, Int> {
        var h = h0
        val pm = ampm == "pm" || Regex("\\b(pm|evening|night|afternoon)\\b").containsMatchIn(s)
        val am = ampm == "am" || Regex("\\b(am|morning)\\b").containsMatchIn(s)
        if (pm && h < 12) h += 12
        if (am && h == 12) h = 0
        return h to min
    }

    private fun fmt(t: Pair<Int, Int>): String {
        val h12 = if (t.first % 12 == 0) 12 else t.first % 12
        return "$h12:${"%02d".format(t.second)} ${if (t.first < 12) "AM" else "PM"}"
    }
}
