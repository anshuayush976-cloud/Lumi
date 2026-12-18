package com.lumi.assistant

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * The small offline speech model that lets Lumi hear her name with the screen off,
 * with no beeps and no internet. Downloaded once (about 36 MB) from the Vosk project.
 */
object VoskModel {
    private val URLS = listOf(
        "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip",  // Indian English
        "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"  // fallback
    )

    fun dir(ctx: Context) = File(ctx.filesDir, "vosk-model")
    fun isReady(ctx: Context) = File(dir(ctx), "conf").isDirectory && File(dir(ctx), "am").isDirectory

    /** Downloads and unpacks the model. progress: 0..100. Returns true on success. */
    suspend fun download(ctx: Context, progress: (Int) -> Unit): Boolean = withContext(Dispatchers.IO) {
        for (u in URLS) {
            val tmp = File(ctx.cacheDir, "vosk.zip")
            try {
                val conn = URL(u).openConnection() as HttpURLConnection
                conn.connectTimeout = 15000; conn.readTimeout = 30000
                if (conn.responseCode != 200) continue
                val total = conn.contentLengthLong.coerceAtLeast(1)
                conn.inputStream.use { inp -> tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024); var done = 0L; var n: Int; var last = -1
                    while (inp.read(buf).also { n = it } > 0) {
                        out.write(buf, 0, n); done += n
                        val p = (done * 90 / total).toInt()
                        if (p != last) { last = p; withContext(Dispatchers.Main) { progress(p) } }
                    }
                } }
                val target = dir(ctx)
                target.deleteRecursively(); target.mkdirs()
                val base = target.canonicalPath + File.separator
                ZipInputStream(tmp.inputStream().buffered()).use { zip ->
                    var e = zip.nextEntry
                    while (e != null) {
                        // drop the top folder name inside the zip
                        val rel = e.name.substringAfter('/', "")
                        if (rel.isNotEmpty()) {
                            val f = File(target, rel)
                            if (!f.canonicalPath.startsWith(base)) throw SecurityException("bad zip entry")
                            if (e.isDirectory) f.mkdirs() else { f.parentFile?.mkdirs(); f.outputStream().use { zip.copyTo(it) } }
                        }
                        e = zip.nextEntry
                    }
                }
                tmp.delete()
                withContext(Dispatchers.Main) { progress(100) }
                if (isReady(ctx)) return@withContext true
            } catch (_: Exception) {
                tmp.delete()
            }
        }
        false
    }
}
