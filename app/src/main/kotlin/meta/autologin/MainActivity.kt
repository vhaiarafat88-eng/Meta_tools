package meta.autologin

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.text.InputType
import android.text.TextUtils
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewDatabase
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.IdentityHashMap
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var webViewContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar
    private lateinit var tvUrl: TextView
    private lateinit var lensAssistant: PerTabGoogleLensHelper
    private lateinit var creatorEngine: MetaMuseCreatorEngine

    private val uiHandler = Handler(Looper.getMainLooper())
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private val selfieRng = java.util.Random()
    private val uaRng = java.util.Random()
    private val usedMobileUas = Collections.synchronizedSet(HashSet<String>())
    @Volatile
    private var currentMobileUa: String = MOBILE_UA
    @Volatile
    private var currentMobileUaTag: String = "Android"

    private val prefs by lazy {
        getSharedPreferences("meta_auto_login_prefs", Context.MODE_PRIVATE)
    }

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val cb = filePathCallback
            filePathCallback = null
            if (cb == null) return@registerForActivityResult
            if (result.resultCode == RESULT_OK) {
                val data = result.data
                val uris: Array<Uri>? = when {
                    data == null -> null
                    data.clipData != null -> {
                        val clip = data.clipData!!
                        Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
                    }
                    data.data != null -> arrayOf(data.data!!)
                    else -> null
                }
                cb.onReceiveValue(uris)
            } else {
                cb.onReceiveValue(null)
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        System.setProperty("sun.net.http.allowRestrictedHeaders", "true")
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        val wvParent = webView.parent as ViewGroup
        webViewContainer = if (wvParent is FrameLayout) {
            wvParent
        } else {
            val idx = wvParent.indexOfChild(webView)
            val oldLp = webView.layoutParams
            wvParent.removeViewAt(idx)
            val wrapper = FrameLayout(this).apply { layoutParams = oldLp }
            wrapper.addView(
                webView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            wvParent.addView(wrapper, idx)
            wrapper
        }
        progressBar = findViewById(R.id.progressBar)
        tvUrl = findViewById(R.id.tvUrl)

        lensAssistant = PerTabGoogleLensHelper(this)
        creatorEngine = MetaMuseCreatorEngine(
            activity = this,
            prefs = prefs,
            onBatchStart = { pwd ->
                clearScriptEmailsForNewBatch(pwd)
            },
            onAccountSuccess = { email, pwd ->
                appendCreatedAccountToScript(email, pwd)
            }
        )

        findViewById<Button>(R.id.btnBack).setOnClickListener {
            if (!lensAssistant.handleBackPressed() && webView.canGoBack()) {
                webView.goBack()
            }
        }
        findViewById<Button>(R.id.btnReload).setOnClickListener {
            webView.reload()
        }
        findViewById<Button>(R.id.btnCreate)?.setOnClickListener {
            creatorEngine.showCreateDialog()
        }
        findViewById<Button>(R.id.btnBiz).setOnClickListener {
            lensAssistant.closeLensForTab(webView)
            webView.loadUrl(MUSE_BUSINESS_URL)
        }
        findViewById<Button>(R.id.btnClear).setOnClickListener {
            lensAssistant.cleanupTab(webView, keepAttached = true)
            nativeClearWebViewData(MUSE_BUSINESS_URL)
            Toast.makeText(this, "All WebView Data & Cookies Cleared", Toast.LENGTH_SHORT).show()
        }

        setupWebView()
        lensAssistant.attachToTab(webView, webViewContainer)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (lensAssistant.handleBackPressed()) {
                    return
                }
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        webView.loadUrl(MUSE_BUSINESS_URL)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.allowFileAccess = true
        s.allowContentAccess = true
        s.javaScriptCanOpenWindowsAutomatically = true
        s.setSupportMultipleWindows(false)
        s.loadWithOverviewMode = true
        s.useWideViewPort = true
        s.builtInZoomControls = false
        s.displayZoomControls = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        s.cacheMode = WebSettings.LOAD_DEFAULT
        val (initUaTag, initUa) = generateRandomMobileUserAgent(androidOnly = false)
        currentMobileUaTag = initUaTag
        currentMobileUa = initUa
        s.userAgentString = initUa

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        webView.addJavascriptInterface(NativeBridge(), "NativeBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                return !(url.startsWith("http://") || url.startsWith("https://"))
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                progressBar.visibility = View.VISIBLE
                if (!url.isNullOrBlank()) tvUrl.text = url
                if (view != null) {
                    if (shouldInject(url)) {
                        view.evaluateJavascript(AUTO_SCRIPT_JS, null)
                    }
                    lensAssistant.injectPageHelpers(view)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                progressBar.visibility = View.GONE
                if (!url.isNullOrBlank()) tvUrl.text = url
                if (view != null) {
                    if (shouldInject(url)) {
                        view.evaluateJavascript(AUTO_SCRIPT_JS, null)
                    }
                    lensAssistant.injectPageHelpers(view)
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.progress = newProgress
                progressBar.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = null

                val curUrl = webView?.url?.lowercase().orEmpty()
                if (curUrl.contains("checkpoint") || curUrl.contains("auth.meta.com") || curUrl.contains("selfie")) {
                    val autoUri = createRandomSelfieTempUri()
                    if (autoUri != null) {
                        filePathCallback?.onReceiveValue(arrayOf(autoUri))
                        Toast.makeText(this@MainActivity, "📸 Auto Selfie Uploaded!", Toast.LENGTH_SHORT).show()
                        return true
                    } else {
                        Toast.makeText(this@MainActivity, "⚠️ res/raw/photo.jpg পাওয়া যায়নি!", Toast.LENGTH_LONG).show()
                    }
                }

                this@MainActivity.filePathCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "image/*"
                    }
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }
        }
    }

    // ═══════════════════════════════════════════════════════
    //   AUTO RANDOM SELFIE LOADER (photo.jpg / photo1.jpg / photo2.jpg)
    //   Checks res/raw/, res/drawable/, assets/res/, assets/, and /sdcard/res/
    // ═══════════════════════════════════════════════════════
    private fun loadRandomSelfieBytes(): ByteArray? {
        val names = mutableListOf("photo", "photo1", "photo2")
        names.shuffle(selfieRng)

        for (name in names) {
            // 1) res/raw/photo.jpg, photo1.jpg, photo2.jpg
            try {
                val rawId = resources.getIdentifier(name, "raw", packageName)
                if (rawId != 0) {
                    resources.openRawResource(rawId).use { input ->
                        val bytes = input.readBytes()
                        if (bytes.size > 100) return bytes
                    }
                }
            } catch (_: Exception) {}

            // 2) res/drawable/photo.jpg, photo1.jpg, photo2.jpg
            try {
                val drwId = resources.getIdentifier(name, "drawable", packageName)
                if (drwId != 0) {
                    val bmp = BitmapFactory.decodeResource(resources, drwId)
                    if (bmp != null) {
                        val out = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
                        bmp.recycle()
                        val bytes = out.toByteArray()
                        if (bytes.size > 100) return bytes
                    }
                }
            } catch (_: Exception) {}

            // 3) assets/res/photo.jpg or assets/photo.jpg
            for (assetPath in listOf("res/$name.jpg", "$name.jpg", "res/$name.jpeg", "$name.jpeg", "res/$name.png", "$name.png")) {
                try {
                    assets.open(assetPath).use { input ->
                        val bytes = input.readBytes()
                        if (bytes.size > 100) return bytes
                    }
                } catch (_: Exception) {}
            }

            // 4) Fallback: external /sdcard/res/photo.jpg
            try {
                val extFile = File(Environment.getExternalStorageDirectory(), "res/$name.jpg")
                if (extFile.exists() && extFile.length() > 100L) {
                    return extFile.readBytes()
                }
            } catch (_: Exception) {}
        }
        return null
    }

    private fun createRandomSelfieTempUri(): Uri? {
        val bytes = loadRandomSelfieBytes() ?: return null
        return try {
            val dir = File(cacheDir, "selfie_auto")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "selfie_${System.currentTimeMillis()}.jpg")
            FileOutputStream(file).use { it.write(bytes) }
            Uri.fromFile(file)
        } catch (_: Exception) {
            null
        }
    }

    private fun nativeTapOnWebView(normX: Float, normY: Float) {
        uiHandler.post {
            if (isFinishing || isDestroyed) return@post
            val w = webView.width
            val h = webView.height
            if (w <= 0 || h <= 0) return@post
            val x = (normX.coerceIn(0.02f, 0.98f)) * w
            val y = (normY.coerceIn(0.02f, 0.98f)) * h
            val downTime = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
            val up = MotionEvent.obtain(downTime, downTime + 60L, MotionEvent.ACTION_UP, x, y, 0)
            try {
                webView.dispatchTouchEvent(down)
                webView.dispatchTouchEvent(up)
            } catch (_: Exception) {
            } finally {
                down.recycle()
                up.recycle()
            }
        }
    }

    // Clears all previous emails from the floating script when a new Create batch starts
    private fun clearScriptEmailsForNewBatch(password: String) {
        val cleanPwd = password.trim()
        synchronized(this) {
            prefs.edit()
                .putString("__META_AUTO_ACCOUNT_LIST__", "")
                .putString("__META_AUTO_ACCOUNT_INDEX__", "0")
                .putString("__META_AUTO_SAVED_PW__", cleanPwd)
                .apply()
        }
        uiHandler.post {
            if (isFinishing || isDestroyed) return@post
            try {
                val syncJs = """
                    (function(){
                      try {
                        var box = document.getElementById('meta-auto-float-box');
                        if (!box || !window.NativeBridge) return;
                        var ta = box.querySelector('textarea');
                        var pw = box.querySelector('input');
                        if (ta) ta.value = '';
                        if (pw && document.activeElement !== pw) {
                          pw.value = window.NativeBridge.getValue('__META_AUTO_SAVED_PW__') || '';
                        }
                      } catch (e) {}
                    })();
                """.trimIndent()
                webView.evaluateJavascript(syncJs, null)
            } catch (_: Exception) {}
        }
    }

    // Automatically appends each newly created email line-by-line & sets the single password into the floating script
    private fun appendCreatedAccountToScript(email: String, password: String) {
        val cleanEmail = email.trim()
        val cleanPwd = password.trim()
        if (cleanEmail.isBlank()) return

        synchronized(this) {
            val rawList = prefs.getString("__META_AUTO_ACCOUNT_LIST__", "") ?: ""
            val lines = rawList.split(Regex("\\r?\\n"))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toMutableList()

            val oldSize = lines.size
            if (!lines.contains(cleanEmail)) {
                lines.add(cleanEmail)
            }
            val newRaw = lines.joinToString("\n")

            val curIdx = (prefs.getString("__META_AUTO_ACCOUNT_INDEX__", "0") ?: "0").toIntOrNull() ?: 0
            val editor = prefs.edit()
                .putString("__META_AUTO_ACCOUNT_LIST__", newRaw)
                .putString("__META_AUTO_SAVED_PW__", cleanPwd)

            // If previous run finished all old accounts, point index directly to the newly added account
            if (curIdx >= oldSize) {
                editor.putString("__META_AUTO_ACCOUNT_INDEX__", oldSize.toString())
            }
            editor.apply()
        }

        uiHandler.post {
            if (isFinishing || isDestroyed) return@post
            Toast.makeText(this, "✅ Added to Script: $cleanEmail", Toast.LENGTH_SHORT).show()
            try {
                // Immediately refresh floating UI textarea & password field if WebView is open
                val syncJs = """
                    (function(){
                      try {
                        var box = document.getElementById('meta-auto-float-box');
                        if (!box || !window.NativeBridge) return;
                        var ta = box.querySelector('textarea');
                        var pw = box.querySelector('input');
                        if (ta && document.activeElement !== ta) {
                          ta.value = window.NativeBridge.getValue('__META_AUTO_ACCOUNT_LIST__') || '';
                        }
                        if (pw && document.activeElement !== pw) {
                          pw.value = window.NativeBridge.getValue('__META_AUTO_SAVED_PW__') || '';
                        }
                      } catch (e) {}
                    })();
                """.trimIndent()
                webView.evaluateJavascript(syncJs, null)
            } catch (_: Exception) {}
        }
    }

    // ═══════════════════════════════════════════════════════
    //   ALL-TIME RANDOM MOBILE-ONLY USER-AGENT GENERATOR
    //   (Strictly Android phones & iPhone — NO desktop/PC/iPad)
    // ═══════════════════════════════════════════════════════
    private fun generateRandomMobileUserAgent(androidOnly: Boolean = false): Pair<String, String> {
        val androidModels = arrayOf(
            "SM-S928B", "SM-S926B", "SM-S918B", "SM-S911B", "SM-A556E", "SM-A546E",
            "SM-A356E", "SM-A256E", "SM-M346B", "SM-M556B", "Pixel 9 Pro", "Pixel 9",
            "Pixel 8 Pro", "Pixel 8", "Pixel 7a", "Pixel 7", "23127PN0CG", "24030PN60G",
            "2311DRK48G", "CPH2581", "CPH2607", "CPH2525", "V2307", "V2338", "V2250",
            "RMX3840", "RMX3741", "Infinix X6886", "Infinix X6850", "TECNO KL7",
            "TECNO LH8n", "M2101K6G", "motorola edge 50 pro", "moto g84 5G", "CPH2449"
        )
        val buildPrefixes = arrayOf("UP1A", "AP2A", "AP3A", "BP1A", "BP2A", "TP1A", "SP1A", "RP1A")

        for (attempt in 0 until 30) {
            val useAndroid = if (androidOnly) true else (uaRng.nextInt(10) < 7)
            val pair: Pair<String, String> = if (useAndroid) {
                val ver = 11 + uaRng.nextInt(6) // Android 11..16
                val model = androidModels[uaRng.nextInt(androidModels.size)]
                val bp = buildPrefixes[uaRng.nextInt(buildPrefixes.size)]
                val yr = 23 + uaRng.nextInt(4)
                val mo = String.format(Locale.US, "%02d", 1 + uaRng.nextInt(12))
                val dy = String.format(Locale.US, "%02d", 10 + uaRng.nextInt(18))
                val bNum = String.format(Locale.US, "%03d", 1 + uaRng.nextInt(25))
                val cMaj = 124 + uaRng.nextInt(15)
                val cBuild = 6300 + uaRng.nextInt(1000)
                val cPatch = 30 + uaRng.nextInt(180)
                "Android $ver ($model)" to
                    "Mozilla/5.0 (Linux; Android $ver; $model Build/$bp.$yr$mo$dy.$bNum) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$cMaj.0.$cBuild.$cPatch Mobile Safari/537.36"
            } else {
                val iosMaj = 16 + uaRng.nextInt(3) // iOS 16..18
                val iosMin = uaRng.nextInt(7)
                val iosPatch = if (uaRng.nextBoolean()) "_${uaRng.nextInt(4)}" else ""
                val mobCode = "${15 + uaRng.nextInt(8)}${('A' + uaRng.nextInt(8))}${100 + uaRng.nextInt(850)}"
                "iPhone iOS $iosMaj.$iosMin" to
                    "Mozilla/5.0 (iPhone; CPU iPhone OS ${iosMaj}_${iosMin}$iosPatch like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/$iosMaj.$iosMin Mobile/$mobCode Safari/604.1"
            }
            if (usedMobileUas.size > 400) usedMobileUas.clear()
            if (usedMobileUas.add(pair.second)) return pair
        }

        val cMaj = 126 + uaRng.nextInt(12)
        val cBuild = 6400 + uaRng.nextInt(800)
        val cPatch = 10 + uaRng.nextInt(180)
        val model = androidModels[uaRng.nextInt(androidModels.size)]
        return "Android 14 ($model)" to
            "Mozilla/5.0 (Linux; Android 14; $model) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$cMaj.0.$cBuild.$cPatch Mobile Safari/537.36"
    }

    private fun rotateMobileUserAgent(showToast: Boolean = false) {
        val (tag, ua) = generateRandomMobileUserAgent(androidOnly = false)
        currentMobileUaTag = tag
        currentMobileUa = ua
        uiHandler.post {
            try {
                webView.settings.userAgentString = ua
                if (showToast && !isFinishing && !isDestroyed) {
                    Toast.makeText(this, "📱 UA: $tag", Toast.LENGTH_SHORT).show()
                }
            } catch (_: Exception) {}
        }
    }

    private fun shouldInject(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val u = url.lowercase()
        return u.contains("meta.ai") ||
            u.contains("meta.com") ||
            u.contains("muse.ai") ||
            u.contains("instagram.com") ||
            u.contains("facebook.com")
    }

    // Native full WebView data, storage, cache & HttpOnly cookie wipe
    private fun nativeClearWebViewData(nextUrl: String) {
        uiHandler.post {
            if (isFinishing || isDestroyed) return@post
            try {
                lensAssistant.cleanupTab(webView, keepAttached = true)
                webView.stopLoading()
                webView.clearCache(true)
                webView.clearFormData()
                webView.clearHistory()
                WebStorage.getInstance().deleteAllData()
                WebViewDatabase.getInstance(applicationContext).clearFormData()
                @Suppress("DEPRECATION")
                WebViewDatabase.getInstance(applicationContext).clearHttpAuthUsernamePassword()
            } catch (_: Exception) {}

            val cm = CookieManager.getInstance()
            cm.removeSessionCookies(null)
            cm.removeAllCookies {
                try {
                    cm.flush()
                } catch (_: Exception) {}
                if (nextUrl.isNotBlank() && !isFinishing && !isDestroyed) {
                    uiHandler.postDelayed({
                        if (!isFinishing && !isDestroyed) {
                            val (newTag, newUa) = generateRandomMobileUserAgent(androidOnly = false)
                            currentMobileUaTag = newTag
                            currentMobileUa = newUa
                            webView.settings.userAgentString = newUa
                            webView.loadUrl(nextUrl)
                        }
                    }, 200L)
                }
            }
        }
    }

    override fun onDestroy() {
        try {
            creatorEngine.destroy()
            lensAssistant.cleanupAll()
            webView.destroy()
        } catch (_: Exception) {}
        super.onDestroy()
    }

    inner class NativeBridge {
        @JavascriptInterface
        fun getValue(key: String): String = prefs.getString(key, "") ?: ""

        @JavascriptInterface
        fun setValue(key: String, value: String) {
            prefs.edit().putString(key, value).apply()
        }

        @JavascriptInterface
        fun copyText(text: String) {
            uiHandler.post {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("MetaAccounts", text))
                    Toast.makeText(this@MainActivity, "Copied!", Toast.LENGTH_SHORT).show()
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun clearAllDataAndLoad(targetUrl: String) {
            nativeClearWebViewData(targetUrl)
        }

        @JavascriptInterface
        fun getRandomSelfieBase64(): String {
            val bytes = loadRandomSelfieBytes() ?: return ""
            return Base64.encodeToString(bytes, Base64.NO_WRAP)
        }

        @JavascriptInterface
        fun nativeTapWebView(normX: Float, normY: Float) {
            nativeTapOnWebView(normX, normY)
        }

        @JavascriptInterface
        fun rotateMobileUa() {
            rotateMobileUserAgent(showToast = false)
        }
    }

    companion object {
        private const val MUSE_BUSINESS_URL = "https://muse.ai/business"
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.6613.127 Mobile Safari/537.36"

        private val AUTO_SCRIPT_JS = """
(function () {
    'use strict';
    if (window.__META_AUTO_LOGIN_BOOTED__) return;
    window.__META_AUTO_LOGIN_BOOTED__ = true;

    function GM_getValue(k, defVal) {
        try {
            if (window.NativeBridge && typeof window.NativeBridge.getValue === 'function') {
                const v = window.NativeBridge.getValue(String(k));
                if (v !== null && v !== undefined && v !== '') return String(v);
            }
        } catch (e) {}
        return defVal !== undefined ? defVal : '';
    }

    function GM_setValue(k, v) {
        try {
            if (window.NativeBridge && typeof window.NativeBridge.setValue === 'function') {
                window.NativeBridge.setValue(String(k), String(v === undefined || v === null ? '' : v));
            }
        } catch (e) {}
    }

    const TWO_FACTOR_URL = 'https://accountscenter.meta.com/password_and_security/two_factor';
    const CONTACT_POINTS_URL = 'https://accountscenter.meta.com/youraccount/contact_points/';
    const MUSE_BUSINESS_URL = 'https://muse.ai/business';

    const LOOP_INTERVAL_MS = 300;
    const PW_CONTINUE_DELAY_MS = 1000;
    const SECOND_REFRESH_WAIT_MS = 2000;
    const POST_REFRESH_SETTLE_MS = 900;
    const REDIRECT_RETRY_MS = 4000;
    const TWO_FA_OPEN_TIMEOUT_MS = 18000;
    const TWO_FA_MAX_STUCK_MS = 35000;
    const MAX_TWO_FA_OPEN_ATTEMPTS = 3;

    const STATE_KEY = '__META_AUTO_STATE_V16__';
    const PW_KEY = '__META_AUTO_SAVED_PW__';
    const ACCOUNT_LIST_KEY = '__META_AUTO_ACCOUNT_LIST__';
    const ACCOUNT_INDEX_KEY = '__META_AUTO_ACCOUNT_INDEX__';
    const BATCH_ACCOUNTS_KEY = '__META_AUTO_BATCH_ACCOUNTS_V1__';
    const LAST_BD_PHONE_KEY = '__META_AUTO_LAST_BD_PHONE__';
    const LAST_TOTP_SECRET_KEY = '__META_AUTO_LAST_TOTP_SECRET__';

    const scriptBootAt = Date.now();
    let pageReadyAt = 0;
    let readyAt = 0;
    let lastClickAt = 0;
    let lastRedirectAt = 0;
    let isReloadingPage = false;
    let isGeneratingTotp = false;
    let isClearingData = false;
    let domObserverStarted = false;
    let recaptchaContinueClickedOnPage = false;

    function getStorageVal(key) {
        try {
            if (typeof GM_getValue === 'function') {
                const val = GM_getValue(key, '');
                if (val !== undefined && val !== null && val !== '') return String(val);
            }
        } catch (e) {}
        try {
            return localStorage.getItem(key) || '';
        } catch (e) {}
        return '';
    }

    function setStorageVal(key, val) {
        try {
            if (typeof GM_setValue === 'function') {
                GM_setValue(key, String(val));
            }
        } catch (e) {}
        try {
            localStorage.setItem(key, String(val));
        } catch (e) {}
    }

    function getSavedPassword() {
        return getStorageVal(PW_KEY);
    }

    function setSavedPassword(pw) {
        setStorageVal(PW_KEY, pw);
    }

    function getSavedAccountListRaw() {
        return getStorageVal(ACCOUNT_LIST_KEY);
    }

    function setSavedAccountListRaw(raw) {
        setStorageVal(ACCOUNT_LIST_KEY, raw);
    }

    function getAccountListArray() {
        const raw = getSavedAccountListRaw();
        if (!raw) return [];
        return raw
            .split(/\r?\n/)
            .map((line) => line.trim())
            .filter(Boolean);
    }

    function getCurrentAccountIndex() {
        const raw = getStorageVal(ACCOUNT_INDEX_KEY);
        const idx = parseInt(raw, 10);
        return Number.isNaN(idx) || idx < 0 ? 0 : idx;
    }

    function setCurrentAccountIndex(idx) {
        const safe = Math.max(0, Number(idx) || 0);
        setStorageVal(ACCOUNT_INDEX_KEY, String(safe));
    }

    function getCurrentAccountFromList() {
        const list = getAccountListArray();
        const idx = getCurrentAccountIndex();
        if (idx >= 0 && idx < list.length) {
            return list[idx];
        }
        return '';
    }

    function getSavedBdPhone() {
        return getStorageVal(LAST_BD_PHONE_KEY);
    }

    function setSavedBdPhone(phone) {
        setStorageVal(LAST_BD_PHONE_KEY, phone);
    }

    function getSavedTotpSecret() {
        return getStorageVal(LAST_TOTP_SECRET_KEY);
    }

    function setSavedTotpSecret(secret) {
        setStorageVal(LAST_TOTP_SECRET_KEY, secret);
    }

    function getBatchAccounts() {
        try {
            const raw = getStorageVal(BATCH_ACCOUNTS_KEY);
            if (!raw) return [];
            const parsed = JSON.parse(raw);
            return Array.isArray(parsed) ? parsed : [];
        } catch (e) {
            return [];
        }
    }

    function saveBatchAccounts(list) {
        try {
            setStorageVal(BATCH_ACCOUNTS_KEY, JSON.stringify(Array.isArray(list) ? list : []));
        } catch (e) {}
    }

    function recordCompletedAccountToBatch(st) {
        const rawPhone = st.bdPhone || getSavedBdPhone();
        const formattedPhone = formatBdPhoneWithCountryCode(rawPhone);
        const pw = getSavedPassword().trim();
        const rawSecret = st.totpSecretKey || getSavedTotpSecret();
        const cleanSecret = String(rawSecret || '').replace(/\s+/g, '');

        if (!formattedPhone || !cleanSecret) return;

        const list = getBatchAccounts();
        const alreadyExists = list.some((item) => item.number === formattedPhone && item.secretKey === cleanSecret);
        if (!alreadyExists) {
            list.push({
                number: formattedPhone,
                password: pw,
                secretKey: cleanSecret
            });
            saveBatchAccounts(list);
        }
    }

    function formatBdPhoneWithCountryCode(phone) {
        const digits = String(phone || '').replace(/\D/g, '');
        if (!digits) return '';
        if (digits.startsWith('880')) return digits;
        if (digits.startsWith('0')) return '88' + digits;
        if (digits.length === 10 && digits.startsWith('1')) return '880' + digits;
        return digits;
    }

    function copyTextReliable(text) {
        if (!text) return false;
        let copied = false;
        try {
            if (window.NativeBridge && typeof window.NativeBridge.copyText === 'function') {
                window.NativeBridge.copyText(String(text));
                copied = true;
            }
        } catch (e) {}
        try {
            const ta = document.createElement('textarea');
            ta.value = text;
            ta.setAttribute('readonly', '');
            Object.assign(ta.style, {
                position: 'fixed',
                top: '-9999px',
                left: '-9999px',
                opacity: '0'
            });
            (document.body || document.documentElement).appendChild(ta);
            ta.focus();
            ta.select();
            ta.setSelectionRange(0, ta.value.length);
            copied = document.execCommand('copy');
            ta.remove();
        } catch (e) {}

        if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
            navigator.clipboard.writeText(text).catch(() => {});
            copied = true;
        }
        return copied;
    }

    function getDefaultState() {
        return {
            running: false,
            stepDone: '',
            currentAccount: '',
            museBusinessPhase: true,
            pendingBusinessClear: false,
            businessEmailSubmitted: false,
            businessUsePwClicked: false,
            businessPwSubmitted: false,
            businessPwSubmittedAt: 0,
            refreshCount: 0,
            selfieUploadClicked: false,
            selfieUploadClickedAt: 0,
            savedProfileReloaded: false,
            clickedSavedAccount: false,
            clickedEnterPassword: false,
            clickedFinalLogin: false,
            smsOptionSelected: false,
            bdPhone: '',
            bdPhoneNextClickedAt: 0,
            bdPhoneTransitionedAt: 0,
            contactPhoneNextClickedAt: 0,
            contactPhoneTransitionedAt: 0,
            secondTwoFactorRound: false,
            totpSecretKey: '',
            totpEnterCodeClicked: false,
            deviceNameFilled: '',
            deviceNameSubmitted: false,
            totpCodeSubmitted: false,
            totpNextClickedAt: 0,
            totpTransitionedAt: 0,
            thirdRoundDeleteEmail: false,
            emailRowClicked: false,
            deleteEmailMenuClicked: false,
            deleteConfirmClicked: false,
            deletePwSubmitted: false,
            twoFactorOpenAttempts: 0,
            twoFactorOpeningStartedAt: 0
        };
    }

    function getState() {
        try {
            if (typeof GM_getValue === 'function') {
                const raw = GM_getValue(STATE_KEY, '');
                if (raw) return Object.assign(getDefaultState(), JSON.parse(raw));
            }
        } catch (e) {}
        try {
            const localRaw = localStorage.getItem(STATE_KEY);
            if (localRaw) return Object.assign(getDefaultState(), JSON.parse(localRaw));
        } catch (e) {}
        try {
            if (window.name && window.name.startsWith(STATE_KEY)) {
                return Object.assign(getDefaultState(), JSON.parse(window.name.slice(STATE_KEY.length)));
            }
        } catch (e) {}
        return getDefaultState();
    }

    function setState(patch) {
        const next = Object.assign(getState(), patch);
        const serialized = JSON.stringify(next);
        try {
            if (typeof GM_setValue === 'function') {
                GM_setValue(STATE_KEY, serialized);
            }
        } catch (e) {}
        try {
            localStorage.setItem(STATE_KEY, serialized);
        } catch (e) {}
        try {
            window.name = STATE_KEY + serialized;
        } catch (e) {}
        updateUI();
        return next;
    }

    function resetTwoFactorAttemptsIfActive(st) {
        if (Number(st.twoFactorOpenAttempts || 0) > 0 || Number(st.twoFactorOpeningStartedAt || 0) > 0) {
            setState({
                twoFactorOpenAttempts: 0,
                twoFactorOpeningStartedAt: 0
            });
        }
    }

    function navigateToUrl(targetUrl, statusLabel, extraPatch, customCooldownMs) {
        const now = Date.now();
        const cooldown = customCooldownMs || REDIRECT_RETRY_MS;
        if (now - lastRedirectAt < cooldown) return false;
        lastRedirectAt = now;
        setState(Object.assign({ stepDone: statusLabel }, extraPatch || {}));
        setTimeout(() => {
            try {
                window.location.assign(targetUrl);
            } catch (e) {
                window.location.href = targetUrl;
            }
        }, 350);
        return true;
    }

    function handleTwoFactorNavigation(statusLabel, extraPatch, forceFreshAttempt) {
        const st = getState();
        const now = Date.now();
        const attempts = Number(st.twoFactorOpenAttempts || 0);
        const startedAt = Number(st.twoFactorOpeningStartedAt || 0);

        if (forceFreshAttempt || attempts === 0) {
            const label = statusLabel || `Opening 2FA (1/${'$'}{MAX_TWO_FA_OPEN_ATTEMPTS})...`;
            navigateToUrl(
                TWO_FACTOR_URL,
                label,
                Object.assign({
                    twoFactorOpenAttempts: 1,
                    twoFactorOpeningStartedAt: now
                }, extraPatch || {}),
                TWO_FA_OPEN_TIMEOUT_MS
            );
            return;
        }

        const elapsed = startedAt > 0 ? (now - startedAt) : 0;
        if (elapsed < TWO_FA_OPEN_TIMEOUT_MS) {
            const waitLabel = attempts > 1
                ? `Loading 2FA (${'$'}{attempts}/${'$'}{MAX_TWO_FA_OPEN_ATTEMPTS})...`
                : `Loading 2FA (1/${'$'}{MAX_TWO_FA_OPEN_ATTEMPTS})...`;
            if (st.stepDone !== waitLabel) {
                setState({ stepDone: waitLabel });
            }
            return;
        }

        if (attempts < MAX_TWO_FA_OPEN_ATTEMPTS) {
            const nextAttempt = attempts + 1;
            lastRedirectAt = 0;
            navigateToUrl(
                TWO_FACTOR_URL,
                `Retry 2FA (${'$'}{nextAttempt}/${'$'}{MAX_TWO_FA_OPEN_ATTEMPTS})...`,
                Object.assign({
                    twoFactorOpenAttempts: nextAttempt,
                    twoFactorOpeningStartedAt: now
                }, extraPatch || {}),
                TWO_FA_OPEN_TIMEOUT_MS
            );
        } else {
            startNextAccountWithCleanup(false);
        }
    }

    function hasCardVerificationBlock(bodyLower) {
        return (
            bodyLower.includes("confirm that it's you with a card") ||
            bodyLower.includes("confirm that it\u2019s you with a card") ||
            bodyLower.includes('add a credit or debit card') ||
            bodyLower.includes("i've added my card") ||
            bodyLower.includes("i\u2019ve added my card") ||
            bodyLower.includes('add card') ||
            bodyLower.includes('verify the card')
        );
    }

    function normalizeQuotes(str) {
        return String(str || '').replace(/[\u2018\u2019\u02BC\u2032]/g, "'");
    }

    function isHumanTextPresent(bodyNorm) {
        return (
            bodyNorm.includes("confirm that you're human") ||
            bodyNorm.includes("confirm you're human") ||
            bodyNorm.includes("confirm that you are human") ||
            bodyNorm.includes("confirm you are human") ||
            bodyNorm.includes("help us confirm that it's you")
        );
    }

    function hasCaptchaCodeInput(visibleInputs) {
        const inputs = Array.isArray(visibleInputs) ? visibleInputs : getAllVisibleTextInputs();
        for (const inp of inputs) {
            const meta = [
                inp.getAttribute('placeholder'),
                inp.getAttribute('aria-label'),
                inp.getAttribute('name'),
                inp.id
            ].filter(Boolean).join(' ').toLowerCase();
            const lbl = (inp.closest && inp.closest('label')) || (inp.id ? document.querySelector(`label[for="${'$'}{inp.id}"]`) : null);
            const near = ((lbl ? (lbl.innerText || lbl.textContent || '') : '') + ' ' +
                (inp.parentElement ? (inp.parentElement.innerText || inp.parentElement.textContent || '') : '')).toLowerCase();
            if (meta.includes('code') || meta.includes('captcha') || meta.includes('character') ||
                near.includes('code') || near.includes('captcha') || near.includes('characters')) {
                return inp;
            }
        }
        return null;
    }

    function hasCodeEntryCaptcha(bodyLower, visibleInputs) {
        if ((location.hostname || '').includes('accountscenter.meta.com')) return false;
        const bodyNorm = normalizeQuotes(bodyLower);
        // Strong direct captcha cues (work with or without "that"!)
        if (
            bodyNorm.includes("can't read this text") ||
            bodyNorm.includes('hear this code') ||
            bodyNorm.includes('get a new code') ||
            bodyNorm.includes('enter the characters') ||
            bodyNorm.includes('type the characters')
        ) {
            return true;
        }

        const isCheckpoint = (location.pathname || '').toLowerCase().includes('/checkpoint');
        const hasHumanText = isHumanTextPresent(bodyNorm);
        if ((hasHumanText || isCheckpoint) && hasCaptchaCodeInput(visibleInputs)) {
            return true;
        }
        return false;
    }

    function isRecaptchaSolved() {
        const tokenFields = document.querySelectorAll('textarea[name="g-recaptcha-response"], input[name="g-recaptcha-response"], textarea[id^="g-recaptcha-response"]');
        for (const field of tokenFields) {
            if (field && typeof field.value === 'string' && field.value.trim().length > 20) {
                return true;
            }
        }
        return false;
    }

    function isElementRendered(el) {
        if (!el || !el.isConnected) return false;
        const rect = el.getBoundingClientRect();
        if (rect.width <= 0 || rect.height <= 0) return false;

        let cur = el;
        while (cur && cur !== document.body && cur !== document.documentElement) {
            const st = window.getComputedStyle(cur);
            if (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity) < 0.05) {
                return false;
            }
            cur = cur.parentElement;
        }
        return true;
    }

    function isElementDisabled(el) {
        if (!el) return true;
        if (el.disabled || el.getAttribute('aria-disabled') === 'true' || el.closest('[aria-disabled="true"]')) {
            return true;
        }
        const st = window.getComputedStyle(el);
        if (st.pointerEvents === 'none' || st.cursor === 'not-allowed') {
            return true;
        }
        return false;
    }

    function ensureInViewport(el) {
        if (!el) return;
        const rect = el.getBoundingClientRect();
        const vh = window.innerHeight || document.documentElement.clientHeight;
        if (rect.top < 10 || rect.bottom > vh - 10) {
            try {
                el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
            } catch (e) {
                try { el.scrollIntoView(true); } catch (_) {}
            }
        }
    }

    function generateRandomDeviceName() {
        const names = [
            'Arafat', 'Rafi', 'Sami', 'Tanvir', 'Nadim', 'Sakib', 'Hasan', 'Ripon',
            'Tariq', 'Mahmud', 'Fahim', 'Nabil', 'Zahid', 'Imran', 'Kamrul', 'Sumon',
            'Shanto', 'Akash', 'Hridoy', 'Sabbir', 'Naim', 'Sohel', 'Rasel', 'Jubayer'
        ];
        const n = names[Math.floor(Math.random() * names.length)];
        const num = Math.floor(10 + Math.random() * 89);
        return `${'$'}{n}${'$'}{num}`;
    }

    function generateRandomBdPhone(excludePhone) {
        const prefixes = ['88013', '88014', '88015', '88016', '88017', '88018', '88019'];
        const cleanExclude = formatBdPhoneWithCountryCode(excludePhone);
        let generated = '';
        for (let i = 0; i < 10; i++) {
            const prefix = prefixes[Math.floor(Math.random() * prefixes.length)];
            const rest = String(Math.floor(10000000 + Math.random() * 90000000));
            generated = prefix + rest;
            if (generated !== cleanExclude) break;
        }
        return generated;
    }

    function hasPhoneInputError(bodyLower) {
        return (
            bodyLower.includes('enter a valid') ||
            bodyLower.includes('valid phone') ||
            bodyLower.includes('valid mobile') ||
            bodyLower.includes('invalid phone') ||
            bodyLower.includes('invalid number') ||
            bodyLower.includes('try another number') ||
            bodyLower.includes('different phone number') ||
            bodyLower.includes('unable to add') ||
            bodyLower.includes('cannot be used') ||
            bodyLower.includes("couldn't add") ||
            bodyLower.includes('something went wrong') ||
            bodyLower.includes('check your phone')
        );
    }

    function base32ToBytes(base32) {
        const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';
        const clean = String(base32 || '').toUpperCase().replace(/[^A-Z2-7]/g, '');
        let bits = 0;
        let value = 0;
        const bytes = [];
        for (let i = 0; i < clean.length; i++) {
            const idx = alphabet.indexOf(clean[i]);
            if (idx === -1) continue;
            value = (value << 5) | idx;
            bits += 5;
            if (bits >= 8) {
                bytes.push((value >>> (bits - 8)) & 0xff);
                bits -= 8;
            }
        }
        return new Uint8Array(bytes);
    }

    async function generateTotpCode(secretBase32) {
        const keyBytes = base32ToBytes(secretBase32);
        if (!keyBytes || keyBytes.length < 8) return '';

        const epochSeconds = Math.floor(Date.now() / 1000);
        const counter = Math.floor(epochSeconds / 30);

        const counterBuf = new ArrayBuffer(8);
        const view = new DataView(counterBuf);
        view.setUint32(0, Math.floor(counter / 0x100000000), false);
        view.setUint32(4, counter >>> 0, false);

        const cryptoKey = await crypto.subtle.importKey(
            'raw',
            keyBytes,
            { name: 'HMAC', hash: { name: 'SHA-1' } },
            false,
            ['sign']
        );
        const sig = await crypto.subtle.sign('HMAC', cryptoKey, counterBuf);
        const hmac = new Uint8Array(sig);
        const offset = hmac[hmac.length - 1] & 0x0f;
        const binary =
            ((hmac[offset] & 0x7f) << 24) |
            ((hmac[offset + 1] & 0xff) << 16) |
            ((hmac[offset + 2] & 0xff) << 8) |
            (hmac[offset + 3] & 0xff);

        return String(binary % 1000000).padStart(6, '0');
    }

    function extractLoadedTotpSecret() {
        const elements = document.querySelectorAll('span, div, p, strong, b, code, pre');
        for (const el of elements) {
            if (el.closest('#meta-auto-float-box')) continue;
            if (!isElementRendered(el)) continue;

            const raw = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
            if (!raw || raw.length < 16 || raw.length > 48) continue;

            if (/^[A-Z2-7]{4}(?:\s+[A-Z2-7]{4}){3,7}${'$'}/.test(raw)) {
                return raw;
            }
            if (/^[A-Z2-7]{16,32}${'$'}/.test(raw) && /[2-7]/.test(raw)) {
                return raw;
            }
        }
        return '';
    }

    function isLoadingSpinnerVisible() {
        const elements = document.querySelectorAll('span, div, p');
        for (const el of elements) {
            if (el.closest('#meta-auto-float-box')) continue;
            if (!isElementRendered(el)) continue;
            const txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
            if (txt === 'loading...' || txt === 'loading') {
                return true;
            }
        }
        return false;
    }

    function fillReactInput(input, value) {
        if (!input) return false;
        ensureInViewport(input);
        try { input.click(); } catch (e) {}
        input.focus();

        const lastVal = input.value;
        const proto = input.tagName === 'TEXTAREA'
            ? window.HTMLTextAreaElement.prototype
            : window.HTMLInputElement.prototype;
        const nativeSetter = Object.getOwnPropertyDescriptor(proto, 'value')?.set;
        if (nativeSetter) {
            nativeSetter.call(input, value);
        } else {
            input.value = value;
        }

        const tracker = input._valueTracker;
        if (tracker) {
            tracker.setValue(lastVal === value ? '' : lastVal);
        }

        try {
            input.dispatchEvent(new InputEvent('beforeinput', { bubbles: true, cancelable: true, inputType: 'insertText', data: value }));
            input.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: value }));
        } catch (e) {}
        input.dispatchEvent(new Event('input', { bubbles: true }));
        input.dispatchEvent(new Event('change', { bubbles: true }));
        if (value) {
            input.dispatchEvent(new KeyboardEvent('keydown', { bubbles: true, key: value.slice(-1) }));
            input.dispatchEvent(new KeyboardEvent('keyup', { bubbles: true, key: value.slice(-1) }));
        }
        return true;
    }

    function dispatchAllClickEvents(target, cx, cy) {
        if (!target) return;
        const pointerOpts = {
            bubbles: true,
            cancelable: true,
            view: window,
            clientX: cx,
            clientY: cy,
            pointerId: 1,
            pointerType: 'touch',
            isPrimary: true,
            button: 0,
            buttons: 1
        };
        const mouseOpts = {
            bubbles: true,
            cancelable: true,
            view: window,
            clientX: cx,
            clientY: cy,
            button: 0,
            buttons: 1
        };

        try {
            if (typeof Touch !== 'undefined' && typeof TouchEvent !== 'undefined') {
                const t = new Touch({
                    identifier: Date.now(),
                    target: target,
                    clientX: cx,
                    clientY: cy,
                    pageX: cx + window.scrollX,
                    pageY: cy + window.scrollY
                });
                target.dispatchEvent(new TouchEvent('touchstart', { bubbles: true, cancelable: true, touches: [t], targetTouches: [t], changedTouches: [t] }));
                target.dispatchEvent(new TouchEvent('touchend', { bubbles: true, cancelable: true, touches: [], targetTouches: [], changedTouches: [t] }));
            }
        } catch (e) {}

        try {
            target.dispatchEvent(new PointerEvent('pointerdown', pointerOpts));
            target.dispatchEvent(new MouseEvent('mousedown', mouseOpts));
            target.dispatchEvent(new PointerEvent('pointerup', pointerOpts));
            target.dispatchEvent(new MouseEvent('mouseup', mouseOpts));
        } catch (e) {}

        if (typeof target.click === 'function') {
            target.click();
        }
    }

    function smartClick(el) {
        if (!el || !isElementRendered(el)) return false;

        if (isElementDisabled(el)) {
            return false;
        }

        if (document.activeElement && (document.activeElement.tagName === 'INPUT' || document.activeElement.tagName === 'TEXTAREA')) {
            document.activeElement.blur();
        }

        ensureInViewport(el);

        const rect = el.getBoundingClientRect();
        const cx = rect.left + rect.width / 2;
        const cy = rect.top + rect.height / 2;

        if (panel) panel.style.pointerEvents = 'none';
        try {
            dispatchAllClickEvents(el, cx, cy);

            const hitEl = document.elementFromPoint(cx, cy);
            if (hitEl && hitEl !== el && !hitEl.closest('#meta-auto-float-box')) {
                const wrapper = hitEl.closest('[role="button"], [role="link"], [role="radio"], [role="menuitem"], label, button, a, [tabindex]') || hitEl;
                if (wrapper !== el) {
                    dispatchAllClickEvents(wrapper, cx, cy);
                }
            }
        } finally {
            if (panel) panel.style.pointerEvents = 'auto';
        }
        return true;
    }

    function findFileInputDeep() {
        const raw = [];
        collectAllInputsDeep(document, raw);
        for (const inp of raw) {
            if (!inp || !inp.isConnected || inp.disabled) continue;
            if ((inp.type || '').toLowerCase() === 'file') return inp;
        }
        return document.querySelector('input[type="file"]');
    }

    function tryDirectInjectSelfieFile(fileInput) {
        if (!fileInput || fileInput.disabled) return false;
        try {
            if (!window.NativeBridge || typeof window.NativeBridge.getRandomSelfieBase64 !== 'function') return false;
            const b64 = window.NativeBridge.getRandomSelfieBase64();
            if (!b64 || b64.length < 100) return false;
            const bin = atob(b64);
            const arr = new Uint8Array(bin.length);
            for (let i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
            const file = new File([arr], 'selfie_' + Date.now() + '.jpg', { type: 'image/jpeg' });
            const dt = new DataTransfer();
            dt.items.add(file);
            fileInput.files = dt.files;
            fileInput.dispatchEvent(new Event('input', { bubbles: true }));
            fileInput.dispatchEvent(new Event('change', { bubbles: true }));
            return Boolean(fileInput.files && fileInput.files.length > 0);
        } catch (e) {
            return false;
        }
    }

    function triggerSelfieUploadImageClick() {
        const fileInput = findFileInputDeep();
        // 1) Try direct DataTransfer injection first (instant, no picker needed)
        if (fileInput && tryDirectInjectSelfieFile(fileInput)) {
            return 'injected';
        }

        // 2) Real native Android touch tap on "Upload Image" button (bypasses WebView gesture block -> triggers auto onShowFileChooser)
        const uploadLabel = findClickableByText('upload image') || findClickableByText('upload photo') || findClickableByText('choose file');
        if (uploadLabel) {
            ensureInViewport(uploadLabel);
            const r = uploadLabel.getBoundingClientRect();
            const vw = window.innerWidth || document.documentElement.clientWidth || 360;
            const vh = window.innerHeight || document.documentElement.clientHeight || 700;
            if (r.width > 0 && r.height > 0 && window.NativeBridge && typeof window.NativeBridge.nativeTapWebView === 'function') {
                const normX = (r.left + r.width / 2) / vw;
                const normY = (r.top + r.height / 2) / vh;
                window.NativeBridge.nativeTapWebView(normX, normY);
                return 'tapped';
            }
            if (smartClick(uploadLabel)) return 'tapped';
        }

        if (fileInput && !fileInput.disabled) {
            try {
                fileInput.click();
                return 'tapped';
            } catch (e) {}
        }

        return '';
    }

    function findEmailLeafOnContactInfo(preferredEmail) {
        const emailSubRegex = /[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}/;
        const candidates = document.querySelectorAll('span, div, p, a, button, [role="button"], [role="link"]');
        const prefLow = String(preferredEmail || '').trim().toLowerCase();
        let best = null;
        let bestLen = Infinity;
        let preferredHit = null;

        for (const el of candidates) {
            if (el.closest('#meta-auto-float-box')) continue;
            if (!isElementRendered(el)) continue;
            const txt = (el.innerText || el.textContent || '').replace(/[\u200B-\u200D\uFEFF\s]+/g, ' ').trim();
            if (!txt || txt.length > 90) continue;
            if (!emailSubRegex.test(txt)) continue;
            if (prefLow && txt.toLowerCase().includes(prefLow)) {
                if (!preferredHit || txt.length < (preferredHit.innerText || '').length) {
                    preferredHit = el;
                }
            }
            if (txt.length < bestLen) {
                bestLen = txt.length;
                best = el;
            }
        }
        return preferredHit || best;
    }

    function nativeTapElement(el) {
        if (!el || !isElementRendered(el)) return false;
        ensureInViewport(el);
        const r = el.getBoundingClientRect();
        if (r.width <= 0 || r.height <= 0) return false;
        const vw = window.innerWidth || document.documentElement.clientWidth || 360;
        const vh = window.innerHeight || document.documentElement.clientHeight || 700;
        if (window.NativeBridge && typeof window.NativeBridge.nativeTapWebView === 'function') {
            const normX = Math.max(0.05, Math.min(0.95, (r.left + r.width * 0.5) / vw));
            const normY = Math.max(0.05, Math.min(0.95, (r.top + r.height * 0.5) / vh));
            window.NativeBridge.nativeTapWebView(normX, normY);
            return true;
        }
        return smartClick(el);
    }

    let emailDeleteClickAttempt = 0;
    function clickRandomEmailRowOnContactInfo(preferredEmail) {
        const emailLeaf = findEmailLeafOnContactInfo(preferredEmail);
        if (!emailLeaf) return false;

        const rowContainer = emailLeaf.closest('[role="button"], [role="link"], button, a, [tabindex]') ||
                             (emailLeaf.parentElement ? emailLeaf.parentElement.parentElement : emailLeaf);

        if (document.activeElement && document.activeElement.tagName === 'INPUT') {
            document.activeElement.blur();
        }
        ensureInViewport(rowContainer);

        emailDeleteClickAttempt++;
        if (emailDeleteClickAttempt % 2 === 1) {
            return nativeTapElement(rowContainer);
        }
        return smartClick(rowContainer);
    }

    function findClickableByTextAny(textList) {
        for (const t of textList) {
            const hit = findClickableByText(t);
            if (hit) return hit;
        }
        return null;
    }

    function selectSmsOrWhatsappOption() {
        const candidates = document.querySelectorAll('span, div, p, label, [role="radio"], [role="button"]');
        let labelMatch = null;
        for (const el of candidates) {
            if (el.closest('#meta-auto-float-box')) continue;
            const txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
            if (txt === 'sms or whatsapp' && isElementRendered(el)) {
                labelMatch = el;
            }
        }
        if (!labelMatch) return false;

        const rowContainer = labelMatch.closest('[role="radio"], label, [role="button"], [tabindex]') ||
                             (labelMatch.parentElement ? labelMatch.parentElement.parentElement : labelMatch);

        ensureInViewport(rowContainer);

        const rowRect = rowContainer.getBoundingClientRect();
        const rightRadioX = rowRect.right - 26;
        const centerX = rowRect.left + rowRect.width * 0.4;
        const rowY = rowRect.top + rowRect.height / 2;

        if (panel) panel.style.pointerEvents = 'none';
        try {
            dispatchAllClickEvents(labelMatch, centerX, rowY);
            dispatchAllClickEvents(rowContainer, rightRadioX, rowY);

            const hitRadio = document.elementFromPoint(rightRadioX, rowY);
            if (hitRadio && !hitRadio.closest('#meta-auto-float-box')) {
                dispatchAllClickEvents(hitRadio, rightRadioX, rowY);
            }

            const radioInput = rowContainer.querySelector('input[type="radio"]');
            if (radioInput) {
                dispatchAllClickEvents(radioInput, rightRadioX, rowY);
            }
        } finally {
            if (panel) panel.style.pointerEvents = 'auto';
        }
        return true;
    }

    function isSmsOrWhatsappChecked() {
        const radios = document.querySelectorAll('[role="radio"], input[type="radio"]');
        for (const r of radios) {
            if (r.closest('#meta-auto-float-box')) continue;
            const container = r.closest('[role="radio"], label, div') || r.parentElement;
            const txt = container ? (container.innerText || container.textContent || '').toLowerCase() : '';
            if (txt.includes('sms or whatsapp')) {
                if (r.getAttribute('aria-checked') === 'true' || r.checked === true) {
                    return true;
                }
            }
        }
        return false;
    }

    function clickSavedProfileCardArrow() {
        const useAnotherBtn = findClickableByText('use another profile') || findClickableByText('use another account');
        if (!useAnotherBtn) return false;

        ensureInViewport(useAnotherBtn);
        const btnRect = useAnotherBtn.getBoundingClientRect();
        if (btnRect.top <= 60) return false;

        let targetCard = null;
        let bestScore = -1;

        const candidates = document.querySelectorAll('[role="button"], button, a, [tabindex], div');
        for (const el of candidates) {
            if (el.closest('#meta-auto-float-box')) continue;
            if (el === useAnotherBtn || el.contains(useAnotherBtn) || useAnotherBtn.contains(el)) continue;
            if (!isElementRendered(el)) continue;

            const r = el.getBoundingClientRect();
            const txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
            const lower = txt.toLowerCase();

            if (r.bottom > btnRect.top + 4) continue;
            if (btnRect.top - r.bottom > 110) continue;
            if (r.width < 200 || r.height < 40 || r.height > 140) continue;
            if (lower.includes('welcome to muse') || lower.includes('log in with your meta account')) continue;
            if (lower.includes('use another')) continue;
            if (!txt) continue;

            const isInteractive = el.getAttribute('role') === 'button' || el.tagName === 'BUTTON' || el.tagName === 'A' || el.hasAttribute('tabindex');
            const score = (isInteractive ? 1000 : 0) + r.width - Math.abs(r.height - 68);
            if (score > bestScore) {
                bestScore = score;
                targetCard = el;
            }
        }

        if (document.activeElement && document.activeElement.tagName === 'INPUT') {
            document.activeElement.blur();
        }

        const cardRect = targetCard ? targetCard.getBoundingClientRect() : {
            left: btnRect.left,
            right: btnRect.right,
            width: btnRect.width,
            top: btnRect.top - 78,
            height: 64
        };

        const arrowX = Math.min(cardRect.right - 24, cardRect.left + cardRect.width * 0.88);
        const centerX = cardRect.left + cardRect.width * 0.45;
        const cardY = cardRect.top + cardRect.height / 2;

        if (panel) panel.style.pointerEvents = 'none';
        try {
            const hitAtArrow = document.elementFromPoint(arrowX, cardY);
            if (hitAtArrow && !hitAtArrow.closest('#meta-auto-float-box')) {
                dispatchAllClickEvents(hitAtArrow, arrowX, cardY);
                const hitWrapper = hitAtArrow.closest('[role="button"], [role="link"], button, a, [tabindex]');
                if (hitWrapper && hitWrapper !== hitAtArrow) {
                    dispatchAllClickEvents(hitWrapper, arrowX, cardY);
                }
            }

            if (targetCard) {
                dispatchAllClickEvents(targetCard, arrowX, cardY);
                dispatchAllClickEvents(targetCard, centerX, cardY);
            }
        } finally {
            if (panel) panel.style.pointerEvents = 'auto';
        }

        return true;
    }

    function findClickableByText(textLower) {
        const candidates = document.querySelectorAll('button, a, [role="button"], [role="link"], [role="option"], [role="menuitem"], span, div, p');
        let bestMatch = null;
        for (const el of candidates) {
            if (el.closest('#meta-auto-float-box')) continue;
            const txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
            if (txt === textLower && isElementRendered(el)) {
                bestMatch = el;
            }
        }
        if (!bestMatch) return null;
        return bestMatch.closest('button, a, [role="button"], [role="link"], [role="option"], [role="menuitem"], [tabindex]') || bestMatch;
    }

    function collectAllInputsDeep(root, out) {
        if (!root || !root.querySelectorAll) return;
        const found = root.querySelectorAll('input');
        for (const inp of found) out.push(inp);
        const all = root.querySelectorAll('*');
        for (const el of all) {
            if (el.shadowRoot) collectAllInputsDeep(el.shadowRoot, out);
        }
    }

    function isInputUsable(inp) {
        if (!inp || !inp.isConnected || inp.disabled || inp.readOnly) return false;
        if (inp.closest && inp.closest('#meta-auto-float-box')) return false;
        const t = (inp.type || 'text').toLowerCase();
        if (['hidden', 'password', 'checkbox', 'radio', 'file', 'submit', 'button', 'image', 'reset'].includes(t)) return false;
        if (isElementRendered(inp)) return true;
        // Handle Comet/React floating-label inputs whose own opacity is 0 while wrapper is visible
        const parent = inp.parentElement;
        if (parent && isElementRendered(parent)) {
            const st = window.getComputedStyle(inp);
            if (st.display !== 'none' && st.visibility !== 'hidden') {
                return true;
            }
        }
        return false;
    }

    function getAllVisibleTextInputs() {
        const raw = [];
        collectAllInputsDeep(document, raw);
        const list = [];
        for (const inp of raw) {
            if (isInputUsable(inp)) {
                list.push(inp);
            }
        }
        return list;
    }

    function findVisiblePasswordInput() {
        const raw = [];
        collectAllInputsDeep(document, raw);
        for (const inp of raw) {
            if (!inp || !inp.isConnected || inp.disabled) continue;
            if (inp.closest && inp.closest('#meta-auto-float-box')) continue;
            if ((inp.type || '').toLowerCase() !== 'password') continue;
            if (isElementRendered(inp) || (inp.parentElement && isElementRendered(inp.parentElement))) {
                return inp;
            }
        }
        return null;
    }

    function findLoginEmailInput(visibleInputs) {
        // Hard block on any checkpoint / human-verification / captcha URL
        const curPath = (location.pathname || '').toLowerCase();
        if (curPath.includes('/checkpoint')) return null;

        const list = Array.isArray(visibleInputs) ? visibleInputs : getAllVisibleTextInputs();
        function isCodeOrCaptchaField(inp) {
            const meta = [
                inp.type,
                inp.name,
                inp.id,
                inp.placeholder,
                inp.getAttribute('aria-label'),
                inp.getAttribute('autocomplete')
            ].filter(Boolean).join(' ').toLowerCase();
            const lbl = (inp.closest && inp.closest('label')) || (inp.id ? document.querySelector(`label[for="${'$'}{inp.id}"]`) : null);
            const parentTxt = inp.parentElement ? (inp.parentElement.innerText || inp.parentElement.textContent || '').toLowerCase() : '';
            const grandTxt = (inp.parentElement && inp.parentElement.parentElement)
                ? (inp.parentElement.parentElement.innerText || inp.parentElement.parentElement.textContent || '').toLowerCase()
                : '';
            const allTxt = meta + ' ' + (lbl ? (lbl.innerText || lbl.textContent || '').toLowerCase() : '') + ' ' + parentTxt + ' ' + grandTxt;
            return (
                allTxt.includes('captcha') ||
                allTxt.includes('security code') ||
                allTxt.includes('verification code') ||
                allTxt.includes('one-time') ||
                allTxt.includes('otp') ||
                allTxt.includes('6-digit') ||
                allTxt.includes('characters') ||
                /\bcode\b/.test(allTxt)
            );
        }

        for (const inp of list) {
            if (inp.maxLength === 1) continue;
            if (isCodeOrCaptchaField(inp)) continue;
            const meta = [
                inp.type,
                inp.name,
                inp.id,
                inp.placeholder,
                inp.getAttribute('aria-label'),
                inp.getAttribute('autocomplete')
            ].filter(Boolean).join(' ').toLowerCase();
            if (
                meta.includes('email') ||
                meta.includes('mobile') ||
                meta.includes('phone') ||
                meta.includes('contact') ||
                meta.includes('username') ||
                meta.includes('identifier')
            ) {
                return inp;
            }
            const lbl = (inp.closest && inp.closest('label')) || (inp.id ? document.querySelector(`label[for="${'$'}{inp.id}"]`) : null);
            const lblTxt = lbl ? (lbl.innerText || lbl.textContent || '').toLowerCase() : '';
            const parentTxt = inp.parentElement ? (inp.parentElement.innerText || inp.parentElement.textContent || '').toLowerCase() : '';
            const grandTxt = (inp.parentElement && inp.parentElement.parentElement)
                ? (inp.parentElement.parentElement.innerText || inp.parentElement.parentElement.textContent || '').toLowerCase()
                : '';
            const nearTxt = lblTxt + ' ' + parentTxt + ' ' + grandTxt;
            if (nearTxt.includes('mobile number or email') || nearTxt.includes('email') || nearTxt.includes('mobile') || nearTxt.includes('phone')) {
                return inp;
            }
        }
        // Fallback ONLY when not on checkpoint/human check and not a code/captcha input
        const bodyNorm = normalizeQuotes(((document.body && document.body.innerText) || '').toLowerCase());
        if (isHumanTextPresent(bodyNorm) || bodyNorm.includes("can't read this text") || bodyNorm.includes('hear this code')) {
            return null;
        }
        for (const inp of list) {
            if (inp.maxLength === 1) continue;
            if (isCodeOrCaptchaField(inp)) continue;
            return inp;
        }
        return null;
    }

    function isPageContentReady() {
        if (document.readyState !== 'complete' && document.readyState !== 'interactive') return false;
        const body = document.body;
        if (!body) return false;
        const text = (body.innerText || '').replace(/\s+/g, ' ').trim();
        if (text.length < 15) return false;
        if (pageReadyAt === 0) {
            pageReadyAt = Date.now();
        }
        return true;
    }

    function triggerNextRefresh(nextCount) {
        if (isReloadingPage) return;
        isReloadingPage = true;
        setState({
            refreshCount: nextCount,
            stepDone: `Refresh ${'$'}{nextCount}/2...`
        });
        setTimeout(() => {
            window.location.reload();
        }, 500);
    }

    async function handleTotpCodeFillAndNext(codeInput, secretKey) {
        if (isGeneratingTotp) return;
        isGeneratingTotp = true;
        try {
            const cleanSecret = String(secretKey || '').replace(/\s+/g, '');
            const code = await generateTotpCode(cleanSecret);
            if (!code || code.length !== 6) {
                setState({ stepDone: 'Bad 2FA Key!' });
                return;
            }

            if (codeInput.value !== code) {
                fillReactInput(codeInput, code);
                codeInput.blur();
                readyAt = Date.now();
                setState({ stepDone: '2FA Code: ' + code });
                return;
            }

            const now = Date.now();
            if (readyAt === 0) {
                readyAt = now;
                return;
            }
            if (now - readyAt < 550) {
                return;
            }

            const nextBtn = findClickableByText('next');
            if (nextBtn && now - lastClickAt > 1600) {
                if (smartClick(nextBtn)) {
                    lastClickAt = now;
                    setState({
                        totpCodeSubmitted: true,
                        totpNextClickedAt: now,
                        totpTransitionedAt: 0,
                        stepDone: 'Verifying 2FA...'
                    });
                }
            }
        } finally {
            isGeneratingTotp = false;
        }
    }

    // কার্ড/ক্যাপচা/অ্যাক্সেস ডিনাইড/কাজ শেষ/2FA ব্যর্থ -> অ্যাপ নেটিভভাবে সব ডাটা ও কুকি ক্লিয়ার করে পরবর্তী একাউন্টে যাবে
    async function startNextAccountWithCleanup(saveCompleted) {
        const st = getState();
        if (isClearingData) return;
        isClearingData = true;

        if (saveCompleted) {
            recordCompletedAccountToBatch(st);
        }

        setSavedBdPhone('');
        setSavedTotpSecret('');


        const list = getAccountListArray();
        const nextIndex = getCurrentAccountIndex() + 1;
        setCurrentAccountIndex(nextIndex);

        if (nextIndex >= list.length) {
            const totalDone = getBatchAccounts().length;
            setState(Object.assign(getDefaultState(), {
                running: false,
                pendingBusinessClear: false,
                stepDone: totalDone > 0 ? `All Done! (${'$'}{totalDone})` : 'All Done!'
            }));
            if (window.NativeBridge && typeof window.NativeBridge.clearAllDataAndLoad === 'function') {
                window.NativeBridge.clearAllDataAndLoad('');
            }
            isClearingData = false;
            return;
        }

        const nextAccount = list[nextIndex];
        setState(Object.assign(getDefaultState(), {
            running: true,
            pendingBusinessClear: false,
            museBusinessPhase: true,
            currentAccount: nextAccount,
            stepDone: `Clearing -> ${'$'}{nextIndex + 1}/${'$'}{list.length}...`
        }));

        if (window.NativeBridge && typeof window.NativeBridge.clearAllDataAndLoad === 'function') {
            setTimeout(() => { isClearingData = false; }, 4000);
            window.NativeBridge.clearAllDataAndLoad(MUSE_BUSINESS_URL);
            return;
        }

        window.location.href = MUSE_BUSINESS_URL;
    }

    let panel, toggleBtn, statusText, listInput, pwInput, batchBox, totalCountLine, copyBatchBtn;
    let savedRight = '14px';
    let savedBottom = '135px';

    function enforcePanelVisibilityStyles(el) {
        if (!el) return;
        el.style.setProperty('position', 'fixed', 'important');
        el.style.setProperty('bottom', savedBottom, 'important');
        el.style.setProperty('right', savedRight, 'important');
        el.style.setProperty('z-index', '2147483647', 'important');
        el.style.setProperty('display', 'flex', 'important');
        el.style.setProperty('visibility', 'visible', 'important');
        el.style.setProperty('opacity', '1', 'important');
        el.style.setProperty('pointer-events', 'auto', 'important');
    }

    function setupPersistenceObservers() {
        if (domObserverStarted) return;
        const root = document.documentElement || document;
        if (!root || typeof MutationObserver !== 'function') return;

        domObserverStarted = true;
        const observer = new MutationObserver(() => {
            const existing = document.getElementById('meta-auto-float-box');
            if (!existing || !existing.isConnected) {
                createFloatingUI();
            } else {
                enforcePanelVisibilityStyles(existing);
            }
        });

        try {
            observer.observe(root, { childList: true, subtree: true });
        } catch (e) {
            domObserverStarted = false;
        }
    }

    function createFloatingUI() {
        setupPersistenceObservers();

        const mountTarget = document.documentElement || document.body;
        if (!mountTarget) return;

        const existing = document.getElementById('meta-auto-float-box');
        if (existing) {
            if (!existing.isConnected) {
                existing.remove();
            } else {
                if (document.documentElement && existing.parentElement !== document.documentElement) {
                    document.documentElement.appendChild(existing);
                }
                enforcePanelVisibilityStyles(existing);
                updateUI();
                return;
            }
        }

        panel = document.createElement('div');
        panel.id = 'meta-auto-float-box';
        Object.assign(panel.style, {
            background: 'rgba(17, 24, 39, 0.96)',
            color: '#fff',
            padding: '8px 10px',
            borderRadius: '14px',
            boxShadow: '0 6px 20px rgba(0,0,0,0.45)',
            border: '1px solid rgba(255,255,255,0.18)',
            fontFamily: 'system-ui, -apple-system, sans-serif',
            fontSize: '12px',
            flexDirection: 'column',
            gap: '6px',
            userSelect: 'none',
            touchAction: 'none',
            minWidth: '205px',
            maxWidth: '250px',
            boxSizing: 'border-box'
        });
        enforcePanelVisibilityStyles(panel);

        const topRow = document.createElement('div');
        Object.assign(topRow.style, {
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            gap: '8px'
        });

        toggleBtn = document.createElement('button');
        Object.assign(toggleBtn.style, {
            border: 'none',
            borderRadius: '8px',
            padding: '5px 10px',
            fontWeight: '700',
            fontSize: '12px',
            color: '#fff',
            cursor: 'pointer',
            flexShrink: '0'
        });

        toggleBtn.addEventListener('click', async (e) => {
            e.stopPropagation();
            readyAt = 0;
            lastClickAt = 0;
            lastRedirectAt = 0;
            pageReadyAt = 0;
            isReloadingPage = false;
            isGeneratingTotp = false;
            isClearingData = false;
            recaptchaContinueClickedOnPage = false;

            const cur = getState();
            if (cur.running) {
                const total = getBatchAccounts().length;
                setState({
                    running: false,
                    stepDone: total > 0 ? `Stopped (${'$'}{total})` : 'Stopped'
                });
            } else {
                const list = getAccountListArray();
                const savedPw = getSavedPassword().trim();

                if (!list.length) {
                    setState({ running: false, stepDone: 'Add Email/Num!' });
                    return;
                }
                if (savedPw.length < 6) {
                    setState({ running: false, stepDone: 'Set PW (6+)!' });
                    return;
                }

                const host = location.hostname;
                const path = location.pathname;
                const isMidFlow = host.includes('accountscenter.meta.com') ||
                                  (host.includes('auth.meta.com') && Boolean(findVisiblePasswordInput()));

                if (isMidFlow) {
                    const activeIdx = getCurrentAccountIndex();
                    const activeAcc = list[activeIdx] || cur.currentAccount || list[0];
                    setState({
                        running: true,
                        pendingBusinessClear: false,
                        twoFactorOpenAttempts: 0,
                        twoFactorOpeningStartedAt: 0,
                        currentAccount: activeAcc,
                        museBusinessPhase: true,
                        stepDone: 'Resuming...'
                    });
                    return;
                }

                let startIdx = getCurrentAccountIndex();
                if (startIdx >= list.length || cur.stepDone.startsWith('All Done')) {
                    startIdx = 0;
                    saveBatchAccounts([]);
                }
                setCurrentAccountIndex(startIdx);
                const firstAccount = list[startIdx];

                setSavedBdPhone('');
                setSavedTotpSecret('');
                setState(Object.assign(getDefaultState(), {
                    running: true,
                    museBusinessPhase: true,
                    pendingBusinessClear: false,
                    currentAccount: firstAccount,
                    stepDone: `Start ${'$'}{startIdx + 1}/${'$'}{list.length}...`
                }));

                if (window.NativeBridge && typeof window.NativeBridge.clearAllDataAndLoad === 'function') {
                    isClearingData = true;
                    window.NativeBridge.clearAllDataAndLoad(MUSE_BUSINESS_URL);
                } else {
                    window.location.href = MUSE_BUSINESS_URL;
                }
            }
        });

        statusText = document.createElement('span');
        Object.assign(statusText.style, {
            fontSize: '11px',
            color: '#93c5fd',
            fontWeight: '500',
            whiteSpace: 'nowrap',
            overflow: 'hidden',
            textOverflow: 'ellipsis'
        });

        listInput = document.createElement('textarea');
        listInput.placeholder = 'Number / Email (1 per line)...';
        listInput.value = getSavedAccountListRaw();
        listInput.rows = 3;
        Object.assign(listInput.style, {
            width: '100%',
            boxSizing: 'border-box',
            padding: '5px 8px',
            borderRadius: '7px',
            border: '1px solid rgba(255,255,255,0.22)',
            background: 'rgba(255,255,255,0.1)',
            color: '#fff',
            fontSize: '11px',
            lineHeight: '1.35',
            outline: 'none',
            resize: 'vertical',
            userSelect: 'text',
            touchAction: 'auto'
        });

        listInput.addEventListener('input', (e) => {
            e.stopPropagation();
            setSavedAccountListRaw(listInput.value);
            const curIdx = getCurrentAccountIndex();
            const arr = getAccountListArray();
            if (curIdx >= arr.length) {
                setCurrentAccountIndex(0);
            }
        });
        listInput.addEventListener('click', (e) => e.stopPropagation());
        listInput.addEventListener('touchstart', (e) => e.stopPropagation(), { passive: true });

        pwInput = document.createElement('input');
        pwInput.type = 'text';
        pwInput.placeholder = 'Set Password...';
        pwInput.value = getSavedPassword();
        Object.assign(pwInput.style, {
            width: '100%',
            boxSizing: 'border-box',
            padding: '5px 8px',
            borderRadius: '7px',
            border: '1px solid rgba(255,255,255,0.22)',
            background: 'rgba(255,255,255,0.1)',
            color: '#fff',
            fontSize: '11px',
            outline: 'none',
            userSelect: 'text',
            touchAction: 'auto'
        });

        pwInput.addEventListener('input', (e) => {
            e.stopPropagation();
            setSavedPassword(pwInput.value);
        });
        pwInput.addEventListener('click', (e) => e.stopPropagation());
        pwInput.addEventListener('touchstart', (e) => e.stopPropagation(), { passive: true });

        batchBox = document.createElement('div');
        Object.assign(batchBox.style, {
            display: 'none',
            flexDirection: 'column',
            gap: '5px',
            fontSize: '11px',
            color: '#e5e7eb',
            background: 'rgba(34, 197, 94, 0.14)',
            border: '1px solid rgba(34, 197, 94, 0.38)',
            borderRadius: '8px',
            padding: '6px 8px'
        });

        totalCountLine = document.createElement('div');
        Object.assign(totalCountLine.style, {
            color: '#86efac',
            fontWeight: '700',
            fontSize: '11.5px',
            textAlign: 'center'
        });

        copyBatchBtn = document.createElement('button');
        copyBatchBtn.textContent = '📋 Copy All';
        Object.assign(copyBatchBtn.style, {
            border: 'none',
            borderRadius: '6px',
            padding: '6px 8px',
            background: '#16a34a',
            color: '#fff',
            fontWeight: '700',
            fontSize: '11px',
            cursor: 'pointer',
            width: '100%'
        });

        copyBatchBtn.addEventListener('click', (e) => {
            e.stopPropagation();
            const list = getBatchAccounts();
            if (!list.length) return;

            const sheetPayload = list
                .map((acc) => `${'$'}{acc.number}\t${'$'}{acc.password}\t${'$'}{acc.secretKey}`)
                .join('\n');

            if (copyTextReliable(sheetPayload)) {
                copyBatchBtn.textContent = `✅ Copied (${'$'}{list.length})!`;
                copyBatchBtn.style.background = '#0284c7';
                setTimeout(() => {
                    if (copyBatchBtn) {
                        const latestCount = getBatchAccounts().length;
                        copyBatchBtn.textContent = `📋 Copy All (${'$'}{latestCount})`;
                        copyBatchBtn.style.background = '#16a34a';
                    }
                }, 1500);
            }
        });
        copyBatchBtn.addEventListener('touchstart', (e) => e.stopPropagation(), { passive: true });

        batchBox.appendChild(totalCountLine);
        batchBox.appendChild(copyBatchBtn);

        topRow.appendChild(toggleBtn);
        topRow.appendChild(statusText);
        panel.appendChild(topRow);
        panel.appendChild(listInput);
        panel.appendChild(pwInput);
        panel.appendChild(batchBox);
        mountTarget.appendChild(panel);

        let dragging = false, startX = 0, startY = 0, origRight = 14, origBottom = 135;
        panel.addEventListener('touchstart', (e) => {
            if (e.target === toggleBtn || e.target === pwInput || e.target === listInput || e.target === copyBatchBtn) return;
            dragging = true;
            startX = e.touches[0].clientX;
            startY = e.touches[0].clientY;
            origRight = parseInt(savedRight, 10) || 14;
            origBottom = parseInt(savedBottom, 10) || 135;
        }, { passive: true });

        panel.addEventListener('touchmove', (e) => {
            if (!dragging) return;
            const dx = startX - e.touches[0].clientX;
            const dy = startY - e.touches[0].clientY;
            savedRight = Math.max(6, origRight + dx) + 'px';
            savedBottom = Math.max(6, origBottom + dy) + 'px';
            panel.style.setProperty('right', savedRight, 'important');
            panel.style.setProperty('bottom', savedBottom, 'important');
        }, { passive: true });

        panel.addEventListener('touchend', () => { dragging = false; });

        updateUI();
    }

    function updateUI() {
        const box = document.getElementById('meta-auto-float-box') || panel;
        if (!box) return;
        const btn = toggleBtn || box.querySelector('button');
        const stSpan = statusText || box.querySelector('span');
        const inp = pwInput || box.querySelector('input');
        const txtArea = listInput || box.querySelector('textarea');
        if (!btn || !stSpan) return;

        const st = getState();
        const batchList = getBatchAccounts();
        const totalDone = batchList.length;
        const accList = getAccountListArray();
        const accIdx = getCurrentAccountIndex();

        if (st.running) {
            btn.textContent = '⏹ Stop';
            btn.style.background = '#ef4444';
            const stepLabel = st.stepDone ? st.stepDone : 'Running...';
            const progressPrefix = accList.length > 0 ? `[${'$'}{Math.min(accIdx + 1, accList.length)}/${'$'}{accList.length}] ` : '';
            stSpan.textContent = progressPrefix + stepLabel;

            if (batchBox) {
                batchBox.style.display = 'none';
            }
        } else {
            btn.textContent = '▶ Start';
            btn.style.background = '#2563eb';
            stSpan.textContent = st.stepDone ? st.stepDone : 'Ready';

            if (batchBox && totalCountLine && copyBatchBtn) {
                if (totalDone > 0) {
                    batchBox.style.display = 'flex';
                    totalCountLine.textContent = `Total Created: ${'$'}{totalDone}`;
                    if (!copyBatchBtn.textContent.startsWith('✅')) {
                        copyBatchBtn.textContent = `📋 Copy All (${'$'}{totalDone})`;
                    }
                } else {
                    batchBox.style.display = 'none';
                }
            }
        }

        if (inp && document.activeElement !== inp) {
            const saved = getSavedPassword();
            if (inp.value !== saved) {
                inp.value = saved;
            }
        }

        if (txtArea && document.activeElement !== txtArea) {
            const savedRaw = getSavedAccountListRaw();
            if (txtArea.value !== savedRaw) {
                txtArea.value = savedRaw;
            }
        }
    }

    function runAutomation() {
        createFloatingUI();
        const st = getState();
        if (!st.running || st.pendingBusinessClear || isClearingData) return;

        const host = location.hostname;
        const path = location.pathname;
        const body = document.body;
        const bodyText = body ? (body.innerText || '') : '';
        const bodyLower = bodyText.toLowerCase();

        // পেজ সম্পূর্ণ লোড না হলে জরুরি এরর/কার্ড/ক্যাপচা/2FA স্টাক ছাড়া ধৈর্য ধরে অপেক্ষা করা
        if (!isPageContentReady()) {
            if (bodyText.trim().length >= 15) {
                if (bodyLower.includes('access denied') || bodyLower.includes('not allowed to access this page')) {
                    startNextAccountWithCleanup(false);
                    return;
                }
                if (hasCardVerificationBlock(bodyLower)) {
                    startNextAccountWithCleanup(false);
                    return;
                }
                if (hasCodeEntryCaptcha(bodyLower)) {
                    if (st.stepDone !== 'Human Check (Wait)') {
                        setState({ stepDone: 'Human Check (Wait)' });
                    }
                    return;
                }
                if (host.includes('accountscenter.meta.com') && (
                    bodyLower.includes("this page isn't available") ||
                    bodyLower.includes("page isn't available") ||
                    bodyLower.includes("can't make this change at the moment")
                )) {
                    startNextAccountWithCleanup(false);
                    return;
                }
            }

            if (host.includes('accountscenter.meta.com') && Number(st.twoFactorOpenAttempts || 0) > 0) {
                const now = Date.now();
                const startedAt = Number(st.twoFactorOpeningStartedAt || scriptBootAt);
                const stuckElapsed = Math.max(now - startedAt, now - scriptBootAt);
                const attempts = Number(st.twoFactorOpenAttempts || 1);
                if (stuckElapsed >= TWO_FA_MAX_STUCK_MS) {
                    if (attempts < MAX_TWO_FA_OPEN_ATTEMPTS) {
                        const nextAttempt = attempts + 1;
                        lastRedirectAt = 0;
                        navigateToUrl(TWO_FACTOR_URL, `Retry 2FA (${'$'}{nextAttempt}/${'$'}{MAX_TWO_FA_OPEN_ATTEMPTS})...`, {
                            twoFactorOpenAttempts: nextAttempt,
                            twoFactorOpeningStartedAt: now
                        }, TWO_FA_OPEN_TIMEOUT_MS);
                    } else {
                        startNextAccountWithCleanup(false);
                    }
                } else {
                    const loadLabel = `Loading 2FA (${'$'}{attempts}/${'$'}{MAX_TWO_FA_OPEN_ATTEMPTS})...`;
                    if (st.stepDone !== loadLabel) {
                        setState({ stepDone: loadLabel });
                    }
                }
            }
            return;
        }

        // ১) যেকোনো পেজে "Allow all cookies" বাটন আসলে অটোমেটিক ক্লিক
        const allowCookiesBtn = findClickableByText('allow all cookies');
        if (allowCookiesBtn) {
            const now = Date.now();
            if (now - lastClickAt > 1200) {
                if (smartClick(allowCookiesBtn)) {
                    lastClickAt = now;
                    setState({ stepDone: 'Allowed Cookies' });
                }
            }
            return;
        }

        // ২) "Save your login info?" পপআপ আসলে অটোমেটিক "Not now"-তে ক্লিক
        if (bodyLower.includes('save your login info') || bodyLower.includes("we'll save the login info")) {
            const notNowBtn = findClickableByText('not now');
            if (notNowBtn) {
                const now = Date.now();
                if (now - lastClickAt > 1200) {
                    if (smartClick(notNowBtn)) {
                        lastClickAt = now;
                        setState({ stepDone: 'Clicked Not Now' });
                    }
                }
                return;
            }
        }

        // ৩) "Access Denied" আসলে অটোমেটিক ডাটা ক্লিয়ার করে পরবর্তী একাউন্টে যাওয়া
        if (
            bodyLower.includes('access denied') ||
            bodyLower.includes('not allowed to access this page')
        ) {
            startNextAccountWithCleanup(false);
            return;
        }

        // ৪) "Confirm that it's you with a card" / "Add card" আসলে সাথে সাথে ডাটা ক্লিয়ার করে পরবর্তী একাউন্ট
        if (hasCardVerificationBlock(bodyLower)) {
            startNextAccountWithCleanup(false);
            return;
        }

        const isMuseOtpScreenNow = bodyText.includes('Enter your code to sign up') ||
                                   bodyText.includes('Enter your code') ||
                                   bodyText.includes('6-digit code');
        const visiblePasswordNow = findVisiblePasswordInput();
        const visibleTextInputsNow = getAllVisibleTextInputs();
        const continueBtnNow = findClickableByText('continue') || findClickableByText('next') || findClickableByText('log in');
        const loginEmailInputNow = findLoginEmailInput(visibleTextInputsNow);
        const isMuseLoginInputNow = host.includes('muse.ai') && !isMuseOtpScreenNow && !visiblePasswordNow && Boolean(loginEmailInputNow);
        const isCheckEmailsLoginNow = bodyLower.includes('enter password instead');
        const isSavedAccountNow = !loginEmailInputNow && !visiblePasswordNow && !isMuseOtpScreenNow && (
            bodyLower.includes('use another profile') ||
            bodyLower.includes('use another account')
        );
        const bodyNormNow = normalizeQuotes(bodyLower);
        const isCheckpointUrlNow = path.toLowerCase().includes('/checkpoint');
        const isHumanCheckpointPage = !host.includes('accountscenter.meta.com') && (
                                      isHumanTextPresent(bodyNormNow) ||
                                      bodyNormNow.includes("can't read this text") ||
                                      bodyNormNow.includes('hear this code') ||
                                      bodyNormNow.includes('get a new code'));
        const isSelfiePageNow = bodyLower.includes('upload a verification selfie');

        // ৫) কোড বসানোর ক্যাপচা / Human সমস্যা আসলে ডাটা ক্লিয়ার করবে না — ভুল ইমেইল থাকলে ক্লিয়ার করে Lens এর জন্য অপেক্ষা করবে
        if (hasCodeEntryCaptcha(bodyLower, visibleTextInputsNow)) {
            resetTwoFactorAttemptsIfActive(st);
            const capInp = hasCaptchaCodeInput(visibleTextInputsNow);
            if (capInp && capInp.value && capInp.value.includes('@')) {
                fillReactInput(capInp, '');
            }
            if (st.stepDone !== 'Human Check (Wait)') {
                setState({ stepDone: 'Human Check (Wait)' });
            }
            return;
        }

        // "Confirm that you're human to use your account" -> সরাসরি Continue বাটনে ক্লিক (WebView-এ কোনো Proxy নেই)
        const isHumanAccountContinuePage = isHumanCheckpointPage &&
            !hasCaptchaCodeInput(visibleTextInputsNow) && (
            bodyNormNow.includes("human to use your account") ||
            bodyNormNow.includes("use your account")
        );
        if (isHumanAccountContinuePage) {
            resetTwoFactorAttemptsIfActive(st);
            const continueBtn = findClickableByText('continue');
            if (continueBtn && !isElementDisabled(continueBtn)) {
                const now = Date.now();
                if (now - lastClickAt > 1500) {
                    if (smartClick(continueBtn)) {
                        lastClickAt = now;
                        setState({ stepDone: 'Human Continue' });
                    }
                }
            }
            return;
        }

        // reCAPTCHA পেজ -> ক্যাপচা সম্পূর্ণ হলে ১ বার Continue বাটনে ক্লিক
        const isRecaptchaPage = isHumanCheckpointPage && (
            bodyLower.includes('recaptcha') ||
            Boolean(document.querySelector('iframe[src*="recaptcha"], textarea[name="g-recaptcha-response"], input[name="g-recaptcha-response"]'))
        );
        if (isRecaptchaPage) {
            resetTwoFactorAttemptsIfActive(st);
            const continueBtn = findClickableByText('continue');
            const solved = isRecaptchaSolved() || Boolean(continueBtn && !isElementDisabled(continueBtn));
            if (solved && continueBtn && !isElementDisabled(continueBtn) && !recaptchaContinueClickedOnPage) {
                const now = Date.now();
                if (now - lastClickAt > 1200) {
                    if (smartClick(continueBtn)) {
                        lastClickAt = now;
                        recaptchaContinueClickedOnPage = true;
                        setState({ stepDone: 'Captcha Continue' });
                    }
                }
            } else if (st.stepDone !== 'Human Check' && st.stepDone !== 'Captcha Continue') {
                setState({ stepDone: 'Human Check' });
            }
            return;
        }

        // সাধারণ "Confirm that you're human" পেজ -> ২বার রিলোড করে অপেক্ষা করবে
        if (isHumanCheckpointPage) {
            resetTwoFactorAttemptsIfActive(st);
            const refreshCount = Number(st.refreshCount || 0);
            if (!st.clickedFinalLogin && refreshCount < 2) {
                if (Date.now() - pageReadyAt >= (refreshCount === 1 ? SECOND_REFRESH_WAIT_MS : 1000)) {
                    triggerNextRefresh(refreshCount + 1);
                }
            } else if (st.stepDone !== 'Human Check') {
                setState({ stepDone: 'Human Check' });
            }
            return;
        }

        // ৬) "Join the waitlist", "Confirm your age", অথবা "Meta Quest" পেজ আসলে 2FA লিংক ওপেন ও ৩ বার রিট্রাই
        const isMetaQuestAccountPage = !host.includes('meta.ai') &&
                                       !host.includes('accountscenter.meta.com') &&
                                       (bodyLower.includes('password, security, personal details') ||
                                        bodyLower.includes('cross-profile experiences'));
        const isMuseWaitlistOrAgePage = !host.includes('accountscenter.meta.com') && (
            bodyLower.includes('join the waitlist for muse') ||
            bodyLower.includes("isn't available in your country") ||
            bodyLower.includes('confirm your age') ||
            bodyLower.includes('choose a secure way to confirm your age') ||
            isMetaQuestAccountPage
        );
        if (isMuseWaitlistOrAgePage) {
            handleTwoFactorNavigation(`Opening 2FA (1/${'$'}{MAX_TWO_FA_OPEN_ATTEMPTS})...`);
            return;
        }

        // ৭) accountscenter.meta.com পেজসমূহ
        if (host.includes('accountscenter.meta.com')) {
            const has2faError = bodyLower.includes("this page isn't available") ||
                                bodyLower.includes("page isn't available") ||
                                bodyLower.includes("can't make this change at the moment");
            if (has2faError) {
                startNextAccountWithCleanup(false);
                return;
            }

            if (isLoadingSpinnerVisible()) {
                const now = Date.now();
                const startedAt = Number(st.twoFactorOpeningStartedAt || scriptBootAt);
                const attempts = Number(st.twoFactorOpenAttempts || 1);
                if (Number(st.twoFactorOpenAttempts || 0) > 0 && now - startedAt >= TWO_FA_MAX_STUCK_MS) {
                    if (attempts < MAX_TWO_FA_OPEN_ATTEMPTS) {
                        const nextAttempt = attempts + 1;
                        lastRedirectAt = 0;
                        navigateToUrl(TWO_FACTOR_URL, `Retry 2FA (${'$'}{nextAttempt}/${'$'}{MAX_TWO_FA_OPEN_ATTEMPTS})...`, {
                            twoFactorOpenAttempts: nextAttempt,
                            twoFactorOpeningStartedAt: now
                        }, TWO_FA_OPEN_TIMEOUT_MS);
                    } else {
                        startNextAccountWithCleanup(false);
                    }
                    return;
                }
                if (!st.stepDone.startsWith('Loading')) {
                    setState({ stepDone: 'Loading 2FA...' });
                }
                return;
            }

            const visibleInputs = visibleTextInputsNow;

            const bodyNormAc = normalizeQuotes(bodyLower);
            const hasAnyEmailOnPage = Boolean(findEmailLeafOnContactInfo(st.currentAccount));
            const emailDeletedText = bodyNormAc.includes('email address deleted') ||
                                     bodyNormAc.includes('email deleted') ||
                                     bodyNormAc.includes('you have deleted your email') ||
                                     bodyNormAc.includes("you've deleted your email");
            const returnedHomeAfterDelete = st.thirdRoundDeleteEmail &&
                                            (st.deleteConfirmClicked || st.deletePwSubmitted) &&
                                            (path === '/' || bodyNormAc.includes('manage your settings across your profiles')) &&
                                            !bodyNormAc.includes('delete email');
            const emailGoneFromContactPoints = st.thirdRoundDeleteEmail &&
                                               (st.deleteConfirmClicked || st.deletePwSubmitted) &&
                                               (Date.now() - lastClickAt > 2800) &&
                                               path.includes('contact_points') &&
                                               !visiblePasswordNow &&
                                               !hasAnyEmailOnPage;
            if (emailDeletedText || returnedHomeAfterDelete || emailGoneFromContactPoints) {
                startNextAccountWithCleanup(true);
                return;
            }

            if (st.thirdRoundDeleteEmail) {
                resetTwoFactorAttemptsIfActive(st);
                const pwField = visiblePasswordNow;
                if (pwField) {
                    const savedPw = getSavedPassword().trim();
                    if (savedPw.length < 6) {
                        if (st.stepDone !== 'Set PW (6+)!') {
                            setState({ stepDone: 'Set PW (6+)!' });
                        }
                        return;
                    }

                    if (pwField.value !== savedPw) {
                        if (fillReactInput(pwField, savedPw)) {
                            pwField.blur();
                            readyAt = Date.now();
                            setState({ stepDone: 'Filled Del PW' });
                        }
                        return;
                    }

                    const now = Date.now();
                    if (readyAt === 0) {
                        readyAt = now;
                        return;
                    }
                    if (now - readyAt < 550) {
                        return;
                    }

                    const continueBtn = findClickableByTextAny(['continue', 'next', 'submit', 'confirm', 'delete']);
                    if (continueBtn && (!st.deletePwSubmitted || now - lastClickAt > 2000)) {
                        const okClk = st.deletePwSubmitted ? nativeTapElement(continueBtn) : smartClick(continueBtn);
                        if (okClk) {
                            lastClickAt = now;
                            setState({
                                deletePwSubmitted: true,
                                stepDone: 'Clicked Del PW Next'
                            });
                        }
                    }
                    return;
                }

                const isDeleteConfirmModal = bodyNormAc.includes('delete email address?') ||
                                             bodyNormAc.includes('delete email?') ||
                                             bodyNormAc.includes('remove email?') ||
                                             bodyNormAc.includes('are you sure you want to delete') ||
                                             bodyNormAc.includes("you won't be able to use this email");
                if (isDeleteConfirmModal) {
                    const now = Date.now();
                    const deleteBtn = findClickableByTextAny(['delete', 'confirm', 'remove', 'yes, delete']);
                    if (deleteBtn && (!st.deleteConfirmClicked || now - lastClickAt > 1800)) {
                        const okClk = st.deleteConfirmClicked ? nativeTapElement(deleteBtn) : smartClick(deleteBtn);
                        if (okClk) {
                            lastClickAt = now;
                            readyAt = now;
                            setState({
                                deleteConfirmClicked: true,
                                stepDone: 'Clicked Confirm Del'
                            });
                        }
                    }
                    return;
                }

                const delEmailOpt = findClickableByTextAny(['delete email address', 'delete email', 'remove email address', 'remove email']);
                if (delEmailOpt) {
                    const now = Date.now();
                    if (!st.deleteEmailMenuClicked || now - lastClickAt > 1800) {
                        const okClk = st.deleteEmailMenuClicked ? nativeTapElement(delEmailOpt) : smartClick(delEmailOpt);
                        if (okClk) {
                            lastClickAt = now;
                            readyAt = now;
                            setState({
                                deleteEmailMenuClicked: true,
                                stepDone: 'Clicked Delete Email'
                            });
                        }
                    }
                    return;
                }

                const isContactInfoList = path.includes('contact_points') ||
                                          bodyNormAc.includes('add new contact info') ||
                                          bodyNormAc.includes('contact info');
                if (isContactInfoList) {
                    const now = Date.now();
                    if (!st.emailRowClicked || now - lastClickAt > 1800) {
                        if (clickRandomEmailRowOnContactInfo(st.currentAccount)) {
                            lastClickAt = now;
                            readyAt = now;
                            setState({
                                emailRowClicked: true,
                                stepDone: 'Opening Email...'
                            });
                        }
                    }
                    return;
                }
            }

            if (bodyLower.includes('get your code from your authentication app')) {
                resetTwoFactorAttemptsIfActive(st);
                if (st.totpNextClickedAt > 0 && Date.now() - st.totpNextClickedAt < 4500) {
                    return;
                }

                const codeInput = visibleInputs[0] || null;
                const savedSecret = st.totpSecretKey || getSavedTotpSecret();
                if (codeInput && savedSecret) {
                    handleTotpCodeFillAndNext(codeInput, savedSecret);
                } else if (!savedSecret && st.stepDone !== 'Missing 2FA Key!') {
                    setState({ stepDone: 'Missing 2FA Key!' });
                }
                return;
            }

            if (st.totpCodeSubmitted && !st.thirdRoundDeleteEmail) {
                resetTwoFactorAttemptsIfActive(st);
                const now = Date.now();
                if (!st.totpTransitionedAt) {
                    setState({
                        totpTransitionedAt: now,
                        stepDone: '2FA Added! Wait...'
                    });
                    return;
                }
                if (now - st.totpTransitionedAt >= 1200) {
                    navigateToUrl(CONTACT_POINTS_URL, 'Opening Contact Info...', {
                        thirdRoundDeleteEmail: true,
                        emailRowClicked: false,
                        deleteEmailMenuClicked: false,
                        deleteConfirmClicked: false,
                        deletePwSubmitted: false
                    });
                }
                return;
            }

            if (bodyLower.includes('connect device')) {
                resetTwoFactorAttemptsIfActive(st);
                const nameInput = visibleInputs[0] || null;
                const chosenDeviceName = st.deviceNameFilled || generateRandomDeviceName();

                if (nameInput) {
                    if (nameInput.value !== chosenDeviceName) {
                        if (fillReactInput(nameInput, chosenDeviceName)) {
                            nameInput.blur();
                            readyAt = Date.now();
                            setState({
                                deviceNameFilled: chosenDeviceName,
                                stepDone: 'Filled Device Name'
                            });
                        }
                        return;
                    }

                    const now = Date.now();
                    if (readyAt === 0) {
                        readyAt = now;
                        return;
                    }
                    if (now - readyAt < 500) {
                        return;
                    }

                    const nextBtn = findClickableByText('next');
                    if (nextBtn && (!st.deviceNameSubmitted || now - lastClickAt > 1500)) {
                        if (smartClick(nextBtn)) {
                            lastClickAt = now;
                            readyAt = now;
                            setState({
                                deviceNameFilled: chosenDeviceName,
                                deviceNameSubmitted: true,
                                stepDone: 'Clicked Device Next'
                            });
                        }
                    }
                }
                return;
            }

            if (bodyLower.includes('instructions for setup') || bodyLower.includes('scan this barcode/qr code')) {
                resetTwoFactorAttemptsIfActive(st);

                const extractedKey = extractLoadedTotpSecret() || st.totpSecretKey || getSavedTotpSecret();
                if (!extractedKey) {
                    if (st.stepDone !== 'Waiting 2FA Key...') {
                        setState({ stepDone: 'Waiting 2FA Key...' });
                    }
                    return;
                }

                setSavedTotpSecret(extractedKey);
                if (st.totpSecretKey !== extractedKey) {
                    readyAt = Date.now();
                    setState({
                        totpSecretKey: extractedKey,
                        stepDone: 'Key Loaded!'
                    });
                    return;
                }

                const now = Date.now();
                if (now - readyAt < 450) {
                    return;
                }

                const enterCodeBtn = findClickableByText('enter code');
                if (enterCodeBtn && (!st.totpEnterCodeClicked || now - lastClickAt > 1500)) {
                    if (smartClick(enterCodeBtn)) {
                        lastClickAt = now;
                        readyAt = now;
                        setState({
                            totpSecretKey: extractedKey,
                            totpEnterCodeClicked: true,
                            stepDone: 'Clicked Enter Code'
                        });
                    }
                }
                return;
            }

            const isAddMobileModal = bodyLower.includes('add mobile number') &&
                                     visibleInputs.length > 0 &&
                                     !bodyLower.includes('add phone number');
            if (isAddMobileModal && !st.secondTwoFactorRound && !st.thirdRoundDeleteEmail) {
                resetTwoFactorAttemptsIfActive(st);
                const now = Date.now();
                if (st.contactPhoneNextClickedAt > 0 && now - st.contactPhoneNextClickedAt < 4500) {
                    return;
                }

                const phoneInput = visibleInputs[0];
                const samePhone = formatBdPhoneWithCountryCode(st.bdPhone || getSavedBdPhone()) || generateRandomBdPhone();
                setSavedBdPhone(samePhone);

                if (phoneInput.value !== samePhone) {
                    if (fillReactInput(phoneInput, samePhone)) {
                        phoneInput.blur();
                        readyAt = Date.now();
                        setState({
                            bdPhone: samePhone,
                            stepDone: 'Filled Same Phone'
                        });
                    }
                    return;
                }

                if (readyAt === 0) {
                    readyAt = now;
                    return;
                }
                if (now - readyAt < 700) {
                    return;
                }

                const nextBtn = findClickableByText('next');
                if (nextBtn && now - lastClickAt > 1600) {
                    if (smartClick(nextBtn)) {
                        lastClickAt = now;
                        setState({
                            bdPhone: samePhone,
                            contactPhoneNextClickedAt: now,
                            contactPhoneTransitionedAt: 0,
                            stepDone: 'Saving Contact...'
                        });
                    }
                }
                return;
            }

            if (st.contactPhoneNextClickedAt > 0 && !st.secondTwoFactorRound && !st.thirdRoundDeleteEmail) {
                const now = Date.now();
                if (!st.contactPhoneTransitionedAt) {
                    setState({
                        contactPhoneTransitionedAt: now,
                        stepDone: 'Contact Saved! Wait...'
                    });
                    return;
                }
                if (now - st.contactPhoneTransitionedAt >= 1200) {
                    handleTwoFactorNavigation('Opening 2FA App...', {
                        contactPhoneNextClickedAt: 0,
                        contactPhoneTransitionedAt: 0,
                        bdPhoneNextClickedAt: 0,
                        bdPhoneTransitionedAt: 0,
                        secondTwoFactorRound: true,
                        totpSecretKey: '',
                        totpEnterCodeClicked: false,
                        deviceNameFilled: '',
                        deviceNameSubmitted: false,
                        totpCodeSubmitted: false,
                        totpNextClickedAt: 0,
                        totpTransitionedAt: 0
                    }, true);
                }
                return;
            }

            const isContactPointsScreen = path.includes('/youraccount/contact_points') ||
                                          bodyLower.includes('add new contact info');
            if (isContactPointsScreen && !st.secondTwoFactorRound && !st.thirdRoundDeleteEmail) {
                resetTwoFactorAttemptsIfActive(st);
                if (st.bdPhoneNextClickedAt > 0) {
                    setState({ bdPhoneNextClickedAt: 0, bdPhoneTransitionedAt: 0 });
                    return;
                }

                const now = Date.now();
                const addMobileOpt = findClickableByText('add mobile number');
                if (addMobileOpt) {
                    if (st.stepDone !== 'Clicked Add Mobile' || now - lastClickAt > 1400) {
                        if (smartClick(addMobileOpt)) {
                            lastClickAt = now;
                            readyAt = now;
                            setState({ stepDone: 'Clicked Add Mobile' });
                        }
                    }
                    return;
                }

                const addNewContactBtn = findClickableByText('add new contact info');
                if (addNewContactBtn) {
                    if (st.stepDone !== 'Clicked Add Contact' || now - lastClickAt > 1500) {
                        if (smartClick(addNewContactBtn)) {
                            lastClickAt = now;
                            readyAt = now;
                            setState({ stepDone: 'Clicked Add Contact' });
                        }
                    }
                    return;
                }

                if (st.stepDone !== 'Contact Points Ready') {
                    setState({ stepDone: 'Contact Points Ready' });
                }
                return;
            }

            const getStartedBtn = findClickableByText('get started');
            if (getStartedBtn && (bodyLower.includes('set up extra protection') || bodyLower.includes('extra login step'))) {
                resetTwoFactorAttemptsIfActive(st);
                const now = Date.now();
                if (now - lastClickAt > 1500) {
                    const okClk = (st.stepDone === 'Clicked Get started')
                        ? nativeTapElement(getStartedBtn)
                        : smartClick(getStartedBtn);
                    if (okClk) {
                        lastClickAt = now;
                        readyAt = now;
                        setState({ stepDone: 'Clicked Get started' });
                    }
                }
                return;
            }

            if (bodyLower.includes('sms or whatsapp') && bodyLower.includes('authentication app')) {
                resetTwoFactorAttemptsIfActive(st);
                const now = Date.now();

                if (st.secondTwoFactorRound) {
                    const continueBtn = findClickableByText('continue');
                    if (continueBtn && now - lastClickAt > 1500) {
                        if (smartClick(continueBtn)) {
                            lastClickAt = now;
                            readyAt = now;
                            setState({ stepDone: 'Clicked Auth Continue' });
                        }
                    }
                    return;
                }

                const alreadyChecked = isSmsOrWhatsappChecked() || st.smsOptionSelected;
                if (!alreadyChecked) {
                    if (now - lastClickAt > 1200) {
                        if (selectSmsOrWhatsappOption()) {
                            lastClickAt = now;
                            readyAt = now;
                            setState({
                                smsOptionSelected: true,
                                stepDone: 'Selected SMS/WA'
                            });
                        }
                    }
                    return;
                }

                if (now - readyAt < 500) {
                    return;
                }

                const continueBtn = findClickableByText('continue');
                if (continueBtn && now - lastClickAt > 1500) {
                    if (smartClick(continueBtn)) {
                        lastClickAt = now;
                        readyAt = now;
                        setState({ stepDone: 'Clicked 2FA Continue' });
                    }
                }
                return;
            }

            if (bodyLower.includes('add phone number') && !st.secondTwoFactorRound && !st.thirdRoundDeleteEmail) {
                resetTwoFactorAttemptsIfActive(st);
                const now = Date.now();
                const phoneInput = visibleInputs[0] || null;

                if (st.bdPhoneNextClickedAt > 0) {
                    const phoneFailed = hasPhoneInputError(bodyLower) || (now - st.bdPhoneNextClickedAt >= 4500);
                    if (phoneFailed) {
                        const replacementPhone = generateRandomBdPhone(st.bdPhone);
                        setSavedBdPhone(replacementPhone);
                        readyAt = now;
                        setState({
                            bdPhone: replacementPhone,
                            bdPhoneNextClickedAt: 0,
                            bdPhoneTransitionedAt: 0,
                            stepDone: 'Replaced Bad Phone'
                        });
                        return;
                    }
                    return;
                }

                const chosenPhone = formatBdPhoneWithCountryCode(st.bdPhone || getSavedBdPhone()) || generateRandomBdPhone();
                setSavedBdPhone(chosenPhone);

                if (phoneInput) {
                    if (phoneInput.value !== chosenPhone) {
                        if (fillReactInput(phoneInput, chosenPhone)) {
                            phoneInput.blur();
                            readyAt = Date.now();
                            setState({
                                bdPhone: chosenPhone,
                                stepDone: 'Filled BD Phone'
                            });
                        }
                        return;
                    }

                    if (readyAt === 0) {
                        readyAt = now;
                        return;
                    }
                    if (now - readyAt < 700) {
                        return;
                    }

                    const nextBtn = findClickableByText('next');
                    if (nextBtn && now - lastClickAt > 1600) {
                        if (smartClick(nextBtn)) {
                            lastClickAt = now;
                            setState({
                                bdPhone: chosenPhone,
                                bdPhoneNextClickedAt: now,
                                bdPhoneTransitionedAt: 0,
                                stepDone: 'Adding 2FA Phone...'
                            });
                        }
                    }
                }
                return;
            }

            if (st.bdPhoneNextClickedAt > 0 && !st.secondTwoFactorRound && !st.thirdRoundDeleteEmail) {
                const now = Date.now();
                if (!st.bdPhoneTransitionedAt) {
                    setState({
                        bdPhoneTransitionedAt: now,
                        stepDone: 'Phone Added! Wait...'
                    });
                    return;
                }
                if (now - st.bdPhoneTransitionedAt >= 1200) {
                    navigateToUrl(CONTACT_POINTS_URL, 'Opening Contact Points...', {
                        bdPhoneNextClickedAt: 0,
                        bdPhoneTransitionedAt: 0
                    });
                }
                return;
            }

            const now = Date.now();
            const attempts = Number(st.twoFactorOpenAttempts || 0);
            if (attempts === 0) {
                setState({
                    twoFactorOpenAttempts: 1,
                    twoFactorOpeningStartedAt: now,
                    stepDone: `Loading 2FA (1/${'$'}{MAX_TWO_FA_OPEN_ATTEMPTS})...`
                });
                return;
            }

            const openStartedAt = Number(st.twoFactorOpeningStartedAt || pageReadyAt || now);
            if (now - openStartedAt >= TWO_FA_OPEN_TIMEOUT_MS) {
                if (attempts < MAX_TWO_FA_OPEN_ATTEMPTS) {
                    const nextAttempt = attempts + 1;
                    lastRedirectAt = 0;
                    navigateToUrl(TWO_FACTOR_URL, `Retry 2FA (${'$'}{nextAttempt}/${'$'}{MAX_TWO_FA_OPEN_ATTEMPTS})...`, {
                        twoFactorOpenAttempts: nextAttempt,
                        twoFactorOpeningStartedAt: now
                    }, TWO_FA_OPEN_TIMEOUT_MS);
                } else {
                    startNextAccountWithCleanup(false);
                }
                return;
            }

            const readyLabel = attempts > 1
                ? `Loading 2FA (${'$'}{attempts}/${'$'}{MAX_TWO_FA_OPEN_ATTEMPTS})...`
                : `Loading 2FA (1/${'$'}{MAX_TWO_FA_OPEN_ATTEMPTS})...`;
            if (st.stepDone !== readyLabel) {
                setState({ stepDone: readyLabel });
            }
            return;
        }

        // ৮) "Upload a verification selfie" পেজ -> অটো র‍্যান্ডম ছবি আপলোড (photo/photo1/photo2) ও "Continue" ক্লিক
        if (isSelfiePageNow) {
            resetTwoFactorAttemptsIfActive(st);
            const now = Date.now();
            const fileInput = findFileInputDeep();
            const continueBtn = findClickableByText('continue');
            const hasSelectedFile = Boolean(fileInput && fileInput.files && fileInput.files.length > 0);
            const isContinueEnabled = Boolean(continueBtn && !isElementDisabled(continueBtn));

            if (isContinueEnabled) {
                if (readyAt === 0) {
                    readyAt = now;
                    return;
                }
                if (now - readyAt >= 700 && continueBtn && now - lastClickAt > 1600) {
                    if (smartClick(continueBtn)) {
                        lastClickAt = now;
                        setState({ stepDone: 'Selfie Continue' });
                    }
                }
                return;
            }

            // If file already injected, wait up to 3.5s for preview & Continue to enable; otherwise retry tap/upload
            if (hasSelectedFile && st.selfieUploadClicked && (now - (st.selfieUploadClickedAt || 0) < 3500)) {
                return;
            }

            if (!st.selfieUploadClicked || now - (st.selfieUploadClickedAt || 0) > 4000) {
                if (now - lastClickAt > 1200) {
                    const resMode = triggerSelfieUploadImageClick();
                    if (resMode) {
                        lastClickAt = now;
                        readyAt = 0;
                        setState({
                            selfieUploadClicked: true,
                            selfieUploadClickedAt: now,
                            stepDone: resMode === 'injected' ? 'Auto Selfie Injected' : 'Auto Selfie Upload...'
                        });
                    }
                }
            }
            return;
        }

        // ৯) সেভ করা প্রোফাইল কার্ড পেজ -> ">" ক্লিক করার আগে ১বার Reload হবে
        if (isSavedAccountNow) {
            resetTwoFactorAttemptsIfActive(st);
            if (Date.now() - pageReadyAt < POST_REFRESH_SETTLE_MS) {
                return;
            }

            if (!st.savedProfileReloaded) {
                if (!isReloadingPage) {
                    isReloadingPage = true;
                    setState({
                        savedProfileReloaded: true,
                        clickedSavedAccount: false,
                        stepDone: 'Reloading Profile...'
                    });
                    setTimeout(() => {
                        window.location.reload();
                    }, 400);
                }
                return;
            }

            const now = Date.now();
            if (!st.clickedSavedAccount || now - lastClickAt > 1600) {
                if (clickSavedProfileCardArrow()) {
                    lastClickAt = now;
                    setState({
                        clickedSavedAccount: true,
                        stepDone: 'Clicked Profile >'
                    });
                }
            }
            return;
        }

        // ১০) Check your emails পেজে "Enter password instead"
        if (isCheckEmailsLoginNow) {
            resetTwoFactorAttemptsIfActive(st);
            const now = Date.now();
            if (!st.clickedEnterPassword || now - lastClickAt > 1600) {
                const enterPwBtn = findClickableByText('enter password instead');
                if (enterPwBtn && smartClick(enterPwBtn)) {
                    lastClickAt = now;
                    readyAt = now;
                    setState({
                        clickedEnterPassword: true,
                        stepDone: 'Clicked Enter PW'
                    });
                }
            }
            return;
        }

        // ১১) muse.ai ও muse.ai/business লগইন (লিস্ট থেকে Number/Email + Password)
        if (host.includes('muse.ai')) {
            resetTwoFactorAttemptsIfActive(st);

            // ক) Enter your password পেজ -> Password fill -> Next/Continue/Log in
            if (visiblePasswordNow) {
                const savedPw = getSavedPassword().trim();
                if (savedPw.length < 6) {
                    if (st.stepDone !== 'Set PW (6+)!') {
                        setState({ stepDone: 'Set PW (6+)!' });
                    }
                    return;
                }

                if (visiblePasswordNow.value !== savedPw) {
                    if (fillReactInput(visiblePasswordNow, savedPw)) {
                        visiblePasswordNow.blur();
                        readyAt = Date.now();
                        setState({
                            museBusinessPhase: true,
                            stepDone: 'Filled Biz PW'
                        });
                    }
                    return;
                }

                const now = Date.now();
                if (readyAt === 0) {
                    readyAt = now;
                    return;
                }
                if (now - readyAt < 550) {
                    return;
                }

                if (isLoadingSpinnerVisible()) {
                    return;
                }

                const nextBtn = findClickableByText('next') || findClickableByText('continue') || findClickableByText('log in');
                if (nextBtn && !isElementDisabled(nextBtn) && (!st.businessPwSubmitted || now - lastClickAt > 4500)) {
                    if (smartClick(nextBtn)) {
                        lastClickAt = now;
                        setState({
                            museBusinessPhase: true,
                            businessPwSubmitted: true,
                            businessPwSubmittedAt: now,
                            refreshCount: 0,
                            stepDone: 'Biz Login Next...'
                        });
                    }
                }
                return;
            }

            // খ) Enter your code পেজ -> সরাসরি "Use password instead" এ ক্লিক
            if (isMuseOtpScreenNow) {
                const usePwBtn = findClickableByText('use password instead');
                if (usePwBtn) {
                    const now = Date.now();
                    if (!st.businessUsePwClicked || now - lastClickAt > 1600) {
                        if (smartClick(usePwBtn)) {
                            lastClickAt = now;
                            readyAt = now;
                            setState({
                                museBusinessPhase: true,
                                businessUsePwClicked: true,
                                stepDone: 'Clicked Use PW'
                            });
                        }
                    }
                }
                return;
            }

            // গ) Mobile number or email পেজ -> লিস্টের বর্তমান লাইনের Number/Email দিয়ে Continue
            if (isMuseLoginInputNow && loginEmailInputNow) {
                const targetAccount = st.currentAccount || getCurrentAccountFromList();
                if (!targetAccount) {
                    setState({ running: false, stepDone: 'No Account Left!' });
                    return;
                }

                const emailInput = loginEmailInputNow;
                if (emailInput.value.trim() !== targetAccount) {
                    if (fillReactInput(emailInput, targetAccount)) {
                        readyAt = Date.now();
                        setState({
                            currentAccount: targetAccount,
                            museBusinessPhase: true,
                            stepDone: 'Filled Biz Mail'
                        });
                    }
                    return;
                }

                const now = Date.now();
                if (readyAt === 0) {
                    readyAt = now;
                    return;
                }
                if (now - readyAt < 450) {
                    return;
                }

                if (continueBtnNow && !isElementDisabled(continueBtnNow) && (!st.businessEmailSubmitted || now - lastClickAt > 2500)) {
                    if (smartClick(continueBtnNow)) {
                        lastClickAt = now;
                        setState({
                            museBusinessPhase: true,
                            businessEmailSubmitted: true,
                            stepDone: 'Biz Continue'
                        });
                    }
                }
                return;
            }

            // গ২) যদি "Mobile number or email" বক্স ক্লিক করলে ইনপুট এক্টিভ হয় বা "Continue with email" দেখায় -> অটো ক্লিক
            if (!visiblePasswordNow && !isMuseOtpScreenNow && !st.businessPwSubmitted) {
                const emailEntryBtn = findClickableByText('mobile number or email') ||
                                      findClickableByText('continue with email') ||
                                      findClickableByText('log in with email') ||
                                      findClickableByText('log in');
                if (emailEntryBtn && !isElementDisabled(emailEntryBtn)) {
                    const now = Date.now();
                    if (now - lastClickAt > 1800) {
                        if (smartClick(emailEntryBtn)) {
                            lastClickAt = now;
                            setState({ stepDone: 'Opening Login...' });
                        }
                    }
                    return;
                }
            }

            // ঘ) Next ক্লিকের পর লগইন লোডিং অবস্থায় অপেক্ষা
            if (st.businessPwSubmitted && st.stepDone !== 'Biz Logging in...') {
                setState({ stepDone: 'Biz Logging in...' });
            }
            return;
        }

        // ১২) auth.meta.com-এ রিডাইরেক্ট হয়ে ইমেইল/নাম্বার বা পাসওয়ার্ড চাইলে অটো লগইন
        if (host.includes('auth.meta.com')) {
            // হার্ড সেফটি গার্ড: /checkpoints/ বা Human/Captcha পেজে কখনোই ইমেইল ফিল করবে না!
            if (isCheckpointUrlNow || isHumanCheckpointPage || hasCodeEntryCaptcha(bodyLower, visibleTextInputsNow)) {
                if (st.stepDone !== 'Human Check (Wait)') {
                    setState({ stepDone: 'Human Check (Wait)' });
                }
                return;
            }
            resetTwoFactorAttemptsIfActive(st);

            // ইমেইল/নাম্বার ইনপুট পেজ (পাসওয়ার্ড বক্স না থাকলে)
            if (!visiblePasswordNow && loginEmailInputNow && !isMuseOtpScreenNow) {
                const targetAccount = st.currentAccount || getCurrentAccountFromList();
                if (!targetAccount) {
                    setState({ running: false, stepDone: 'No Account Left!' });
                    return;
                }

                if (loginEmailInputNow.value.trim() !== targetAccount) {
                    if (fillReactInput(loginEmailInputNow, targetAccount)) {
                        readyAt = Date.now();
                        setState({
                            currentAccount: targetAccount,
                            stepDone: 'Filled Auth Mail'
                        });
                    }
                    return;
                }

                const now = Date.now();
                if (readyAt === 0) {
                    readyAt = now;
                    return;
                }
                if (now - readyAt < 500) {
                    return;
                }

                const nextBtn = findClickableByText('next') || findClickableByText('continue') || findClickableByText('log in');
                if (nextBtn && !isElementDisabled(nextBtn) && now - lastClickAt > 2000) {
                    if (smartClick(nextBtn)) {
                        lastClickAt = now;
                        setState({
                            businessEmailSubmitted: true,
                            stepDone: 'Auth Email Next'
                        });
                    }
                }
                return;
            }

            // "Continue with email" বাটন থাকলে অটো ক্লিক
            if (!visiblePasswordNow && !loginEmailInputNow && !isMuseOtpScreenNow) {
                const contEmailBtn = findClickableByText('continue with email') || findClickableByText('log in with email');
                if (contEmailBtn && !isElementDisabled(contEmailBtn)) {
                    const now = Date.now();
                    if (now - lastClickAt > 1800) {
                        if (smartClick(contEmailBtn)) {
                            lastClickAt = now;
                            setState({ stepDone: 'Continue Email' });
                        }
                    }
                    return;
                }
            }

            if (visiblePasswordNow) {
                const savedPw = getSavedPassword().trim();
                if (savedPw.length < 6) {
                    if (st.stepDone !== 'Set PW (6+)!') {
                        setState({ stepDone: 'Set PW (6+)!' });
                    }
                    return;
                }

                if (visiblePasswordNow.value !== savedPw) {
                    if (fillReactInput(visiblePasswordNow, savedPw)) {
                        visiblePasswordNow.blur();
                        readyAt = Date.now();
                        setState({ stepDone: 'Filled PW...' });
                    }
                    return;
                }

                const now = Date.now();
                if (readyAt === 0) {
                    readyAt = now;
                    return;
                }
                if (now - readyAt < PW_CONTINUE_DELAY_MS) {
                    return;
                }

                const loginBtn = findClickableByText('log in');
                if (loginBtn) {
                    if (!st.clickedFinalLogin || now - lastClickAt > 1800) {
                        if (smartClick(loginBtn)) {
                            lastClickAt = now;
                            setState({
                                clickedFinalLogin: true,
                                stepDone: 'Clicked Final Login'
                            });
                        }
                    }
                    return;
                }

                const continueBtn = findClickableByText('continue');
                if (continueBtn && (st.stepDone !== 'Clicked PW Continue' || now - lastClickAt > 1800)) {
                    if (smartClick(continueBtn)) {
                        lastClickAt = now;
                        setState({
                            clickedFinalLogin: true,
                            stepDone: 'Clicked PW Continue'
                        });
                    }
                }
            }
            return;
        }

        // ১৩) অন্য কোনো অচেনা ডোমেইনে 2FA নেভিগেশন চলতে থাকলে ১৮ সেকেন্ড পরপর ৩ বার রিট্রাই
        if (Number(st.twoFactorOpenAttempts || 0) > 0) {
            handleTwoFactorNavigation();
        }
    }



    createFloatingUI();
    document.addEventListener('readystatechange', createFloatingUI);
    document.addEventListener('DOMContentLoaded', createFloatingUI);
    window.addEventListener('load', createFloatingUI);
    window.addEventListener('pageshow', () => {
        pageReadyAt = Date.now();
        recaptchaContinueClickedOnPage = false;
        createFloatingUI();
    });
    window.addEventListener('popstate', () => {
        pageReadyAt = Date.now();
        recaptchaContinueClickedOnPage = false;
        createFloatingUI();
    });
    window.addEventListener('hashchange', createFloatingUI);
    document.addEventListener('visibilitychange', () => {
        if (!document.hidden) createFloatingUI();
    });

    setInterval(createFloatingUI, 200);
    setInterval(runAutomation, LOOP_INTERVAL_MS);
})();

        """.trimIndent()
    }
}
/**
 * Per-Tab In-App Google Lens Image Search Assistant for single-tab & scaled multi-tab WebView grids.
 *
 * Features:
 * 1. Exact image-only capture via offscreen white-background <canvas> with CORS PixelCopy fallback
 *    using uniform cssToScreen scale clamped to the tab container's visible window bounds.
 * 2. Auto captcha detection via MutationObserver + per-tab floating "Search Google" pill (auto-opens once per capKey).
 * 3. Per-tab inline Google Lens WebView inside each tab's own FrameLayout (56% / 94% expandable, 360dp virtual width scaling for narrow grids).
 * 4. Subtle translucent tap-to-fill code chip (human-in-the-loop: fills code ONLY on tap, never auto-clicks Continue).
 * 5. Long-press image menu (Open in new tab, Picture Mode, Copy image, Save Image, Search Google, Share...) with MediaStore URIs.
 */
