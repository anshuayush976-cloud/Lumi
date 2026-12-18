package com.lumi.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.SpeechService
import java.util.Locale
import kotlin.concurrent.thread

/**
 * "Hey Lumi". Two engines:
 *  - Offline (Vosk): works with the screen OFF and on the lock screen, no beeps, no data.
 *    Used once the 36 MB offline model is downloaded from Lumi's settings.
 *  - Google: fallback before the model is downloaded; works while the screen is on.
 * When it hears Lumi's name it opens Lumi (over the lock screen if needed), and if a
 * command follows the name ("Lumi, open YouTube") Lumi runs it straight away.
 */
class WakeWordService : Service() {

    companion object {
        const val EXTRA_COMMAND = "lumi_command"
        const val EXTRA_WAKE = "lumi_wake"
        /** True while Lumi's own screen is using the microphone. */
        @Volatile var paused = false
        var running = false
            private set
        var offline = false
            private set

        // How speech recognition tends to hear "Lumi"
        val NAME = Regex("\\b(hey |hi |ok |okay )?(lumi|loomy|lumy|loomi|lumee|lumie|lummy|loomie|lu me|loo me|lou me|looney|loony|lumia|lumi's|lou mee|blue me)\\b", RegexOption.IGNORE_CASE)

        fun start(ctx: Context) = ContextCompat.startForegroundService(ctx, Intent(ctx, WakeWordService::class.java))
        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, WakeWordService::class.java))
        fun restart(ctx: Context) { stop(ctx); Handler(Looper.getMainLooper()).postDelayed({ start(ctx) }, 500) }
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var audio: AudioManager
    private lateinit var power: PowerManager
    private var wakeLock: PowerManager.WakeLock? = null

    // Google engine
    private var recognizer: SpeechRecognizer? = null
    private var mutedBeep = false

    // Vosk engine
    private var model: Model? = null
    private var vosk: SpeechService? = null
    private var lastWake = 0L

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onCreate() {
        super.onCreate()
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        power = getSystemService(POWER_SERVICE) as PowerManager
        running = true
        offline = VoskModel.isReady(this)
        val notif = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) startForeground(7, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(7, notif)
        } catch (e: Exception) { running = false; stopSelf(); return }   // no mic permission yet: don't crash Lumi

        if (offline) startOffline() else googleLoop()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("wake", "Hey Lumi", NotificationManager.IMPORTANCE_MIN))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, "wake")
            .setSmallIcon(R.drawable.ic_lumi)
            .setContentTitle("Lumi is listening for her name")
            .setContentText(if (offline) "Say \"Hey Lumi\" anytime, even with the screen off" else "Say \"Hey Lumi\" while the screen is on")
            .setContentIntent(open)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }

    // ===================== Offline engine (Vosk) =====================

    private fun startOffline() {
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lumi:wake").apply { setReferenceCounted(false); acquire() }
        thread {
            try {
                LibVosk.setLogLevel(LogLevel.WARNINGS)
                model = Model(VoskModel.dir(this).absolutePath)
                handler.post { voskTick() }
            } catch (e: Exception) {
                handler.post { offline = false; googleLoop() }
            }
        }
    }

    /** Keeps Vosk listening except while Lumi's own screen has the mic. */
    private fun voskTick() {
        if (!running) return
        if (paused) { stopVosk() }
        else if (vosk == null) {
            try {
                val rec = Recognizer(model, 16000f)
                vosk = SpeechService(rec, 16000f).also { it.startListening(voskListener) }
            } catch (e: Exception) { stopVosk() }
        }
        handler.postDelayed({ voskTick() }, 1000)
    }

    private fun stopVosk() {
        try { vosk?.stop(); vosk?.shutdown() } catch (_: Exception) {}
        vosk = null
    }

    private val voskListener = object : org.vosk.android.RecognitionListener {
        override fun onPartialResult(hypothesis: String?) {
            val text = parse(hypothesis, "partial")
            // React to the name fast, from the partial result
            if (NAME.containsMatchIn(text) && text.trim().split(" ").size <= 3) wake(text, allowCommand = false)
        }
        override fun onResult(hypothesis: String?) {
            val text = parse(hypothesis, "text")
            if (NAME.containsMatchIn(text)) wake(text, allowCommand = true)
        }
        override fun onFinalResult(hypothesis: String?) {}
        override fun onError(exception: Exception?) { handler.post { stopVosk() } }
        override fun onTimeout() { handler.post { stopVosk() } }
    }

    private fun parse(json: String?, key: String) = try { JSONObject(json ?: "{}").optString(key) } catch (_: Exception) { "" }

    // ===================== Google engine (fallback) =====================

    private fun googleLoop() {
        if (!running || offline) return
        if (paused || !power.isInteractive) {
            destroyRecognizer()
            handler.postDelayed({ googleLoop() }, 1500)
            return
        }
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply { setRecognitionListener(googleListener) }
        }
        muteBeep(true)
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        try { recognizer?.startListening(i) } catch (e: Exception) { googleAgain(2000) }
    }

    private fun googleAgain(delay: Long = 250) {
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({ googleLoop() }, delay)
    }

    private val googleListener = object : RecognitionListener {
        override fun onReadyForSpeech(p: Bundle?) { handler.postDelayed({ muteBeep(false) }, 400) }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rms: Float) {}
        override fun onBufferReceived(b: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(b: Bundle?) {}
        override fun onEvent(t: Int, b: Bundle?) {}
        override fun onError(error: Int) {
            muteBeep(false)
            googleAgain(if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == 10) 3000 else 300)
        }
        override fun onResults(b: Bundle?) {
            muteBeep(false)
            val hit = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty().firstOrNull { NAME.containsMatchIn(it) }
            if (hit != null) { destroyRecognizer(); wake(hit, allowCommand = true); googleAgain(3000) } else googleAgain()
        }
    }

    /** The recognizer beeps every time it starts; hush it so "Hey Lumi" mode isn't noisy. */
    private fun muteBeep(mute: Boolean) {
        if (mute == mutedBeep) return
        mutedBeep = mute
        try { audio.adjustStreamVolume(AudioManager.STREAM_SYSTEM, if (mute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0) } catch (_: Exception) {}
    }

    private fun destroyRecognizer() {
        try { recognizer?.cancel(); recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
    }

    // ===================== waking Lumi =====================

    private fun wake(heard: String, allowCommand: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastWake < 4000) return
        lastWake = now
        handler.post {
            if (offline) { stopVosk(); paused = true; handler.postDelayed({ if (!MainActivity.visible) paused = false }, 6000) }
            val m = NAME.find(heard)
            val after = if (m == null) "" else heard.substring(m.range.last + 1)
                .replace(Regex("^[\\s,.!]*(wake up|are you there|you there)?[\\s,.!]*", RegexOption.IGNORE_CASE), "").trim()
            val open = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_WAKE, true)
            // The offline model is tuned for the name; Google's ears are better for the command itself.
            if (allowCommand && !offline && after.split(" ").size >= 2) open.putExtra(EXTRA_COMMAND, after)
            // Android lets background apps open screens when Lumi's phone control (accessibility) is on.
            try { (LumiAccessibilityService.instance ?: this).startActivity(open) } catch (_: Exception) {}
        }
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        destroyRecognizer()
        stopVosk()
        try { model?.close() } catch (_: Exception) {}
        muteBeep(false)
        try { wakeLock?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
