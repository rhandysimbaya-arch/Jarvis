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
import android.speech.tts.Voice as TtsVoice
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.FutureTask

/** Callbacks from native code into the WebView (always invoked on the main thread). */
object Bus {
    @Volatile var onHeard: ((String) -> Unit)? = null
    @Volatile var onSpoken: (() -> Unit)? = null
    @Volatile var onState: ((String) -> Unit)? = null
    @Volatile var onDl: ((Int, String) -> Unit)? = null
    @Volatile var onLocal: ((Int, String, String) -> Unit)? = null
}

/**
 * Native voice engine.
 *  - Wake word: offline "jarvis" keyword spotter ([Wake]) - no beeping.
 *  - Commands: Android SpeechRecognizer, used once per command.
 *  - Speech: Android TextToSpeech, preferring a British male voice.
 * All state is touched on the main thread only; public methods post to it.
 */
object Voice : TextToSpeech.OnInitListener {
    private const val GOOGLE_TTS = "com.google.android.tts"

    private var app: Context? = null
    private val main = Handler(Looper.getMainLooper())

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var usingDefaultEngine = false
    private var rec: SpeechRecognizer? = null

    var wake = false
        private set
    private var once = false
    private var speaking = false
    private var listening = false
    private var awaiting = false          // a command was handed to the brain; do not listen yet
    private var preferOffline = true
    private var wakeFailed = false        // keyword model could not load -> fall back to recognizer loop
    private var afterSpeak: (() -> Unit)? = null
    private val mutedStreams = mutableSetOf<Int>()

    private val wakeRegex = Regex("\\b(jarvis|jervis|jarvus|garvis)\\b[,.!?\\s]*(.*)", RegexOption.IGNORE_CASE)
    private val maleBritish = Regex("(gbb|gbd|rjs)", RegexOption.IGNORE_CASE)

    fun init(ctx: Context) {
        if (app != null) return
        val c = ctx.applicationContext
        app = c
        tts = TextToSpeech(c, this, GOOGLE_TTS)
    }

    private fun <T> onMain(f: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return f()
        val task = FutureTask { f() }
        main.post(task)
        return task.get()
    }

    private fun prefs() = app!!.getSharedPreferences("jarvis", Context.MODE_PRIVATE)

    // ---------- text to speech ----------

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            // Google's engine is not installed: use the phone's default engine instead.
            if (!usingDefaultEngine) {
                usingDefaultEngine = true
                try {
                    tts?.shutdown()
                } catch (e: Exception) {
                }
                tts = TextToSpeech(app!!, this)
            }
            return
        }
        val t = tts ?: return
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
        applyVoice()
    }

    private fun enVoices(): List<TtsVoice> =
        try {
            (tts?.voices ?: emptySet<TtsVoice>()).filter { it.locale.language == "en" }
        } catch (e: Exception) {
            emptyList()
        }

    private fun isBritishMale(v: TtsVoice) =
        v.locale.country == "GB" && (maleBritish.containsMatchIn(v.name) ||
            (v.name.contains("male", true) && !v.name.contains("female", true)))

    private fun autoPick(): TtsVoice? {
        val all = enVoices()
        return all.firstOrNull { isBritishMale(it) && !it.isNetworkConnectionRequired }
            ?: all.firstOrNull { isBritishMale(it) }
            ?: all.firstOrNull { it.locale.country == "GB" }
    }

    private fun applyVoice() {
        val t = tts ?: return
        val saved = prefs().getString("voice", "") ?: ""
        val v = enVoices().firstOrNull { it.name == saved } ?: autoPick()
        if (v != null) {
            t.setVoice(v)
        } else {
            val r = t.setLanguage(Locale.UK)
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) t.setLanguage(Locale.US)
        }
        t.setPitch(0.85f)
        t.setSpeechRate(1.02f)
    }

    fun voicesJson(): String = onMain {
        val arr = JSONArray()
        val saved = prefs().getString("voice", "") ?: ""
        val list = enVoices().sortedWith(
            compareBy<TtsVoice>({ it.locale.country != "GB" }, { !isBritishMale(it) }, { it.name })
        )
        for (v in list) {
            val label = v.name + "  [" + v.locale.toLanguageTag() +
                (if (v.isNetworkConnectionRequired) ", needs internet" else ", offline") + "]" +
                (if (isBritishMale(v)) "  ★ British male" else "")
            arr.put(JSONObject().put("name", v.name).put("label", label))
        }
        JSONObject()
            .put("voices", arr)
            .put("selected", if (saved.isNotEmpty()) saved else (autoPick()?.name ?: ""))
            .put("engine", (if (usingDefaultEngine) "phone default engine" else "Google Text-to-Speech"))
            .toString()
    }

    fun setVoiceName(name: String) {
        prefs().edit().putString("voice", name).apply()
        main.post { applyVoice() }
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
            startWakeEngine()
        } else {
            Bus.onState?.invoke("idle")
        }
    }

    // ---------- wake word ----------

    private fun startWakeEngine() {
        val ctx = app ?: return
        if (!wake || speaking || awaiting) return
        if (Wake.ready) {
            Bus.onState?.invoke("wake")
            Wake.start { onWakeWord() }
        } else if (wakeFailed) {
            beginListen(false)          // fallback: recognizer loop (may beep on some phones)
        } else {
            Bus.onState?.invoke("wake_loading")
            Wake.load(ctx) { ok ->
                if (!ok) {
                    wakeFailed = true
                    Bus.onState?.invoke("info:Offline wake model failed to load; using the basic wake loop.")
                }
                startWakeEngine()
            }
        }
    }

    private fun onWakeWord() {
        if (!wake) return
        awaiting = false
        afterSpeak = { beginListen(true) }
        speak("Yes?")
    }

    private fun restartWake() {
        main.postDelayed({
            if (wake && !speaking && !listening && !awaiting) startWakeEngine()
        }, 400)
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
                if (!speaking) startWakeEngine()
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
            if (wake && !speaking && !listening) startWakeEngine()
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
        Wake.stop()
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
            restartWake()
        }
    }

    private fun stopListening() {
        Wake.stop()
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

    private fun deliver(text: String) {
        val h = Bus.onHeard
        if (h == null) {
            if (wake) restartWake()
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
            unmute()
            if (once) {
                once = false
                Bus.onState?.invoke(if (wake) "wake" else "idle")
            }
            if (wake) restartWake()
        }

        override fun onResults(results: Bundle?) {
            listening = false
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            if (text.isEmpty()) {
                unmute()
                if (once) {
                    once = false
                    Bus.onState?.invoke(if (wake) "wake" else "idle")
                }
                if (wake) restartWake()
                return
            }
            if (once) {
                once = false
                unmute()
                deliver(text)
                return
            }
            // legacy wake loop (only used if the offline keyword model failed to load)
            val m = wakeRegex.find(text)
            if (m == null) {
                restartWake()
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
        val am = audio() ?: return
        val streams = mutableListOf(AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM)
        if (!am.isMusicActive) streams.add(AudioManager.STREAM_MUSIC) // never silence the user's music
        for (s in streams) {
            if (mutedStreams.contains(s)) continue
            try {
                am.adjustStreamVolume(s, AudioManager.ADJUST_MUTE, 0)
                mutedStreams.add(s)
            } catch (e: Exception) {
            }
        }
    }

    private fun unmute() {
        if (mutedStreams.isEmpty()) return
        val am = audio()
        for (s in mutedStreams.toList()) {
            try {
                am?.adjustStreamVolume(s, AudioManager.ADJUST_UNMUTE, 0)
            } catch (e: Exception) {
            }
        }
        mutedStreams.clear()
    }
}
