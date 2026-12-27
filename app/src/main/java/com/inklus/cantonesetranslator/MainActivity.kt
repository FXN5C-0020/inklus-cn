package com.inklus.cantonesetranslator

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.app.DownloadManager
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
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
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var webView: WebView
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    @Volatile private var offlineEngineReady = false
    @Volatile private var offlineEngineError: String? = null
    private val voiceInstallRunning = AtomicBoolean(false)
    private val voicePackPrefs by lazy { getSharedPreferences("voice_pack", Context.MODE_PRIVATE) }
    private val voicePackDir by lazy { File(filesDir, "cantonese-voice-pack") }
    private val voiceDownloadIdKey = "download_id"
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

        try {
            System.loadLibrary("canto_tts_jni")
            if (isVoicePackInstalled()) bgExecutor.execute { initializeOfflineEngine() }
        } catch (_: UnsatisfiedLinkError) {
            // Old/debug builds without the optional native engine keep using the system TTS.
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

    private external fun nativeInit(modelDir: String, g2pDir: String, ortLibrary: String): Int
    private external fun nativeReady(): Boolean
    private external fun nativeSynthesize(text: String, outputPath: String): Int
    private external fun nativeShutdown()

    private fun isVoicePackInstalled(): Boolean =
        File(voicePackDir, "model/browser_poc_manifest.json").isFile &&
            listOf("word.bin", "char.bin").all { File(voicePackDir, "g2p/$it").isFile }

    private fun initializeOfflineEngine() {
        if (offlineEngineReady || !isVoicePackInstalled()) return
        try {
            val ort = File(applicationInfo.nativeLibraryDir, "libonnxruntime.so")
            if (!ort.isFile) throw IllegalStateException("Android ONNX Runtime 未打包")
            nativeInit(File(voicePackDir, "model").absolutePath,
                File(voicePackDir, "g2p").absolutePath, ort.absolutePath)
            offlineEngineReady = nativeReady()
            offlineEngineError = if (offlineEngineReady) null else "离线引擎没有成功启动"
            if (offlineEngineReady) notifyJsTTS("offline_ready", "高质量离线粤语语音已就绪。")
        } catch (e: Exception) {
            offlineEngineReady = false
            offlineEngineError = e.message ?: "离线语音引擎初始化失败"
            notifyJsTTS("offline_error", e.message ?: "离线语音引擎初始化失败")
        } catch (e: UnsatisfiedLinkError) {
            offlineEngineReady = false
            offlineEngineError = "离线语音组件无法加载"
            notifyJsTTS("offline_error", "离线语音组件无法加载")
        }
    }

    private fun enqueueVoicePackDownload(): Long {
        val url = "https://github.com/FXN5C-0020/inklus-cn/releases/download/cantonese-v1.0.1/cantonese-voice-pack-v1.0.1.zip"
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle("港语通高质量粤语语音包")
            .setDescription("约 0.8 GB；请连接 Wi-Fi，下载完成后可离线朗读")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setAllowedOverMetered(false)
            .setAllowedOverRoaming(false)
            .setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS,
                "cantonese-voice-pack-v1.0.1.zip")
        val id = (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
        voicePackPrefs.edit().putLong(voiceDownloadIdKey, id).apply()
        return id
    }

    private fun installDownloadedVoicePack(id: Long) {
        if (!voiceInstallRunning.compareAndSet(false, true)) return
        try {
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val pfd = dm.openDownloadedFile(id)
            val staging = File(filesDir, "cantonese-voice-pack.staging")
            staging.deleteRecursively()
            staging.mkdirs()
            pfd.use { descriptor ->
                ZipInputStream(FileInputStream(descriptor.fileDescriptor).buffered()).use { zip ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val out = File(staging, entry.name).canonicalFile
                        val root = staging.canonicalFile.path + File.separator
                        if (out.path != staging.canonicalPath && !out.path.startsWith(root)) {
                            throw SecurityException("语音包包含非法路径")
                        }
                        if (entry.isDirectory) out.mkdirs() else {
                            out.parentFile?.mkdirs()
                            out.outputStream().buffered().use { sink ->
                                while (true) {
                                    val n = zip.read(buffer)
                                    if (n < 0) break
                                    total += n
                                    if (total > 2_000_000_000L) throw SecurityException("语音包大小异常")
                                    sink.write(buffer, 0, n)
                                }
                            }
                        }
                        zip.closeEntry()
                    }
                }
            }
            verifyVoicePack(staging)
            val old = File(filesDir, "cantonese-voice-pack.old")
            old.deleteRecursively()
            if (voicePackDir.exists() && !voicePackDir.renameTo(old)) throw IllegalStateException("无法替换旧语音包")
            if (!staging.renameTo(voicePackDir)) {
                old.renameTo(voicePackDir)
                throw IllegalStateException("无法安装语音包")
            }
            old.deleteRecursively()
            voicePackPrefs.edit().putBoolean("installed", true).apply()
            dm.remove(id)
            bgExecutor.execute { initializeOfflineEngine() }
        } catch (e: Exception) {
            File(filesDir, "cantonese-voice-pack.staging").deleteRecursively()
            (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).remove(id)
            voicePackPrefs.edit().remove(voiceDownloadIdKey).apply()
            notifyJsTTS("voice_pack_error", e.message ?: "语音包安装失败")
        } finally {
            voiceInstallRunning.set(false)
        }
    }

    private fun verifyVoicePack(root: File) {
        val sums = File(root, "SHA256SUMS")
        if (!sums.isFile) throw SecurityException("语音包缺少校验清单")
        sums.forEachLine { line ->
            val match = Regex("^([0-9a-fA-F]{64})\\s+(.+)$").matchEntire(line.trim())
                ?: throw SecurityException("语音包校验清单格式错误")
            val target = File(root, match.groupValues[2]).canonicalFile
            if (!target.path.startsWith(root.canonicalPath + File.separator) || !target.isFile)
                throw SecurityException("语音包文件缺失或路径非法")
            val digest = MessageDigest.getInstance("SHA-256")
            target.inputStream().buffered().use { input ->
                val buffer = ByteArray(128 * 1024)
                while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(match.groupValues[1], ignoreCase = true))
                throw SecurityException("语音包校验失败：${target.name}")
        }
        if (!File(root, "model/browser_poc_manifest.json").isFile ||
            !File(root, "g2p/word.bin").isFile || !File(root, "g2p/char.bin").isFile)
            throw SecurityException("语音包缺少必要模型或粤拼词典")
    }

    private fun playOfflineCantonese(text: String, rate: Float) {
        val session = playSessionId
        val wav = File(cacheDir, "cantonese-${UUID.randomUUID()}.wav")
        notifyJsTTS("generating", "正在本机生成粤语语音…")
        bgExecutor.execute {
            try {
                nativeSynthesize(text, wav.absolutePath)
                runOnUiThread {
                    if (session != playSessionId) { wav.delete(); return@runOnUiThread }
                    try {
                        val player = MediaPlayer().apply {
                            setAudioAttributes(AudioAttributes.Builder()
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .setUsage(AudioAttributes.USAGE_MEDIA).build())
                            setDataSource(wav.absolutePath)
                            setOnPreparedListener { p ->
                                if (session != playSessionId) { p.release(); wav.delete(); return@setOnPreparedListener }
                                try { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) p.playbackParams = PlaybackParams().setSpeed(rate.coerceIn(0.6f, 1.5f)) } catch (_: Exception) {}
                                p.start()
                            }
                            setOnCompletionListener { p -> p.release(); wav.delete(); if (mediaPlayer === p) mediaPlayer = null; notifyJsTTS("done", "") }
                            setOnErrorListener { p, _, _ -> p.release(); wav.delete(); if (mediaPlayer === p) mediaPlayer = null; notifyJsTTS("error", "离线粤语音频播放失败"); true }
                        }
                        mediaPlayer = player
                        player.prepareAsync()
                        notifyJsTTS("start", "")
                    } catch (e: Exception) {
                        wav.delete(); notifyJsTTS("error", e.message ?: "离线音频播放失败")
                    }
                }
            } catch (e: Exception) {
                wav.delete()
                runOnUiThread { if (session == playSessionId) notifyJsTTS("error", e.message ?: "离线粤语合成失败") }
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
                val isCantonese = lang.equals("zh-HK", ignoreCase = true) ||
                    lang.startsWith("yue", ignoreCase = true)
                if (isCantonese && offlineEngineReady && nativeReady()) {
                    playOfflineCantonese(clean, rate)
                    return@runOnUiThread
                }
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
        fun getVoicePackStatus(): String {
            val json = JSONObject()
            json.put("installed", offlineEngineReady || isVoicePackInstalled())
            json.put("ready", offlineEngineReady)
            offlineEngineError?.let { json.put("error", it) }
            json.put("installing", voiceInstallRunning.get())
            val id = voicePackPrefs.getLong(voiceDownloadIdKey, -1L)
            if (id < 0) { json.put("state", if (isVoicePackInstalled()) "loading" else "missing"); return json.toString() }
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val cursor = dm.query(DownloadManager.Query().setFilterById(id))
            cursor?.use {
                if (!it.moveToFirst()) { json.put("state", if (isVoicePackInstalled()) "loading" else "missing"); return json.toString() }
                val status = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                val downloaded = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                val total = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                json.put("downloaded", downloaded); json.put("total", total)
                when (status) {
                    DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PENDING, DownloadManager.STATUS_PAUSED -> json.put("state", "downloading")
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        json.put("state", if (voiceInstallRunning.get()) "installing" else "installing")
                        if (!isVoicePackInstalled() && !voiceInstallRunning.get()) bgExecutor.execute { installDownloadedVoicePack(id) }
                    }
                    DownloadManager.STATUS_FAILED -> { json.put("state", "failed"); json.put("reason", it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))) }
                    else -> json.put("state", "missing")
                }
            }
            return json.toString()
        }

        @JavascriptInterface
        fun startVoicePackDownload(): String {
            if (isVoicePackInstalled()) { bgExecutor.execute { initializeOfflineEngine() }; return "installed" }
            val existing = voicePackPrefs.getLong(voiceDownloadIdKey, -1L)
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            if (existing >= 0) {
                val c = dm.query(DownloadManager.Query().setFilterById(existing))
                c?.use { if (it.moveToFirst() && it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) in listOf(DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PENDING, DownloadManager.STATUS_PAUSED)) return "downloading" }
                dm.remove(existing)
            }
            return try { enqueueVoicePackDownload(); "started" } catch (e: Exception) { "error:${e.message ?: "下载任务无法启动"}" }
        }

        @JavascriptInterface
        fun deleteVoicePack(): Boolean {
            return try {
                if (offlineEngineReady) nativeShutdown()
                offlineEngineReady = false
                offlineEngineError = null
                val downloadId = voicePackPrefs.getLong(voiceDownloadIdKey, -1L)
                if (downloadId >= 0) (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).remove(downloadId)
                voicePackDir.deleteRecursively()
                voicePackPrefs.edit().remove("installed").remove(voiceDownloadIdKey).apply()
                true
            } catch (_: Exception) { false }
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