class PerTabGoogleLensHelper(private val activity: Activity) {

    private class TabLensState(
        val webView: WebView,
        val container: FrameLayout
    ) {
        var lastTouchX: Float = -1f
        var lastTouchY: Float = -1f
        var currentCapKey: String = ""
        val autoTriggeredKeys = HashSet<String>()
        val dismissedKeys = HashSet<String>()
        var autoOpenRunnable: Runnable? = null
        var autoFillRunnable: Runnable? = null
        val autoFilledKeys = HashSet<String>()

        var searchPillView: View? = null
        var codeChipView: TextView? = null
        var detectedCode: String = ""

        var lensPanelView: LinearLayout? = null
        var lensBodyHost: FrameLayout? = null
        var lensWebView: WebView? = null
        var lensProgressBar: ProgressBar? = null
        var lensExpanded: Boolean = false
        var lensPageLoaded: Boolean = false
        var lensRetryCount: Int = 0
        var lastUploadedHtml: String = ""
        var layoutListener: View.OnLayoutChangeListener? = null
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val tabs = IdentityHashMap<WebView, TabLensState>()
    private val density: Float
        get() = activity.resources.displayMetrics.density

    private fun dp(v: Int): Int = (v * density).toInt()

    @SuppressLint("ClickableViewAccessibility", "SetJavaScriptEnabled")
    fun attachToTab(webView: WebView, container: FrameLayout) {
        if (tabs.containsKey(webView)) return
        val state = TabLensState(webView, container)
        tabs[webView] = state

        webView.addJavascriptInterface(TabCaptchaBridge(state), "LensBridge")

        webView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN || event.action == MotionEvent.ACTION_MOVE) {
                state.lastTouchX = event.x
                state.lastTouchY = event.y
            }
            false
        }

