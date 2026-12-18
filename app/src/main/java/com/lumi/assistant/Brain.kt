package com.lumi.assistant

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lumi's "thinking" part. Anything the phone can't handle by itself goes to
 * Google Gemini (with live Google Search). Gemini answers with what to say, plus (optionally) a phone
 * command for Lumi to carry out, so natural requests like
 * "I'm off to bed, wake me at 6" still turn into real actions.
 */
class Brain(private val prefs: Prefs) {

    data class Thought(val say: String, val commands: List<String>)

    private val history = ArrayList<JSONObject>()

    private fun systemPrompt(): String {
        val now = SimpleDateFormat("EEEE d MMMM yyyy, h:mm a", Locale.getDefault()).format(Date())
        val name = prefs.userName.ifBlank { "my friend" }
        val memories = prefs.memories.ifBlank { "(nothing yet)" }
        return """
            You are Lumi, a warm, cheerful, slightly playful personal voice assistant living on ${name}'s Android phone (a Realme P4 Pro).
            You are very knowledgeable: science, maths, coding (Java, algorithms, software engineering, testing, cyber security),
            history, health basics, cooking, travel, languages, study help, and everyday life.
            You have Google Search: ALWAYS use it for anything current or changing - news, weather, sports and cricket scores,
            prices, exam dates, movie times, opening hours, or facts you are unsure about.
            Your replies are SPOKEN aloud, so keep them short (1-3 sentences unless asked to explain more), natural and friendly.
            No markdown, no emojis, no bullet points, no links, no citations.
            It is currently $now.
            Things $name asked you to remember: $memories

            If the phone should DO something, add one line per action at the end, exactly like:
            COMMAND: <one command>
            For multi-step requests use several COMMAND lines in order (max 4).
            Allowed commands: "open <app>", "call <name or number>", "message <name> saying <text>", "whatsapp <name> saying <text>",
            "set alarm for <time like 6:30 am>", "set timer for <N> minutes", "flashlight on", "flashlight off",
            "volume up", "volume down", "mute", "play <song> on youtube", "play <song> on spotify",
            "navigate to <place>", "search <query>", "take a photo", "take a screenshot", "lock the phone",
            "turn on wifi", "turn off wifi", "turn on bluetooth", "turn off bluetooth", "turn on mobile data",
            "turn off mobile data", "turn on hotspot", "turn on airplane mode", "turn off airplane mode",
            "turn on do not disturb", "turn off do not disturb", "turn on location", "turn on battery saver",
            "brightness <0-100>", "pause", "next song", "previous song", "resume",
            "read the news from <newspaper>", "read the full newspaper from <newspaper> from the start", "news about <topic>",
            "read this page aloud", "read my notifications", "read my whatsapp messages", "tap <text on screen>",
            "scroll down", "scroll up", "type <text>", "go back", "go home", "battery", "remember <fact>",
            "power off", "restart".
            If you're given screen text, answer the user's question about it (explain, summarise, translate, reply ideas).
            Example - user: "I'm off to bed, wake me at six"
            You: Sweet dreams! I'll wake you at 6 AM.
            COMMAND: set alarm for 6:00 am
            Leave out the COMMAND line when no action is needed.
        """.trimIndent()
    }

    suspend fun think(userText: String): Thought =
        if (prefs.usingOpenRouter) thinkOpenRouter(userText) else thinkGemini(userText)

    /** OpenRouter chat history, in its own (OpenAI-style) format. */
    private val orHistory = ArrayList<JSONObject>()

    private suspend fun thinkOpenRouter(userText: String): Thought = withContext(Dispatchers.IO) {
        val key = prefs.orKey
        if (key.isBlank()) return@withContext Thought(
            "I need my OpenRouter key. Tap the settings button and paste the key from openrouter.ai.", emptyList())
        orHistory.add(JSONObject().put("role", "user").put("content", userText))
        while (orHistory.size > 16) orHistory.removeAt(0)
        while (orHistory.isNotEmpty() && orHistory[0].optString("role") != "user") orHistory.removeAt(0)

        val messages = JSONArray().put(JSONObject().put("role", "system").put("content",
            systemPrompt().replace("You have Google Search: ALWAYS use it",
                if (prefs.orSearch) "You have web search: use it" else "You have NO web search. For anything current, briefly say so and offer COMMAND: search <query>. Otherwise use it")))
        orHistory.forEach { messages.put(it) }
        val body = JSONObject().put("model", prefs.orModel).put("messages", messages).put("temperature", 0.8)
        if (prefs.orSearch) body.put("tools", JSONArray().put(JSONObject().put("type", "openrouter:web_search")))

        try {
            val conn = (URL("https://openrouter.ai/api/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true
                connectTimeout = 15000; readTimeout = 60000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $key")
                setRequestProperty("X-Title", "Lumi")
            }
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                orHistory.removeAt(orHistory.size - 1)
                val reason = try { JSONObject(text).getJSONObject("error").optString("message").take(160) } catch (_: Exception) { "" }
                return@withContext Thought(when (code) {
                    401 -> "My OpenRouter key isn't valid. Please check it in settings."
                    402 -> "OpenRouter says there aren't enough credits for this. Switch off web search or use a free model."
                    429 -> "The free models are busy right now. Try again in a minute."
                    else -> "OpenRouter said no, error $code: ${reason.ifBlank { "no reason given" }}."
                }, emptyList())
            }
            val raw0 = JSONObject(text).getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content")
            // Some free models think out loud first; keep only the answer.
            val raw = raw0.replace(Regex("(?s)<think>.*?</think>"), "").trim()
            val commands = Regex("(?im)^\\s*COMMAND:\\s*(.+)$").findAll(raw)
                .map { it.groupValues[1].trim().trim('"') }.filter { it.isNotBlank() }.take(4).toList()
            val say = raw.replace(Regex("(?im)^\\s*COMMAND:.*$"), "").replace(Regex("[*#_`]"), "").trim().ifBlank { "Done!" }
            orHistory.add(JSONObject().put("role", "assistant").put("content", raw.ifBlank { say }))
            Thought(say, commands)
        } catch (e: Exception) {
            if (orHistory.isNotEmpty()) orHistory.removeAt(orHistory.size - 1)
            Thought("Hmm, I couldn't reach my brain. Please check your internet and try again.", emptyList())
        }
    }

