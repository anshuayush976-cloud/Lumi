package com.lumi.assistant

import android.content.Context

/** Small wrapper around SharedPreferences for Lumi's settings. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("lumi", Context.MODE_PRIVATE)

    var apiKey: String
        get() = sp.getString("api_key", "") ?: ""
        set(v) = sp.edit().putString("api_key", v.trim()).apply()

    /** "gemini-flash-latest" always points at Google's newest Flash model. */
    var model: String
        get() = sp.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL
        set(v) = sp.edit().putString("model", v.trim().ifEmpty { DEFAULT_MODEL }).apply()

    var userName: String
        get() = sp.getString("user_name", "") ?: ""
        set(v) = sp.edit().putString("user_name", v.trim()).apply()

    /** Facts the user asked Lumi to remember, one per line. */
    var memories: String
        get() = sp.getString("memories", "") ?: ""
        set(v) = sp.edit().putString("memories", v.trim()).apply()

    var wakeWord: Boolean
        get() = sp.getBoolean("wake_word", false)
        set(v) = sp.edit().putBoolean("wake_word", v).apply()

    /** Read messages back and wait for "yes" before sending. */
    var confirmSend: Boolean
        get() = sp.getBoolean("confirm_send", true)
        set(v) = sp.edit().putBoolean("confirm_send", v).apply()

    /** Use Gemini's natural voice instead of the phone's robot voice. */
    var niceVoice: Boolean
        get() = sp.getBoolean("nice_voice", true)
        set(v) = sp.edit().putBoolean("nice_voice", v).apply()

    var voiceName: String
        get() = sp.getString("voice_name", "Leda") ?: "Leda"
        set(v) = sp.edit().putString("voice_name", v).apply()

    companion object {
        const val DEFAULT_MODEL = "gemini-flash-latest"
    }
}
