package hu.cruze.launcher

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import org.json.JSONObject

/**
 * Figyeli a többi app (YouTube Music, gyári rádió stb.) MediaSession-jeit, és a
 * legfrissebb aktívat továbbítja a felületnek. Ehhez értesítés-hozzáférés kell
 * ([MediaListenerService]); ha nincs, a vezérlés médiagomb-eseményekkel megy tovább.
 */
class MediaWatcher(
    private val ctx: Context,
    private val onChange: (JSONObject) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val msm = ctx.getSystemService(MediaSessionManager::class.java)
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val listenerComponent = ComponentName(ctx, MediaListenerService::class.java)

    private var controller: MediaController? = null
    private var started = false
    private var lastArtKey: String? = null
    private var lastArt: String = ""

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        pick(list.orEmpty())
    }

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = pushCurrent()
        override fun onPlaybackStateChanged(state: PlaybackState?) = pushCurrent()
        override fun onSessionDestroyed() = refresh()
    }

    fun hasAccess(): Boolean = try {
        msm.getActiveSessions(listenerComponent); true
    } catch (e: SecurityException) {
        false
    }

    fun start() {
        if (started) { refresh(); return }
        try {
            msm.addOnActiveSessionsChangedListener(sessionsListener, listenerComponent, main)
            started = true
            refresh()
        } catch (e: SecurityException) {
            // Még nincs értesítés-hozzáférés.
            onChange(JSONObject().put("access", false))
        }
    }

    fun stop() {
        if (started) runCatching { msm.removeOnActiveSessionsChangedListener(sessionsListener) }
        controller?.unregisterCallback(callback)
        controller = null
        started = false
    }

    private fun refresh() {
        val list = try { msm.getActiveSessions(listenerComponent) } catch (e: SecurityException) { emptyList() }
        pick(list)
    }

    /** A lejátszó session-t választjuk; ha egyik sem játszik, a lista elsejét (legutóbb aktív). */
    private fun pick(list: List<MediaController>) {
        val best = list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: list.firstOrNull()
        if (best?.sessionToken != controller?.sessionToken) {
            controller?.unregisterCallback(callback)
            controller = best
            best?.registerCallback(callback, main)
        }
        pushCurrent()
    }

    fun pushCurrent() = onChange(current())

    fun current(): JSONObject {
        val c = controller ?: return JSONObject().put("access", hasAccess()).put("active", false)
        val md = c.metadata
        val st = c.playbackState
        val position = st?.let {
            // A pozíciót a lejátszási sebességgel előre számoljuk a legutóbbi frissítés óta.
            val elapsed = SystemClock.elapsedRealtime() - it.lastPositionUpdateTime
            if (it.state == PlaybackState.STATE_PLAYING) it.position + (elapsed * it.playbackSpeed).toLong()
            else it.position
        } ?: 0L

        return JSONObject()
            .put("access", true)
            .put("active", true)
            .put("pkg", c.packageName)
            .put("title", md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "")
            .put("artist", md?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) ?: "")
            .put("album", md?.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: "")
            .put("duration", md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L)
            .put("position", position)
            .put("playing", st?.state == PlaybackState.STATE_PLAYING)
            .put("art", art(md))
    }

    /** Borító kicsinyítve, JPEG data: URL-ként; csak akkor kódoljuk újra, ha változott. */
    private fun art(md: MediaMetadata?): String {
        if (md == null) return ""
        val bmp: Bitmap = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: return ""
        val key = "${md.getString(MediaMetadata.METADATA_KEY_TITLE)}|${bmp.width}x${bmp.height}|${bmp.generationId}"
        if (key != lastArtKey) {
            val scale = 320f / maxOf(bmp.width, bmp.height)
            val small = if (scale < 1f)
                Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true)
            else bmp
            lastArt = "data:image/jpeg;base64," + small.toBase64(Bitmap.CompressFormat.JPEG, 85)
            lastArtKey = key
        }
        return lastArt
    }

    fun control(action: String) {
        val t = controller?.transportControls
        if (t != null) {
            main.post {
                when (action) {
                    "play" -> t.play()
                    "pause" -> t.pause()
                    "toggle" -> if (controller?.playbackState?.state == PlaybackState.STATE_PLAYING) t.pause() else t.play()
                    "next" -> t.skipToNext()
                    "prev" -> t.skipToPrevious()
                }
            }
            return
        }
        // Tartalék: médiagomb-esemény a rendszernek (értesítés-hozzáférés nélkül is működik).
        val key = when (action) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> return
        }
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
    }
}
