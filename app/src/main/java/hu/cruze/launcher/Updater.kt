package hu.cruze.launcher

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

/**
 * Önfrissítés a GitHub-kiadásokból (Releases). Minden kiadásban három fájl van:
 *   update.json         – { versionCode, versionName, nativeHash, webHash }
 *   web.zip             – a HTML/CSS/JS felület
 *   cruze-launcher.apk  – az app
 *
 * - Ha csak a felület változott (webHash), csendben letölti, és újratölti a WebView-t.
 * - Ha a natív rész is (nativeHash), szól a felületnek ("update" esemény), és a
 *   felhasználó egy koppintással telepíti (az Android rákérdez).
 */
class Updater(private val activity: MainActivity) {

    private val exec = Executors.newSingleThreadExecutor()
    private val repo = BuildConfig.UPDATE_REPO
    private val token = BuildConfig.UPDATE_TOKEN

    /** A letöltött felület helye; ha nincs benne index.html, a beépített (assets) fut. */
    val webDir = File(activity.filesDir, "web")
    private val metaFile = File(activity.filesDir, "web.meta.json")

    @Volatile private var apkAsset: String? = null
    @Volatile private var latest: JSONObject? = null

    val enabled get() = repo.isNotBlank()

    init {
        // App-frissítés után a beépített felület az újabb: a régi letöltöttet eldobjuk.
        val meta = readMeta()
        if (meta == null || meta.optInt("apkVersion") < BuildConfig.VERSION_CODE) clearDownloadedWeb()
        webDir.mkdirs()
    }

    fun hasDownloadedWeb() = File(webDir, "index.html").isFile

    fun currentWebHash(): String =
        if (hasDownloadedWeb()) readMeta()?.optString("webHash") ?: BuildConfig.WEB_HASH else BuildConfig.WEB_HASH

    fun versionInfo(): JSONObject = JSONObject()
        .put("version", BuildConfig.VERSION_NAME)
        .put("nativeHash", BuildConfig.NATIVE_HASH)
        .put("webHash", currentWebHash())
        .put("updates", enabled)
        .put("latest", latest?.optString("versionName") ?: JSONObject.NULL)

    /** Új verzió keresése. silent = automatikus (hibát nem jelez a felületnek). */
    fun checkForUpdate(silent: Boolean) {
        if (!enabled) {
            if (!silent) activity.emit("update", JSONObject().put("error", "Az önfrissítés nincs beállítva ebben a buildben"))
            return
        }
        exec.execute {
            try {
                val rel = JSONObject(String(get("https://api.github.com/repos/$repo/releases/latest", json = true)))
                val assets = rel.getJSONArray("assets")
                fun assetUrl(name: String): String? = (0 until assets.length())
                    .map { assets.getJSONObject(it) }
                    .firstOrNull { it.getString("name") == name }
                    ?.getString("url")

                val manifest = JSONObject(String(get(assetUrl("update.json") ?: error("nincs update.json"))))
                latest = manifest

                // 1) Felület
                val webHash = manifest.optString("webHash")
                if (webHash.isNotBlank() && webHash != currentWebHash()) {
                    assetUrl("web.zip")?.let { url ->
                        installWeb(get(url).inputStream(), webHash)
                        Log.i(MainActivity.TAG, "Felület frissítve: $webHash")
                        activity.onWebUpdated()
                    }
                }

                // 2) Natív app
                val nativeChanged = manifest.optString("nativeHash") != BuildConfig.NATIVE_HASH
                val newer = manifest.optInt("versionCode") > BuildConfig.VERSION_CODE
                apkAsset = if (nativeChanged && newer) assetUrl("cruze-launcher.apk") else null
                activity.emit("update", JSONObject()
                    .put("available", apkAsset != null)
                    .put("version", manifest.optString("versionName"))
                    .put("silent", silent))
            } catch (e: Exception) {
                Log.w(MainActivity.TAG, "Frissítés-ellenőrzés sikertelen", e)
                if (!silent) activity.emit("update", JSONObject().put("error", e.message ?: "hiba"))
            }
        }
    }

