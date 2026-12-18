package com.lumi.assistant

import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.xmlpull.v1.XmlPullParser
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Lumi's newspaper: today's stories from a paper's news feed, and the full text of any
 * article so Lumi can read it aloud from the start.
 */
object News {

    data class Story(val title: String, val summary: String, val link: String)

    private const val UA = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"

    /** Spoken name -> (proper name, feed addresses to try in order, site for the Google News fallback). */
    private val PAPERS = listOf(
        Triple(Regex("hindustan|\\bht\\b"), "Hindustan Times", listOf(
            "https://www.hindustantimes.com/feeds/rss/india-news/rssfeed.xml",
            "https://www.hindustantimes.com/rss/india-news/rssfeed.xml",
            "https://www.hindustantimes.com/feeds/rss/latest/rssfeed.xml",
            "https://www.hindustantimes.com/rss/latest-news/rssfeed.xml") to "hindustantimes.com"),
        Triple(Regex("times of india|\\btoi\\b"), "Times of India", listOf(
            "https://timesofindia.indiatimes.com/rssfeedstopstories.cms",
            "https://timesofindia.indiatimes.com/rssfeeds/-2128936835.cms") to "timesofindia.indiatimes.com"),
        Triple(Regex("the hindu\\b|^hindu\\b| hindu\\b"), "The Hindu", listOf(
            "https://www.thehindu.com/news/national/feeder/default.rss",
            "https://www.thehindu.com/news/feeder/default.rss") to "thehindu.com"),
        Triple(Regex("indian express|express"), "The Indian Express", listOf(
            "https://indianexpress.com/feed/") to "indianexpress.com"),
        Triple(Regex("ndtv"), "NDTV", listOf(
            "https://feeds.feedburner.com/ndtvnews-top-stories") to "ndtv.com"),
        Triple(Regex("india today"), "India Today", listOf(
            "https://www.indiatoday.in/rss/home") to "indiatoday.in"),
        Triple(Regex("economic times|\\bet\\b"), "The Economic Times", listOf(
            "https://economictimes.indiatimes.com/rssfeedstopstories.cms") to "economictimes.indiatimes.com"),
        Triple(Regex("\\bbbc\\b"), "BBC News", listOf(
            "https://feeds.bbci.co.uk/news/rss.xml") to "bbc.com"),
    )

    /** Finds which paper the user named, or null for general top news. */
    fun paperIn(text: String): String? = PAPERS.firstOrNull { it.first.containsMatchIn(text.lowercase()) }?.second

    /** Today's stories. Tries the paper's own feeds, then Google News. */
    suspend fun stories(paper: String?, topic: String? = null, max: Int = 10): List<Story> = withContext(Dispatchers.IO) {
        val p = PAPERS.firstOrNull { it.second == paper }
        if (p != null && topic == null) {
            for (u in p.third.first) {
                val s = try { parseFeed(fetch(u)) } catch (_: Exception) { emptyList() }
                if (s.isNotEmpty()) return@withContext s.take(max)
            }
        }
        val q = listOfNotNull(topic, p?.let { "site:${it.third.second}" }, "when:1d").joinToString(" ")
        val g = if (q == "when:1d") "https://news.google.com/rss?hl=en-IN&gl=IN&ceid=IN:en"
                else "https://news.google.com/rss/search?q=${URLEncoder.encode(q, "UTF-8")}&hl=en-IN&gl=IN&ceid=IN:en"
        try { parseFeed(fetch(g)).take(max) } catch (_: Exception) { emptyList() }
    }

    /** Full readable text of an article page (its paragraphs, in order). */
    suspend fun article(url: String): String? = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.connect(url).userAgent(UA).timeout(20000).followRedirects(true).get()
            doc.select("script, style, nav, header, footer, aside, form, figure, .ad, .ads, [class*=related], [class*=newsletter]").remove()
            // Pick the block holding the most paragraph text: that's the story.
            val candidates = doc.select("article, [itemprop=articleBody], .storyDetails, .story-details, .articlebodycontent, .article-body, .story-content, main, body")
            var best: Element? = null; var bestLen = 0
            for (c in candidates) {
                val len = c.select("p").sumOf { it.text().length }
                if (len > bestLen) { best = c; bestLen = len }
            }
            val title = doc.selectFirst("h1")?.text().orEmpty()
            val paras = best?.select("p")?.map { it.text().trim() }
                ?.filter { it.length > 40 && !it.contains("subscribe", true) && !it.contains("download the app", true) }
                ?.distinct().orEmpty()
            if (paras.sumOf { it.length } < 300) null
            else (if (title.isNotBlank()) "$title.\n\n" else "") + paras.joinToString("\n\n")
        } catch (_: Exception) { null }
    }

    private fun fetch(u: String): String {
        val c = URL(u).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 20000
        c.setRequestProperty("User-Agent", UA)
        c.instanceFollowRedirects = true
        if (c.responseCode !in 200..299) throw Exception("HTTP ${c.responseCode}")
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    private fun parseFeed(xml: String): List<Story> {
        val out = ArrayList<Story>()
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        p.setInput(xml.reader())
        var inItem = false; var title = ""; var desc = ""; var link = ""
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                when (p.name.lowercase()) {
                    "item", "entry" -> { inItem = true; title = ""; desc = ""; link = "" }
                    "title" -> if (inItem) title = p.nextText()
                    "description", "summary" -> if (inItem) desc = p.nextText()
                    "link" -> if (inItem) { val h = p.getAttributeValue(null, "href"); link = h ?: p.nextText() }
                }
            } else if (ev == XmlPullParser.END_TAG && (p.name.equals("item", true) || p.name.equals("entry", true))) {
                inItem = false
                if (title.isNotBlank()) out += Story(clean(title), clean(desc).take(400), link.trim())
            }
            ev = p.next()
        }
        return out
    }

    /** Strips HTML and the " - Paper Name" tail Google News adds. */
    private fun clean(s: String) = Jsoup.parse(s).text().replace(Regex("\\s+-\\s+[^-]{2,40}$"), "").trim()
}
