package com.rhandy.jarvis

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService

/**
 * Always-on "jarvis" keyword spotter. Reads the microphone directly (AudioRecord) and runs a tiny
 * offline Vosk model limited to one word, so there is no recognizer restart loop and no beeping.
 */
object Wake {
    private val main = Handler(Looper.getMainLooper())
    private var model: Model? = null
    private var loading = false
    @Volatile private var running = false
    private var thread: Thread? = null

    val ready: Boolean get() = model != null

    /** Unpacks the bundled model on first use, then calls [done] on the main thread. */
    fun load(ctx: Context, done: (Boolean) -> Unit) {
        if (model != null) {
            done(true)
            return
        }
        if (loading) return
        loading = true
        try {
            StorageService.unpack(
                ctx.applicationContext, "model-en-us", "model",
                { m: Model ->
                    model = m
                    loading = false
                    main.post { done(true) }
                },
                { _: java.io.IOException ->
                    loading = false
                    main.post { done(false) }
                }
            )
        } catch (e: Throwable) {
            loading = false
            done(false)
        }
    }

    /** Starts listening; [onWake] runs on the main thread, after the microphone has been released. */
    fun start(onWake: () -> Unit) {
        stop()
        val m = model ?: return
        running = true
        thread = Thread { loop(m, onWake) }.also {
            it.name = "jarvis-wake"
            it.start()
        }
    }

    fun stop() {
        running = false
        val t = thread
        thread = null
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(800)
            } catch (e: InterruptedException) {
            }
        }
    }

    private fun loop(m: Model, onWake: () -> Unit) {
        val rate = 16000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufSize = maxOf(minBuf, rate) // about half a second of audio
        val rec: AudioRecord
        try {
            rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, rate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize
            )
        } catch (e: Exception) {
            main.post { Bus.onState?.invoke("error:Could not open the microphone: ${e.message}") }
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            main.post { Bus.onState?.invoke("error:Microphone is busy or not allowed.") }
            return
        }
        val recognizer = Recognizer(m, rate.toFloat(), "[\"jarvis\", \"[unk]\"]")
        var hit = false
        try {
            rec.startRecording()
            val buf = ShortArray(2000)
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                val finalResult = recognizer.acceptWaveForm(buf, n)
                val json = if (finalResult) recognizer.result else recognizer.partialResult
                if (json.contains("jarvis")) {
                    hit = true
                    break
                }
            }
        } catch (e: Throwable) {
            main.post { Bus.onState?.invoke("error:Wake listener stopped: ${e.message}") }
        } finally {
            try {
                rec.stop()
            } catch (e: Exception) {
            }
            rec.release()
            recognizer.close()
        }
        if (hit && running) {
            running = false
            main.post(onWake)
        }
    }
}
