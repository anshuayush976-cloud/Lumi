package com.lumi.assistant

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Lumi's sweet natural voice, made by Google's Gemini text-to-speech with the same free key.
 * If it isn't available (no key, no internet, daily limit), Lumi falls back to the phone's voice.
 */
class NiceVoice(private val prefs: Prefs) {

    companion object {
        /** Gemini's voices, sweetest female ones first (name to how it sounds). */
        val VOICES = linkedMapOf(
            "Leda" to "Sweet and youthful",
            "Aoede" to "Light and breezy",
            "Kore" to "Bright and clear",
            "Zephyr" to "Cheerful and bright",
            "Achernar" to "Soft and gentle",
            "Sulafat" to "Warm and caring"
        )
        // Tried in order; Google renames preview models now and then.
        private val MODELS = listOf("gemini-3.1-flash-tts-preview", "gemini-2.5-flash-preview-tts")
    }

    @Volatile private var track: AudioTrack? = null
    private var workingModel: String? = null

    /** Speaks [text]. Returns true when played to the end (or stopped), false if Lumi should use the phone voice. */
    suspend fun speak(text: String): Boolean = withContext(Dispatchers.IO) {
        val key = prefs.apiKey
        if (key.isBlank() || !prefs.niceVoice || text.length > 600) return@withContext false
        val pcm = synth(text, key) ?: return@withContext false
        play(pcm)
        true
    }

    private fun synth(text: String, key: String): ByteArray? {
        val models = workingModel?.let { listOf(it) } ?: MODELS
        for (m in models) {
            try {
                val body = JSONObject()
                    .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject()
                        .put("text", "Say in a sweet, warm, friendly and cheerful young woman's voice: $text")))))
                    .put("generationConfig", JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put("speechConfig", JSONObject().put("voiceConfig", JSONObject()
                            .put("prebuiltVoiceConfig", JSONObject().put("voiceName", prefs.voiceName)))))
                val c = (URL("https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent")
                    .openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; doOutput = true
                    connectTimeout = 5000; readTimeout = 8000   // slow internet: fall back to the phone voice quickly
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("x-goog-api-key", key)
                }
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                if (c.responseCode == 404) continue          // model renamed: try the next one
                if (c.responseCode !in 200..299) return null  // limit reached or key problem: phone voice
                val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                val data = json.getJSONArray("candidates").getJSONObject(0).getJSONObject("content")
                    .getJSONArray("parts").getJSONObject(0).getJSONObject("inlineData").getString("data")
                workingModel = m
                return Base64.decode(data, Base64.DEFAULT)
            } catch (_: Exception) { return null }
        }
        return null
    }

    /** Plays 24 kHz, 16-bit mono PCM and waits until it finishes. */
    private fun play(pcm: ByteArray) {
        stop()
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(24000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size)
            .build()
        track = t
        t.write(pcm, 0, pcm.size)
        t.play()
        val frames = pcm.size / 2
        while (track === t && t.playState == AudioTrack.PLAYSTATE_PLAYING && t.playbackHeadPosition < frames) {
            Thread.sleep(50)
        }
        if (track === t) { t.release(); track = null }
    }

    fun stop() {
        val t = track ?: return
        track = null
        try { t.stop(); t.release() } catch (_: Exception) {}
    }
}