        webView.setOnLongClickListener {
            handleWebViewLongPress(state)
        }
    }

    fun injectPageHelpers(webView: WebView) {
        try {
            webView.evaluateJavascript(LENS_CAPTURE_HELPER_JS, null)
            webView.evaluateJavascript(LENS_CAPTCHA_WATCHER_JS, null)
        } catch (_: Exception) {}
    }

    fun closeLensForTab(webView: WebView) {
        val state = tabs[webView] ?: return
        uiHandler.post {
            destroyInlineLens(state)
        }
    }

    fun cleanupTab(webView: WebView, keepAttached: Boolean = false) {
        val state = tabs[webView] ?: return
        uiHandler.post {
            state.autoOpenRunnable?.let { uiHandler.removeCallbacks(it) }
            state.autoOpenRunnable = null
            state.autoFillRunnable?.let { uiHandler.removeCallbacks(it) }
            state.autoFillRunnable = null
            state.currentCapKey = ""
            state.detectedCode = ""
            state.autoTriggeredKeys.clear()
            state.autoFilledKeys.clear()
            state.dismissedKeys.clear()
            removeSearchPill(state)
            removeCodeChip(state)
            destroyInlineLens(state)
            if (!keepAttached) {
                tabs.remove(webView)
            }
        }
    }

    fun cleanupAll() {
        val snap = ArrayList(tabs.keys)
        for (wv in snap) {
            cleanupTab(wv, keepAttached = false)
        }
    }

    fun handleBackPressed(): Boolean {
        for (state in tabs.values) {
            if (state.lensPanelView != null) {
                if (state.currentCapKey.isNotEmpty()) {
                    state.dismissedKeys.add(state.currentCapKey)
                }
                destroyInlineLens(state)
                return true
            }
        }
        return false
    }

    // ═══════════════════════════════════════════════════════
    //   1. EXACT IMAGE-ONLY CAPTURE (CANVAS + PIXELCOPY FALLBACK)
    // ═══════════════════════════════════════════════════════
    private fun captureImageFromTab(
        state: TabLensState,
        imgSrcOpt: String? = null,
        touchCssX: Float? = null,
        touchCssY: Float? = null,
        onCaptured: (Bitmap?) -> Unit
    ) {
        val srcArg = if (imgSrcOpt.isNullOrBlank()) "null" else JSONObject.quote(imgSrcOpt)
        val xArg = if (touchCssX != null) touchCssX.toString() else "null"
        val yArg = if (touchCssY != null) touchCssY.toString() else "null"

        val jsCall = "(function(){if(typeof window.__LENS_CAPTURE_TARGET__==='function'){return JSON.stringify(window.__LENS_CAPTURE_TARGET__($srcArg,$xArg,$yArg));}return JSON.stringify({ok:false});})();"

        uiHandler.post {
            try {
                state.webView.evaluateJavascript(jsCall) { rawResult ->
                    val jsonStr = unquoteEvalResult(rawResult)
                    if (jsonStr.isBlank()) {
                        onCaptured(null)
                        return@evaluateJavascript
                    }
                    try {
                        val obj = JSONObject(jsonStr)
                        if (!obj.optBoolean("ok", false)) {
                            onCaptured(null)
                            return@evaluateJavascript
                        }
                        val mode = obj.optString("mode", "")
                        if (mode == "dataUrl") {
                            val dataUrl = obj.optString("dataUrl", "")
                            val b64 = dataUrl.substringAfter("base64,", "")
                            if (b64.isNotBlank()) {
                                val bytes = Base64.decode(b64, Base64.DEFAULT)
                                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                if (bmp != null) {
                                    onCaptured(prepareBitmapForLens(bmp))
                                    return@evaluateJavascript
                                }
                            }
                        }

                        // Fallback: PixelCopy with UNIFORM scale factor clamped to tab container bounds
                        val leftCss = obj.optDouble("left", 0.0).toFloat()
                        val topCss = obj.optDouble("top", 0.0).toFloat()
                        val rightCss = obj.optDouble("right", 0.0).toFloat()
                        val bottomCss = obj.optDouble("bottom", 0.0).toFloat()
                        val vpWidth = obj.optDouble("vpWidth", 0.0).toFloat()
                        val vpOffsetLeft = obj.optDouble("vpOffsetLeft", 0.0).toFloat()
                        val vpOffsetTop = obj.optDouble("vpOffsetTop", 0.0).toFloat()

                        if (rightCss <= leftCss || bottomCss <= topCss || vpWidth <= 1f) {
                            onCaptured(null)
                            return@evaluateJavascript
                        }

                        captureViaPixelCopyUniform(
                            state = state,
                            leftCss = leftCss,
                            topCss = topCss,
                            rightCss = rightCss,
                            bottomCss = bottomCss,
                            vpWidth = vpWidth,
                            vpOffsetLeft = vpOffsetLeft,
                            vpOffsetTop = vpOffsetTop,
                            onDone = onCaptured
                        )
                    } catch (_: Exception) {
                        onCaptured(null)
                    }
                }
            } catch (_: Exception) {
                onCaptured(null)
            }
        }
    }

    private fun captureViaPixelCopyUniform(
        state: TabLensState,
        leftCss: Float,
        topCss: Float,
        rightCss: Float,
        bottomCss: Float,
        vpWidth: Float,
        vpOffsetLeft: Float,
        vpOffsetTop: Float,
        onDone: (Bitmap?) -> Unit
    ) {
        val wv = state.webView
        val parentView = state.container
        if (wv.width <= 0 || wv.height <= 0 || parentView.width <= 0 || parentView.height <= 0) {
            onDone(null)
            return
        }

        val wvLoc = IntArray(2)
        wv.getLocationInWindow(wvLoc)
        val parentLoc = IntArray(2)
        parentView.getLocationInWindow(parentLoc)

        // Strict visible tab container bounds in window coordinates
        val parentRight = parentLoc[0] + (parentView.width * parentView.scaleX).toInt()
        val parentBottom = parentLoc[1] + (parentView.height * parentView.scaleY).toInt()
        val parentRect = Rect(
            parentLoc[0].coerceAtLeast(0),
            parentLoc[1].coerceAtLeast(0),
            parentRight.coerceAtLeast(1),
            parentBottom.coerceAtLeast(1)
        )

        // UNIFORM scale factor in both X and Y
        val cssToScreen = (wv.width * wv.scaleX) / vpWidth

        val rawLeft = (wvLoc[0] + ((leftCss + vpOffsetLeft) * cssToScreen)).toInt()
        val rawTop = (wvLoc[1] + ((topCss + vpOffsetTop) * cssToScreen)).toInt()
        val rawRight = (wvLoc[0] + ((rightCss + vpOffsetLeft) * cssToScreen)).toInt()
        val rawBottom = (wvLoc[1] + ((bottomCss + vpOffsetTop) * cssToScreen)).toInt()

        val clampedLeft = rawLeft.coerceIn(parentRect.left, parentRect.right - 1)
        val clampedTop = rawTop.coerceIn(parentRect.top, parentRect.bottom - 1)
        val clampedRight = rawRight.coerceIn(clampedLeft + 1, parentRect.right)
        val clampedBottom = rawBottom.coerceIn(clampedTop + 1, parentRect.bottom)

        val srcRect = Rect(clampedLeft, clampedTop, clampedRight, clampedBottom)
        if (srcRect.width() < 4 || srcRect.height() < 4) {
            onDone(null)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val outBmp = Bitmap.createBitmap(srcRect.width(), srcRect.height(), Bitmap.Config.ARGB_8888)
                PixelCopy.request(
                    activity.window,
                    srcRect,
                    outBmp,
                    { copyResult ->
                        if (copyResult == PixelCopy.SUCCESS) {
                            onDone(prepareBitmapForLens(outBmp))
                        } else {
                            try { outBmp.recycle() } catch (_: Exception) {}
                            onDone(null)
                        }
                    },
                    uiHandler
                )
                return
            } catch (_: Exception) {}
        }

        // Pre-API 26 fallback
        try {
            val full = Bitmap.createBitmap(wv.width, wv.height, Bitmap.Config.ARGB_8888)
            val c = Canvas(full)
            c.drawColor(Color.WHITE)
            wv.draw(c)
            val relL = (srcRect.left - wvLoc[0]).coerceIn(0, full.width - 1)
            val relT = (srcRect.top - wvLoc[1]).coerceIn(0, full.height - 1)
            val relW = srcRect.width().coerceIn(1, full.width - relL)
            val relH = srcRect.height().coerceIn(1, full.height - relT)
            val cropped = Bitmap.createBitmap(full, relL, relT, relW, relH)
            full.recycle()
            onDone(prepareBitmapForLens(cropped))
        } catch (_: Exception) {
            onDone(null)
        }
    }

    /**
     * Composite onto solid white background, upscale small images cleanly (>= 640px width),
     * and add a ~28px white padding border.
     */
    private fun prepareBitmapForLens(src: Bitmap): Bitmap {
        val targetMinWidth = 640
        val pad = 28

        val scale = if (src.width in 1 until targetMinWidth) {
            targetMinWidth.toFloat() / src.width.toFloat()
        } else {
            1f
        }
        val scaledW = (src.width * scale).toInt().coerceAtLeast(1)
        val scaledH = (src.height * scale).toInt().coerceAtLeast(1)

        val outW = scaledW + pad * 2
        val outH = scaledH + pad * 2
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val dstRect = Rect(pad, pad, pad + scaledW, pad + scaledH)
        canvas.drawBitmap(src, null, dstRect, paint)
        return out
    }

    // ═══════════════════════════════════════════════════════
    //   2. AUTO CAPTCHA DETECTION & PER-TAB "SEARCH GOOGLE" PILL
    // ═══════════════════════════════════════════════════════
    private inner class TabCaptchaBridge(private val state: TabLensState) {
        @JavascriptInterface
        fun onCaptchaImageDetected(capKey: String) {
            if (capKey.isBlank()) return
            uiHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                state.currentCapKey = capKey
                if (state.dismissedKeys.contains(capKey)) return@post

                showSearchPill(state)

                if (!state.autoTriggeredKeys.contains(capKey)) {
                    state.autoTriggeredKeys.add(capKey)
                    state.autoOpenRunnable?.let { uiHandler.removeCallbacks(it) }
                    val r = Runnable {
                        if (activity.isFinishing || activity.isDestroyed) return@Runnable
                        if (state.currentCapKey == capKey && !state.dismissedKeys.contains(capKey)) {
                            openLensForCaptcha(state)
                        }
                    }
                    state.autoOpenRunnable = r
                    uiHandler.postDelayed(r, 300L)
                }
            }
        }

        @JavascriptInterface
        fun onCaptchaPageLeft() {
            uiHandler.post {
                state.autoOpenRunnable?.let { uiHandler.removeCallbacks(it) }
                state.autoOpenRunnable = null
                state.autoFillRunnable?.let { uiHandler.removeCallbacks(it) }
                state.autoFillRunnable = null
                state.currentCapKey = ""
                state.detectedCode = ""
                removeSearchPill(state)
                removeCodeChip(state)
                destroyInlineLens(state)
            }
        }
    }

    private fun showSearchPill(state: TabLensState) {
        if (state.searchPillView != null) return

        val pillBg = GradientDrawable().apply {
            setColor(Color.parseColor("#E61E293B"))
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), Color.parseColor("#38BDF8"))
        }

        val pill = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg
            setPadding(dp(10), dp(5), dp(6), dp(5))
            elevation = dp(6).toFloat()
        }

        val tvSearch = TextView(activity).apply {
            text = "🔍 Search Google"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setOnClickListener {
                openLensForCaptcha(state)
            }
        }

        val btnDismiss = TextView(activity).apply {
            text = "✕"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(dp(8), dp(2), dp(4), dp(2))
            setOnClickListener {
                if (state.currentCapKey.isNotEmpty()) {
                    state.dismissedKeys.add(state.currentCapKey)
                }
                state.autoOpenRunnable?.let { uiHandler.removeCallbacks(it) }
                removeSearchPill(state)
            }
        }

        pill.addView(tvSearch)
        pill.addView(btnDismiss)

        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.START
        ).apply {
            setMargins(dp(10), dp(10), dp(10), dp(14))
        }

        state.searchPillView = pill
        state.container.addView(pill, lp)
    }

    private fun removeSearchPill(state: TabLensState) {
        val v = state.searchPillView ?: return
        state.searchPillView = null
        try { state.container.removeView(v) } catch (_: Exception) {}
    }

    // ═══════════════════════════════════════════════════════
    //   3. PER-TAB INLINE GOOGLE LENS WEBVIEW (INSIDE EACH TAB BOX)
    // ═══════════════════════════════════════════════════════
    private fun openLensForCaptcha(
        state: TabLensState,
        imgSrcOpt: String? = null,
        touchCssX: Float? = null,
        touchCssY: Float? = null
    ) {
        captureImageFromTab(state, imgSrcOpt, touchCssX, touchCssY) { bmp ->
            if (bmp == null) {
                uiHandler.post {
                    Toast.makeText(activity, "Could not capture image for Google Lens", Toast.LENGTH_SHORT).show()
                }
                return@captureImageFromTab
            }
            val jpegBytes = ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                out.toByteArray()
            }
            val w = bmp.width
            val h = bmp.height
            val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            try { bmp.recycle() } catch (_: Exception) {}

            val html = buildLensAutoPostHtml(b64, w, h)
            uiHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                showInlineLensPanel(state, html)
            }
        }
    }

    private fun buildLensAutoPostHtml(base64Jpeg: String, width: Int, height: Int): String {
        return """<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<style>
  body { margin:0; background:#0F172A; color:#E2E8F0; font-family:sans-serif; display:flex; align-items:center; justify-content:center; height:100vh; font-size:13px; }
</style>
</head>
<body>
<div>Uploading image to Google Lens...</div>
<form id="lensForm" method="POST" enctype="multipart/form-data" action="https://lens.google.com/v3/upload" style="display:none;">
  <input id="fileInp" type="file" name="encoded_image" />
  <input type="hidden" name="processed_image_dimensions" value="${width},${height}" />
</form>
<script>
(function(){
  try {
    var b64 = "$base64Jpeg";
    var bin = atob(b64);
    var arr = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
    var file = new File([arr], "captcha.jpg", { type: "image/jpeg" });
    var dt = new DataTransfer();
    dt.items.add(file);
    var inp = document.getElementById("fileInp");
    inp.files = dt.files;
    document.getElementById("lensForm").submit();
  } catch (e) {
    document.body.innerText = "Upload error: " + e.message;
  }
})();
</script>
</body>
</html>"""
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showInlineLensPanel(state: TabLensState, uploadHtml: String) {
        state.lastUploadedHtml = uploadHtml
        state.detectedCode = ""
        state.lensPageLoaded = false
        state.lensRetryCount = 0
        state.autoFillRunnable?.let { uiHandler.removeCallbacks(it) }
        state.autoFillRunnable = null
        removeCodeChip(state)

        if (state.lensPanelView == null) {
            val panelBg = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadii = floatArrayOf(dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat(), 0f, 0f, 0f, 0f)
                setStroke(dp(1), Color.parseColor("#334155"))
            }

            val panel = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = panelBg
                elevation = dp(10).toFloat()
            }

            val header = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Color.parseColor("#1E293B"))
                setPadding(dp(6), dp(2), dp(4), dp(2))
            }

            val titleTv = TextView(activity).apply {
                text = "🔍 Lens"
                textSize = 10.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            fun makeHdrBtn(label: String, onClick: () -> Unit): TextView {
                return TextView(activity).apply {
                    text = label
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    setPadding(dp(6), dp(1), dp(6), dp(1))
                    setOnClickListener { onClick() }
                }
            }

            val btnReload = makeHdrBtn("↻") {
                val capKey = state.currentCapKey.ifBlank { "manual" }
                state.autoFilledKeys.remove(capKey)
                state.detectedCode = ""
                removeCodeChip(state)
                val lwv = state.lensWebView
                if (lwv != null) {
                    if (state.lastUploadedHtml.isNotBlank()) {
                        lwv.loadDataWithBaseURL("https://lens.google.com/", state.lastUploadedHtml, "text/html", "UTF-8", null)
                    } else {
                        lwv.reload()
                    }
                }
            }

            val btnExpand = makeHdrBtn("⤢") {
                state.lensExpanded = !state.lensExpanded
                applyLensPanelSizing(state)
            }

            val btnClose = makeHdrBtn("✕") {
                if (state.currentCapKey.isNotEmpty()) {
                    state.dismissedKeys.add(state.currentCapKey)
                }
                destroyInlineLens(state)
            }

            header.addView(titleTv)
            header.addView(btnReload)
            header.addView(btnExpand)
            header.addView(btnClose)

            val prog = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2))
                visibility = View.VISIBLE
            }

            val bodyHost = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                clipChildren = true
                clipToPadding = true
            }

            val lensWv = WebView(activity).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.databaseEnabled = true
                settings.loadWithOverviewMode = true
                settings.useWideViewPort = true
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                settings.userAgentString = randomAndroidMobileUa()

                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                addJavascriptInterface(LensResultBridge(state), "LensResultBridge")

                webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        state.lensPageLoaded = false
                        prog.visibility = View.VISIBLE
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        prog.visibility = View.GONE
                        if (view != null && url != null && (url.contains("google.com") || url.contains("lens.google"))) {
                            val isResultPage = !url.endsWith("lens.google.com/") && !url.contains("/v3/upload")
                            if (isResultPage) {
                                state.lensPageLoaded = true
                            }
                            view.evaluateJavascript(LENS_RESULT_OBSERVER_JS, null)
                            uiHandler.postDelayed({
                                if (state.lensWebView === view) {
                                    try { view.evaluateJavascript(LENS_RESULT_OBSERVER_JS, null) } catch (_: Exception) {}
                                }
                            }, 1200L)
                        }
                    }

                    @Suppress("DEPRECATION")
                    override fun onReceivedError(
                        view: WebView?,
                        errorCode: Int,
                        description: String?,
                        failingUrl: String?
                    ) {
                        super.onReceivedError(view, errorCode, description, failingUrl)
                        if (view != null && state.lensRetryCount < 2 && state.lastUploadedHtml.isNotBlank()) {
                            state.lensRetryCount++
                            uiHandler.postDelayed({
                                if (state.lensWebView === view && state.lastUploadedHtml.isNotBlank()) {
                                    view.loadDataWithBaseURL("https://lens.google.com/", state.lastUploadedHtml, "text/html", "UTF-8", null)
                                }
                            }, 1500L)
                        }
                    }
                }

                webChromeClient = object : WebChromeClient() {
                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                        prog.progress = newProgress
                        prog.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
                    }
                }
            }

            bodyHost.addView(
                lensWv,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )

            panel.addView(header)
            panel.addView(prog)
            panel.addView(bodyHost)

            state.lensPanelView = panel
            state.lensBodyHost = bodyHost
            state.lensWebView = lensWv
            state.lensProgressBar = prog
            state.lensExpanded = false

            state.container.addView(
                panel,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(145),
                    Gravity.BOTTOM
                )
            )

            val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                applyLensPanelSizing(state)
            }
            state.layoutListener = layoutListener
            state.container.addOnLayoutChangeListener(layoutListener)
            applyLensPanelSizing(state)
        }

        state.lensWebView?.loadDataWithBaseURL(
            "https://lens.google.com/",
            uploadHtml,
            "text/html",
            "UTF-8",
            null
        )
    }

    private fun applyLensPanelSizing(state: TabLensState) {
        val panel = state.lensPanelView ?: return
        val bodyHost = state.lensBodyHost ?: return
        val lensWv = state.lensWebView ?: return

        val hostW = state.container.width
        val hostH = state.container.height
        if (hostW <= 0 || hostH <= 0) {
            state.container.post { applyLensPanelSizing(state) }
            return
        }

        val targetPanelH = if (state.lensExpanded) {
            (hostH * 0.85f).toInt().coerceAtLeast(dp(180))
        } else {
            (hostH * 0.22f).toInt().coerceIn(dp(105), dp(165))
        }
        val pLp = panel.layoutParams as? FrameLayout.LayoutParams
        if (pLp != null && pLp.height != targetPanelH) {
            pLp.height = targetPanelH
            pLp.gravity = Gravity.BOTTOM
            panel.layoutParams = pLp
        }

        val headerApproxH = dp(24)
        val bodyH = (targetPanelH - headerApproxH).coerceAtLeast(dp(72))
        val narrowThresholdPx = dp(310)

        if (hostW < narrowThresholdPx) {
            // Narrow multi-tab grid: render at virtual 360dp mobile width and scale down cleanly
            val virtualW = dp(360)
            val scale = hostW.toFloat() / virtualW.toFloat()
            val virtualH = (bodyH / scale).toInt().coerceAtLeast(dp(120))
            val wLp = lensWv.layoutParams as? FrameLayout.LayoutParams
                ?: FrameLayout.LayoutParams(virtualW, virtualH)
            if (wLp.width != virtualW || wLp.height != virtualH) {
                wLp.width = virtualW
                wLp.height = virtualH
                lensWv.layoutParams = wLp
            }
            lensWv.pivotX = 0f
            lensWv.pivotY = 0f
            lensWv.scaleX = scale
            lensWv.scaleY = scale
        } else {
            val wLp = lensWv.layoutParams as? FrameLayout.LayoutParams
                ?: FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            if (wLp.width != ViewGroup.LayoutParams.MATCH_PARENT || wLp.height != ViewGroup.LayoutParams.MATCH_PARENT) {
                wLp.width = ViewGroup.LayoutParams.MATCH_PARENT
                wLp.height = ViewGroup.LayoutParams.MATCH_PARENT
                lensWv.layoutParams = wLp
            }
            lensWv.scaleX = 1f
            lensWv.scaleY = 1f
        }
        bodyHost.requestLayout()
    }

    private fun destroyInlineLens(state: TabLensState) {
        state.layoutListener?.let {
            try { state.container.removeOnLayoutChangeListener(it) } catch (_: Exception) {}
        }
        state.layoutListener = null

        val lwv = state.lensWebView
        state.lensWebView = null
        if (lwv != null) {
            try {
                lwv.stopLoading()
                lwv.loadUrl("about:blank")
                (lwv.parent as? ViewGroup)?.removeView(lwv)
                lwv.destroy()
            } catch (_: Exception) {}
        }

        val panel = state.lensPanelView
        state.lensPanelView = null
        state.lensBodyHost = null
        state.lensProgressBar = null
        if (panel != null) {
            try { state.container.removeView(panel) } catch (_: Exception) {}
        }
    }

    // ═══════════════════════════════════════════════════════
    //   4. SUBTLE TRANSLUCENT TAP-TO-FILL CODE CHIP (HUMAN-IN-THE-LOOP)
    // ═══════════════════════════════════════════════════════
    private inner class LensResultBridge(private val state: TabLensState) {
        @JavascriptInterface
        fun onCodeDetected(rawCode: String) {
            val clean = rawCode.trim().replace(Regex("[^A-Za-z0-9]"), "")
            if (clean.length !in 4..10) return
            uiHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                if (state.lensPanelView == null) return@post
                state.detectedCode = clean
                showTranslucentCodeChip(state, clean)

                val capKey = state.currentCapKey.ifBlank { "manual" }
                if (state.autoFilledKeys.contains(capKey)) return@post

                // Schedule automatic click on the code chip after brief stabilization so VPN/AI Overview finishes cleanly
                state.autoFillRunnable?.let { uiHandler.removeCallbacks(it) }
                val fillTask = Runnable {
                    if (activity.isFinishing || activity.isDestroyed) return@Runnable
                    if (state.lensPanelView == null) return@Runnable
                    val finalCode = state.detectedCode
                    if (finalCode.length !in 4..10) return@Runnable
                    if (state.autoFilledKeys.contains(capKey)) return@Runnable
                    state.autoFilledKeys.add(capKey)

                    val chip = state.codeChipView
                    if (chip != null && chip.isAttachedToWindow) {
                        chip.performClick()
                    } else {
                        onUserTappedCodeChip(state, finalCode)
                    }
                }
                state.autoFillRunnable = fillTask
                uiHandler.postDelayed(fillTask, 650L)
            }
        }
    }

    private fun showTranslucentCodeChip(state: TabLensState, code: String) {
        val existing = state.codeChipView
        if (existing != null) {
            existing.text = "📋 $code"
            return
        }

        val chipBg = GradientDrawable().apply {
            setColor(Color.parseColor("#0F172A"))
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), Color.parseColor("#38BDF8"))
        }

        val chip = TextView(activity).apply {
            text = "📋 $code"
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#E0F2FE"))
            background = chipBg
            alpha = 0.78f
            setPadding(dp(10), dp(5), dp(10), dp(5))
            elevation = dp(12).toFloat()
            setOnClickListener {
                val chosen = state.detectedCode
                if (chosen.isNotBlank()) {
                    onUserTappedCodeChip(state, chosen)
                }
            }
        }

        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply {
            setMargins(dp(8), dp(8), dp(8), dp(8))
        }

        state.codeChipView = chip
        state.container.addView(chip, lp)
    }

    private fun removeCodeChip(state: TabLensState) {
        val v = state.codeChipView ?: return
        state.codeChipView = null
        try { state.container.removeView(v) } catch (_: Exception) {}
    }

    /**
     * Copies detected code to clipboard, fills THAT tab's Code <input> via native setter + input/change events,
     * closes that tab's Lens panel, and automatically clicks the Continue button once enabled.
     */
    private fun onUserTappedCodeChip(state: TabLensState, code: String) {
        state.autoFillRunnable?.let { uiHandler.removeCallbacks(it) }
        state.autoFillRunnable = null

        try {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("CaptchaCode", code))
        } catch (_: Exception) {}

        val quotedCode = JSONObject.quote(code)
        val fillAndContinueJs = """
            (function(){
              var code = $quotedCode;
              var inputs = Array.from(document.querySelectorAll('input')).filter(function(el){
                if (!el || el.disabled || el.readOnly) return false;
                if (el.closest && el.closest('#meta-auto-float-box')) return false;
                var t = (el.type || 'text').toLowerCase();
                if (['hidden','password','checkbox','radio','file','submit','button'].indexOf(t) !== -1) return false;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
              });
              var target = null;
              for (var i = 0; i < inputs.length; i++) {
                var inp = inputs[i];
                var meta = ((inp.placeholder||'')+' '+(inp.name||'')+' '+(inp.id||'')+' '+(inp.getAttribute('aria-label')||'')).toLowerCase();
                if (meta.indexOf('code') !== -1 || meta.indexOf('captcha') !== -1 || meta.indexOf('text') !== -1) {
                  target = inp; break;
                }
              }
              if (!target && inputs.length > 0) target = inputs[0];
              if (!target) return false;
              try { target.click(); } catch (e) {}
              target.focus();
              var setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
              var prev = target.value;
              if (setter) setter.call(target, code); else target.value = code;
              if (target._valueTracker) target._valueTracker.setValue(prev === code ? '' : prev);
              try {
                target.dispatchEvent(new InputEvent('beforeinput', { bubbles: true, cancelable: true, inputType: 'insertText', data: code }));
                target.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: code }));
              } catch (e) {}
              target.dispatchEvent(new Event('input', { bubbles: true }));
              target.dispatchEvent(new Event('change', { bubbles: true }));
              target.dispatchEvent(new KeyboardEvent('keyup', { bubbles: true, key: code.slice(-1) }));
              try { target.blur(); } catch (e) {}

              // Auto-click Continue once React/Bloks enables the button (up to 3.5s)
              var tries = 0;
              function tryClickContinue() {
                tries++;
                var btns = Array.from(document.querySelectorAll('button, [role="button"], input[type="submit"], div[tabindex], span'));
                var best = null;
                for (var j = 0; j < btns.length; j++) {
                  var el = btns[j];
                  if (!el || !el.isConnected) continue;
                  if (el.closest && el.closest('#meta-auto-float-box')) continue;
                  var txt = (el.innerText || el.value || el.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim().toLowerCase();
                  if (txt === 'continue' || txt === 'next' || txt === 'submit') {
                    var r = el.getBoundingClientRect();
                    if (r.width > 0 && r.height > 0) {
                      best = el.closest('button, [role="button"], [tabindex]') || el;
                      break;
                    }
                  }
                }
                if (best) {
                  var disabled = best.disabled || best.getAttribute('aria-disabled') === 'true' ||
                    (best.closest && best.closest('[aria-disabled="true"]'));
                  if (!disabled) {
                    var br = best.getBoundingClientRect();
                    var cx = br.left + br.width / 2;
                    var cy = br.top + br.height / 2;
                    var opts = { bubbles: true, cancelable: true, view: window, clientX: cx, clientY: cy };
                    try {
                      best.dispatchEvent(new PointerEvent('pointerdown', opts));
                      best.dispatchEvent(new MouseEvent('mousedown', opts));
                      best.dispatchEvent(new PointerEvent('pointerup', opts));
                      best.dispatchEvent(new MouseEvent('mouseup', opts));
                    } catch (e) {}
                    try { best.click(); } catch (e) {}
                    return;
                  }
                }
                if (tries < 12) {
                  setTimeout(tryClickContinue, 300);
                }
              }
              setTimeout(tryClickContinue, 350);
              return true;
            })();
        """.trimIndent()

        try {
            state.webView.evaluateJavascript(fillAndContinueJs, null)
        } catch (_: Exception) {}

        if (state.currentCapKey.isNotEmpty()) {
            state.dismissedKeys.add(state.currentCapKey)
        }
        destroyInlineLens(state)
        removeCodeChip(state)
        Toast.makeText(activity, "✅ Auto Filled: $code → Continue", Toast.LENGTH_SHORT).show()
    }

    // ═══════════════════════════════════════════════════════
    //   5. LONG-PRESS IMAGE MENU + MEDIASTORE URIS
    // ═══════════════════════════════════════════════════════
    private fun handleWebViewLongPress(state: TabLensState): Boolean {
        val hit = state.webView.hitTestResult
        val isHitImg = hit.type == WebView.HitTestResult.IMAGE_TYPE ||
            hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
        val hitSrc = if (isHitImg) hit.extra else null

        if (!hitSrc.isNullOrBlank()) {
            showImageActionMenu(state, hitSrc, null, null)
            return true
        }

        // Fallback for scaled tabs or <canvas> images via elementsFromPoint
        val wv = state.webView
        if (state.lastTouchX < 0f || state.lastTouchY < 0f || wv.width <= 0) return false
        val relX = state.lastTouchX / wv.width.toFloat()
        val relY = state.lastTouchY / wv.height.toFloat()

        val probeJs = """
            (function(){
              var vv = window.visualViewport;
              var vw = (vv && vv.width) || window.innerWidth || 1;
              var vh = (vv && vv.height) || window.innerHeight || 1;
              var cx = ${relX} * vw;
              var cy = ${relY} * vh;
              var els = document.elementsFromPoint ? document.elementsFromPoint(cx, cy) : [];
              for (var i = 0; i < els.length; i++) {
                var el = els[i];
                if (!el || (el.closest && el.closest('#meta-auto-float-box'))) continue;
                var tag = (el.tagName || '').toUpperCase();
                if (tag === 'IMG' || tag === 'CANVAS') {
                  return JSON.stringify({ found: true, src: (el.currentSrc || el.src || ''), cx: cx, cy: cy });
                }
              }
              return JSON.stringify({ found: false });
            })();
        """.trimIndent()

        wv.evaluateJavascript(probeJs) { raw ->
            val s = unquoteEvalResult(raw)
            try {
                val o = JSONObject(s)
                if (o.optBoolean("found", false)) {
                    val src = o.optString("src", "").ifBlank { null }
                    val cx = o.optDouble("cx", 0.0).toFloat()
                    val cy = o.optDouble("cy", 0.0).toFloat()
                    showImageActionMenu(state, src, cx, cy)
                }
            } catch (_: Exception) {}
        }
        return false
    }

    private fun showImageActionMenu(
        state: TabLensState,
        imgSrc: String?,
        touchCssX: Float?,
        touchCssY: Float?
    ) {
        val items = arrayOf(
            "Open image in new tab",
            "Picture Mode",
            "Copy image",
            "Save Image",
            "Search Google for this image",
            "Share..."
        )

        AlertDialog.Builder(activity)
            .setTitle("Image Options")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        if (!imgSrc.isNullOrBlank()) {
                            state.webView.loadUrl(imgSrc)
                        } else {
                            captureImageFromTab(state, imgSrc, touchCssX, touchCssY) { bmp ->
                                if (bmp != null) showPictureModeDialog(bmp)
                            }
                        }
                    }
                    1 -> {
                        captureImageFromTab(state, imgSrc, touchCssX, touchCssY) { bmp ->
                            if (bmp != null) {
                                uiHandler.post { showPictureModeDialog(bmp) }
                            } else {
                                uiHandler.post { Toast.makeText(activity, "Image capture failed", Toast.LENGTH_SHORT).show() }
                            }
                        }
                    }
                    2 -> {
                        captureImageFromTab(state, imgSrc, touchCssX, touchCssY) { bmp ->
                            if (bmp != null) {
                                val uri = saveBitmapToCacheUri(bmp)
                                try { bmp.recycle() } catch (_: Exception) {}
                                uiHandler.post {
                                    if (uri != null) {
                                        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newUri(activity.contentResolver, "Image", uri))
                                        Toast.makeText(activity, "Image copied!", Toast.LENGTH_SHORT).show()
                                    } else {
                                        Toast.makeText(activity, "Copy failed", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        }
                    }
                    3 -> {
                        captureImageFromTab(state, imgSrc, touchCssX, touchCssY) { bmp ->
                            if (bmp != null) {
                                val ok = saveBitmapToGallery(bmp)
                                try { bmp.recycle() } catch (_: Exception) {}
                                uiHandler.post {
                                    Toast.makeText(activity, if (ok) "Image saved to Pictures!" else "Save failed", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                    4 -> {
                        openLensForCaptcha(state, imgSrc, touchCssX, touchCssY)
                    }
                    5 -> {
                        captureImageFromTab(state, imgSrc, touchCssX, touchCssY) { bmp ->
                            if (bmp != null) {
                                val uri = saveBitmapToCacheUri(bmp)
                                try { bmp.recycle() } catch (_: Exception) {}
                                uiHandler.post {
                                    if (uri != null) {
                                        val intent = Intent(Intent.ACTION_SEND).apply {
                                            type = "image/jpeg"
                                            putExtra(Intent.EXTRA_STREAM, uri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        activity.startActivity(Intent.createChooser(intent, "Share image"))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .show()
    }

    private fun showPictureModeDialog(bmp: Bitmap) {
        val iv = ImageView(activity).apply {
            setImageBitmap(bmp)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        AlertDialog.Builder(activity)
            .setTitle("Picture Mode")
            .setView(iv)
            .setPositiveButton("Close") { d, _ ->
                d.dismiss()
                try { bmp.recycle() } catch (_: Exception) {}
            }
            .setOnDismissListener {
                try { if (!bmp.isRecycled) bmp.recycle() } catch (_: Exception) {}
            }
            .show()
    }

    private fun saveBitmapToCacheUri(bmp: Bitmap): Uri? {
        return try {
            val fileName = "LENS_${System.currentTimeMillis()}.jpg"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/MetaAutoLogin")
                }
                val uri = activity.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                activity.contentResolver.openOutputStream(uri)?.use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
                uri
            } else {
                @Suppress("DEPRECATION")
                val path = MediaStore.Images.Media.insertImage(
                    activity.contentResolver,
                    bmp,
                    fileName,
                    "Lens Image"
                )
                if (!path.isNullOrBlank()) Uri.parse(path) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun saveBitmapToGallery(bmp: Bitmap): Boolean {
        return try {
            val fileName = "IMG_${System.currentTimeMillis()}.jpg"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/MetaAutoLogin")
                }
                val uri = activity.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return false
                activity.contentResolver.openOutputStream(uri)?.use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
                true
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "MetaAutoLogin")
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, fileName)
                FileOutputStream(file).use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun unquoteEvalResult(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null") return ""
        return try {
            JSONObject("{\"v\":$raw}").optString("v", "")
        } catch (_: Exception) {
            raw.trim().removeSurrounding("\"")
        }
    }

    companion object {
        private val LENS_UA_RNG = java.util.Random()
        private fun randomAndroidMobileUa(): String {
            val models = arrayOf("SM-S928B", "SM-A556E", "Pixel 8 Pro", "Pixel 7", "CPH2581", "V2307", "RMX3840", "Infinix X6886", "23127PN0CG")
            val ver = 12 + LENS_UA_RNG.nextInt(4)
            val m = models[LENS_UA_RNG.nextInt(models.size)]
            val cMaj = 126 + LENS_UA_RNG.nextInt(12)
            val cBuild = 6400 + LENS_UA_RNG.nextInt(800)
            val cPatch = 20 + LENS_UA_RNG.nextInt(170)
            return "Mozilla/5.0 (Linux; Android $ver; $m) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$cMaj.0.$cBuild.$cPatch Mobile Safari/537.36"
        }

        private val LENS_CAPTURE_HELPER_JS = """
(function(){
  if (window.__LENS_CAPTURE_TARGET__) return;
  window.__LENS_CAPTURE_TARGET__ = function(imgSrcOpt, touchCssX, touchCssY) {
    function isVis(el) {
      if (!el || !el.isConnected) return false;
      if (el.closest && el.closest('#meta-auto-float-box')) return false;
      var r = el.getBoundingClientRect();
      return r.width >= 24 && r.height >= 16;
    }
    var target = null;
    if (imgSrcOpt) {
      var imgs = document.querySelectorAll('img');
      for (var i = 0; i < imgs.length; i++) {
        if (!isVis(imgs[i])) continue;
        if (imgs[i].currentSrc === imgSrcOpt || imgs[i].src === imgSrcOpt) { target = imgs[i]; break; }
      }
    }
    if (!target && typeof touchCssX === 'number' && typeof touchCssY === 'number' && document.elementsFromPoint) {
      var hits = document.elementsFromPoint(touchCssX, touchCssY);
      for (var j = 0; j < hits.length; j++) {
        var tag = (hits[j].tagName || '').toUpperCase();
        if ((tag === 'IMG' || tag === 'CANVAS') && isVis(hits[j])) { target = hits[j]; break; }
      }
    }
    if (!target) {
      var candidates = Array.from(document.querySelectorAll('img, canvas')).filter(isVis);
      var bestScore = -1;
      for (var k = 0; k < candidates.length; k++) {
        var el = candidates[k];
        var r = el.getBoundingClientRect();
        var src = (el.currentSrc || el.src || '').toLowerCase();
        var alt = (el.alt || el.getAttribute('aria-label') || '').toLowerCase();
        var score = 0;
        if (src.indexOf('captcha') !== -1 || src.indexOf('tfbimage') !== -1 || alt.indexOf('captcha') !== -1 || alt.indexOf('code') !== -1) score += 100;
        if (r.width >= 100 && r.width <= 420 && r.height >= 35 && r.height <= 220) score += 40;
        if (el.tagName.toUpperCase() === 'IMG' && el.complete && el.naturalWidth > 40) score += 20;
        if (el.tagName.toUpperCase() === 'CANVAS' && el.width > 40) score += 15;
        if (score > bestScore) { bestScore = score; target = el; }
      }
    }
    if (!target) return { ok: false };

    var rect = target.getBoundingClientRect();
    var vv = window.visualViewport;
    var vpWidth = (vv && vv.width) ? vv.width : (window.innerWidth || document.documentElement.clientWidth || 360);
    var vpOffsetLeft = (vv && vv.offsetLeft) ? vv.offsetLeft : 0;
    var vpOffsetTop = (vv && vv.offsetTop) ? vv.offsetTop : 0;

    // 1) Try direct offscreen white-background <canvas> export first
    try {
      var natW = (target.tagName.toUpperCase() === 'IMG') ? (target.naturalWidth || Math.round(rect.width)) : (target.width || Math.round(rect.width));
      var natH = (target.tagName.toUpperCase() === 'IMG') ? (target.naturalHeight || Math.round(rect.height)) : (target.height || Math.round(rect.height));
      if (natW > 10 && natH > 10) {
        var off = document.createElement('canvas');
        off.width = natW;
        off.height = natH;
        var ctx = off.getContext('2d');
        ctx.fillStyle = '#ffffff';
        ctx.fillRect(0, 0, natW, natH);
        ctx.drawImage(target, 0, 0, natW, natH);
        var dataUrl = off.toDataURL('image/jpeg', 0.96);
        if (dataUrl && dataUrl.indexOf('data:image/jpeg;base64,') === 0 && dataUrl.length > 200) {
          return { ok: true, mode: 'dataUrl', dataUrl: dataUrl };
        }
      }
    } catch (corsErr) {
      // Tainted canvas -> fall through to PixelCopy rect mode
    }

    return {
      ok: true,
      mode: 'rect',
      left: rect.left,
      top: rect.top,
      right: rect.right,
      bottom: rect.bottom,
      vpWidth: vpWidth,
      vpOffsetLeft: vpOffsetLeft,
      vpOffsetTop: vpOffsetTop
    };
  };
})();
        """.trimIndent()

        private val LENS_CAPTCHA_WATCHER_JS = """
(function(){
  if (window.__LENS_CAPTCHA_WATCHER_INIT__) return;
  window.__LENS_CAPTCHA_WATCHER_INIT__ = true;

  var lastKey = '';
  var wasCaptcha = false;

  function isCaptchaPageNow() {
    var txt = ((document.body && document.body.innerText) || '').toLowerCase().replace(/[\u2018\u2019\u02BC]/g, "'");
    var hasCue = txt.indexOf("confirm that you're human") !== -1 ||
                 txt.indexOf("confirm you're human") !== -1 ||
                 txt.indexOf('confirm that you are human') !== -1 ||
                 txt.indexOf('confirm you are human') !== -1 ||
                 txt.indexOf("can't read this text") !== -1 ||
                 txt.indexOf('hear this code') !== -1 ||
                 txt.indexOf('get a new code') !== -1 ||
                 txt.indexOf('enter the characters') !== -1;
    if (hasCue) return true;
    return (location.pathname || '').toLowerCase().indexOf('/checkpoint') !== -1 &&
           Boolean(document.querySelector('input[placeholder*="code" i], input[aria-label*="code" i]'));
  }

  function findLoadedCaptchaMedia() {
    var els = document.querySelectorAll('img, canvas');
    for (var i = 0; i < els.length; i++) {
      var el = els[i];
      if (el.closest && el.closest('#meta-auto-float-box')) continue;
      var r = el.getBoundingClientRect();
      if (r.width < 60 || r.height < 24) continue;
      if (el.tagName.toUpperCase() === 'IMG') {
        if (!el.complete || el.naturalWidth < 30) {
          el.addEventListener('load', scan, { once: true });
          continue;
        }
        var src = el.currentSrc || el.src || '';
        return location.pathname + '|' + src.slice(0, 140) + '|' + el.naturalWidth + 'x' + el.naturalHeight;
      } else {
        if (el.width >= 40 && el.height >= 20) {
          return location.pathname + '|canvas|' + el.width + 'x' + el.height;
        }
      }
    }
    return '';
  }

  function scan() {
    if (!window.LensBridge) return;
    if (!isCaptchaPageNow()) {
      if (wasCaptcha) {
        wasCaptcha = false;
        lastKey = '';
        try { window.LensBridge.onCaptchaPageLeft(); } catch (e) {}
      }
      return;
    }
    var key = findLoadedCaptchaMedia();
    if (key) {
      wasCaptcha = true;
      if (key !== lastKey) {
        lastKey = key;
        try { window.LensBridge.onCaptchaImageDetected(key); } catch (e) {}
      }
    }
  }

  var obs = new MutationObserver(function(){ scan(); });
  try { obs.observe(document.documentElement || document, { childList: true, subtree: true, attributes: true }); } catch (e) {}
  setInterval(scan, 700);
  scan();
})();
        """.trimIndent()

        private val LENS_RESULT_OBSERVER_JS = """
(function(){
  if (window.__LENS_RESULT_OBSERVER_INIT__) {
    if (typeof window.__LENS_SCAN_NOW__ === 'function') window.__LENS_SCAN_NOW__();
    return;
  }
  window.__LENS_RESULT_OBSERVER_INIT__ = true;
  var injectedAt = Date.now();

  var STOP_WORDS = new Set([
    'google','search','lens','images','image','translate','copy','copied','listen','share',
    'about','results','result','feedback','privacy','terms','sign','signin','menu','filter',
    'visual','matches','match','exact','products','homework','overview','captcha','code',
    'text','select','selected','shopping','videos','news','more','tools','settings','help',
    'login','meta','facebook','human','confirm','continue','enter','audio','reload','close',
    'english','bengali','detect','language','source','website','visit','download','upload',
    'accept','reject','agree','cookie','cookies','before','https','http','gmail','chrome',
    'looks','like','appears','could','would','should','distorted','heavily','crossed',
    'digit','digits','last','first','middle','though','maybe','check','again','image',
    'looks','letter','letters','number','numbers','reads','seems','shows','might','clear'
  ]);

  var lastReported = '';
  var pendingCode = '';
  var pendingHits = 0;
  var consentClickedAt = 0;

  function toAsciiDigits(str) {
    var bn = '০১২৩৪৫৬৭৮৯';
    return String(str || '').replace(/[০-৯]/g, function(ch){ return String(bn.indexOf(ch)); });
  }

  function isValidCaptchaToken(tok, allowAllCaps) {
    if (!tok) return false;
    var clean = toAsciiDigits(tok).trim().replace(/[^A-Za-z0-9]/g, '');
    if (clean.length < 4 || clean.length > 8) return false;
    if (STOP_WORDS.has(clean.toLowerCase())) return false;
    // Skip obvious 4-digit calendar years
    if (/^(19\d{2}|20[1-3]\d)${'$'}/.test(clean)) return false;
    if (/^\d{4,8}${'$'}/.test(clean)) return true;
    var hasDigit = /\d/.test(clean);
    var hasAlpha = /[A-Za-z]/.test(clean);
    if (hasDigit && hasAlpha) return true;
    if (allowAllCaps && /^[A-Z]{4,8}${'$'}/.test(clean)) return true;
    return false;
  }

  function tryAutoAcceptGoogleConsent() {
    var now = Date.now();
    if (now - consentClickedAt < 2500) return false;
    var btns = document.querySelectorAll('button, [role="button"], input[type="submit"]');
    for (var i = 0; i < btns.length; i++) {
      var b = btns[i];
      if (!b || b.disabled) continue;
      var t = (b.innerText || b.value || '').replace(/\s+/g, ' ').trim().toLowerCase();
      if (
        t === 'accept all' || t === 'i agree' || t === 'agree' ||
        t === 'alle akzeptieren' || t === 'tout accepter' || t === 'aceptar todo' ||
        t === 'accetta tutto' || t === 'alles accepteren' || t === 'সব স্বীকার করুন'
      ) {
        var r = b.getBoundingClientRect();
        if (r.width > 0 && r.height > 0) {
          consentClickedAt = now;
          try { b.click(); } catch (e) {}
          return true;
        }
      }
    }
    return false;
  }

  function emitNow(raw) {
    if (!raw || !window.LensResultBridge) return;
    var clean = toAsciiDigits(raw).trim().replace(/[^A-Za-z0-9]/g, '');
    if (clean.length < 4 || clean.length > 10) return;
    if (STOP_WORDS.has(clean.toLowerCase())) return;
    if (clean === lastReported) return;
    lastReported = clean;
    try { window.LensResultBridge.onCodeDetected(clean); } catch (e) {}
  }

  function observeCandidate(raw, highConfidence) {
    var clean = toAsciiDigits(raw || '').trim().replace(/[^A-Za-z0-9]/g, '');
    if (clean.length < 4 || clean.length > 10) return;
    if (STOP_WORDS.has(clean.toLowerCase())) return;
    if (clean === lastReported) return;
    if (clean === pendingCode) {
      pendingHits++;
    } else {
      pendingCode = clean;
      pendingHits = 1;
    }
    var ready = document.readyState === 'complete' || (Date.now() - injectedAt >= 1800);
    if ((highConfidence && pendingHits >= 2 && ready) || (pendingHits >= 3 && ready)) {
      emitNow(clean);
    }
  }

  // 1) Hook navigator.clipboard.writeText (instant when user/Lens copies)
  try {
    if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
      var origWrite = navigator.clipboard.writeText.bind(navigator.clipboard);
      navigator.clipboard.writeText = function(txt) {
        emitNow(txt);
        return origWrite(txt);
      };
    }
  } catch (e) {}

  function findCandidateFromFullText() {
    var bodyText = toAsciiDigits((document.body && document.body.innerText) || '');
    if (!bodyText || bodyText.length < 4) return '';

    // Strategy A1: Direct AI Overview English & Bengali phrasing (NO 60-char cap!)
    var strongPatterns = [
      /(?:captcha|code|text|characters|digits|number|image)[^.\n]{0,55}?(?:looks like|appears to be|seems to be|reads as|reads|likely|probably|says|shows|is)\s*[:\-]?\s*["'`*]*([A-Za-z0-9]{4,8})["'`*]*/ig,
      /(?:looks like|appears to be|seems to be|reads as|is likely|is probably)\s*[:\-]?\s*["'`*]*([A-Za-z0-9]{4,8})["'`*]*/ig,
      /\bif\s+["'`*]*([A-Za-z0-9]{4,8})["'`*]*\s+(?:doesn['\u2019]t|does not|won['\u2019]t|fails)/ig,
      /(?:সম্ভবত|মনে হচ্ছে|কোডটি|ক্যাপচাটি|লেখাটি|দেখা যাচ্ছে|হলো|হতে পারে)\s*[:\-]?\s*["'`*]*([A-Za-z0-9]{4,8})["'`*]*/ig,
      /([A-Za-z0-9]{5,8})\s*(?:চেষ্টা|লিখে|বসিয়ে)/ig
    ];
    for (var p = 0; p < strongPatterns.length; p++) {
      var rx = strongPatterns[p];
      var m;
      while ((m = rx.exec(bodyText)) !== null) {
        if (isValidCaptchaToken(m[1], false)) {
          return toAsciiDigits(m[1]).replace(/[^A-Za-z0-9]/g, '');
        }
      }
    }
    return '';
  }

  function findCandidateFromBoldNodes() {
    var selectors = [
      '[aria-label*="AI Overview"] strong',
      '[aria-label*="AI Overview"] b',
      '[data-attrid] strong',
      '[data-attrid] b',
      '[data-hveid] strong',
      '[data-hveid] b',
      '#rso strong', '#rso b',
      '#main strong', '#main b',
      'strong', 'b', 'code', 'mark'
    ];
    var bestMixed = '';
    var bestDigits = '';
    var bestCaps = '';
    for (var s = 0; s < selectors.length; s++) {
      var nodes = document.querySelectorAll(selectors[s]);
      for (var i = 0; i < nodes.length; i++) {
        var t = toAsciiDigits((nodes[i].innerText || '').trim());
        if (!t || t.length > 40) continue;
        var toks = t.split(/[\s,.;:।!?"'()\[\]]+/);
        for (var j = 0; j < toks.length; j++) {
          var tok = toks[j].replace(/[^A-Za-z0-9]/g, '');
          if (!isValidCaptchaToken(tok, true)) continue;
          if (/^\d{5,8}${'$'}/.test(tok) && !bestDigits) { bestDigits = tok; break; }
          if (/\d/.test(tok) && /[A-Za-z]/.test(tok) && !bestMixed) { bestMixed = tok; }
          if (/^[A-Z]{4,8}${'$'}/.test(tok) && !bestCaps) { bestCaps = tok; }
        }
        if (bestDigits) return bestDigits;
      }
    }
    return bestDigits || bestMixed || bestCaps || '';
  }

  function findAnyStandalone6DigitInOverview() {
    var txt = toAsciiDigits((document.body && document.body.innerText) || '');
    var idx = txt.toLowerCase().indexOf('ai overview');
    if (idx === -1) idx = txt.indexOf('AI উত্তর');
    if (idx !== -1) {
      var slice = txt.slice(idx, idx + 400);
      var m = slice.match(/(?<!\d)(\d{5,8})(?!\d)/);
      if (m && isValidCaptchaToken(m[1], false)) return m[1];
    }
    return '';
  }

  function scanResults() {
    try {
      if (tryAutoAcceptGoogleConsent()) return;

      // Priority 1: Phrasing match inside full AI Overview text (catches "looks like 251736, though...")
      var c1 = findCandidateFromFullText();
      if (c1) { observeCandidate(c1, true); return; }

      // Priority 2: Bold/code tokens anywhere on page (strong/b/code/mark)
      var c2 = findCandidateFromBoldNodes();
      if (c2) { observeCandidate(c2, true); return; }

      // Priority 3: Standalone 5-8 digit code inside AI Overview slice
      var c3 = findAnyStandalone6DigitInOverview();
      if (c3) { observeCandidate(c3, false); return; }
    } catch (e) {}
  }

  window.__LENS_SCAN_NOW__ = scanResults;
  var obs = new MutationObserver(function(){ scanResults(); });
  try { obs.observe(document.documentElement || document, { childList: true, subtree: true, characterData: true }); } catch (e) {}
  setInterval(scanResults, 450);
  scanResults();
})();
        """.trimIndent()
    }
}
/**
 * Native Kotlin Meta/Muse Account Creator (NO Proxy):
 * New Flow:
 * 1. Generate random @gmail.com email
 * 2. Fast Meta Create using that random @gmail.com (captures session cookies like fs=...)
 * 3. Create tt.mail inbox (https://temp-mail-9es6.vercel.app/api/ttmail/create)
 * 4. Update email to tt.mail via POST https://auth.meta.com/api/update-email-and-send-otp/
 * 5. Muse Login OTP -> verify via tt.mail
 * 6. Meta Forgot Password -> Reset OTP via tt.mail -> Set custom password
 * 7. Clears old script emails on Create click, auto-adds each newly created tt.mail + password
 */
class MetaMuseCreatorEngine(
    private val activity: Activity,
    private val prefs: android.content.SharedPreferences,
    private val onBatchStart: (password: String) -> Unit,
    private val onAccountSuccess: (email: String, password: String) -> Unit
) {
    private data class WorkerState(
        val idx: Int,
        @Volatile var phase: String = "queued",
        @Volatile var message: String = "Queued",
        @Volatile var gmail: String = "",
        @Volatile var email: String = "",
        @Volatile var uid: String = "",
        @Volatile var password: String = ""
    )

    private data class FastCreateResult(
        val ok: Boolean,
        val uidOrErr: String,
        val fbDtsg: String = "",
        val lsd: String = "",
        val rev: String = "",
        val entryNonce: String = ""
    )

    private val uiHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val rng = java.util.Random()
    private val stateLock = Any()

    @Volatile
    private var isRunning: Boolean = false

    @Volatile
    private var batchId: Int = 0

    private val workers = Collections.synchronizedList(ArrayList<WorkerState>())
    private val liveLogs = Collections.synchronizedList(ArrayList<String>())

    private var activeDialog: AlertDialog? = null
    private var tvWorkersStatus: TextView? = null
    private var tvLogsView: TextView? = null
    private var scrollLogsView: ScrollView? = null
    private var btnStartCreate: Button? = null
    private var tvSummaryStatus: TextView? = null

    private val countOptions = listOf("1", "2", "3")

    private val density: Float
        get() = activity.resources.displayMetrics.density

    private fun dp(v: Int): Int = (v * density).toInt()

    fun destroy() {
        try { activeDialog?.dismiss() } catch (_: Exception) {}
        activeDialog = null
        try { executor.shutdownNow() } catch (_: Exception) {}
    }

    fun showCreateDialog() {
        try { activeDialog?.dismiss() } catch (_: Exception) {}

        val rootScroll = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
        }

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        rootScroll.addView(container)

        fun addLabel(txt: String) {
            val tv = TextView(activity).apply {
                text = txt
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#93C5FD"))
                setPadding(0, dp(6), 0, dp(3))
            }
            container.addView(tv)
        }

        fun makeEdit(hintTxt: String, initVal: String, multiLine: Boolean = false): EditText {
            return EditText(activity).apply {
                hint = hintTxt
                setText(initVal)
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#64748B"))
                setBackgroundColor(Color.parseColor("#1E293B"))
                setPadding(dp(8), dp(6), dp(8), dp(6))
                if (multiLine) {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    minLines = 2
                    maxLines = 3
                } else {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    isSingleLine = true
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4) }
            }
        }

        val savedMuseCk = prefs.getString(KEY_MUSE_COOKIE, "") ?: ""
        val savedMetaCk = prefs.getString(KEY_META_COOKIE, "") ?: ""
        val savedPwd = (prefs.getString("__META_AUTO_SAVED_PW__", "") ?: "").ifBlank { "arafat@@##" }
        val savedRegion = (prefs.getString(KEY_REGION, "CA") ?: "CA").ifBlank { "CA" }
        val savedCount = prefs.getInt(KEY_COUNT, 2).coerceIn(1, 3)

        addLabel("🍪 Muse Cookie (hatch_native_auth_csrf) " + if (savedMuseCk.contains(MUSE_CSRF_COOKIE)) "✅" else "❌")
        val etMuseCk = makeEdit("Paste Muse cookie...", savedMuseCk, multiLine = true)
        container.addView(etMuseCk)

        addLabel("🌐 Meta Cookie (datr=...; meta_csrf=...) " + if (savedMetaCk.isNotBlank()) "✅" else "❌")
        val etMetaCk = makeEdit("Paste Meta cookie...", savedMetaCk, multiLine = true)
        container.addView(etMetaCk)

        val btnSaveCookies = Button(activity).apply {
            text = "💾 Save Muse & Meta Cookies"
            isAllCaps = false
            textSize = 11.5f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#0F766E"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)).apply {
                topMargin = dp(2)
                bottomMargin = dp(6)
            }
            setOnClickListener {
                val m1 = etMuseCk.text.toString().trim()
                val m2 = etMetaCk.text.toString().trim()
                if (m1.isBlank() || !m1.contains(MUSE_CSRF_COOKIE)) {
                    Toast.makeText(activity, "❌ Muse Cookie-তে $MUSE_CSRF_COOKIE থাকতে হবে!", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                if (m2.isBlank()) {
                    Toast.makeText(activity, "❌ Meta Cookie খালি রাখা যাবে না!", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                prefs.edit()
                    .putString(KEY_MUSE_COOKIE, m1)
                    .putString(KEY_META_COOKIE, m2)
                    .apply()
                Toast.makeText(activity, "✅ Muse & Meta Cookies Saved!", Toast.LENGTH_SHORT).show()
            }
        }
        container.addView(btnSaveCookies)

        // Row: Flow Badge (Gmail -> tt.mail Update) + Count (1, 2, 3)
        val row1 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(4)
            }
        }

        val colMail = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f).apply {
                marginEnd = dp(6)
            }
        }
        colMail.addView(TextView(activity).apply {
            text = "Create Flow"
            textSize = 10.5f
            setTextColor(Color.parseColor("#93C5FD"))
        })
        colMail.addView(TextView(activity).apply {
            text = "📧 Gmail → tt.mail"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#4ADE80"))
            setBackgroundColor(Color.parseColor("#1E293B"))
            setPadding(dp(8), dp(8), dp(8), dp(8))
        })

        val colCount = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f)
        }
        colCount.addView(TextView(activity).apply {
            text = "Create (1-3)"
            textSize = 10.5f
            setTextColor(Color.parseColor("#93C5FD"))
        })
        val spCount = Spinner(activity).apply {
            setBackgroundColor(Color.parseColor("#1E293B"))
            adapter = makeDarkSpinnerAdapter(countOptions)
            setSelection((savedCount - 1).coerceIn(0, 2))
        }
        colCount.addView(spCount)

        row1.addView(colMail)
        row1.addView(colCount)
        container.addView(row1)

        // Row: Password + Region
        val row2 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }

        val colPwd = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f).apply {
                marginEnd = dp(6)
            }
        }
        colPwd.addView(TextView(activity).apply {
            text = "Password (Auto-sets in Script)"
            textSize = 10.5f
            setTextColor(Color.parseColor("#93C5FD"))
        })
        val etPwd = makeEdit("Password (6+ chars)", savedPwd, multiLine = false)
        colPwd.addView(etPwd)

        val colReg = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.6f)
        }
        colReg.addView(TextView(activity).apply {
            text = "Region"
            textSize = 10.5f
            setTextColor(Color.parseColor("#93C5FD"))
        })
        val etReg = makeEdit("CA", savedRegion, multiLine = false)
        colReg.addView(etReg)

        row2.addView(colPwd)
        row2.addView(colReg)
        container.addView(row2)

        val startBtn = Button(activity).apply {
            text = if (isRunning) "⏳ Creating Batch #$batchId..." else "🚀 Create Accounts"
            isEnabled = !isRunning
            isAllCaps = false
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setBackgroundColor(if (isRunning) Color.parseColor("#475569") else Color.parseColor("#16A34A"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply {
                bottomMargin = dp(6)
            }
        }
        container.addView(startBtn)

        val summaryTv = TextView(activity).apply {
            text = if (isRunning) {
                "Batch #$batchId running (Gmail Create → tt.mail Update)..."
            } else {
                "Ready • Create চাপলে পুরোনো ইমেইল মুছে নতুনগুলো বসবে।"
            }
            textSize = 11f
            setTextColor(Color.parseColor("#4ADE80"))
            setPadding(0, dp(2), 0, dp(6))
        }
        container.addView(summaryTv)

        addLabel("👥 Accounts Progress")
        val workersTv = TextView(activity).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#E2E8F0"))
            setBackgroundColor(Color.parseColor("#111827"))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        container.addView(workersTv)

        addLabel("📜 Live Log (Gmail → Update → Muse → Forgot)")
        val logTv = TextView(activity).apply {
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#93C5FD"))
        }
        val logScroll = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#05080D"))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(130))
            addView(logTv)
        }
        container.addView(logScroll)

        btnStartCreate = startBtn
        tvSummaryStatus = summaryTv
        tvWorkersStatus = workersTv
        tvLogsView = logTv
        scrollLogsView = logScroll

        startBtn.setOnClickListener {
            if (isRunning) return@setOnClickListener

            val museCk = etMuseCk.text.toString().trim()
            val metaCk = etMetaCk.text.toString().trim()
            val pwd = etPwd.text.toString().trim()
            val region = etReg.text.toString().trim().uppercase(Locale.US).ifBlank { "CA" }
            val count = (spCount.selectedItemPosition + 1).coerceIn(1, 3)

            if (museCk.isBlank() || !museCk.contains(MUSE_CSRF_COOKIE)) {
                Toast.makeText(activity, "❌ Valid Muse Cookie দিন ($MUSE_CSRF_COOKIE)!", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (metaCk.isBlank()) {
                Toast.makeText(activity, "❌ Meta Cookie দিন (datr=...; meta_csrf=...)!", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (pwd.length < 6) {
                Toast.makeText(activity, "❌ Password কমপক্ষে ৬ অক্ষরের হতে হবে!", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (region.length != 2) {
                Toast.makeText(activity, "❌ Region ২ অক্ষরের দিন (যেমন CA)!", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }

            prefs.edit()
                .putString(KEY_MUSE_COOKIE, museCk)
                .putString(KEY_META_COOKIE, metaCk)
                .putString(KEY_REGION, region)
                .putInt(KEY_COUNT, count)
                .apply()

            // Immediately delete old filled emails from script & set new password
            onBatchStart(pwd)

            startBatch(count, pwd, region, museCk, metaCk)
        }

        val dlg = AlertDialog.Builder(activity)
            .setTitle("⚡ Meta/Muse Create (Gmail → tt.mail)")
            .setView(rootScroll)
            .setNegativeButton("Close", null)
            .create()
        dlg.setOnDismissListener {
            if (activeDialog === dlg) {
                activeDialog = null
                tvWorkersStatus = null
                tvLogsView = null
                scrollLogsView = null
                btnStartCreate = null
                tvSummaryStatus = null
            }
        }
        activeDialog = dlg
        dlg.show()
        refreshDialogUi()
    }

    private fun makeDarkSpinnerAdapter(items: List<String>): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(activity, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(position, convertView, parent) as TextView
                tv.setTextColor(Color.WHITE)
                tv.textSize = 12f
                tv.setPadding(dp(8), dp(6), dp(8), dp(6))
                return tv
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getDropDownView(position, convertView, parent) as TextView
                tv.setTextColor(Color.WHITE)
                tv.setBackgroundColor(Color.parseColor("#1E293B"))
                tv.textSize = 12f
                tv.setPadding(dp(12), dp(10), dp(12), dp(10))
                return tv
            }
        }.apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
    }

    private fun logMsg(idx: Int, msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val tag = if (idx >= 0) "[#${idx + 1}]" else "[--]"
        synchronized(liveLogs) {
            liveLogs.add("$ts $tag $msg")
            if (liveLogs.size > 90) {
                liveLogs.removeAt(0)
            }
        }
        refreshDialogUi()
    }

    private fun refreshDialogUi() {
        uiHandler.post {
            val wTv = tvWorkersStatus
            if (wTv != null) {
                val snap = synchronized(workers) { workers.toList() }
                if (snap.isEmpty()) {
                    wTv.text = "Not started"
                } else {
                    val sb = StringBuilder()
                    for (w in snap) {
                        val icon = when (w.phase) {
                            "success" -> "✅"
                            "failed" -> "❌"
                            "queued" -> "⏸"
                            else -> "⏳"
                        }
                        sb.append("$icon #${w.idx + 1} [${w.phase}]: ${w.message}\n")
                    }
                    wTv.text = sb.toString().trimEnd()
                }
            }

            val lTv = tvLogsView
            if (lTv != null) {
                val logSnap = synchronized(liveLogs) { liveLogs.toList() }
                lTv.text = if (logSnap.isEmpty()) "Ready." else logSnap.joinToString("\n")
                scrollLogsView?.post { scrollLogsView?.fullScroll(View.FOCUS_DOWN) }
            }

            val btn = btnStartCreate
            if (btn != null) {
                btn.isEnabled = !isRunning
                btn.text = if (isRunning) "⏳ Creating Batch #$batchId..." else "🚀 Create Accounts"
                btn.setBackgroundColor(if (isRunning) Color.parseColor("#475569") else Color.parseColor("#16A34A"))
            }

            val sum = tvSummaryStatus
            if (sum != null) {
                val snap = synchronized(workers) { workers.toList() }
                if (isRunning) {
                    sum.text = "⏳ Batch #$batchId running (${snap.size} accounts • Gmail → tt.mail)..."
                    sum.setTextColor(Color.parseColor("#38BDF8"))
                } else if (snap.isNotEmpty()) {
                    val ok = snap.count { it.phase == "success" }
                    sum.text = "🎉 Batch #$batchId Done: $ok/${snap.size} filled into script!"
                    sum.setTextColor(if (ok > 0) Color.parseColor("#4ADE80") else Color.parseColor("#F87171"))
                }
            }
        }
    }

    private fun startBatch(
        count: Int,
        password: String,
        region: String,
        museCookie: String,
        metaCookie: String
    ) {
        synchronized(stateLock) {
            if (isRunning) return
            isRunning = true
            batchId++
            synchronized(workers) {
                workers.clear()
                for (i in 0 until count) {
                    workers.add(WorkerState(idx = i, password = password))
                }
            }
            synchronized(liveLogs) { liveLogs.clear() }
        }
        logMsg(-1, "Cleared old emails. Starting Batch #$batchId ($count accounts, Gmail → tt.mail, $region)")
        refreshDialogUi()

        executor.execute {
            try {
                for (i in 0 until count) {
                    val wState = synchronized(workers) { workers[i] }
                    runSingleAccount(wState, password, region, museCookie, metaCookie)
                    if (i < count - 1) {
                        logMsg(-1, "⏳ Preparing next account...")
                        try { Thread.sleep(1500L) } catch (_: Exception) {}
                    }
                }
            } finally {
                val ok = synchronized(workers) { workers.count { it.phase == "success" } }
                isRunning = false
                logMsg(-1, "✅ Batch #$batchId finished — $ok/$count succeeded")
                refreshDialogUi()
            }
        }
    }

    private fun updateWorker(w: WorkerState, phase: String, msg: String) {
        w.phase = phase
        w.message = msg
        refreshDialogUi()
    }

    private fun generateRandomGmail(): String {
        val prefixes = arrayOf(
            "alex", "john", "mike", "david", "ryan", "lucas", "noah", "liam", "ethan", "mason",
            "emma", "olivia", "sophia", "ava", "mia", "chloe", "grace", "hannah", "daniel", "james",
            "kevin", "brian", "chris", "jason", "tyler", "aaron", "nathan", "caleb", "dylan", "owen"
        )
        val p = prefixes[rng.nextInt(prefixes.size)]
        val letters = "abcdefghijklmnopqrstuvwxyz"
        val mid = StringBuilder()
        for (i in 0 until 4) mid.append(letters[rng.nextInt(letters.length)])
        val num = 1000 + rng.nextInt(8999)
        return "${p}${mid}${num}@gmail.com"
    }

    private fun runSingleAccount(
        w: WorkerState,
        password: String,
        region: String,
        museCookie: String,
        metaCookie: String
    ) {
        val idx = w.idx
        try {
            // 1. Generate random @gmail.com email FIRST
            val gmail = generateRandomGmail()
            w.gmail = gmail
            logMsg(idx, "🎲 Random Gmail: $gmail")

            // 2. Fast Meta Create (CA) using random @gmail.com + capture session cookies (fs=...)
            val wf = UUID.randomUUID().toString()
            val regCookies = parseCookieMap(metaCookie)
            updateWorker(w, "meta_create", "Creating Meta (Gmail)...")
            val mcRes = metaFastCreate(gmail, wf, regCookies)
            if (!mcRes.ok) {
                updateWorker(w, "failed", "meta-create: ${mcRes.uidOrErr.take(100)}")
                logMsg(idx, "❌ meta-create: ${mcRes.uidOrErr.take(120)}")
                return
            }
            w.uid = mcRes.uidOrErr
            logMsg(idx, "✅ Meta UID=${mcRes.uidOrErr} (Gmail)")

            // 3. NOW generate tt.mail temp inbox
            updateWorker(w, "tt_mail", "Creating tt.mail...")
            val box = ttMailCreateBox()
            val email = box?.optString("email", "")?.trim().orEmpty()
            val ttUuid = box?.optString("uuid", "")?.trim().orEmpty()
            val ttEmailId = box?.optString("emailId", "")?.trim().orEmpty()
            if (box == null || email.isBlank() || ttUuid.isBlank() || ttEmailId.isBlank()) {
                updateWorker(w, "failed", "tt.mail create failed")
                logMsg(idx, "❌ tt.mail create failed")
                return
            }
            w.email = email
            logMsg(idx, "📧 tt.mail: $email")

            val seen = HashSet<String>()
            drainInbox(box, seen)

            // 4. Update email from Gmail -> tt.mail via /api/update-email-and-send-otp/
            updateWorker(w, "email_update", "Updating email → tt.mail...")
            val (updOk, updMsg) = metaUpdateEmailAndSendOtp(email, wf, regCookies, mcRes)
            if (!updOk) {
                updateWorker(w, "failed", "email-update: ${updMsg.take(100)}")
                logMsg(idx, "❌ email-update: ${updMsg.take(120)}")
                return
            }
            logMsg(idx, "✅ Email updated → $email ($updMsg)")

            // 5. Wait 10s & drain update/create emails
            updateWorker(w, "meta_prop1", "Draining update emails (10s)...")
            Thread.sleep(10000L)
            drainInbox(box, seen)

            // 6. Muse Login using updated tt.mail email
            val museCookies = parseCookieMap(museCookie)
            val csrf = extractMuseCsrf(museCookies)
            if (csrf.isBlank()) {
                updateWorker(w, "failed", "CSRF missing")
                return
            }
            val museWaterfall = UUID.randomUUID().toString()

            updateWorker(w, "muse_send", "Sending muse OTP...")
            val (sendOk, sendMsg) = museLoginSendWithRetry(museCookies, museWaterfall, email, region)
            if (!sendOk) {
                updateWorker(w, "failed", "muse send: $sendMsg")
                logMsg(idx, "❌ muse send: $sendMsg")
                return
            }
            logMsg(idx, "✅ Muse OTP requested")

            updateWorker(w, "muse_wait", "Waiting muse OTP (tt.mail)...")
            val otp1 = waitForOtp(idx, box, seen, 120, "Muse OTP", "muse")
            if (otp1.isNullOrBlank()) {
                updateWorker(w, "failed", "Muse OTP timeout")
                return
            }

            updateWorker(w, "muse_confirm", "Confirming muse...")
            val (confOk, confMsg) = museLoginConfirmWithRetry(museCookies, museWaterfall, otp1)
            if (confOk) {
                logMsg(idx, "✅ Muse logged in")
            } else {
                logMsg(idx, "⚠ Muse confirm: $confMsg (continuing)")
            }

            // 7. Wait 5s & drain delayed muse emails + 8s propagation
            updateWorker(w, "muse_drain", "Draining muse emails (5s)...")
            Thread.sleep(5000L)
            drainInbox(box, seen)

            updateWorker(w, "meta_prop", "Propagating (8s)...")
            Thread.sleep(8000L)

            // 8. Isolated Meta Forgot Session (only copy dpr/wd, fresh datr)
            val metaSess = IsolatedMetaSession(museCookie)
            metaSess.init(idx)

            updateWorker(w, "meta_forgot", "Reset lookup...")
            val (fOk, encCp, dispOrErr) = metaSess.handleForgot(email)
            if (!fOk || encCp.isBlank()) {
                updateWorker(w, "failed", "forgot: $dispOrErr")
                logMsg(idx, "❌ forgot: $dispOrErr")
                return
            }
            logMsg(idx, "✅ Lookup: $dispOrErr")

            updateWorker(w, "meta_nonce", "Sending reset OTP...")
            val (nOk, nErr) = metaSess.sendNonce(encCp)
            if (!nOk) {
                updateWorker(w, "failed", "nonce: $nErr")
                logMsg(idx, "❌ nonce: $nErr")
                return
            }

            updateWorker(w, "meta_wait", "Waiting reset OTP (tt.mail)...")
            var otp2 = waitForOtp(idx, box, seen, 120, "Reset OTP", "reset")
            if (otp2.isNullOrBlank()) {
                updateWorker(w, "failed", "Reset OTP timeout")
                return
            }

            updateWorker(w, "meta_validate", "Validating reset OTP...")
            var (vOk, encAccId, vErr) = metaSess.validateNonce(encCp, otp2)
            if (!vOk && vErr.contains("3571094")) {
                logMsg(idx, "⚠ 3571094 — checking tt.mail for newer Reset OTP...")
                val otp2b = waitForOtp(idx, box, seen, 25, "Reset OTP Retry", "reset")
                if (!otp2b.isNullOrBlank()) {
                    otp2 = otp2b
                    val retryRes = metaSess.validateNonce(encCp, otp2)
                    vOk = retryRes.first
                    encAccId = retryRes.second
                    vErr = retryRes.third
                }
            }
            if (!vOk || encAccId.isBlank()) {
                updateWorker(w, "failed", "validate: $vErr")
                logMsg(idx, "❌ validate: $vErr")
                return
            }

            updateWorker(w, "meta_pwd", "Setting password...")
            val (pOk, pErr) = metaSess.updatePassword(encCp, encAccId, otp2, password)
            if (!pOk) {
                updateWorker(w, "failed", "pwd: $pErr")
                logMsg(idx, "❌ pwd: $pErr")
                return
            }

            logMsg(idx, "🎉 $email:$password")
            updateWorker(w, "success", "✅ $email:$password")

            // Auto-add new tt.mail email line-by-line + password directly into floating script!
            onAccountSuccess(email, password)
        } catch (e: Exception) {
            val msg = e.message ?: "crash"
            logMsg(idx, "❌ Crash: ${msg.take(100)}")
            updateWorker(w, "failed", "crash: ${msg.take(80)}")
        }
    }

    // ─── TT.MAIL API ONLY ────────────────────────────────
    private fun ttMailCreateBox(): JSONObject? {
        return try {
            val headers = mapOf("Content-Type" to "application/json")
            val (code, body) = httpCall("POST", "$MAIL_BASE/api/ttmail/create", headers, "{}")
            if (code in 200..201 && body.trim().startsWith("{")) {
                val j = JSONObject(body)
                if (j.optString("email", "").isNotBlank() &&
                    j.optString("uuid", "").isNotBlank() &&
                    j.optString("emailId", "").isNotBlank()
                ) j else null
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private fun ttMailFetch(box: JSONObject): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        try {
            val uuid = box.optString("uuid", "")
            val emailId = box.optString("emailId", "")
            val url = "$MAIL_BASE/api/ttmail/emails?uuid=${urlEnc(uuid)}&emailId=${urlEnc(emailId)}"
            val (code, body) = httpCall("GET", url, emptyMap(), null)
            if (code == 200) {
                val tr = body.trim()
                if (tr.startsWith("[")) {
                    val arr = JSONArray(tr)
                    for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
                } else if (tr.startsWith("{")) {
                    val arr = JSONObject(tr).optJSONArray("emails")
                    if (arr != null) {
                        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
                    }
                }
            }
        } catch (_: Exception) {}
        return out
    }

    private fun msgUid(m: JSONObject): String {
        return m.optString("id", "")
            .ifBlank { m.optString("uuid", "") }
            .ifBlank { "${m.optString("created_at", "")}_${m.optString("subject", "")}" }
    }

    private fun drainInbox(box: JSONObject, seen: MutableSet<String>) {
        for (m in ttMailFetch(box)) {
            val id = msgUid(m)
            if (id.isNotBlank()) seen.add(id)
        }
    }

    private fun recipientMismatch(d: JSONObject, boxEmail: String): Boolean {
        if (boxEmail.isBlank()) return false
        val lowBox = boxEmail.lowercase(Locale.US)
        for (k in listOf("to", "recipient", "delivered_to", "recipients", "email")) {
            val v = d.optString(k, "").lowercase(Locale.US)
            if (v.contains("@") && !v.contains(lowBox)) return true
        }
        return false
    }

    private fun classifyMatches(kind: String, textAll: String): Boolean {
        val low = textAll.lowercase(Locale.US)
        return when (kind) {
            "reset" -> listOf("reset", "password", "recover", "meta", "facebook").any { low.contains(it) }
            "muse" -> {
                if (listOf("reset your password", "password reset", "reset password").any { low.contains(it) }) false
                else listOf("muse", "login", "sign in", "verify", "verification", "meta").any { low.contains(it) }
            }
            else -> true
        }
    }

    private fun extractOtpFallback(text: String): String {
        if (text.isBlank()) return ""
        val pats = listOf(
            Regex("[Cc]onfirmation\\s+code[^0-9]{0,40}(\\d{4,8})"),
            Regex("[Vv]erification\\s+code[^0-9]{0,40}(\\d{4,8})"),
            Regex("[Yy]our\\s+code\\s*(?:is|:)?\\s*(\\d{4,8})", RegexOption.IGNORE_CASE),
            Regex("[Ss]ecurity\\s+code[^0-9]{0,40}(\\d{4,8})"),
            Regex("[Rr]eset\\s+code[^0-9]{0,40}(\\d{4,8})"),
            Regex("code\\s+to\\s+continue[^0-9]{0,20}(\\d{4,8})", RegexOption.IGNORE_CASE),
            Regex("[Cc]ode[^0-9]{0,30}(\\d{4,8})"),
            Regex("OTP[^0-9]{0,20}(\\d{4,8})", RegexOption.IGNORE_CASE)
        )
        for (p in pats) {
            for (m in p.findAll(text)) {
                val v = m.groupValues[1]
                if (v.length in 4..8 && !BLOCKED_OTPS.contains(v)) return v
            }
        }
        for (m in Regex("(?<!\\d)(\\d{6})(?!\\d)").findAll(text)) {
            val v = m.groupValues[1]
            if (!BLOCKED_OTPS.contains(v)) return v
        }
        return ""
    }

    private fun waitForOtp(
        idx: Int,
        box: JSONObject,
        seen: MutableSet<String>,
        timeoutSec: Int,
        label: String,
        kind: String
    ): String? {
        val deadline = System.currentTimeMillis() + timeoutSec * 1000L
        var lastCheck = 0L
        val boxEmail = box.optString("email", "")

        while (System.currentTimeMillis() < deadline) {
            val now = System.currentTimeMillis()
            if (now - lastCheck < 3000L) {
                Thread.sleep(600L + rng.nextInt(500))
                continue
            }
            lastCheck = now

            val msgs = ttMailFetch(box)
            for (m in msgs) {
                val mid = msgUid(m)
                if (mid.isBlank() || seen.contains(mid)) continue
                seen.add(mid)

                if (recipientMismatch(m, boxEmail)) continue

                val textAll = listOf("subject", "sender", "from", "otpLabel", "text", "html", "body")
                    .joinToString(" ") { m.optString(it, "") }

                if (kind != "any" && !classifyMatches(kind, textAll)) continue

                val rawOtp = m.optString("otp", "")
                var otpStr = if (rawOtp.isNotBlank() && rawOtp != "null") rawOtp.replace(Regex("\\D"), "") else ""
                if (otpStr.isBlank() || BLOCKED_OTPS.contains(otpStr)) {
                    otpStr = extractOtpFallback(textAll)
                }

                if (otpStr.isNotBlank()) {
                    val lbl = m.optString("otpLabel", label).ifBlank { label }
                    logMsg(idx, "📬 $lbl: ${otpStr.take(3)}***")
                    return otpStr
                }
            }
            Thread.sleep(900L)
        }
        return null
    }

    // ─── META FAST CREATE (WITH RANDOM GMAIL, CAPTURES SESSION COOKIES) ───
    private fun metaFastCreate(
        gmail: String,
        wf: String,
        regCookies: MutableMap<String, String>
    ): FastCreateResult {
        if (regCookies.isEmpty()) return FastCreateResult(false, "Meta cookie missing")
        val nowSec = (System.currentTimeMillis() / 1000L).toString()
        val nowFloat = String.format(Locale.US, "%.3f", System.currentTimeMillis() / 1000.0)
        val dob = String.format(Locale.US, "%04d-%02d-%02d", 1985 + rng.nextInt(21), 1 + rng.nextInt(12), 1 + rng.nextInt(28))
        val redirectUri = FAST_REDIRECT_URI_BASE.replace("{WF}", wf)

        val form = linkedMapOf(
            "client_consent_timestamp" to nowSec,
            "nta_disclosures_summary_cms_id" to "",
            "tos_cms_id" to "957798449862312",
            "username" to "Unused",
            "consent_version" to "",
            "contact_point" to gmail,
            "contact_point_type" to "EMAIL_ADDRESS",
            "csi" to "11ADkggmZ1PSgCmN0CkNPkbj",
            "date_of_birth" to dob,
            "device_id" to "",
            "fb_encrypted_access_token" to "",
            "fb_oidc_access_token" to "",
            "first_name" to "",
            "github_prefill" to "",
            "google_id_token" to "",
            "has_youth_consent" to "false",
            "ig_encrypted_access_token" to "",
            "ig_encrypted_auth_header" to "",
            "ig_oidc_access_token" to "",
            "last_name" to "",
            "opt_into_marketing" to "false",
            "passwordless_registration" to "true",
            "redirect_uri" to redirectUri,
            "reg_integrity" to FAST_REG_INTEGRITY,
            "should_save_credentials" to "true",
            "source_app_id" to "2403310080153219",
            "third_party_age_verification_id" to "",
            "waterfall_id" to wf,
            "caa_event_flow" to "ntm",
            "entry_point" to "login_home",
            "event_client_time" to nowFloat,
            "is_kadabra_zero" to "false",
            "regulation_jurisdiction" to "[\"CA\"]",
            "qpl_join_id" to "f${randHex(16)}",
            "__user" to "0", "__a" to "1", "__req" to "q",
            "__hs" to "20809.HYP:frl_comet_auth_pkg.2.1...0",
            "dpr" to "3", "__ccg" to "GOOD", "__rev" to FAST_REV,
            "__s" to "g54xms:h56non:rvzdwd",
            "__hsi" to "7721937929809053444",
            "__dyn" to "7xe6E5q5U5ObwKBAg5S1Dxu13w8CewSwMwNw9G2S0lW4o0B-q1ew2io2awpUO0n24o5-0Bo7O2l0Fwqo31w9O0H8-U2zxe2GewbS361qw8Xwn82Lw6OyES1Tw8W0Lo6-1FwCwe-1Iw4swUw8S1Tw4-w3C8doW0DE6K",
            "__csr" to "s6jiccy25_lQCiVlBWHGjJCnb5iFsgBrSijyqglCKSFe5CA55gkmKJaUW69J00jOt28S0fQw9m00oBm0fjw0joEy9way8wu4",
            "__hsdp" to "gfcJj82pN2AgRJe7EZovXweJ0d-as2216xa3-0cDg8o2MwdeU06Ym07oU",
            "__hblp" to "0cq6EmyE16E12UpwiUO3i2eax20bxwHxB1edw9O4U3jyo0qxw0T5w2-o0htwbG06G80ym2G08rze0oK024y3C0gK0n2",
            "__sjsp" to "gfcJj8_0xsg",
            "__comet_req" to "33",
            "lsd" to FAST_LSD,
            "jazoest" to FAST_JAZOEST,
            "__spin_r" to FAST_REV,
            "__spin_b" to "trunk",
            "__spin_t" to nowSec,
            "__jssesw" to "1"
        )

        val headers = mapOf(
            "User-Agent" to FAST_UA,
            "Accept-Encoding" to "gzip, deflate",
            "Content-Type" to "application/x-www-form-urlencoded",
            "sec-ch-ua-full-version-list" to "\"Not/A)Brand\";v=\"8.0.0.0\", \"Chromium\";v=\"159.0.8154.107\"",
            "sec-ch-ua-platform" to "\"macOS\"",
            "sec-ch-ua" to "\"Not/A)Brand\";v=\"8\", \"Chromium\";v=\"159\"",
            "sec-ch-ua-model" to "\"Infinix X6886\"",
            "sec-ch-ua-mobile" to "?0",
            "x-asbd-id" to "359341",
            "x-fb-entry-nonce" to FAST_ENTRY_NONCE,
            "x-fb-lsd" to FAST_LSD,
            "sec-ch-prefers-color-scheme" to "light",
            "sec-ch-ua-platform-version" to "\"16.0.0\"",
            "origin" to "https://auth.meta.com",
            "x-requested-with" to "mark.via.gp",
            "sec-fetch-site" to "same-origin",
            "sec-fetch-mode" to "cors",
            "sec-fetch-dest" to "empty",
            "referer" to "https://auth.meta.com/?waterfall_id=$wf",
            "accept-language" to "en-US,en;q=0.9",
            "Cookie" to formatCookieMap(regCookies)
        )

        return try {
            val (code, raw) = httpCallWithCookies("POST", META_REGISTER_URL, headers, encodeForm(form), regCookies, followRedirects = true)
            if (code >= 400 || code == 0) return FastCreateResult(false, "HTTP $code: ${raw.take(160)}")
            val body = raw.trim().removePrefix("for (;;);")
            var uid = ""
            try {
                val j = JSONObject(body)
                val pl = j.optJSONObject("payload")
                uid = pl?.optString("uid", "")?.ifBlank { pl.optString("account_id", "") }.orEmpty()
                if (uid == "0") uid = ""
            } catch (_: Exception) {}

            if (uid.isBlank()) {
                uid = Regex("\"uid\"\\s*:\\s*\"?(\\d{5,})\"?").find(raw)?.groupValues?.get(1).orEmpty()
            }
            if (uid.isBlank()) {
                uid = Regex("\"account_id\"\\s*:\\s*\"?(\\d{5,})\"?").find(raw)?.groupValues?.get(1).orEmpty()
            }
            if (uid.isNotBlank()) {
                val dtsg = Regex("\"DTSGInitialData\",\\[\\],\\{\"token\":\"([^\"]+)\"").find(raw)?.groupValues?.get(1)
                    ?: Regex("\"fb_dtsg\"\\s*:\\s*\"([^\"]+)\"").find(raw)?.groupValues?.get(1)
                    ?: ""
                val lsd = Regex("\"LSD\",\\[\\],\\{\"token\":\"([^\"]+)\"").find(raw)?.groupValues?.get(1).orEmpty()
                return FastCreateResult(true, uid, fbDtsg = dtsg, lsd = lsd)
            }

            var err = ""
            try {
                val j = JSONObject(body)
                err = j.optString("errorDescription", "")
                    .ifBlank { j.optString("error", "") }
                    .ifBlank { j.optString("message", "") }
                    .ifBlank { j.optString("error_message", "") }
            } catch (_: Exception) {}
            FastCreateResult(false, (err.ifBlank { raw }.take(180)))
        } catch (e: Exception) {
            FastCreateResult(false, e.message ?: "net err")
        }
    }

    // ─── META UPDATE EMAIL & SEND OTP (FRESH CSRF/TOKEN FIX) ───
    private fun extractMetaTokensFromHtml(html: String): Map<String, String> {
        val out = HashMap<String, String>()
        if (html.isBlank()) return out

        val dtsgPatterns = listOf(
            Regex("\"DTSGInitialData\",\\[\\],\\{\"token\":\"([^\"]+)\""),
            Regex("\"DTSGInitData\",\\[\\],\\{\"token\":\"([^\"]+)\""),
            Regex("\"dtsg\":\\{\"token\":\"([^\"]+)\""),
            Regex("\"fb_dtsg\"\\s*:\\s*\"([^\"]+)\""),
            Regex("name=\"fb_dtsg\"\\s+value=\"([^\"]+)\"")
        )
        for (p in dtsgPatterns) {
            val m = p.find(html)?.groupValues?.get(1)?.replace("\\/", "/").orEmpty()
            if (m.isNotBlank()) {
                out["fb_dtsg"] = m
                break
            }
        }

        val lsdPatterns = listOf(
            Regex("\"LSD\",\\[\\],\\{\"token\":\"([^\"]+)\""),
            Regex("\"lsd\"\\s*:\\s*\"([^\"]+)\""),
            Regex("name=\"lsd\"\\s+value=\"([^\"]+)\"")
        )
        for (p in lsdPatterns) {
            val m = p.find(html)?.groupValues?.get(1).orEmpty()
            if (m.isNotBlank()) {
                out["lsd"] = m
                break
            }
        }

        val rev = Regex("\"__spin_r\":(\\d+)").find(html)?.groupValues?.get(1)
            ?: Regex("\"server_revision\":(\\d+)").find(html)?.groupValues?.get(1)
            ?: ""
        if (rev.isNotBlank()) out["rev"] = rev

        val hsi = Regex("\"__hsi\":\"(\\d+)\"").find(html)?.groupValues?.get(1)
            ?: Regex("\"hsi\":\"(\\d+)\"").find(html)?.groupValues?.get(1)
            ?: ""
        if (hsi.isNotBlank()) out["hsi"] = hsi

        val entryNonce = Regex("\"entry_nonce\":\"([^\"]+)\"").find(html)?.groupValues?.get(1)
            ?: Regex("\"x-fb-entry-nonce\"\\s*:\\s*\"([^\"]+)\"").find(html)?.groupValues?.get(1)
            ?: ""
        if (entryNonce.isNotBlank()) out["entry_nonce"] = entryNonce

        return out
    }

    private fun fetchFreshMetaPageTokens(
        urls: List<String>,
        regCookies: MutableMap<String, String>
    ): Map<String, String> {
        val merged = HashMap<String, String>()
        for (u in urls) {
            try {
                val getH = mapOf(
                    "User-Agent" to UPDATE_UA,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Accept-Encoding" to "gzip, deflate",
                    "Accept-Language" to "en-US,en;q=0.9",
                    "sec-ch-ua-platform" to "\"Android\"",
                    "sec-ch-ua" to "\"Android WebView\";v=\"159\", \"Not/A)Brand\";v=\"8\", \"Chromium\";v=\"159\"",
                    "sec-ch-ua-mobile" to "?1",
                    "sec-ch-prefers-color-scheme" to "light",
                    "upgrade-insecure-requests" to "1",
                    "sec-fetch-site" to "none",
                    "sec-fetch-mode" to "navigate",
                    "sec-fetch-user" to "?1",
                    "sec-fetch-dest" to "document",
                    "x-requested-with" to "mark.via.gp",
                    "Cookie" to formatCookieMap(regCookies)
                )
                val (gCode, gBody) = httpCallWithCookies("GET", u, getH, null, regCookies, followRedirects = true)
                if (gCode in 200..299 && gBody.isNotBlank()) {
                    val found = extractMetaTokensFromHtml(gBody)
                    for ((k, v) in found) {
                        if (merged[k].isNullOrBlank()) merged[k] = v
                    }
                    if (!merged["fb_dtsg"].isNullOrBlank() && !merged["lsd"].isNullOrBlank()) {
                        return merged
                    }
                }
            } catch (_: Exception) {}
        }
        return merged
    }

    private fun metaUpdateEmailAndSendOtp(
        newTempEmail: String,
        wf: String,
        regCookies: MutableMap<String, String>,
        createRes: FastCreateResult
    ): Pair<Boolean, String> {
        val redirectUri = FAST_REDIRECT_URI_BASE.replace("{WF}", wf)
        val refererUrl = "https://auth.meta.com/?waterfall_id=$wf&redirect_uri=${urlEnc(redirectUri)}&source_app_id=2403310080153219&force_reauth=0"
        val tokenPages = listOf(refererUrl, "https://auth.meta.com/?waterfall_id=$wf", "https://auth.meta.com/")

        var fbDtsg = createRes.fbDtsg
        var lsd = createRes.lsd
        var rev = createRes.rev
        var entryNonce = createRes.entryNonce
        var hsi = "7722899177460739182"

        if (fbDtsg.isBlank() || lsd.isBlank()) {
            val fetched = fetchFreshMetaPageTokens(tokenPages, regCookies)
            if (fbDtsg.isBlank()) fbDtsg = fetched["fb_dtsg"].orEmpty()
            if (lsd.isBlank()) lsd = fetched["lsd"].orEmpty()
            if (rev.isBlank()) rev = fetched["rev"].orEmpty()
            if (entryNonce.isBlank()) entryNonce = fetched["entry_nonce"].orEmpty()
            fetched["hsi"]?.takeIf { it.isNotBlank() }?.let { hsi = it }
        }

        for (attempt in 0 until 2) {
            if (attempt == 1) {
                val fetched = fetchFreshMetaPageTokens(tokenPages, regCookies)
                fetched["fb_dtsg"]?.takeIf { it.isNotBlank() }?.let { fbDtsg = it }
                fetched["lsd"]?.takeIf { it.isNotBlank() }?.let { lsd = it }
                fetched["rev"]?.takeIf { it.isNotBlank() }?.let { rev = it }
                fetched["entry_nonce"]?.takeIf { it.isNotBlank() }?.let { entryNonce = it }
                fetched["hsi"]?.takeIf { it.isNotBlank() }?.let { hsi = it }
            }

            if (fbDtsg.isBlank()) fbDtsg = UPDATE_FB_DTSG
            if (lsd.isBlank()) lsd = UPDATE_LSD
            if (rev.isBlank()) rev = UPDATE_REV
            if (entryNonce.isBlank()) entryNonce = UPDATE_ENTRY_NONCE

            val jazoest = if (lsd == UPDATE_LSD) UPDATE_JAZOEST else ("2" + lsd.sumOf { it.code })
            val nowSec = (System.currentTimeMillis() / 1000L).toString()

            val form = linkedMapOf(
                "contact_point" to newTempEmail,
                "event_flow" to "ntm",
                "source_app_id" to "2403310080153219",
                "waterfall_id" to wf,
                "__user" to "0",
                "__a" to "1",
                "__req" to "1e",
                "__hs" to "20811.HYP:frl_comet_auth_pkg.2.1...0",
                "dpr" to "3",
                "__ccg" to "EXCELLENT",
                "__rev" to rev,
                "__s" to "2c7mjm:n9dwch:k72rkz",
                "__hsi" to hsi,
                "__dyn" to "7xe6E5q5U5ObwKBAg5S1Dxu13w8CewSwMwNw9G2S0lW4o0B-q1ew2io2awpUO0n24o5-0Bo7O2l0Fwqo31w9O0H8-U2zxe2GewbS361qw8Xwn82Lw6OyES1Tw8W0Lo6-1FwCwe-1Iw4swUw8S1Tw4-w3C8doW0DE6K",
                "__csr" to "gpBbml5BbmqGZ6HHRGhWCCmFljOYLts8G9UgAyepDhrx7By4qXKEKaBglLGl7yE0rJU046IEQw0xm00toa01SnUsw2PVDwkEy",
                "__hsdp" to "s3IyEI2qxEVpk9hGhBwwg3VxtwdCa0xwgEvwQw2S8dobE2sw0t3U0s7w0H8w9a",
                "__hblp" to "0cu6E8e0FE2ow4jwxwCwVxe4ES0blG2K9xC587S7E2bw3mU0fU82nw0yKw1Mu0azw6LwDwMwKU1ro1D80Ta0bZwhU88",
                "__sjsp" to "s3IyEIps7y6w",
                "__comet_req" to "33",
                "fb_dtsg" to fbDtsg,
                "jazoest" to jazoest,
                "lsd" to lsd,
                "__spin_r" to rev,
                "__spin_b" to "trunk",
                "__spin_t" to nowSec,
                "__jssesw" to "2"
            )

            val headers = mapOf(
                "User-Agent" to UPDATE_UA,
                "Accept-Encoding" to "gzip, deflate",
                "Content-Type" to "application/x-www-form-urlencoded",
                "sec-ch-ua-full-version-list" to "",
                "sec-ch-ua-platform" to "\"Android\"",
                "sec-ch-ua" to "\"Android WebView\";v=\"159\", \"Not/A)Brand\";v=\"8\", \"Chromium\";v=\"159\"",
                "sec-ch-ua-model" to "\"\"",
                "sec-ch-ua-mobile" to "?1",
                "x-asbd-id" to "359341",
                "x-fb-entry-nonce" to entryNonce,
                "x-fb-lsd" to lsd,
                "sec-ch-prefers-color-scheme" to "light",
                "sec-ch-ua-platform-version" to "\"\"",
                "origin" to "https://auth.meta.com",
                "x-requested-with" to "mark.via.gp",
                "sec-fetch-site" to "same-origin",
                "sec-fetch-mode" to "cors",
                "sec-fetch-dest" to "empty",
                "referer" to refererUrl,
                "accept-language" to "en-US,en;q=0.9",
                "priority" to "u=1, i",
                "Cookie" to formatCookieMap(regCookies)
            )

            try {
                val (code, raw) = httpCallWithCookies("POST", META_UPDATE_EMAIL_URL, headers, encodeForm(form), regCookies, followRedirects = true)
                if (code >= 400 || code == 0) {
                    if (attempt == 0) continue
                    return false to "HTTP $code: ${raw.take(160)}"
                }
                val body = raw.trim().removePrefix("for (;;);").trim()
                if (body.startsWith("<")) {
                    if (attempt == 0) continue
                    return false to "HTML response ($code)"
                }
                var errMsg = ""
                try {
                    val j = JSONObject(body)
                    val errTop = j.optString("errorDescription", "")
                        .ifBlank { j.optString("errorSummary", "") }
                        .ifBlank { j.optString("error", "") }
                    if (errTop.isNotBlank() && errTop != "null" && errTop != "0") {
                        errMsg = errTop.take(160)
                    } else {
                        val pl = j.optJSONObject("payload")
                        val errPl = pl?.optString("error_message", "")
                            ?.ifBlank { pl.optString("error", "") }
                            .orEmpty()
                        if (errPl.isNotBlank() && errPl != "null" && errPl != "0") {
                            errMsg = errPl.take(160)
                        }
                    }
                } catch (_: Exception) {}

                if (errMsg.isBlank()) {
                    return true to "HTTP $code"
                }

                val lowErr = errMsg.lowercase(Locale.US)
                if (attempt == 0 && (lowErr.contains("closing and re-opening") || lowErr.contains("try again") || lowErr.contains("session"))) {
                    continue
                }
                return false to errMsg
            } catch (e: Exception) {
                if (attempt == 0) continue
                return false to (e.message ?: "net err")
            }
        }
        return false to "email update failed"
    }

    // ─── MUSE LOGIN ──────────────────────────────────────
    private fun extractMuseCsrf(cookies: Map<String, String>): String {
        val v = cookies[MUSE_CSRF_COOKIE] ?: return ""
        return v.substringBefore(".")
    }

    private fun musePost(
        cookies: MutableMap<String, String>,
        waterfall: String,
        primaryUrl: String,
        altUrl: String,
        payloadJson: String
    ): Pair<Int, String> {
        val targets = listOf(
            primaryUrl to mapOf("Host" to "muse.ai"),
            primaryUrl to emptyMap(),
            altUrl to emptyMap()
        )
        var lastErr = "unknown"
        for ((u, extraH) in targets) {
            val h = LinkedHashMap<String, String>()
            h["User-Agent"] = MUSE_UA
            h["Accept"] = "*/*"
            h["Accept-Language"] = "en-US,en;q=0.9"
            h["Content-Type"] = "application/json"
            h["x-hatch-waterfall-id"] = waterfall
            h["x-hatch-csrf-token"] = extractMuseCsrf(cookies)
            h["x-hatch-caa-reg-entry-point"] = "login_home"
            h["sec-ch-ua"] = "\"Chromium\";v=\"158\", \"Not.A/Brand\";v=\"24\", \"Android WebView\";v=\"158\""
            h["sec-ch-ua-mobile"] = "?1"
            h["sec-ch-ua-platform"] = "\"Android\""
            h["Origin"] = "https://muse.ai"
            h["Referer"] = "https://muse.ai/"
            h["Sec-Fetch-Site"] = "same-origin"
            h["Sec-Fetch-Mode"] = "cors"
            h["Sec-Fetch-Dest"] = "empty"
            h["X-Requested-With"] = "mark.via.gp"
            h["Cookie"] = formatCookieMap(cookies)
            h.putAll(extraH)

            val (code, body) = httpCallWithCookies("POST", u, h, payloadJson, cookies, followRedirects = true)
            if (code > 0) return code to body
            lastErr = body
        }
        return 0 to lastErr
    }

    private fun museLoginSendWithRetry(
        cookies: MutableMap<String, String>,
        waterfall: String,
        email: String,
        preferredRegion: String
    ): Pair<Boolean, String> {
        val regions = ArrayList<String>()
        if (preferredRegion.isNotBlank()) regions.add(preferredRegion)
        for (r in listOf("CA", "US", "BD", "UK", "PH", "IN")) {
            if (!regions.contains(r)) regions.add(r)
        }
        for (attempt in 0 until 2) {
            for (reg in regions) {
                val payload = JSONObject().put("contact_point", email).put("region", reg).toString()
                val (code, body) = musePost(cookies, waterfall, MUSE_SEND_OTP_URL, MUSE_SEND_OTP_ALT, payload)
                if (code in 200..399) {
                    try {
                        val j = JSONObject(body)
                        if (j.optBoolean("has_muse_account", false)) return false to "ALREADY_EXISTS"
                        val st = j.optString("registration_state", "otp_sent")
                        if (st == "otp_sent" || st == "logged_in") return true to st
                        val err = j.optString("error", "").ifBlank { j.optString("message", "") }.ifBlank { j.optString("detail", "") }
                        if (err.isNotBlank()) continue
                        return true to st
                    } catch (_: Exception) {
                        return true to "otp_sent"
                    }
                }
                Thread.sleep(800L + rng.nextInt(400))
            }
            if (attempt == 0) Thread.sleep(1500L)
        }
        return false to "all regions failed"
    }

    private fun museLoginConfirmWithRetry(
        cookies: MutableMap<String, String>,
        waterfall: String,
        otp: String
    ): Pair<Boolean, String> {
        val cleanOtp = otp.replace(Regex("\\D"), "")
        val payload = JSONObject().put("otp_code", cleanOtp).toString()
        var lastErr = ""
        for (attempt in 0 until 3) {
            val (code, body) = musePost(cookies, waterfall, MUSE_CONFIRM_OTP_URL, MUSE_CONFIRM_OTP_ALT, payload)
            if (code in 200..399) return true to "ok"
            lastErr = if (code > 0) "HTTP $code" else body.take(80)
            if (code in 400..499) return false to lastErr
            Thread.sleep(1500L + attempt * 1000L)
        }
        return false to lastErr
    }

    // ─── ISOLATED META FORGOT SESSION ────────────────────
    private inner class IsolatedMetaSession(museCookie: String) {
        private val cookies = LinkedHashMap<String, String>()
        private var lsd: String = ""
        private var jazoest: String = ""
        private var rev: String = "1049721894"
        private var hsi: String = ""
        private val waterfall: String = UUID.randomUUID().toString()

        init {
            val parsed = parseCookieMap(museCookie)
            parsed["dpr"]?.let { cookies["dpr"] = it }
            parsed["wd"]?.let { cookies["wd"] = it }
        }

        fun init(idx: Int) {
            val h = LinkedHashMap<String, String>()
            h["User-Agent"] = META_FORGOT_UA
            h["Accept"] = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
            h["Accept-Encoding"] = "gzip, deflate"
            h["Accept-Language"] = "en-US,en;q=0.9"
            h["sec-ch-ua-platform"] = "\"Android\""
            h["sec-ch-ua"] = "\"Android WebView\";v=\"153\", \"Not_A Brand\";v=\"8\", \"Chromium\";v=\"153\""
            h["sec-ch-ua-mobile"] = "?1"
            h["sec-ch-prefers-color-scheme"] = "light"
            h["upgrade-insecure-requests"] = "1"
            h["sec-fetch-site"] = "none"
            h["sec-fetch-mode"] = "navigate"
            h["sec-fetch-user"] = "?1"
            h["sec-fetch-dest"] = "document"
            if (cookies.isNotEmpty()) h["Cookie"] = formatCookieMap(cookies)

            val (code, body) = httpCallWithCookies("GET", META_FORGOT_PAGE, h, null, cookies, followRedirects = true)
            logMsg(idx, "[meta] init → $code")

            val foundLsd = Regex("\"LSD\",\\[\\],\\{\"token\":\"([^\"]+)\"\\}").find(body)?.groupValues?.get(1)
                ?: Regex("name=\"lsd\"\\s+value=\"([^\"]+)\"").find(body)?.groupValues?.get(1)
                ?: Regex("\"lsd\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1)
                ?: throw RuntimeException("LSD not found")

            lsd = foundLsd
            jazoest = "2" + lsd.sumOf { it.code }
            rev = Regex("\"__spin_r\":(\\d+)").find(body)?.groupValues?.get(1)
                ?: Regex("\"server_revision\":(\\d+)").find(body)?.groupValues?.get(1)
                ?: "1049721894"
            hsi = Regex("\"hsi\":\"(\\d+)\"").find(body)?.groupValues?.get(1)
                ?: Regex("\"__hsi\":\"(\\d+)\"").find(body)?.groupValues?.get(1)
                ?: "7${100000000000000000L + (Math.abs(rng.nextLong()) % 899999999999999999L)}"

            if (!cookies.containsKey("datr")) {
                val letter = "ABCDEF"[rng.nextInt(6)]
                cookies["datr"] = "${randHex(2)}$letter${randHex(21)}"
            }
        }

        private fun post(url: String, reqTag: String, extra: Map<String, String>): Pair<Int, String> {
            val nowSec = (System.currentTimeMillis() / 1000L).toString()
            val nowFloat = String.format(Locale.US, "%.3f", System.currentTimeMillis() / 1000.0)
            val data = linkedMapOf(
                "qpl_join_id" to "f${randHex(15)}",
                "caa_event_flow" to "account_recovery",
                "csi" to "",
                "event_client_time" to nowFloat,
                "waterfall_id" to waterfall,
                "__user" to "0", "__a" to "1", "__req" to reqTag,
                "__hs" to "20734.HYP:comet_plat_default_pkg.2.1...0",
                "dpr" to "2", "__ccg" to "EXCELLENT", "__rev" to rev,
                "__s" to "${randHex(6)}:mlpqfp:ut5t6a",
                "__hsi" to hsi,
                "__dyn" to "7xe6E5q5U5ObwKBAg5S1Dxu13w8CewSwMwNw9G2S0lW4o0B-q1ew2io2awpUO0n24o5-0Bo7O2l0Fwqo31w9O0H8-U2zxe2GewbS361qw8Xwn82Lw6OyES1Tw8W0Lo6-1FwCwe-1Iwqo5u1qwUw8S1Tw4-w3C8doW",
                "__csr" to "hYbi8z5hlhYlaTlXuJqJv9ikBbuZuKDQaHLPLRZd4EGPlp-BRAWbpdHVSfXC_h8OaJeOkXF5gB997_QpVKFkhypp9Al2AalyqVEoajXDhFEKjxei4VA7EJ1q2a5EB1PBhGwm8jxqcAG4EvG5Eeo4iE4-0zo2Qxe5E2mwIwmU2Zws8564Utzo1q8gwxwiU3owa60C86y363eu0um0pm1gw6hwc-0b4w0Fwxu014Yw0jf80P60a7w2E801-oGo1AWGE0YK0iG0hC0ajw18OU0atU_g041a0b3G05XobC0bHg",
                "__hsdp" to "gbWf44su2iKdUhwUx22-0N81zU0Z208Mg2Pw91N0022cw7kw0rbE0c9818U0X-05-E0ryw1Jm0jq03oe4o1qQ1MUW",
                "__hblp" to "01F208yw2eo0zi02Fi1-w0AHw29UbE0v9w7kw2yE0vXCws80pqwfa062E0Jq02Sq0Lo1Eo0PGq0fGw7AwkE0_m0O808Qo1dE1ro0msw1EG0mJ1O",
                "__sjsp" to "gbWf44iNE9aUTx619wLwci0o-0fgw2c40IU2gsg",
                "__comet_req" to "1",
                "lsd" to lsd,
                "jazoest" to jazoest,
                "__spin_r" to rev,
                "__spin_b" to "trunk",
                "__spin_t" to nowSec,
                "__jssesw" to "1"
            )
            data.putAll(extra)

            val h = LinkedHashMap<String, String>()
            h["User-Agent"] = META_FORGOT_UA
            h["Accept"] = "*/*"
            h["Accept-Encoding"] = "gzip, deflate"
            h["Accept-Language"] = "en-US,en;q=0.9"
            h["Content-Type"] = "application/x-www-form-urlencoded"
            h["sec-ch-ua-platform"] = "\"Android\""
            h["sec-ch-ua"] = "\"Android WebView\";v=\"153\", \"Not_A Brand\";v=\"8\", \"Chromium\";v=\"153\""
            h["sec-ch-ua-mobile"] = "?1"
            h["x-asbd-id"] = "359341"
            h["x-fb-lsd"] = lsd
            h["sec-ch-prefers-color-scheme"] = "light"
            h["Origin"] = "https://auth.meta.com"
            h["X-Requested-With"] = "mark.via.gp"
            h["Sec-Fetch-Site"] = "same-origin"
            h["Sec-Fetch-Mode"] = "cors"
            h["Sec-Fetch-Dest"] = "empty"
            h["Referer"] = META_FORGOT_PAGE
            h["Cookie"] = formatCookieMap(cookies)

            return httpCallWithCookies("POST", url, h, encodeForm(data), cookies, followRedirects = false)
        }

        private fun safeJson(raw: String): JSONObject? {
            val s = raw.trim().removePrefix("for (;;);").trim()
            if (s.isEmpty() || s.startsWith("<")) return null
            return try { JSONObject(s) } catch (_: Exception) { null }
        }

        fun handleForgot(email: String): Triple<Boolean, String, String> {
            val (st, body) = post(META_HANDLE_FORGOT, "8", mapOf("contact_point" to email))
            val j = safeJson(body) ?: return Triple(false, "", "HTML/bad JSON ($st)")
            val cps = j.optJSONObject("payload")
                ?.optJSONObject("initiate_view_data")
                ?.optJSONArray("all_cps")
            if (cps == null || cps.length() == 0) {
                return Triple(false, "", j.optString("error", "not found").take(140))
            }
            val first = cps.optJSONObject(0) ?: return Triple(false, "", "empty cp")
            val enc = first.optString("encrypted_cp", "")
            val disp = first.optString("display_cp", email)
            return if (enc.isNotBlank()) Triple(true, enc, disp) else Triple(false, "", "No encrypted_cp")
        }

        fun sendNonce(encCp: String): Pair<Boolean, String> {
            val (st, body) = post(
                META_SEND_NONCE,
                "h",
                mapOf("contact_point" to encCp, "is_contact_point_encrypted" to "true")
            )
            return if (st == 200) true to "ok" else false to body.take(140)
        }

        fun validateNonce(encCp: String, otp: String): Triple<Boolean, String, String> {
            val clean = otp.replace(Regex("\\D"), "")
            val (st, body) = post(
                META_VALIDATE_NONCE,
                "p",
                mapOf("contact_point" to encCp, "is_contact_point_encrypted" to "true", "nonce" to clean)
            )
            val j = safeJson(body) ?: return Triple(false, "", "Bad JSON ($st)")
            val pl = j.optJSONObject("payload")
            val acc = pl?.optString("account_id", "").orEmpty()
            val sel = pl?.optJSONArray("account_selector_data")
            val encAcc = if (sel != null && sel.length() > 0) sel.optJSONObject(0)?.optString("encrypted_account_id", "").orEmpty() else ""
            if (acc.isBlank() || encAcc.isBlank()) {
                return Triple(false, "", j.optString("error", "OTP wrong").take(150))
            }
            return Triple(true, encAcc, acc)
        }

        fun updatePassword(encCp: String, encAccId: String, otp: String, pwd: String): Pair<Boolean, String> {
            val ts = System.currentTimeMillis() / 1000L
            val encoded = "#PWD_BROWSER:0:$ts:$pwd"
            val (st, body) = post(
                META_UPDATE_PASSWORD,
                "w",
                mapOf(
                    "contact_point" to encCp,
                    "csi" to "",
                    "encrypted_account_id" to encAccId,
                    "is_contact_point_encrypted" to "true",
                    "is_parental_consent_flow" to "false",
                    "native_sso_etoken" to "",
                    "new_password" to encoded,
                    "nonce" to otp.replace(Regex("\\D"), ""),
                    "stay_logged_in" to "true"
                )
            )
            val j = safeJson(body) ?: return false to "Bad JSON ($st)"
            val err1 = j.optString("error", "")
            if (err1.isNotBlank() && err1 != "null" && err1 != "0") return false to err1.take(150)
            val err2 = j.optJSONObject("payload")?.optString("error", "").orEmpty()
            if (err2.isNotBlank() && err2 != "null" && err2 != "0") return false to err2.take(150)
            return if (st == 200) true to "ok" else false to body.take(150)
        }
    }

    // ─── HTTP HELPERS (DIRECT CONNECTION — NO PROXY) ────
    private fun httpCall(
        method: String,
        urlStr: String,
        headers: Map<String, String>,
        body: String?
    ): Pair<Int, String> {
        return httpCallWithCookies(method, urlStr, headers, body, null, followRedirects = true)
    }

    private fun httpCallWithCookies(
        method: String,
        urlStr: String,
        headers: Map<String, String>,
        body: String?,
        cookieStore: MutableMap<String, String>?,
        followRedirects: Boolean
    ): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 25000
                readTimeout = 25000
                instanceFollowRedirects = followRedirects
                for ((k, v) in headers) setRequestProperty(k, v)
                if (body != null && method != "GET" && method != "HEAD") {
                    doOutput = true
                    outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
            }
            val code = conn.responseCode
            if (cookieStore != null) {
                val headerFields = conn.headerFields
                for ((k, vals) in headerFields) {
                    if (k != null && k.equals("Set-Cookie", ignoreCase = true)) {
                        for (rawCookie in vals) {
                            val firstPart = rawCookie.substringBefore(";").trim()
                            val eq = firstPart.indexOf('=')
                            if (eq > 0) {
                                val ckName = firstPart.substring(0, eq).trim()
                                val ckVal = firstPart.substring(eq + 1).trim()
                                if (ckName.isNotBlank() && ckVal != "deleted") {
                                    cookieStore[ckName] = ckVal
                                }
                            }
                        }
                    }
                }
            }
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            code to readStream(stream, conn.contentEncoding)
        } catch (e: Exception) {
            0 to (e.message ?: "net error")
        } finally {
            conn?.disconnect()
        }
    }

    private fun readStream(stream: InputStream?, encoding: String?): String {
        if (stream == null) return ""
        val actual = if (encoding?.equals("gzip", ignoreCase = true) == true) GZIPInputStream(stream) else stream
        return actual.use { input ->
            val baos = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var len: Int
            while (input.read(buf).also { len = it } != -1) {
                baos.write(buf, 0, len)
            }
            baos.toString("UTF-8")
        }
    }

    private fun parseCookieMap(raw: String): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        for (p in raw.split(";")) {
            val s = p.trim()
            val eq = s.indexOf('=')
            if (eq > 0) {
                map[s.substring(0, eq).trim()] = s.substring(eq + 1).trim()
            }
        }
        return map
    }

    private fun formatCookieMap(map: Map<String, String>): String {
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun encodeForm(fields: Map<String, String>): String {
        return fields.entries.joinToString("&") { (k, v) -> "${urlEnc(k)}=${urlEnc(v)}" }
    }

    private fun urlEnc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun randHex(n: Int): String {
        val hex = "0123456789abcdef"
        val sb = StringBuilder(n)
        for (i in 0 until n) sb.append(hex[rng.nextInt(16)])
        return sb.toString()
    }

    companion object {
        private const val KEY_MUSE_COOKIE = "creator_muse_cookie"
        private const val KEY_META_COOKIE = "creator_meta_cookie"
        private const val KEY_REGION = "creator_region"
        private const val KEY_COUNT = "creator_count"

        private const val MAIL_BASE = "https://temp-mail-9es6.vercel.app"
        private const val MUSE_CSRF_COOKIE = "hatch_native_auth_csrf"

        private const val MUSE_SEND_OTP_URL = "https://auth.meta.com/api/auth/native/send-otp"
        private const val MUSE_CONFIRM_OTP_URL = "https://api.muse.ai/api/auth/native/confirm-otp"
        private const val MUSE_SEND_OTP_ALT = "https://muse.ai/api/auth/native/send-otp"
        private const val MUSE_CONFIRM_OTP_ALT = "https://muse.ai/api/auth/native/confirm-otp"

        private const val META_REGISTER_URL = "https://auth.meta.com/login/device-based/kadabra-register-save-credentials/"
        private const val META_UPDATE_EMAIL_URL = "https://auth.meta.com/api/update-email-and-send-otp/"
        private const val META_FORGOT_PAGE = "https://auth.meta.com/forgot_password/"
        private const val META_HANDLE_FORGOT = "https://auth.meta.com/api/reset-password/handle-forgot-password/"
        private const val META_SEND_NONCE = "https://auth.meta.com/api/reset-password/send-nonce/"
        private const val META_VALIDATE_NONCE = "https://auth.meta.com/api/reset-password/validate-nonce/"
        private const val META_UPDATE_PASSWORD = "https://auth.meta.com/api/reset-password/update-password/"

        private const val MUSE_UA =
            "Mozilla/5.0 (Linux; Android 16; Infinix X6886 Build/BP2A.250605.031.A3) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.8127.92 Mobile Safari/537.36"
        private const val META_FORGOT_UA =
            "Mozilla/5.0 (Linux; Android 12; itel S665L Build/SP1A.210812.016) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/153.0.8010.39 Mobile Safari/537.36"
        private const val FAST_UA =
            "Mozilla/5.0 (Linux; Android 16; Infinix X6886 Build/BP2A.250605.031.A3) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.8154.107 Mobile Safari/537.36"
        private const val UPDATE_UA =
            "Mozilla/5.0 (Linux; Android 16; Infinix X6886 Build/BP2A.250605.031.A3) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.8154.107 Mobile Safari/537.36"

        private const val FAST_LSD = "AdT-5GuJ1Y2ygYZtblkL19-qCR0"
        private const val FAST_JAZOEST = "22166"
        private const val FAST_REV = "1060288859"
        private const val FAST_ENTRY_NONCE = "mxFT0Rei"

        private const val UPDATE_LSD = "AdRH5wQCmzq6XljIwCQ3wcoOdkI"
        private const val UPDATE_JAZOEST = "25077"
        private const val UPDATE_REV = "1060696341"
        private const val UPDATE_ENTRY_NONCE = "BPtdp792"
        private const val UPDATE_FB_DTSG = "NAfwaTV5K1booCK0I5d0FJXT3l4pxM4Ch62bdUFI9i1b-u1HJt1S4Fw:22:1798127613"

        private const val FAST_REG_INTEGRITY =
            "Q8W2BUnjWUEdMb-W8zdGgGQjZiu02nceKd4K6DjViZTf_DQ8tYTLNGC1tqYRa3mbHmtFbLKxzTw" +
            "SzWd3xjK5mrgoXXS0kY_bHBT9JxnxkM7Jxydl-XqLJeB5v8acUT2cWQVSqCTBRjWMI7NhuYKa-P" +
            "OLteA2Q1xw-cvYOLlRrNGSCqYgR-J8_Z0Bpbs42HBUSCty8Tg56HIKJZWMluIq5i9lmBRNVQW1K" +
            "hZEq89m_nQtynnJaYroQxZo7XUIH-fbwW2FMznYZf1Tjik_4t8WFbqNFqFIWoG-5OSgMC34cNqCS" +
            "QLxB4GuvmpRD68d0HIpYzmeOahHDn1Mn0H83P_nEeWCGZqA2rsJAwLeRNm_Jv4_Ssku18GBjhqivf" +
            "nDji4pNQ|kregenc"
        private const val FAST_REDIRECT_URI_BASE =
            "https://auth.meta.com/oidc/?app_id=2403310080153219" +
            "&redirect_uri=https%3A%2F%2Fauth.meta.ai%2Fmodel_api" +
            "&response_type=code&scope=openid%2Blinking" +
            "&state=eyJjc3JmX3Rva2VuIjoicDM1NDNlUFlTU25WbEo2Qm1yWHdBSlM0VEdPS0RvLV81VG0tNU9Ud0pWUSIs" +
            "InJlZGlyZWN0X3RvIjoiaHR0cHM6Ly9kZXYubWV0YS5haS9hcGkvYXV0aC9jYWxsYmFjaz9hdHRlbXB0" +
            "X2lkPWI5MWJhNTJlZTYzNTJjZTExNTFhYWRmYjkxYTIwYzNlIiwiZXh0cmFfcGFyYW1zIjp7InByb3Zp" +
            "ZGVyIjoibWEiLCJyZXF1ZXN0X2lkIjoiMTIxZDlkZTctN2U4MS00OTY5LWI2OTEtMjM2ZTIwNjBhYTFm" +
            "IiwiYXV0aF9hdHRlbXB0X2lkIjoiMTIxZDlkZTctN2U4MS00OTY5LWI2OTEtMjM2ZTIwNjBhYTFmIn19" +
            "&waterfall_id={WF}&code_challenge=AEYyt7oPUvjJfPVWXXYxmrKTsQ6qUo0Nabbjjz0aWoE" +
            "&code_challenge_method=S256"

        private val BLOCKED_OTPS = setOf(
            "123456", "141818", "141821", "141824", "141819", "999999", "0000",
            "141820", "141827", "141822", "111111", "141823", "222222", "000000",
            "141826", "141825", "123123", "00000"
        )
    }
}