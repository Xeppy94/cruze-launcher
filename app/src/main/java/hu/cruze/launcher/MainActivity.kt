package hu.cruze.launcher

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject

/**
 * A launcher egyetlen Activity-je: egy teljes képernyős WebView, amiben a
 * HTML/CSS/JS felület fut (assets/web). A natív funkciókat a [HeadUnitBridge]
 * adja `window.HeadUnit` néven; a natív oldal eseményeit az [emit] küldi a
 * `window.hu._emit(név, adat)` függvénynek.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    lateinit var bridge: HeadUnitBridge
        private set
    lateinit var voice: VoiceAssistant
        private set
    lateinit var media: MediaWatcher
        private set
    lateinit var location: LocationWatcher
        private set
    lateinit var updater: Updater
        private set

    private val main = Handler(Looper.getMainLooper())
    private var pendingReload = false
    private val periodicCheck = object : Runnable {
        override fun run() {
            updater.checkForUpdate(silent = true)
            main.postDelayed(this, UPDATE_INTERVAL_MS)
        }
    }

    private var pageReady = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Debug buildben a WebView Chrome-ból vizsgálható: chrome://inspect (ADB-n át)
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        media = MediaWatcher(this) { emit("media", it) }
        location = LocationWatcher(this) { emit("location", it) }
        bridge = HeadUnitBridge(this)
        updater = Updater(this)
        voice = VoiceAssistant(this)

        // A felület (/ui/) a letöltött, frissebb változatból jön, ha van; különben a beépítettből.
        val downloaded = WebViewAssetLoader.InternalStoragePathHandler(this, updater.webDir)
        val bundled = WebViewAssetLoader.AssetsPathHandler(this)
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/ui/") { path ->
                if (updater.hasDownloadedWeb()) downloaded.handle(path) else bundled.handle("web/$path")
            }
            .build()

        webView = WebView(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false

            addJavascriptInterface(bridge, "HeadUnit")

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView, request: WebResourceRequest
                ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)

                override fun shouldOverrideUrlLoading(
                    view: WebView, request: WebResourceRequest
                ): Boolean {
                    // Csak a saját felület töltődhet be a WebView-ba; minden más link
                    // külső appban nyílik meg.
                    if (request.url.host == WebViewAssetLoader.DEFAULT_DOMAIN) return false
                    runCatching {
                        startActivity(Intent(Intent.ACTION_VIEW, request.url)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    return true
                }

                override fun onPageFinished(view: WebView, url: String) {
                    pageReady = true
                    media.pushCurrent()
                    location.pushLast()
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
                    Log.d(TAG, "JS ${m.messageLevel()}: ${m.message()} (${m.sourceId()}:${m.lineNumber()})")
                    return true
                }
            }
        }
        setContentView(webView)
        webView.loadUrl(START_URL)

        // Launcherként a "vissza" nem lépteti ki az appot: a felület kapja meg.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = emit("back", JSONObject())
        })

        ensureLocationPermission()

        // Frissítés keresése indulás után 15 mp-cel, majd 6 óránként.
        main.postDelayed(periodicCheck, 15_000)
    }

    /** Az Updater hívja, ha új felület érkezett: álló autóban azonnal, menet közben később tölt újra. */
    fun onWebUpdated() = runOnUiThread {
        val speed = location.last()?.optDouble("speedKmh") ?: 0.0
        if (speed < 3) webView.reload() else pendingReload = true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // HOME gomb, miközben már a launcher van elöl: vissza a főoldalra.
        if (intent.hasCategory(Intent.CATEGORY_HOME)) emit("home", JSONObject())
    }

    override fun onResume() {
        super.onResume()
        media.start()          // újrapróbálja, ha közben megadták az értesítés-hozzáférést
        location.start()
        voice.onResume()
        if (pendingReload) { pendingReload = false; webView.reload() }
        emit("resume", JSONObject())
    }

    override fun onPause() {
        voice.onPause()
        super.onPause()
    }

    /** A kormány / fejegység hang- vagy keresőgombja indítja az asszisztenst. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOICE_ASSIST || keyCode == KeyEvent.KEYCODE_SEARCH ||
            keyCode == KeyEvent.KEYCODE_ASSIST) {
            voice.start(); return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        voice.destroy()
        main.removeCallbacks(periodicCheck)
        media.stop()
        location.stop()
        webView.destroy()
        super.onDestroy()
    }

    /** Esemény küldése a JS-nek. Bármelyik szálról hívható. */
    fun emit(event: String, data: JSONObject) {
        if (!pageReady) return
        val js = "window.hu && window.hu._emit(${JSONObject.quote(event)}, $data)"
        runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    // --- Engedélyek ---------------------------------------------------------------

    private fun ensureLocationPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                REQ_LOCATION
            )
        }
    }

    fun hasMicPermission() = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

    fun requestMicPermission() =
        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == REQ_LOCATION) location.start()
        if (code == REQ_MIC && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) voice.start()
    }

    fun openAppDetails() {
        startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null)))
    }

    companion object {
        const val TAG = "CruzeLauncher"
        private const val REQ_LOCATION = 1
        private const val REQ_MIC = 2
        private const val START_URL = "https://${WebViewAssetLoader.DEFAULT_DOMAIN}/ui/index.html"
        private const val UPDATE_INTERVAL_MS = 6 * 60 * 60 * 1000L
    }
}
