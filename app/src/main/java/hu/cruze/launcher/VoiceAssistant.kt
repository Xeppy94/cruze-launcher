package hu.cruze.launcher

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Hangasszisztens: beszédfelismerés (hu-HU) -> Claude (eszközökkel) -> felolvasás.
 * Állapotai "voice" eseményként mennek a felületnek:
 *   { state: "listening"|"thinking"|"speaking"|"idle"|"error", text?, reply?, error? }
 *
 * Ébresztőszó ("Hé Cruze"): ha be van kapcsolva, álló felületnél folyamatosan hallgatózik
 * a rendszer beszédfelismerőjével. Ez kísérleti: több akkut/adatot fogyaszthat, és
 * a felismerő minőségétől függ.
 */
class VoiceAssistant(private val activity: MainActivity) : CarActions {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val prefs = activity.getSharedPreferences("assistant", Context.MODE_PRIVATE)
    private val am = activity.getSystemService(AudioManager::class.java)

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var agent: ClaudeAgent? = null
    private var focus: AudioFocusRequest? = null

    private var state = "idle"
    private var wakeListening = false
    private var resumed = false

    // --- Beállítások (a kulcs csak a készüléken, SharedPreferences-ben él) -------------

    fun hasApiKey() = !prefs.getString(KEY_API, null).isNullOrBlank()

    fun setApiKey(key: String) {
        prefs.edit().putString(KEY_API, key.trim()).apply()
        agent = null
    }

    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean(KEY_WAKE, false)
        set(v) {
            prefs.edit().putBoolean(KEY_WAKE, v).apply()
            main.post { if (v) startWakeLoop() else stopWakeLoop() }
        }

    fun settings(): JSONObject = JSONObject()
        .put("hasApiKey", hasApiKey())
        .put("home", place("home"))
        .put("work", place("work"))
        .put("wakeWord", wakeWordEnabled)
        .put("recognizer", SpeechRecognizer.isRecognitionAvailable(activity))
        .put("state", state)

    // --- Életciklus -----------------------------------------------------------------

