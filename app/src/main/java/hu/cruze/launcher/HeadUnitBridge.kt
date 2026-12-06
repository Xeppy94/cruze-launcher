package hu.cruze.launcher

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * A JS felől `window.HeadUnit.<metódus>(...)` néven hívható natív funkciók.
 *
 * Szabályok:
 *  - Minden metódus a WebView saját szálán fut (nem a fő szálon), ezért ami UI-t
 *    vagy Activity-t indít, az runOnUiThread-en megy.
 *  - Csak String / Boolean / szám / void típust adunk vissza; összetett adat JSON-szövegként.
 */
class HeadUnitBridge(private val activity: MainActivity) {

    private val pm get() = activity.packageManager

    // --- Rendszer ------------------------------------------------------------------

    @JavascriptInterface
    fun getDeviceInfo(): String {
        val dm = activity.resources.displayMetrics
        return JSONObject()
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("board", Build.BOARD)
            .put("hardware", Build.HARDWARE)
            .put("android", Build.VERSION.RELEASE)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("build", Build.DISPLAY)
            .put("screen", "${dm.widthPixels}x${dm.heightPixels}@${dm.densityDpi}dpi")
            .put("appVersion", BuildConfigCompat.versionName(activity))
            .toString()
    }

    @JavascriptInterface
    fun log(message: String) = Log.i(MainActivity.TAG, "JS: $message")

    @JavascriptInterface
    fun openSystemSettings() = start(Intent(Settings.ACTION_SETTINGS))

    @JavascriptInterface
    fun openAppSettings() = activity.runOnUiThread { activity.openAppDetails() }

    // --- Frissítés ---------------------------------------------------------------

    /** { version, nativeHash, webHash, updates, latest } */
    @JavascriptInterface
    fun getVersionInfo(): String = activity.updater.versionInfo().toString()

    /** Kézi ellenőrzés; az eredmény "update" eseményként jön. */
    @JavascriptInterface
    fun checkForUpdate() = activity.updater.checkForUpdate(silent = false)

    /** A megtalált új app-verzió telepítése (az Android rákérdez). */
    @JavascriptInterface
    fun installUpdate() = activity.updater.installApk()

    // --- Appok --------------------------------------------------------------------

