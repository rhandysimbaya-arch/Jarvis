package com.rhandy.jarvis

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

class MainActivity : Activity() {

    private lateinit var web: WebView
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Voice.init(this)

        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#02070D"))
        setContentView(web)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            mediaPlaybackRequiresUserGesture = false
            setGeolocationEnabled(true)
        }
        web.webViewClient = WebViewClient()
        web.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                callback?.invoke(origin, true, false)
            }
        }
        web.addJavascriptInterface(Bridge(), "JarvisNative")

        Bus.onHeard = { t -> js("window.__nHeard && window.__nHeard(" + JSONObject.quote(t) + ")") }
        Bus.onSpoken = { js("window.__nSpoken && window.__nSpoken()") }
        Bus.onState = { s -> js("window.__nState && window.__nState(" + JSONObject.quote(s) + ")") }
        Bus.onDl = { p, msg -> js("window.__nDl && window.__nDl(" + p + "," + JSONObject.quote(msg) + ")") }
        Bus.onLocal = { id, text, err ->
            js("window.__nLocal && window.__nLocal(" + id + "," + JSONObject.quote(text) + "," + JSONObject.quote(err) + ")")
        }

        askPermissions()
        web.loadUrl("file:///android_asset/jarvis.html")
    }

    private fun js(code: String) {
        main.post { if (::web.isInitialized) web.evaluateJavascript(code, null) }
    }

    private fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun askPermissions() {
        val need = mutableListOf<String>()
        if (!hasMic()) need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 42)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 42 && hasMic()) js("window.__nState && window.__nState('perm_ok')")
    }

    override fun onDestroy() {
        Bus.onHeard = null
        Bus.onSpoken = null
        Bus.onState = null
        Bus.onDl = null
        Bus.onLocal = null
        Voice.shutdown()
        LocalModel.shutdown()
        if (::web.isInitialized) web.destroy()
        super.onDestroy()
    }

    /** Methods exposed to the page as window.JarvisNative (called on a background thread). */
    inner class Bridge {
        @JavascriptInterface
        fun isNative(): Boolean = true

        @JavascriptInterface
        fun speak(text: String) {
            Voice.speak(text)
        }

        @JavascriptInterface
        fun stopSpeak() {
            Voice.stopSpeak()
        }

        @JavascriptInterface
        fun listenOnce() {
            if (hasMic()) Voice.listenOnce() else main.post { askPermissions() }
        }

        @JavascriptInterface
        fun setWake(on: Boolean): Boolean {
            if (on && !hasMic()) {
                main.post { askPermissions() }
                return false
            }
            Voice.setWake(on)
            return true
        }

        @JavascriptInterface
        fun resume() {
            Voice.resume()
        }

        // ----- voice settings -----
        @JavascriptInterface
        fun getVoices(): String = Voice.voicesJson()

        @JavascriptInterface
        fun setVoice(name: String) {
            Voice.setVoiceName(name)
        }

        @JavascriptInterface
        fun installVoiceData() {
            main.post {
                try {
                    startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                    openTtsSettings()
                }
            }
        }

        @JavascriptInterface
        fun openTtsSettings() {
            main.post {
                try {
                    startActivity(Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                    try {
                        startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e2: Exception) {
                    }
                }
            }
        }

        // ----- offline Gemma -----
        @JavascriptInterface
        fun modelStatus(): String = LocalModel.statusJson(this@MainActivity)

        @JavascriptInterface
        fun localReady(): Boolean = LocalModel.installed(this@MainActivity)

        @JavascriptInterface
        fun downloadModel() {
            LocalModel.download(this@MainActivity)
        }

        @JavascriptInterface
        fun cancelDownload() {
            LocalModel.cancelDownload()
        }

        @JavascriptInterface
        fun deleteModel() {
            LocalModel.delete(this@MainActivity)
        }

        @JavascriptInterface
        fun localChat(id: Int, prompt: String) {
            LocalModel.chat(this@MainActivity, id, prompt)
        }

        @JavascriptInterface
        fun openUrl(url: String) {
            main.post {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (e: Exception) {
                }
            }
        }
    }
}