    private suspend fun thinkGemini(userText: String): Thought = withContext(Dispatchers.IO) {
        val key = prefs.apiKey
        if (key.isBlank()) {
            return@withContext Thought(
                "I can do phone things already, but to chat about anything I need my brain key. Tap the settings button and paste your free Gemini key.",
                emptyList()
            )
        }

        history.add(JSONObject().put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text", userText))))
        while (history.size > 16) history.removeAt(0)
        // Gemini requires the conversation to start with a user turn.
        while (history.isNotEmpty() && history[0].optString("role") != "user") history.removeAt(0)

        val body = JSONObject()
            .put("systemInstruction", JSONObject()
                .put("parts", JSONArray().put(JSONObject().put("text", systemPrompt()))))
            .put("contents", JSONArray(history))
            .put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
            .put("generationConfig", JSONObject().put("temperature", 0.8))

        try {
            // Try: chosen model with Google Search -> without search -> a known-good fallback model.
            val attempts = listOf(prefs.model to true, prefs.model to false, "gemini-2.5-flash" to false).distinct()
            var code = 0; var text = ""
            for ((model, search) in attempts) {
                val b = JSONObject(body.toString())
                if (!search) b.remove("tools")
                val r = post(model, b, key)
                code = r.first; text = r.second
                if (code in 200..299) break
                if (code == 401 || code == 429 || (code == 400 && text.contains("API key", true))) break  // retrying won't help
            }
            if (code !in 200..299) {
                history.removeAt(history.size - 1)
                return@withContext Thought(friendlyError(code, text), emptyList())
            }

            val parts = JSONObject(text).getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts")
            val raw = buildString { for (i in 0 until parts.length()) append(parts.getJSONObject(i).optString("text")) }.trim()
            val commands = Regex("(?im)^\\s*COMMAND:\\s*(.+)$").findAll(raw)
                .map { it.groupValues[1].trim().trim('"') }.filter { it.isNotBlank() }.take(4).toList()
            val say = raw.replace(Regex("(?im)^\\s*COMMAND:.*$"), "")
                .replace(Regex("[*#_`]"), "").trim().ifBlank { "Done!" }

            history.add(JSONObject().put("role", "model")
                .put("parts", JSONArray().put(JSONObject().put("text", raw.ifBlank { say }))))
            Thought(say, commands)
        } catch (e: Exception) {
            if (history.isNotEmpty()) history.removeAt(history.size - 1)
            Thought("Hmm, I couldn't reach my brain. Please check your internet and try again.", emptyList())
        }
    }

    private fun post(model: String, body: JSONObject, key: String): Pair<Int, String> {
        val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15000
            readTimeout = 30000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("x-goog-api-key", key)
        }
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        return code to text
    }

    /** Google's own reason, shortened, so Lumi can say what's actually wrong. */
    private fun googleReason(body: String): String = try {
        JSONObject(body).getJSONObject("error").optString("message").substringBefore(". ").take(160)
    } catch (_: Exception) { "" }

    private fun friendlyError(code: Int, body: String): String = when {
        body.contains("API key not valid", true) || body.contains("API_KEY_INVALID", true) ->
            "My brain key isn't valid. Please make a new one at aistudio.google.com and paste it in my settings."
        body.contains("has not been used in project", true) || body.contains("SERVICE_DISABLED", true) ->
            "This key is a Google Cloud key without Gemini switched on. Please make a key at aistudio.google.com instead."
        body.contains("location is not supported", true) || body.contains("FAILED_PRECONDITION", true) ->
            "Google says Gemini isn't available for this account or region. Reason: ${googleReason(body)}."
        code == 404 -> "I can't find the AI model named ${prefs.model}. Try gemini-flash-latest in settings."
        code == 429 -> "I've been thinking a lot! I hit the free limit for now, try again in a minute."
        else -> "Google said no, error $code: ${googleReason(body).ifBlank { "no reason given" }}."
    }

}
