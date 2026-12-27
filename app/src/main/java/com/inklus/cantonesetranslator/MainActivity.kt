package com.inklus.cantonesetranslator

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var webView: WebView
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    @Volatile private var mediaPlayer: MediaPlayer? = null
    @Volatile private var playSessionId = 0
    private val bgExecutor = Executors.newSingleThreadExecutor()

    private val lightBg = Color.parseColor("#F6F5F0")
    private val darkBg = Color.parseColor("#0F1417")

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        applySystemBars(isDark = false)

        webView = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(lightBg)
        }
        setContentView(webView)

        ViewCompat.setOnApplyWindowInsetsListener(webView) { view, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottom = maxOf(sysBars.bottom, ime.bottom)
            view.setPadding(sysBars.left, sysBars.top, sysBars.right, bottom)
            insets
        }

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            builtInZoomControls = false
            displayZoomControls = false
            setSupportZoom(false)
            textZoom = 100
        }

        webView.addJavascriptInterface(AndroidTTSBridge(), "AndroidTTS")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url ?: return false
                val scheme = url.scheme?.lowercase(Locale.ROOT) ?: return false
                if (scheme == "file") return false
                if (scheme == "http" || scheme == "https") {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, url))
                    } catch (_: Exception) {
                        // ignore
                    }
                    return true
                }
                return false
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                val grants = request.resources.filter {
                    it == PermissionRequest.RESOURCE_AUDIO_CAPTURE
                }
                if (grants.isNotEmpty()) {
                    if (ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                    ) {
                        request.grant(grants.toTypedArray())
                    } else {
                        ActivityCompat.requestPermissions(
                            this@MainActivity,
                            arrayOf(Manifest.permission.RECORD_AUDIO),
                            1001
                        )
                        request.deny()
                    }
                } else {
                    request.deny()
                }
            }
        }

        // Initialize Android TextToSpeech
        try {
            tts = TextToSpeech(this, this)
        } catch (_: Exception) {
            ttsReady = false
        }

        webView.loadUrl("file:///android_asset/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "typeof window.__onAndroidBack === 'function' ? window.__onAndroidBack() : 'exit'"
                ) { result ->
                    val cleaned = result?.trim('"')
                    if (cleaned != "handled") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    notifyJsTTS("start", "")
                }

                override fun onDone(utteranceId: String?) {
                    notifyJsTTS("done", "")
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    notifyJsTTS("error", "系统语音播报失败，请检查语音包或网络连接。")
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    notifyJsTTS("error", "系统语音播报失败 (code $errorCode)。")
                }
            })
        } else {
            ttsReady = false
        }
    }

    private fun applySystemBars(isDark: Boolean) {
        val bg = if (isDark) darkBg else lightBg
        @Suppress("DEPRECATION")
        window.statusBarColor = bg
        @Suppress("DEPRECATION")
        window.navigationBarColor = bg
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = !isDark
        controller.isAppearanceLightNavigationBars = !isDark
    }

    private fun notifyJsTTS(event: String, detail: String) {
        val safeEvent = JSONObject.quote(event)
        val safeDetail = JSONObject.quote(detail)
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript(
                    "if(typeof window.__onTTSState==='function'){window.__onTTSState($safeEvent,$safeDetail);}",
                    null
                )
            }
        }
    }

    private fun isLocaleInstalled(engine: TextToSpeech, locale: Locale): Boolean {
        val avail = engine.isLanguageAvailable(locale)
        return avail == TextToSpeech.LANG_COUNTRY_AVAILABLE ||
            avail == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE ||
            avail == TextToSpeech.LANG_AVAILABLE
    }

    private fun findCantoneseLocale(engine: TextToSpeech): Locale? {
        val candidates = listOf(
            Locale("yue", "HK"),
            Locale("zh", "HK"),
            Locale("yue")
        )
        for (loc in candidates) {
            val res = engine.isLanguageAvailable(loc)
            if (res == TextToSpeech.LANG_COUNTRY_AVAILABLE ||
                res == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE
            ) {
                return loc
            }
        }
        try {
            val voices = engine.voices ?: return null
            val found = voices.firstOrNull { v ->
                val l = v.locale
                val langTag = l.toLanguageTag().lowercase(Locale.ROOT)
                val name = v.name.lowercase(Locale.ROOT)
                langTag.startsWith("yue") ||
                    langTag == "zh-hk" ||
                    name.contains("cantonese") ||
                    name.contains("hong_kong") ||
                    name.contains("zh-hk") ||
                    name.contains("yue")
            }
            if (found != null) return found.locale
        } catch (_: Exception) {
            // ignore
        }
        return null
    }

    private fun stopPlayback() {
        playSessionId++
        try {
            tts?.stop()
        } catch (_: Exception) {
            // ignore
        }
        try {
            mediaPlayer?.let {
                if (it.isPlaying) it.stop()
                it.reset()
                it.release()
            }
        } catch (_: Exception) {
            // ignore
        }
        mediaPlayer = null
    }

    private fun splitChunks(text: String, maxLen: Int = 140): List<String> {
        val clean = text.trim().replace(Regex("\\s+"), " ")
        if (clean.length <= maxLen) return listOf(clean)
        val result = mutableListOf<String>()
        var idx = 0
        while (idx < clean.length) {
            val end = minOf(idx + maxLen, clean.length)
            if (end == clean.length) {
                result.add(clean.substring(idx, end).trim())
                break
            }
            var splitAt = -1
            for (i in end downTo maxOf(idx + 30, idx)) {
                val c = clean[i - 1]
                if (c == '。' || c == '！' || c == '？' || c == '!' || c == '?' ||
                    c == '，' || c == ',' || c == '；' || c == ';' || c == '.' || c == ' '
                ) {
                    splitAt = i
                    break
                }
            }
            if (splitAt <= idx) splitAt = end
            result.add(clean.substring(idx, splitAt).trim())
            idx = splitAt
        }
        return result.filter { it.isNotEmpty() }
    }

    private fun playOnlineChunks(text: String, lang: String, rate: Float) {
        stopPlayback()
        val mySession = playSessionId
        val chunks = splitChunks(text)
        if (chunks.isEmpty()) {
            notifyJsTTS("done", "")
            return
        }
        notifyJsTTS("start", "")
        playChunkAt(chunks, 0, lang, rate, mySession)
    }

    private fun playChunkAt(
        chunks: List<String>,
        index: Int,
        lang: String,
        rate: Float,
        sessionId: Int
    ) {
        if (sessionId != playSessionId) return
        if (index >= chunks.size) {
            notifyJsTTS("done", "")
            return
        }

        val chunk = chunks[index]
        val encoded = try {
            URLEncoder.encode(chunk, "UTF-8")
        } catch (_: Exception) {
            Uri.encode(chunk)
        }
        val url = "https://translate.googleapis.com/translate_tts?ie=UTF-8&client=tw-ob&tl=$lang&q=$encoded"

        bgExecutor.execute {
            if (sessionId != playSessionId) return@execute
            try {
                val mp = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .build()
                    )
                    val headers = mapOf("User-Agent" to "Mozilla/5.0")
                    setDataSource(this@MainActivity, Uri.parse(url), headers)
                    setOnPreparedListener { player ->
                        if (sessionId != playSessionId) {
                            player.release()
                            return@setOnPreparedListener
                        }
                        try {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                val clampedRate = rate.coerceIn(0.6f, 1.5f)
                                val params = PlaybackParams().setSpeed(clampedRate)
                                player.playbackParams = params
                            }
                            player.start()
                        } catch (_: Exception) {
                            player.start()
                        }
                    }
                    setOnCompletionListener { player ->
                        try { player.release() } catch (_: Exception) {}
                        if (mediaPlayer === player) mediaPlayer = null
                        runOnUiThread {
                            playChunkAt(chunks, index + 1, lang, rate, sessionId)
                        }
                    }
                    setOnErrorListener { player, _, _ ->
                        try { player.release() } catch (_: Exception) {}
                        if (mediaPlayer === player) mediaPlayer = null
                        notifyJsTTS("error", "在线语音播放失败，请检查网络连接或安装系统粤语语音包。")
                        true
                    }
                }
                mediaPlayer = mp
                mp.prepareAsync()
            } catch (_: Exception) {
                notifyJsTTS("error", "无法连接在线语音服务，请检查网络或下载系统粤语包。")
            }
        }
    }

    inner class AndroidTTSBridge {

        @JavascriptInterface
        fun speak(text: String, lang: String, rate: Float, pitch: Float, preferOnlineFallback: Boolean) {
            runOnUiThread {
                val clean = text.trim()
                if (clean.isEmpty()) {
                    notifyJsTTS("done", "")
                    return@runOnUiThread
                }

                stopPlayback()
                val engine = tts
                if (!ttsReady || engine == null) {
                    if (preferOnlineFallback) {
                        notifyJsTTS("fallback_online", "系统语音引擎未就绪，已自动切换在线音频朗读。")
                        playOnlineChunks(clean, lang, rate)
                    } else {
                        notifyJsTTS("error", "设备系统 TTS 引擎未就绪。")
                    }
                    return@runOnUiThread
                }

                val isCantonese = lang.equals("zh-HK", ignoreCase = true) ||
                    lang.startsWith("yue", ignoreCase = true)

                if (isCantonese) {
                    val yueLocale = findCantoneseLocale(engine)
                    if (yueLocale != null) {
                        engine.language = yueLocale
                        engine.setSpeechRate(rate.coerceIn(0.5f, 1.8f))
                        engine.setPitch(pitch.coerceIn(0.7f, 1.4f))
                        engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
                    } else if (preferOnlineFallback) {
                        notifyJsTTS("fallback_online", "手机未安装香港粤语语音包，已自动使用在线港音朗读。")
                        playOnlineChunks(clean, "zh-HK", rate)
                    } else {
                        engine.language = Locale.TRADITIONAL_CHINESE
                        engine.setSpeechRate(rate.coerceIn(0.5f, 1.8f))
                        engine.setPitch(pitch.coerceIn(0.7f, 1.4f))
                        notifyJsTTS("fallback_voice", "手机未安装香港粤语语音包，已回退使用繁体中文语音。")
                        engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
                    }
                    return@runOnUiThread
                }

                val targetLocale = when {
                    lang.equals("zh-CN", ignoreCase = true) -> Locale.SIMPLIFIED_CHINESE
                    lang.startsWith("en", ignoreCase = true) -> Locale.US
                    else -> Locale.forLanguageTag(lang)
                }

                if (isLocaleInstalled(engine, targetLocale)) {
                    engine.language = targetLocale
                    engine.setSpeechRate(rate.coerceIn(0.5f, 1.8f))
                    engine.setPitch(pitch.coerceIn(0.7f, 1.4f))
                    engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
                } else if (preferOnlineFallback) {
                    notifyJsTTS("fallback_online", "设备缺少 $lang 语音包，已自动使用在线音频。")
                    playOnlineChunks(clean, lang, rate)
                } else {
                    notifyJsTTS("error", "设备未安装 $lang 语音包。")
                }
            }
        }

        @JavascriptInterface
        fun playOnlineAudio(text: String, lang: String, rate: Float) {
            runOnUiThread {
                val clean = text.trim()
                if (clean.isEmpty()) {
                    notifyJsTTS("done", "")
                    return@runOnUiThread
                }
                playOnlineChunks(clean, lang, rate)
            }
        }

        @JavascriptInterface
        fun stop() {
            runOnUiThread {
                stopPlayback()
            }
        }

        @JavascriptInterface
        fun getEngineStatus(): String {
            val engine = tts
            val json = JSONObject()
            if (ttsReady && engine != null) {
                json.put("ready", true)
                json.put("zhHK", findCantoneseLocale(engine) != null)
                json.put("zhCN", isLocaleInstalled(engine, Locale.SIMPLIFIED_CHINESE))
                json.put("enUS", isLocaleInstalled(engine, Locale.US))
                json.put("engine", engine.defaultEngine ?: "")
            } else {
                json.put("ready", false)
                json.put("zhHK", false)
                json.put("zhCN", false)
                json.put("enUS", false)
                json.put("engine", "")
            }
            return json.toString()
        }

        @JavascriptInterface
        fun openTtsSettings() {
            runOnUiThread {
                try {
                    val intent = Intent("com.android.settings.TTS_SETTINGS")
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                } catch (_: Exception) {
                    try {
                        val fallback = Intent(android.provider.Settings.ACTION_SETTINGS)
                        fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(fallback)
                    } catch (_: Exception) {
                        // ignore
                    }
                }
            }
        }

        @JavascriptInterface
        fun installTtsData() {
            runOnUiThread {
                try {
                    val intent = Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                } catch (_: Exception) {
                    openTtsSettings()
                }
            }
        }

        @JavascriptInterface
        fun copyText(text: String) {
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("CantoneseTranslator", text))
            }
        }

        @JavascriptInterface
        fun setDarkMode(isDark: Boolean) {
            runOnUiThread {
                applySystemBars(isDark)
                webView.setBackgroundColor(if (isDark) darkBg else lightBg)
            }
        }
    }

    override fun onDestroy() {
        stopPlayback()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
            // ignore
        }
        bgExecutor.shutdownNow()
        webView.destroy()
        super.onDestroy()
    }
}
