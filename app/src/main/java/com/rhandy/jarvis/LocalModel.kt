package com.rhandy.jarvis

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** Offline Gemma 4 (E2B) via LiteRT-LM: download once, then answer without internet. */
object LocalModel {
    private const val URL_MODEL =
        "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm"
    private const val FILE_NAME = "gemma-4-E2B-it.litertlm"
    private const val MIN_VALID_BYTES = 2_000_000_000L

    private val main = Handler(Looper.getMainLooper())

    @Volatile var downloading = false
        private set
    @Volatile private var cancelFlag = false
    @Volatile private var pct = 0
    private var engine: Engine? = null

    private fun dir(ctx: Context) = File(ctx.filesDir, "models").also { it.mkdirs() }
    private fun file(ctx: Context) = File(dir(ctx), FILE_NAME)
    private fun part(ctx: Context) = File(dir(ctx), "$FILE_NAME.part")

    fun installed(ctx: Context): Boolean = file(ctx).let { it.exists() && it.length() > MIN_VALID_BYTES }

    fun statusJson(ctx: Context): String {
        val partLen = if (part(ctx).exists()) part(ctx).length() else 0L
        return "{\"installed\":${installed(ctx)},\"downloading\":$downloading,\"pct\":$pct," +
            "\"partialMb\":${partLen / 1_000_000}}"
    }

    private fun progress(p: Int, msg: String) {
        main.post { Bus.onDl?.invoke(p, msg) }
    }

    fun download(ctx: Context) {
        if (downloading || installed(ctx)) return
        downloading = true
        cancelFlag = false
        val app = ctx.applicationContext
        Thread {
            try {
                val part = part(app)
                var have = if (part.exists()) part.length() else 0L
                val conn = URL(URL_MODEL).openConnection() as HttpURLConnection
                conn.connectTimeout = 20000
                conn.readTimeout = 30000
                conn.instanceFollowRedirects = true
                if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
                conn.connect()
                val code = conn.responseCode
                if (code != 200 && code != 206) {
                    throw RuntimeException("Download refused (HTTP $code). Check your internet connection.")
                }
                if (code == 200 && have > 0) have = 0L // server ignored Range: start over
                val total = if (code == 206) {
                    conn.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: (have + conn.contentLengthLong)
                } else conn.contentLengthLong
                val out = FileOutputStream(part, have > 0)
                val buf = ByteArray(256 * 1024)
                var done = have
                var lastPct = -1
                conn.inputStream.use { input ->
                    while (true) {
                        if (cancelFlag) break
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val p = (done * 100 / total).toInt()
                            if (p != lastPct) {
                                lastPct = p
                                pct = p
                                progress(p, "Downloading… $p% (${done / 1_000_000} / ${total / 1_000_000} MB)")
                            }
                        }
                    }
                }
                out.flush()
                out.close()
                if (cancelFlag) {
                    progress(pct, "Paused. Tap Download to resume.")
                } else if (total > 0 && done < total) {
                    progress(pct, "Connection dropped. Tap Download to resume.")
                } else {
                    part.renameTo(file(app))
                    pct = 100
                    progress(100, "Done")
                }
            } catch (e: Throwable) {
                progress(pct, "Download error: ${e.message}. Tap Download to resume.")
            } finally {
                downloading = false
                main.post { Bus.onDl?.invoke(-1, "") }
            }
        }.also { it.name = "gemma-download" }.start()
    }

    fun cancelDownload() {
        cancelFlag = true
    }

    fun delete(ctx: Context) {
        cancelFlag = true
        closeEngine()
        file(ctx).delete()
        part(ctx).delete()
        pct = 0
    }

    @Synchronized
    private fun closeEngine() {
        try {
            engine?.close()
        } catch (e: Throwable) {
        }
        engine = null
    }

    @Synchronized
    private fun ensureEngine(ctx: Context): Engine {
        engine?.let { return it }
        val e = Engine(EngineConfig(modelPath = file(ctx).path))
        e.initialize()
        engine = e
        return e
    }

    /** Runs one prompt on a background thread and reports through [Bus.onLocal]. */
    fun chat(ctx: Context, id: Int, prompt: String) {
        val app = ctx.applicationContext
        Thread {
            var reply = ""
            var err = ""
            try {
                val e = ensureEngine(app)
                reply = e.createConversation().use { c ->
                    runBlocking { c.sendMessage(prompt) }.toString()
                }
            } catch (t: Throwable) {
                err = t.message ?: t.toString()
            }
            val r = reply
            val er = err
            main.post { Bus.onLocal?.invoke(id, r, er) }
        }.also { it.name = "gemma-chat" }.start()
    }

    fun shutdown() {
        closeEngine()
    }
}
