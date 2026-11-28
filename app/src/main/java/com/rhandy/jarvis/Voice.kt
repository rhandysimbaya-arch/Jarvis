package com.rhandy.jarvis

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/** Callbacks from native voice into the WebView (always invoked on the main thread). */
object Bus {
    @Volatile var onHeard: ((String) -> Unit)? = null
    @Volatile var onSpoken: (() -> Unit)? = null
    @Volatile var onState: ((String) -> Unit)? = null
}

/**
 * Native voice engine: wake-word loop ("Jarvis ..."), one-shot listening and text-to-speech.
 * All state is touched on the main thread only; public methods post to it.
 */
object Voice : TextToSpeech.OnInitListener {
    private var app: Context? = null
    private val main = Handler(Looper.getMainLooper())

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var rec: SpeechRecognizer? = null

    var wake = false
        private set
    private var once = false
    private var speaking = false
    private var listening = false
    private var awaiting = false          // a command was handed to the brain; do not restart listening yet
    private var preferOffline = true
    private var muted = false
    private var afterSpeak: (() -> Unit)? = null

    private val wakeRegex = Regex("\\b(jarvis|jervis|jarvus|garvis)\\b[,.!?\\s]*(.*)", RegexOption.IGNORE_CASE)

    fun init(ctx: Context) {
        if (app != null) return
        val c = ctx.applicationContext
        app = c
        tts = TextToSpeech(c, this)
    }

    // ---------- text to speech ----------

    override fun onInit(status: Int) {
        val t = tts ?: return
        if (status != TextToSpeech.SUCCESS) return
        val r = t.setLanguage(Locale.UK)
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            t.setLanguage(Locale.US)
        }
        t.setPitch(0.85f)
        t.setSpeechRate(1.02f)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                main.post { Bus.onState?.invoke("speaking") }
            }

            override fun onDone(utteranceId: String?) {
                main.post { speakDone() }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                main.post { speakDone() }
            }
        })
        ttsReady = true
    }

    fun speak(text: String) {
        main.post {
            awaiting = false
            stopListening()
            unmute()
            val t = tts
            if (t == null || !ttsReady || text.isBlank()) {
                speakDone()
            } else {
                speaking = true
                t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jv" + System.nanoTime())
            }
        }
    }

    fun stopSpeak() {
        main.post {
            tts?.stop()
            speakDone()
        }
    }

    private fun speakDone() {
        speaking = false
        Bus.onSpoken?.invoke()
        val next = afterSpeak
        afterSpeak = null
        if (next != null) {
            next()
        } else if (wake) {
            beginListen(false)
        } else {
            Bus.onState?.invoke("idle")
        }
    }

    // ---------- listening ----------

    fun listenOnce() {
        main.post {
            awaiting = false
            tts?.stop()
            speaking = false
            afterSpeak = null
            stopListening()
            beginListen(true)
        }
    }

    fun setWake(on: Boolean) {
        main.post {
            val ctx = app ?: return@post
            wake = on
            if (on) {
                try {
                    ctx.startForegroundService(Intent(ctx, JarvisService::class.java))
                } catch (e: Exception) {
                    wake = false
                    Bus.onState?.invoke("error:Could not start the background service: ${e.message}")
                    return@post
                }
                awaiting = false
                if (!speaking) beginListen(false)
            } else {
                stopListening()
                unmute()
                ctx.stopService(Intent(ctx, JarvisService::class.java))
                destroyRecognizer()
                Bus.onState?.invoke("idle")
            }
        }
    }

    /** Called by the web layer when it has finished handling a command. */
    fun resume() {
        main.post {
            awaiting = false
            if (wake && !speaking && !listening) beginListen(false)
        }
    }

    fun shutdown() {
        main.post {
            wake = false
            stopListening()
            unmute()
            destroyRecognizer()
            tts?.stop()
            app?.let { it.stopService(Intent(it, JarvisService::class.java)) }
        }
    }

    private fun beginListen(isOnce: Boolean) {
        val ctx = app ?: return
        if (speaking) return
        once = isOnce
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            Bus.onState?.invoke("error:No speech recognition service found on this phone.")
            return
        }
        if (rec == null) {
            rec = SpeechRecognizer.createSpeechRecognizer(ctx).also { it.setRecognitionListener(listener) }
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
        }
        muteBeep()
        listening = true
        try {
            rec?.startListening(intent)
            Bus.onState?.invoke(if (isOnce) "listening" else "wake")
        } catch (e: Exception) {
            listening = false
            scheduleRestart()
        }
    }

    private fun stopListening() {
        try {
            rec?.cancel()
        } catch (e: Exception) {
        }
        listening = false
    }

    private fun destroyRecognizer() {
        try {
            rec?.destroy()
        } catch (e: Exception) {
        }
        rec = null
        listening = false
    }

    private fun scheduleRestart() {
        main.postDelayed({
            if (wake && !speaking && !listening && !awaiting) beginListen(false)
        }, 400)
    }

    private fun deliver(text: String) {
        val h = Bus.onHeard
        if (h == null) {
            if (wake) scheduleRestart()
            return
        }
        awaiting = true
        Bus.onState?.invoke("thinking")
        h(text)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onError(error: Int) {
            listening = false
            // 12 = language not supported, 13 = language unavailable (offline pack missing)
            if (error == 12 || error == 13) preferOffline = false
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                wake = false
                unmute()
                Bus.onState?.invoke("error:Microphone permission is missing.")
                return
            }
            if (once) {
                once = false
                unmute()
                Bus.onState?.invoke(if (wake) "wake" else "idle")
                if (wake) scheduleRestart()
                return
            }
            scheduleRestart()
        }

        override fun onResults(results: Bundle?) {
            listening = false
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            if (text.isEmpty()) {
                if (once) {
                    once = false
                    unmute()
                    Bus.onState?.invoke(if (wake) "wake" else "idle")
                }
                if (wake) scheduleRestart()
                return
            }
            if (once) {
                once = false
                unmute()
                deliver(text)
                return
            }
            val m = wakeRegex.find(text)
            if (m == null) {
                scheduleRestart()
                return
            }
            val cmd = m.groupValues[2].trim()
            unmute()
            if (cmd.isEmpty()) {
                afterSpeak = { beginListen(true) }
                speak("Yes?")
            } else {
                deliver(cmd)
            }
        }
    }

    // ---------- beep muting (best effort) ----------

    private fun audio(): AudioManager? = app?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private fun muteBeep() {
        if (muted) return
        try {
            val am = audio() ?: return
            if (am.isMusicActive) return   // don't silence the user's music
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
            muted = true
        } catch (e: Exception) {
        }
    }

    private fun unmute() {
        if (!muted) return
        try {
            audio()?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
        } catch (e: Exception) {
        }
        muted = false
    }
}