    /** Az indítható appok listája: [{ "pkg": "...", "label": "..." }], ABC-sorrendben. */
    @JavascriptInterface
    fun listApps(): String {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val arr = JSONArray()
        pm.queryIntentActivities(intent, 0)
            .filter { it.activityInfo.packageName != activity.packageName }
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }
            .forEach { (pkg, label) -> arr.put(JSONObject().put("pkg", pkg).put("label", label)) }
        return arr.toString()
    }

    /** Az app ikonja data: URL-ként (PNG), vagy üres szöveg, ha nincs ilyen app. */
    @JavascriptInterface
    fun getAppIcon(pkg: String, sizePx: Int): String = runCatching {
        val d = pm.getApplicationIcon(pkg)
        val size = sizePx.coerceIn(24, 256)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, size, size)
        d.draw(Canvas(bmp))
        "data:image/png;base64," + bmp.toBase64(Bitmap.CompressFormat.PNG)
    }.getOrDefault("")

    @JavascriptInterface
    fun isInstalled(pkg: String): Boolean =
        runCatching { pm.getPackageInfo(pkg, 0); true }.getOrDefault(false)

    @JavascriptInterface
    fun launchApp(pkg: String): Boolean {
        val intent = pm.getLaunchIntentForPackage(pkg) ?: return false
        return start(intent)
    }

    // --- Navigáció ----------------------------------------------------------------

    /**
     * Navigáció indítása. app: "maps" | "waze" | "" (a rendszer választ).
     * A query lehet cím ("Budapest, Andrássy út 1") vagy "lat,lon".
     */
    @JavascriptInterface
    fun navigate(query: String, app: String): Boolean {
        val q = Uri.encode(query)
        val intent = when (app) {
            "maps" -> Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$q"))
                .setPackage(PKG_MAPS)
            "waze" -> Intent(Intent.ACTION_VIEW, Uri.parse("https://waze.com/ul?q=$q&navigate=yes"))
                .setPackage(PKG_WAZE)
            else -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$q"))
        }
        return start(intent)
    }

    // --- Média --------------------------------------------------------------------

    /** action: "play" | "pause" | "toggle" | "next" | "prev" */
    @JavascriptInterface
    fun media(action: String) = activity.media.control(action)

    /** Hangerő a zenei csatornán: "up" | "down" | "mute". A rendszer saját hangerő-sávja is megjelenik. */
    @JavascriptInterface
    fun volume(dir: String) {
        val am = activity.getSystemService(AudioManager::class.java)
        val adj = when (dir) {
            "up" -> AudioManager.ADJUST_RAISE
            "down" -> AudioManager.ADJUST_LOWER
            else -> AudioManager.ADJUST_TOGGLE_MUTE
        }
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, adj, AudioManager.FLAG_SHOW_UI)
    }

    /** Az aktuálisan szóló média adatai JSON-ként (ugyanaz, mint a "media" esemény). */
    @JavascriptInterface
    fun getNowPlaying(): String = activity.media.current().toString()

    /** Igaz, ha megkaptuk az értesítés-hozzáférést (kell a többi app MediaSession-jéhez). */
    @JavascriptInterface
    fun hasMediaAccess(): Boolean = activity.media.hasAccess()

    @JavascriptInterface
    fun openMediaAccessSettings() =
        start(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))

    /**
     * Hangkeresés-szerű lejátszás: pl. playFromSearch("Queen Bohemian Rhapsody", "").
     * Alapból a YouTube Music kapja (MEDIA_PLAY_FROM_SEARCH).
     */
    @JavascriptInterface
    fun playFromSearch(query: String, pkg: String): Boolean {
        val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .putExtra(SearchManager.QUERY, query)
            .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            .setPackage(pkg.ifBlank { PKG_YT_MUSIC })
        return start(intent)
    }

    // --- Helyzet ------------------------------------------------------------------

    /** Utolsó ismert helyzet JSON-ként (ugyanaz, mint a "location" esemény), vagy "{}". */
    @JavascriptInterface
    fun getLastLocation(): String = activity.location.last()?.toString() ?: "{}"

    // --- Hangasszisztens ---------------------------------------------------------------

    @JavascriptInterface
    fun startVoice() = activity.runOnUiThread { activity.voice.start() }

    @JavascriptInterface
    fun stopVoice() = activity.runOnUiThread { activity.voice.stop() }

    /** { hasApiKey, wakeWord, recognizer, state } — maga a kulcs sosem jön vissza a JS-nek. */
    @JavascriptInterface
    fun getAssistantSettings(): String = activity.voice.settings().toString()

    /** A Claude API-kulcs mentése a készüléken (üres szöveg törli). */
    @JavascriptInterface
    fun setApiKey(key: String) = activity.voice.setApiKey(key)

    /** A felület (OSM-ből) jelenti az aktuális út sebességkorlátját; az asszisztens is tudja. 0 = ismeretlen. */
    @JavascriptInterface
    fun setSpeedLimit(limit: Int, road: String) = activity.voice.setRoadInfo(limit, road)

    /** Otthon ("home") vagy munkahely ("work") címe a "vigyél haza" típusú parancsokhoz. */
    @JavascriptInterface
    fun setPlace(name: String, address: String) = activity.voice.setPlace(name, address)

    @JavascriptInterface
    fun setWakeWord(enabled: Boolean) { activity.voice.wakeWordEnabled = enabled }

    // --- Segédek ------------------------------------------------------------------

    private fun start(intent: Intent): Boolean = try {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        activity.runOnUiThread {
            try { activity.startActivity(intent) }
            catch (e: ActivityNotFoundException) { Log.w(MainActivity.TAG, "Nincs app ehhez: $intent") }
        }
        intent.resolveActivity(pm) != null
    } catch (e: Exception) {
        Log.w(MainActivity.TAG, "Indítás sikertelen", e)
        false
    }

    companion object {
        const val PKG_YT_MUSIC = "com.google.android.apps.youtube.music"
        const val PKG_YOUTUBE = "com.google.android.youtube"
        const val PKG_MAPS = "com.google.android.apps.maps"
        const val PKG_WAZE = "com.waze"
    }
}

internal fun Bitmap.toBase64(format: Bitmap.CompressFormat, quality: Int = 90): String {
    val out = ByteArrayOutputStream()
    compress(format, quality, out)
    return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
}

internal object BuildConfigCompat {
    fun versionName(ctx: android.content.Context): String =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "" }
            .getOrDefault("")
}
