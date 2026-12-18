package com.lumi.assistant

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object { @Volatile var visible = false }

    private lateinit var prefs: Prefs
    private lateinit var commands: CommandProcessor
    private lateinit var brain: Brain
    private lateinit var voice: NiceVoice
    private var speakJob: kotlinx.coroutines.Job? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var listenAfterSpeaking = false
    private var lastUtterance = ""
    private var readingJob: kotlinx.coroutines.Job? = null
    private var lastStories: List<News.Story> = emptyList()

    private lateinit var orb: View
    private lateinit var status: TextView
    private lateinit var chat: LinearLayout
    private lateinit var scroll: ScrollView
    private var pulse: ObjectAnimator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = Prefs(this)
        commands = CommandProcessor(this, prefs)
        commands.speakLater = { msg -> runOnUiThread { addBubble(msg, fromUser = false); say(msg) } }
        brain = Brain(prefs)
        voice = NiceVoice(prefs)

        orb = findViewById(R.id.orb)
        status = findViewById(R.id.txtStatus)
        chat = findViewById(R.id.chat)
        scroll = findViewById(R.id.scroll)
        val input = findViewById<EditText>(R.id.input)

        orb.setOnClickListener { if (listening) stopListening() else startListening() }
        findViewById<Button>(R.id.btnSend).setOnClickListener { sendTyped(input) }
        input.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEND) { sendTyped(input); true } else false
        }
        findViewById<ImageButton>(R.id.btnSettings).setOnClickListener { showSettings() }

        tts = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) {
                tts?.language = Locale.getDefault()
                pickSweetPhoneVoice()
                tts?.setPitch(1.12f)   // a little brighter = a little sweeter
                tts?.setSpeechRate(0.97f)
                ttsReady = true
            }
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { runOnUiThread { afterSpeech(id) } }
            @Deprecated("Deprecated in Java") override fun onError(id: String?) {}
        })

        askPermissions()
        idleGlow()
        // Start "Hey Lumi" quietly if the mic is already allowed; otherwise it starts once you tap Allow.
        if (prefs.wakeWord && !WakeWordService.running && hasMic()) startWake()

        if (prefs.apiKey.isBlank() && prefs.orKey.isBlank()) {
            addBubble("Hi! I'm Lumi ✨ Tap Mochi and talk to me. To chat about anything, add your free Gemini or OpenRouter key in settings (top right).", fromUser = false)
        } else {
            addBubble("Hi${if (prefs.userName.isNotBlank()) " ${prefs.userName}" else ""}! Tap Mochi and talk to me ✨", fromUser = false)
        }
        handleLaunch(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLaunch(intent)
    }

    /** Opened by the assistant gesture / long-press power: start listening right away, like Siri. */
    private fun handleLaunch(i: Intent?) {
        if (i?.action == Intent.ACTION_SEND) {
            // Shared an article link to Lumi from Chrome / a news app -> read it aloud.
            val shared = i.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            i.action = Intent.ACTION_MAIN
            Regex("https?://\\S+").find(shared)?.value?.let { url -> orb.postDelayed({ readUrl(url) }, 300) }
            return
        }
        if (i?.getBooleanExtra(WakeWordService.EXTRA_WAKE, false) == true || i?.action == Intent.ACTION_ASSIST) {
            stopReading()             // "Hey Lumi" while she's reading = stop and listen
            setShowWhenLocked(true)   // "Hey Lumi" works on the lock screen too
            setTurnScreenOn(true)
        }
        val cmd = i?.getStringExtra(WakeWordService.EXTRA_COMMAND)
        i?.removeExtra(WakeWordService.EXTRA_COMMAND)
        if (!cmd.isNullOrBlank()) {
            orb.postDelayed({ process(cmd) }, 300)          // "Lumi, open YouTube" -> just do it
        } else if (i?.action == Intent.ACTION_ASSIST || i?.action == Intent.ACTION_VOICE_COMMAND ||
            i?.getBooleanExtra(WakeWordService.EXTRA_WAKE, false) == true) {
            i.removeExtra(WakeWordService.EXTRA_WAKE)
            orb.postDelayed({
                startListening()   // straight to listening (short beep) so you can talk right away
            }, 150)
        }
    }

    // While Lumi's screen is open it owns the microphone; the wake-word listener waits.
    override fun onResume() { super.onResume(); visible = true; WakeWordService.paused = true }
    override fun onPause() { super.onPause(); visible = false; WakeWordService.paused = false }

    // ---------------- listening ----------------

    private fun startListening() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            notice("I need the microphone to hear you. Please tap Allow. If no popup appears, open Settings > Apps > Lumi > Permissions > Microphone > Allow.")
            askPermissions(); return
        }
        stopReading()
        recognizer?.destroy()
        recognizer = makeRecognizer()
        if (recognizer == null) {
            // No speech service Lumi can use directly: use Google's own voice-typing popup instead.
            if (!listenWithPopup()) notice("Your phone has no speech recognition. Please install or update the \"Google\" app and \"Speech Recognition & Synthesis from Google\" from the Play Store, then try again.")
            return
        }
        recognizer?.setRecognitionListener(listener)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        try { recognizer?.startListening(intent) } catch (e: Exception) {
            if (!listenWithPopup()) notice("I couldn't start listening: ${e.message}")
            return
        }
        listening = true
        status.text = "Listening… 👂"
        listeningGlow()
    }

    /** Picks a speech service that exists on this phone: Google's first, then any other, then on-device. */
    private fun makeRecognizer(): SpeechRecognizer? {
        val google = android.content.ComponentName("com.google.android.googlequicksearchbox",
            "com.google.android.voicesearch.serviceapi.GoogleRecognitionService")
        val services = packageManager.queryIntentServices(Intent(android.speech.RecognitionService.SERVICE_INTERFACE), 0)
            .map { android.content.ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }
        return try {
            when {
                services.contains(google) -> SpeechRecognizer.createSpeechRecognizer(this, google)
                SpeechRecognizer.isRecognitionAvailable(this) -> SpeechRecognizer.createSpeechRecognizer(this)
                services.isNotEmpty() -> SpeechRecognizer.createSpeechRecognizer(this, services.first())
                android.os.Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this) ->
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                else -> null
            }
        } catch (_: Exception) { null }
    }

    private val popupLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
        idleGlow(); status.text = "Tap me and talk ✨"
        val heard = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
        if (heard.isNotBlank()) process(heard)
    }

    /** Google's voice-typing popup: works on phones where Lumi can't use the speech service directly. */
    private fun listenWithPopup(): Boolean = try {
        popupLauncher.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Lumi is listening…"))
        status.text = "Listening… 👂"; true
    } catch (_: Exception) { false }

    /** Shows a problem as a chat bubble AND says it, so Lumi never fails silently. */
    private fun notice(msg: String) {
        addBubble(msg, fromUser = false)
        status.text = "Tap me and talk ✨"
        idleGlow()
        say(msg)
    }

    private fun stopListening() {
        recognizer?.stopListening()
        listening = false
        status.text = "Tap me and talk ✨"
        idleGlow()
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(p: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rms: Float) {
            // Mochi squishes as you talk: wider and shorter with your voice
            val s = rms.coerceIn(0f, 10f) / 50f
            orb.scaleX = 1f + s; orb.scaleY = 1f - s
        }
        override fun onBufferReceived(b: ByteArray?) {}
        override fun onEndOfSpeech() { status.text = "Thinking… 💭" }
        override fun onError(error: Int) {
            listening = false
            idleGlow()
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> status.text = "I didn't catch that. Tap to try again ✨"
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> notice("I need internet to understand you right now. Please check your connection.")
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> notice("I need microphone permission. Open Settings > Apps > Lumi > Permissions > Microphone > Allow.")
                SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_SERVER, 12, 13 /* language not supported/unavailable */ ->
                    if (!listenWithPopup()) notice("My speech service had a problem (code $error). Please update the Google app from the Play Store.")
                else -> status.text = "Tap me and talk ✨ (code $error)"
            }
        }
        override fun onPartialResults(b: Bundle?) {
            b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let {
                if (it.isNotBlank()) status.text = "“$it”"
            }
        }
        override fun onResults(b: Bundle?) {
            listening = false
            val heard = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            if (heard.isBlank()) { idleGlow(); status.text = "I didn't catch that ✨"; return }
            process(heard)
        }
        override fun onEvent(t: Int, b: Bundle?) {}
    }

    // ---------------- thinking & speaking ----------------

    private fun sendTyped(input: EditText) {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        input.setText("")
        process(text, spoken = false)
    }

    private fun process(text: String, spoken: Boolean = true) {
        addBubble(text, fromUser = true)
        thinkingGlow()
        status.text = "Thinking… 💭"

        if (tryReading(text)) return
        val local = commands.handle(text)
        if (local != null && !local.startsWith(CommandProcessor.SCREEN_PREFIX)) { reply(local, spoken, commands.needsBackground); return }

        lifecycleScope.launch {
            val question = local?.removePrefix(CommandProcessor.SCREEN_PREFIX) ?: text
            val thought = brain.think(question)
            var problem: String? = null
            var background = false
            thought.commands.forEachIndexed { n, c ->
                if (n > 0) kotlinx.coroutines.delay(1800) // let each step finish (apps opening, panels sliding)
                if (tryReading(c)) return@launch
                val r = commands.handle(c)
                background = background || commands.needsBackground
                if (r != null && problem == null &&
                    Regex("permission|couldn't|need|which|what time|how long|say yes", RegexOption.IGNORE_CASE).containsMatchIn(r)) problem = r
            }
            reply(problem ?: thought.say, spoken, background)
        }
    }

    private fun reply(text: String, spoken: Boolean, stepAside: Boolean = false) {
        addBubble(text, fromUser = false)
        // Tap/scroll/type/WhatsApp act on the app behind Lumi, so get out of the way.
        if (stepAside) orb.postDelayed({ moveTaskToBack(true) }, 300)
        idleGlow()
        status.text = "Tap me and talk ✨"
        // If Lumi asked a question, keep the conversation going hands-free.
        listenAfterSpeaking = spoken && !stepAside && (text.trim().endsWith("?") || text.contains("say yes", ignoreCase = true))
        say(text)
    }

    private fun afterSpeech(id: String?) {
        if (id != lastUtterance) return   // wait for the last piece of a long reading
        if (readingJob?.isActive != true && status.text.startsWith("Reading")) status.text = "Tap me and talk ✨"
        if (listenAfterSpeaking) { listenAfterSpeaking = false; startListening() }
    }

    /** Short replies use Lumi's sweet Gemini voice; if that's unavailable, the phone's voice. */
    private fun say(text: String) {
        val id = "lumi-${System.currentTimeMillis()}"
        lastUtterance = id
        tts?.stop(); voice.stop(); speakJob?.cancel()
        speakJob = lifecycleScope.launch {
            val clean = text.replace(Regex("[\\p{So}\\p{Cn}]"), "").trim()
            if (voice.speak(clean)) { afterSpeech(id); return@launch }
            if (lastUtterance == id && ttsReady) tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, id)
        }
    }

    /** Chooses the phone's most natural-sounding female English voice, if it has one. */
    private fun pickSweetPhoneVoice() {
        val voices = try { tts?.voices.orEmpty() } catch (_: Exception) { emptySet() }
        val femaleIds = listOf("female", "en-in-x-ahp", "en-in-x-cxx", "en-in-x-ena", "en-us-x-tpf", "en-us-x-sfg", "en-us-x-tpc", "en-gb-x-gba")
        val best = voices
            .filter { it.locale.language == "en" && !it.isNetworkConnectionRequired }
            .sortedWith(compareBy({ v -> femaleIds.indexOfFirst { v.name.contains(it, true) }.let { if (it < 0) 99 else it } },
                { v -> if (v.locale.country == "IN") 0 else 1 }, { v -> -v.quality }))
            .firstOrNull { v -> femaleIds.any { v.name.contains(it, true) } }
        if (best != null) tts?.voice = best
    }

    // ---------------- reading aloud: newspapers & articles ----------------

    /** Queues a long text, piece by piece (TTS can't take a whole article at once). */
    private fun speakLong(text: String) {
        if (!ttsReady) return
        val max = (TextToSpeech.getMaxSpeechInputLength() - 100).coerceAtMost(3500)
        val pieces = ArrayList<String>()
        val sb = StringBuilder()
        for (sentence in text.split(Regex("(?<=[.!?])\\s+|\\n+"))) {
            if (sb.length + sentence.length > max && sb.isNotEmpty()) { pieces += sb.toString(); sb.clear() }
            sb.append(sentence.take(max)).append(' ')
        }
        if (sb.isNotBlank()) pieces += sb.toString()
        for (p in pieces) {
            lastUtterance = "read-${System.nanoTime()}"
            tts?.speak(p, TextToSpeech.QUEUE_ADD, null, lastUtterance)
        }
    }

    private fun stopReading() {
        readingJob?.cancel(); readingJob = null
        speakJob?.cancel(); voice.stop()
        tts?.stop()
    }

    private val ORDINALS = mapOf("first" to 1, "second" to 2, "third" to 3, "fourth" to 4, "fifth" to 5, "sixth" to 6,
        "seventh" to 7, "eighth" to 8, "ninth" to 9, "tenth" to 10, "one" to 1, "two" to 2, "three" to 3, "four" to 4,
        "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10)

    private fun storyNumber(t: String): Int? {
        Regex("\\b(\\d{1,2})\\b").find(t)?.let { return it.value.toInt() }
        return ORDINALS.entries.firstOrNull { Regex("\\b${it.key}\\b").containsMatchIn(t) }?.value
    }

    /** Handles news and read-aloud requests. Returns true if it took the request. */
    private fun tryReading(text: String): Boolean {
        val t = text.lowercase().replace(Regex("^\\s*(hey |hi |ok )?lumi[,\\s]*"), "")

        // Picking from the headlines Lumi just read
        if (lastStories.isNotEmpty()) {
            if (Regex("^(read )?(them )?all( of them| stories| the stories)?$|read (them )?all|read everything|whole (paper|newspaper)").containsMatchIn(t.trim())) {
                readStories(lastStories, intro = "Reading all ${lastStories.size} stories."); return true
            }
            val n = storyNumber(t)
            if (n != null && n in 1..lastStories.size && (t.trim().split(" ").size <= 3 || Regex("\\b(read|story|number|news|headline)\\b").containsMatchIn(t)) &&
                !Regex("\\b(minute|minutes|second|seconds|hour|hours|am|pm|percent|alarm|timer|volume|brightness|call)\\b").containsMatchIn(t)) {
                readStories(listOf(lastStories[n - 1]), intro = null); return true
            }
        }

        // "Read today's Hindustan Times", "news about cricket", "read the newspaper from the start"
        if (Regex("\\b(news|headlines|newspaper|paper|hindustan times|times of india|the hindu|ndtv|indian express)\\b").containsMatchIn(t) &&
            Regex("\\b(read|tell|what|today|latest|give|top|from|any|news)\\b").containsMatchIn(t) &&
            !Regex("notification|whatsapp").containsMatchIn(t)) {
            val paper = News.paperIn(t)
            val topic = Regex("news (about|on|regarding) (.+)").find(t)?.groupValues?.get(2)
            val fullFromStart = Regex("from (the )?(start|starting|beginning)|full (paper|newspaper)|whole|read (me )?(the |today's )?(whole |full )?(newspaper|paper)|read everything|all (the )?(news|stories)").containsMatchIn(t)
            readNews(paper, topic, fullFromStart); return true
        }

        // "Read this page / article / screen aloud" -> word for word
        if (Regex("read (this|the|it|that)( page| article| screen| post| story)?( out| aloud| out loud)|read (this|the) (page|article|screen|post|story)").containsMatchIn(t)) {
            val hands = LumiAccessibilityService.instance
            if (hands == null) { reply("Turn on phone control in my settings so I can see your screen.", true); return true }
            val (_, screen) = hands.readScreen()
            if (screen.isBlank()) { reply("I can't see any text on the screen right now.", true); return true }
            addBubble("Reading your screen 📖", fromUser = false)
            status.text = "Reading… tap the orb to stop 📖"
            idleGlow(); stopReading(); speakLong(screen)
            return true
        }
        return false
    }

    private fun readNews(paper: String?, topic: String?, fullFromStart: Boolean) {
        stopReading()
        status.text = "Fetching the news… 📰"
        thinkingGlow()
        readingJob = lifecycleScope.launch {
            val stories = News.stories(paper, topic, max = if (fullFromStart) 8 else 10)
            idleGlow()
            if (stories.isEmpty()) { reply("I couldn't get the news right now. Please check your internet.", true); return@launch }
            lastStories = stories
            val from = paper ?: "today's top news"
            if (fullFromStart) {
                readStories(stories, intro = "Here's ${if (paper != null) "today's $paper" else from}, from the start.")
                return@launch
            }
            addBubble(stories.mapIndexed { i, s -> "${i + 1}. ${s.title}" }.joinToString("\n"), fromUser = false)
            status.text = "Reading… tap the orb to stop 📰"
            lastUtterance = ""
            tts?.stop()
            speakLong("Here are the top headlines from $from. " +
                stories.mapIndexed { i, s -> "Number ${i + 1}. ${s.title}." }.joinToString(" "))
            listenAfterSpeaking = true
            speakLong("Which one should I read in full? Say a number, or say read all.")
        }
    }

    /** Reads each story's full article, one after another. */
    private fun readStories(stories: List<News.Story>, intro: String?) {
        stopReading()
        status.text = "Reading… tap the orb to stop 📰"
        readingJob = lifecycleScope.launch {
            if (intro != null) { addBubble(intro, fromUser = false); speakLong(intro) }
            stories.forEachIndexed { i, s ->
                val body = if (s.link.isNotBlank()) News.article(s.link) else null
                addBubble("📰 ${s.title}", fromUser = false)
                val text = body ?: "${s.title}. ${s.summary}. I couldn't open the full article, so that's the summary."
                if (i > 0) speakLong("Next story.")
                speakLong(text)
            }
            speakLong("That's all for now.")
        }
    }

    private fun readUrl(url: String) {
        stopReading()
        addBubble("Reading this article for you 📖", fromUser = false)
        status.text = "Opening the article… 📖"
        readingJob = lifecycleScope.launch {
            val body = News.article(url)
            if (body == null) { reply("I couldn't open that article. It may be behind a paywall or need a login.", true); return@launch }
            status.text = "Reading… tap the orb to stop 📖"
            speakLong(body)
        }
    }

    // ---------------- UI bits ----------------

    private fun addBubble(text: String, fromUser: Boolean) {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 16f
            setTextColor(ContextCompat.getColor(context, if (fromUser) R.color.bg else R.color.text))
            setBackgroundResource(R.drawable.bubble)
            if (fromUser) background.setTint(ContextCompat.getColor(context, R.color.lumi))
            setPadding(36, 24, 36, 24)
        }
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = if (fromUser) Gravity.END else Gravity.START
            topMargin = 16
            if (fromUser) marginStart = 80 else marginEnd = 80
        }
        chat.addView(tv, lp)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun animateOrb(scale: Float, ms: Long) {
        pulse?.cancel()
        orb.scaleX = 1f; orb.scaleY = 1f
        pulse = ObjectAnimator.ofPropertyValuesHolder(orb,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, scale),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, scale)).apply {
            duration = ms
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }
    private var bounce: ObjectAnimator? = null
    /** Mochi bounces gently while waiting. */
    private fun idleGlow() {
        orb.alpha = 1f; animateOrb(1.04f, 1600)
        if (bounce == null) bounce = ObjectAnimator.ofFloat(orb, View.TRANSLATION_Y, 0f, -14f).apply {
            duration = 900; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE; start()
        }
    }
    private fun listeningGlow() { pulse?.cancel(); bounce?.cancel(); bounce = null; orb.translationY = 0f; orb.alpha = 1f }
    private fun thinkingGlow() { orb.alpha = 0.85f; animateOrb(1.12f, 450) }

    private fun showSettings() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        val name = EditText(this).apply { hint = "Your name (so Lumi can greet you)"; setText(prefs.userName) }
        val key = EditText(this).apply { hint = "Gemini API key (optional with OpenRouter; gives the sweet voice)"; setText(prefs.apiKey) }
        val model = EditText(this).apply { hint = "Model"; setText(prefs.model) }
        val access = Button(this).apply {
            text = if (LumiAccessibilityService.isOn) "Phone control: ON ✓" else "Turn on phone control (lock, power off…)"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        val assistant = Button(this).apply {
            text = "Make Lumi my default assistant"
            setOnClickListener { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }
        }
        val wake = com.google.android.material.switchmaterial.SwitchMaterial(this).apply {
            text = "\"Hey Lumi\" wake word (screen on)"
            isChecked = prefs.wakeWord
            setOnCheckedChangeListener { _, on ->
                prefs.wakeWord = on
                if (on) { askPermissions(); startWake() } else WakeWordService.stop(this@MainActivity)
            }
        }
        val offline = Button(this).apply {
            text = if (VoskModel.isReady(context)) "Screen-off \"Hey Lumi\": installed ✓" else "Download screen-off \"Hey Lumi\" (36 MB)"
            setOnClickListener {
                if (VoskModel.isReady(context)) return@setOnClickListener
                isEnabled = false
                lifecycleScope.launch {
                    val ok = VoskModel.download(context) { p -> text = "Downloading… $p%" }
                    text = if (ok) "Screen-off \"Hey Lumi\": installed ✓" else "Download failed, tap to retry"
                    isEnabled = !ok
                    if (ok) {
                        say("All done! Now I can hear you even with the screen off.")
                        if (prefs.wakeWord) WakeWordService.restart(this@MainActivity)
                    }
                }
            }
        }
        val confirmSw = com.google.android.material.switchmaterial.SwitchMaterial(this).apply {
            text = "Read messages back before sending"
            isChecked = prefs.confirmSend
            setOnCheckedChangeListener { _, on -> prefs.confirmSend = on }
        }
        val notifAccess = Button(this).apply {
            text = if (LumiNotificationListener.connected) "Read notifications: ON ✓" else "Let Lumi read notifications"
            setOnClickListener { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        }
        val brightness = Button(this).apply {
            text = if (Settings.System.canWrite(context)) "Brightness control: ON ✓" else "Let Lumi change brightness"
            setOnClickListener { startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, android.net.Uri.parse("package:$packageName"))) }
        }
        val niceSw = com.google.android.material.switchmaterial.SwitchMaterial(this).apply {
            text = "Sweet natural voice (uses Gemini key)"
            isChecked = prefs.niceVoice
            setOnCheckedChangeListener { _, on -> prefs.niceVoice = on }
        }
        val voiceBtn = Button(this).apply {
            fun label() = "Voice: ${prefs.voiceName} (${NiceVoice.VOICES[prefs.voiceName]}) - tap to change"
            text = label()
            setOnClickListener {
                val names = NiceVoice.VOICES.keys.toList()
                prefs.voiceName = names[(names.indexOf(prefs.voiceName) + 1) % names.size]
                text = label()
                if (key.text.isNotBlank()) prefs.apiKey = key.text.toString()
                say("Hi! I'm Lumi. Do you like my voice?")
            }
        }
        val brainBtn = Button(this).apply {
            fun label() = "AI brain: " + (if (prefs.usingOpenRouter) "OpenRouter" else "Gemini") + " (tap to switch)"
            text = label()
            setOnClickListener {
                prefs.brainProvider = if (prefs.usingOpenRouter) "gemini" else "openrouter"
                text = label()
            }
        }
        val orKeyBox = EditText(this).apply { hint = "OpenRouter key (openrouter.ai/settings/keys)"; setText(prefs.orKey) }
        val orModelBox = EditText(this).apply { hint = "OpenRouter model"; setText(prefs.orModel) }
        val orSearchSw = com.google.android.material.switchmaterial.SwitchMaterial(this).apply {
            text = "OpenRouter web search (costs credits)"
            isChecked = prefs.orSearch
            setOnCheckedChangeListener { _, on -> prefs.orSearch = on }
        }
        listOf(name, brainBtn, orKeyBox, orModelBox, orSearchSw, key, model, niceSw, voiceBtn, wake, offline, confirmSw, access, notifAccess, brightness, assistant).forEach { box.addView(it) }
        AlertDialog.Builder(this)
            .setTitle("Lumi settings")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                prefs.userName = name.text.toString()
                prefs.apiKey = key.text.toString()
                prefs.model = model.text.toString()
                prefs.orKey = orKeyBox.text.toString()
                prefs.orModel = orModelBox.text.toString()
                say("Saved! I'm all set${if (prefs.userName.isNotBlank()) ", ${prefs.userName}" else ""}.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun hasMic() = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (hasMic()) {
            if (prefs.wakeWord && !WakeWordService.running) startWake()
        } else if (permissions.contains(Manifest.permission.RECORD_AUDIO)) {
            notice("I can't hear you without the microphone. Open Settings > Apps > Lumi > Permissions > Microphone > Allow.")
        }
    }

    private fun startWake() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            notice("For Hey Lumi I need the microphone. Please allow it, then switch Hey Lumi on again.")
            askPermissions(); return
        }
        try { WakeWordService.start(this) } catch (e: Exception) { notice("Hey Lumi couldn't start: ${e.message}") }
    }

    private fun askPermissions() {
        val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE, Manifest.permission.SEND_SMS)
        if (android.os.Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        val needed = wanted
            .filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isNotEmpty()) ActivityCompat.requestPermissions(this, needed.toTypedArray(), 1)
    }

    override fun onDestroy() {
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }
}