    /** A letöltött APK telepítése. Első alkalommal az Android engedélyt kér az ismeretlen forráshoz. */
    fun installApk() {
        val url = apkAsset ?: return
        val pm = activity.packageManager
        if (!pm.canRequestPackageInstalls()) {
            activity.runOnUiThread {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}")))
            }
            activity.emit("update", JSONObject().put("needsPermission", true))
            return
        }
        exec.execute {
            try {
                activity.emit("update", JSONObject().put("downloading", true))
                val apk = File(activity.cacheDir, "update.apk")
                apk.writeBytes(get(url))

                val installer = pm.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(activity.packageName)
                val id = installer.createSession(params)
                installer.openSession(id).use { session ->
                    session.openWrite("base.apk", 0, apk.length()).use { out ->
                        apk.inputStream().use { it.copyTo(out) }
                        session.fsync(out)
                    }
                    val pi = PendingIntent.getBroadcast(
                        activity, id, Intent(activity, InstallReceiver::class.java),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                    )
                    session.commit(pi.intentSender)
                }
            } catch (e: Exception) {
                Log.w(MainActivity.TAG, "Telepítés sikertelen", e)
                activity.emit("update", JSONObject().put("error", "Telepítés sikertelen: ${e.message}"))
            }
        }
    }

    // --- Belső -------------------------------------------------------------------

    private fun installWeb(zip: InputStream, hash: String) {
        val tmp = File(activity.filesDir, "web.tmp").apply { deleteRecursively(); mkdirs() }
        val root = tmp.canonicalPath + File.separator
        ZipInputStream(zip).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                val out = File(tmp, e.name)
                require(out.canonicalPath.startsWith(root)) { "Érvénytelen útvonal a zipben: ${e.name}" }
                if (e.isDirectory) out.mkdirs()
                else { out.parentFile?.mkdirs(); out.outputStream().use { zin.copyTo(it) } }
            }
        }
        require(File(tmp, "index.html").isFile) { "A web.zip-ben nincs index.html" }
        clearDownloadedWeb()
        check(tmp.renameTo(webDir)) { "Nem sikerült a felületet a helyére tenni" }
        metaFile.writeText(JSONObject().put("webHash", hash).put("apkVersion", BuildConfig.VERSION_CODE).toString())
    }

    private fun clearDownloadedWeb() {
        webDir.deleteRecursively()
        metaFile.delete()
    }

    private fun readMeta(): JSONObject? = runCatching { JSONObject(metaFile.readText()) }.getOrNull()

    /**
     * HTTP GET. A GitHub a fájlokat átirányítással (más szerverre) adja; az átirányítást kézzel
     * követjük, hogy a tokent ne küldjük tovább a tárhelyszolgáltatónak.
     */
    private fun get(url: String, json: Boolean = false): ByteArray {
        var target = url
        var withAuth = true
        repeat(5) {
            val c = (URL(target).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "CruzeLauncher/${BuildConfig.VERSION_NAME}")
                setRequestProperty("Accept", if (json) "application/vnd.github+json" else "application/octet-stream")
                if (withAuth && token.isNotBlank()) setRequestProperty("Authorization", "Bearer $token")
            }
            try {
                when (val code = c.responseCode) {
                    in 200..299 -> return c.inputStream.use { it.readBytes() }
                    301, 302, 303, 307, 308 -> {
                        target = c.getHeaderField("Location") ?: error("Átirányítás cím nélkül")
                        withAuth = URL(target).host.endsWith("github.com")
                    }
                    else -> error("HTTP $code: $target")
                }
            } finally {
                c.disconnect()
            }
        }
        error("Túl sok átirányítás")
    }
}

/** A telepítő visszajelzése: ha megerősítés kell, megnyitja az Android telepítő ablakát. */
class InstallReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> Log.i(MainActivity.TAG, "Frissítés telepítve")
            else -> Log.w(MainActivity.TAG, "Telepítés: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
        }
    }
}