    fun onResume() {
        resumed = true
        if (tts == null) {
            tts = TextToSpeech(activity) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    tts?.language = Locale("hu", "HU")
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(id: String?) {}
                        override fun onDone(id: String?) { main.post { afterSpeaking() } }
                        @Deprecated("régi API") override fun onError(id: String?) { main.post { afterSpeaking() } }
                    })
                }
            }
        }
        if (wakeWordEnabled && state == "idle") main.postDelayed({ startWakeLoop() }, 1500)
    }

    fun onPause() {
        resumed = false
        stopWakeLoop()
    }

    fun destroy() {
        stopWakeLoop()
        recognizer?.destroy(); recognizer = null
        tts?.shutdown(); tts = null
        worker.shutdownNow()
    }

    // --- Indítás / leállítás -----------------------------------------------------------

    /** Gomb, kormánygomb vagy ébresztőszó indítja. Fő szálon hívd. */
    fun start() {
        if (state == "thinking") return
        if (!activity.hasMicPermission()) {
            activity.requestMicPermission()
            return
        }
        tts?.stop()
        stopWakeLoop()
        listen()
    }

    fun stop() {
        recognizer?.cancel()
        tts?.stop()
        releaseFocus()
        setState("idle")
        if (wakeWordEnabled && resumed) main.postDelayed({ startWakeLoop() }, 800)
    }

    // --- Beszédfelismerés ----------------------------------------------------------

    private fun recognizerIntent(partial: Boolean) =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hu-HU")
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, partial)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)

    private fun ensureRecognizer(): SpeechRecognizer? {
        if (!SpeechRecognizer.isRecognitionAvailable(activity)) return null
        return recognizer ?: SpeechRecognizer.createSpeechRecognizer(activity).also { recognizer = it }
    }

    private fun listen() {
        val r = ensureRecognizer() ?: run {
            setState("error", JSONObject().put("error", "norecognizer"))
            speak("Ezen a készüléken nincs beszédfelismerő.")
            return
        }
        requestFocus()
        setState("listening", JSONObject().put("text", ""))
        r.setRecognitionListener(object : SimpleListener() {
            override fun onPartialResults(b: Bundle) {
                best(b)?.let { setState("listening", JSONObject().put("text", it)) }
            }
            override fun onResults(b: Bundle) {
                val text = best(b)
                if (text.isNullOrBlank()) stop() else handle(text)
            }
            override fun onError(error: Int) {
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    stop()
                } else {
                    Log.w(MainActivity.TAG, "Beszédfelismerési hiba: $error")
                    setState("error", JSONObject().put("error", "recognizer:$error"))
                    releaseFocus()
                }
            }
        })
        r.startListening(recognizerIntent(partial = true))
    }

    /** Ébresztőszó-figyelés: rövid felismerési körök egymás után, amíg nem hallja a "Cruze"-t. */
    private fun startWakeLoop() {
        if (!wakeWordEnabled || !resumed || state != "idle" || wakeListening) return
        if (!activity.hasMicPermission()) return
        val r = ensureRecognizer() ?: return
        wakeListening = true
        r.setRecognitionListener(object : SimpleListener() {
            override fun onResults(b: Bundle) {
                wakeListening = false
                val all = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val hit = all.firstOrNull { WAKE.containsMatchIn(it) }
                if (hit != null) {
                    val rest = WAKE.split(hit, 2).getOrNull(1)?.trim(' ', ',', '!', '.').orEmpty()
                    if (rest.length > 2) { requestFocus(); handle(rest) } else { tone(); listen() }
                } else main.postDelayed({ startWakeLoop() }, 200)
            }
            override fun onError(error: Int) {
                wakeListening = false
                main.postDelayed({ startWakeLoop() }, if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 2000 else 300)
            }
        })
        r.startListening(recognizerIntent(partial = false))
    }

    private fun stopWakeLoop() {
        if (wakeListening) { recognizer?.cancel(); wakeListening = false }
    }

    private fun best(b: Bundle): String? =
        b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()

    // Az aktuális út (a felület tölti ki az OSM-adatokból).
    @Volatile private var speedLimit = 0
    @Volatile private var roadName = ""
    fun setRoadInfo(limit: Int, road: String) { speedLimit = limit; roadName = road }

    // --- Kérés feldolgozása: előbb helyben (ingyen), csak a többi megy a Claude-hoz -----------

    private fun handle(text: String) {
        val local = LocalCommands.parse(text)
        if (local == LocalCommands.Intent.Cancel) { stop(); return }
        setState("thinking", JSONObject().put("text", text))
        val ctx = if (local == null) contextLine() else ""
        worker.execute {
            val reply = try {
                when {
                    local != null -> runLocal(local)
                    hasApiKey() -> {
                        val a = agent ?: ClaudeAgent(prefs.getString(KEY_API, "")!!, ClaudeAgent.DEFAULT_MODEL, this)
                            .also { agent = it }
                        a.ask(text, ctx)
                    }
                    else -> "Ezt alap módban nem értem. Mondd például: navigálj Győrbe, játssz Queent, " +
                        "vagy halkíts. A mit tudsz kérdésre elmondom, mit értek."
                }
            } catch (e: Exception) {
                Log.w(MainActivity.TAG, "Asszisztens hiba", e)
                val msg = e.message.orEmpty()
                when {
                    "401" in msg || "authentication" in msg.lowercase() -> "Az API-kulcs nem érvényes. Ellenőrizd a beállításokban."
                    e is java.io.IOException || "timeout" in msg.lowercase() -> "Most nem érem el a szervert. Van internet?"
                    else -> "Valami hiba történt, próbáld újra."
                }
            }
            main.post {
                setState("speaking", JSONObject().put("text", text).put("reply", reply))
                speak(reply)
            }
        }
    }

    /** Az alap mód parancsainak végrehajtása; a visszaadott mondatot felolvassuk. Háttérszálon fut. */
    private fun runLocal(i: LocalCommands.Intent): String = when (i) {
        is LocalCommands.Intent.Navigate -> {
            val r = navigate(i.destination)
            if (r.startsWith("Nincs")) r else "Indítom a navigációt: ${i.destination}."
        }
        is LocalCommands.Intent.NavigatePlace -> {
            val addr = place(i.place)
            val label = if (i.place == "home") "haza" else "a munkahelyre"
            if (addr.isBlank()) "Még nincs megadva ${if (i.place == "home") "az otthoni" else "a munkahelyi"} cím. " +
                "Az Asszisztens beállításainál tudod megadni."
            else { navigate(addr); "Indítom a navigációt $label." }
        }
        is LocalCommands.Intent.PlayMusic -> {
            if (bridge.playFromSearch(i.query, "")) "Lejátszom: ${i.query}." else "A YouTube Music nincs telepítve."
        }
        is LocalCommands.Intent.Media -> {
            activity.media.control(i.action)
            when (i.action) { "next" -> "Következő."; "prev" -> "Előző."; "pause" -> "Megállítottam."; else -> "Indítom." }
        }
        is LocalCommands.Intent.Volume -> {
            setVolume(i.direction, i.steps)
            when (i.direction) { "up" -> "Hangosabban."; "down" -> "Halkabban."; else -> "Némítva." }
        }
        is LocalCommands.Intent.OpenApp -> {
            val r = openApp(i.name)
            if (r.startsWith("Megnyitva")) "Megnyitom." else "Nem találok ilyen alkalmazást: ${i.name}."
        }
        LocalCommands.Intent.Weather -> weatherSentence()
        LocalCommands.Intent.Time -> {
            val c = java.util.Calendar.getInstance()
            val day = SimpleDateFormat("MMMM d., EEEE", Locale("hu", "HU")).format(c.time)
            "${c.get(java.util.Calendar.HOUR_OF_DAY)} óra ${c.get(java.util.Calendar.MINUTE)} perc van, $day."
        }
        LocalCommands.Intent.SpeedLimit ->
            if (speedLimit > 0) "Itt ${speedLimit} kilométer per óra a megengedett sebesség" +
                (if (roadName.isNotBlank()) ", ez a $roadName." else ".")
            else "Ezen az úton nem ismerem a sebességkorlátot."
        LocalCommands.Intent.Help -> LocalCommands.HELP
        LocalCommands.Intent.Cancel -> ""
    }

    private fun weatherSentence(): String {
        val j = JSONObject(weather())
        val cur = j.optJSONObject("current") ?: return "Most nem tudom lekérni az időjárást."
        val daily = j.optJSONObject("daily")
        val temp = Math.round(cur.optDouble("temperature_2m"))
        val desc = LocalCommands.wmo(cur.optInt("weather_code"))
        val sb = StringBuilder("Most $temp fok van")
        if (desc.isNotBlank()) sb.append(", ").append(desc)
        if (daily != null) {
            val max = daily.optJSONArray("temperature_2m_max")?.optDouble(0)
            val min = daily.optJSONArray("temperature_2m_min")?.optDouble(0)
            val rain = daily.optJSONArray("precipitation_probability_max")?.optInt(0) ?: 0
            if (max != null && !max.isNaN()) sb.append(". Ma ${Math.round(min ?: max)} és ${Math.round(max)} fok között")
            if (rain >= 30) sb.append(", az eső esélye $rain százalék")
        }
        return sb.append('.').toString()
    }

    // --- Otthon / munkahely címe -------------------------------------------------------------

    fun place(name: String): String = prefs.getString("place_$name", "") ?: ""
    fun setPlace(name: String, address: String) = prefs.edit().putString("place_$name", address.trim()).apply()

    private fun contextLine(): String {
        val now = SimpleDateFormat("yyyy-MM-dd EEEE HH:mm", Locale("hu", "HU")).format(Date())
        val loc = activity.location.last()
        val pos = if (loc != null) "helyzet ${"%.4f".format(Locale.US, loc.optDouble("lat"))},${"%.4f".format(Locale.US, loc.optDouble("lon"))}, sebesség ${loc.optInt("speedKmh")} km/h" else "helyzet ismeretlen"
        val np = activity.media.current()
        val music = if (np.optBoolean("active")) ", most szól: ${np.optString("artist")} – ${np.optString("title")}" else ""
        val roadInfo = buildString {
            if (roadName.isNotBlank()) append(", út: $roadName")
            if (speedLimit > 0) append(", sebességkorlát: $speedLimit km/h")
        }
        val places = buildString {
            if (place("home").isNotBlank()) append(", otthon címe: ${place("home")}")
            if (place("work").isNotBlank()) append(", munkahely címe: ${place("work")}")
        }
        return "[Állapot] $now, $pos$roadInfo$music$places"
    }

    // --- Felolvasás ----------------------------------------------------------------

    private fun speak(text: String) {
        if (!ttsReady) { afterSpeaking(); return }
        requestFocus()
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "reply-${System.nanoTime()}")
    }

    private fun afterSpeaking() {
        // Ha a válasz kérdéssel végződik, rögtön figyelünk a válaszra.
        val last = lastReply
        if (state == "speaking" && last.trimEnd().endsWith("?")) { listen(); return }
        releaseFocus()
        if (state != "error") setState("idle")
        if (wakeWordEnabled && resumed) main.postDelayed({ startWakeLoop() }, 800)
    }

    private fun tone() = runCatching {
        android.media.ToneGenerator(AudioManager.STREAM_MUSIC, 60)
            .startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 120)
    }

    // --- Audio focus: a zene lehalkul, amíg beszélünk ----------------------------------

    private fun requestFocus() {
        if (focus != null) return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build())
            .build()
        am.requestAudioFocus(req)
        focus = req
    }

    private fun releaseFocus() {
        focus?.let { am.abandonAudioFocusRequest(it) }
        focus = null
    }

    // --- Állapot ------------------------------------------------------------------

    private var lastReply = ""

    private fun setState(s: String, data: JSONObject = JSONObject()) {
        state = s
        if (data.has("reply")) lastReply = data.getString("reply")
        activity.emit("voice", data.put("state", s))
    }

    // --- CarActions: amit Claude kérhet ---------------------------------------------

    private val bridge get() = activity.bridge

    override fun navigate(destination: String): String {
        if (bridge.navigate(destination, "waze")) return "Waze elindítva: $destination"
        if (bridge.navigate(destination, "maps")) return "A Waze nincs telepítve, Google Térkép indítva: $destination"
        return "Nincs navigációs app telepítve."
    }

    override fun playMusic(query: String): String =
        if (bridge.playFromSearch(query, "")) "Lejátszás indítva a YouTube Musicban: $query"
        else "A YouTube Music nincs telepítve."

    override fun mediaControl(action: String): String {
        activity.media.control(action)
        return "Kész: $action"
    }

    override fun setVolume(direction: String, steps: Int): String {
        val n = if (direction == "mute") 1 else steps.coerceIn(1, 8)
        repeat(n) { bridge.volume(direction) }
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return "Hangerő most: $cur / $max"
    }

    override fun openApp(name: String): String {
        val pm = activity.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
        val needle = name.lowercase().trim()
        val hit = apps.firstOrNull { it.second.lowercase() == needle }
            ?: apps.firstOrNull { needle in it.second.lowercase() || it.second.lowercase() in needle }
            ?: return "Nem találok ilyen appot: $name. Telepített appok: " +
                apps.joinToString(", ") { it.second }.take(600)
        bridge.launchApp(hit.first)
        return "Megnyitva: ${hit.second}"
    }

    override fun weather(): String {
        val loc = activity.location.last() ?: return "Nincs GPS-helyzet, nem tudom lekérni az időjárást."
        val url = URL("https://api.open-meteo.com/v1/forecast?latitude=${loc.optDouble("lat")}" +
            "&longitude=${loc.optDouble("lon")}&current=temperature_2m,weather_code,wind_speed_10m,precipitation" +
            "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max&forecast_days=2&timezone=auto")
        val c = url.openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        return c.inputStream.bufferedReader().use { it.readText() }.let {
            // Nyers JSON-t adunk vissza; Claude érthetően összefoglalja (WMO-kódokat ismeri).
            JSONObject(it).let { j -> JSONObject().put("current", j.opt("current")).put("daily", j.opt("daily")).toString() }
        }
    }

    private open class SimpleListener : RecognitionListener {
        override fun onReadyForSpeech(p: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(v: Float) {}
        override fun onBufferReceived(b: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onError(error: Int) {}
        override fun onResults(b: Bundle) {}
        override fun onPartialResults(b: Bundle) {}
        override fun onEvent(t: Int, p: Bundle?) {}
    }

    companion object {
        private const val KEY_API = "anthropic_api_key"
        private const val KEY_WAKE = "wake_word"
        private val WAKE = Regex("""\b(h[eé]j?|szia)?,?\s*(cruze|krúz|kruz|crúz|cruz)\b""", RegexOption.IGNORE_CASE)
    }
}
