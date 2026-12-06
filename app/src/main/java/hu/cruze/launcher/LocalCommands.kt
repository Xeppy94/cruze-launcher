package hu.cruze.launcher

/**
 * Ingyenes "alap mód": a gyakori magyar hangparancsok felismerése helyben, internetes MI nélkül.
 * A [parse] csak értelmezi a mondatot (tisztán szöveg → szándék), így könnyen tesztelhető;
 * a végrehajtás a VoiceAssistant dolga.
 */
object LocalCommands {

    sealed class Intent {
        data class Navigate(val destination: String) : Intent()
        data class NavigatePlace(val place: String) : Intent()          // "home" | "work"
        data class PlayMusic(val query: String) : Intent()
        data class Media(val action: String) : Intent()                 // play|pause|next|prev
        data class Volume(val direction: String, val steps: Int) : Intent()
        data class OpenApp(val name: String) : Intent()
        object Weather : Intent()
        object Time : Intent()
        object SpeedLimit : Intent()
        object Help : Intent()
        object Cancel : Intent()
    }

    fun parse(raw: String): Intent? {
        val t = raw.lowercase().trim().trimEnd('.', '!', '?', ',').replace(Regex("\\s+"), " ")
            .replace(Regex("^(hé |hej |szia )?(cruze|krúz|kruz|cruz)[,!]? "), "")
            .replace(Regex("^(kérlek|légyszi|légy szíves|légyszíves) "), "")
            .replace(Regex(" (kérlek|légyszi|légy szíves|légyszíves)$"), "")
        if (t.isBlank()) return null

        // --- Mégse ---------------------------------------------------------------------
        if (Regex("^(mégse|semmi|hagyjuk|köszönöm|kösz|köszi|nem kell)( semmi)?$").matches(t)) return Intent.Cancel

        // --- Navigáció ------------------------------------------------------------------
        if (Regex("^(vigyél|vigyel|menjünk|navigálj|irány) ?(haza|hazafelé)$|^(haza|hazafelé)$|^(menjünk|megyünk) haza$").matches(t) ||
            Regex("^(navigálj|vigyél|tervezz útvonalat) (az )?otthon(ra|omba)?$").matches(t))
            return Intent.NavigatePlace("home")
        if (Regex("^(vigyél|navigálj|menjünk|irány) (be )?(a )?(munkába|munkahelyre|melóba|dolgozni|az irodába)$").matches(t))
            return Intent.NavigatePlace("work")
        Regex("^(navigálj|navigáció|vigyél el|vigyél|vigyel|menjünk|irány|tervezz útvonalat|útvonal|keresd meg a térképen)( el)?( ide| oda)?:? (a |az )?(.+)$")
            .find(t)?.let { m -> return Intent.Navigate(stripPlaceSuffix(m.groupValues[5])) }

        // --- Hangerő ---------------------------------------------------------------------
        val much = if (Regex("\\b(nagyon|sokkal|jobban|nagyot)\\b").containsMatchIn(t)) 4 else 2
        if (Regex("^(halkíts|halkabban|halkabbra|halkítsd|halkítsál|vedd lejjebb|lejjebb|halkabb)").containsMatchIn(t)) return Intent.Volume("down", much)
        if (Regex("^(hangosíts|hangosabban|hangosabbra|hangosítsd|hangosítsál|vedd feljebb|feljebb|hangosabb|erősebben)").containsMatchIn(t)) return Intent.Volume("up", much)
        if (Regex("^(némíts|némítsd|némítás|csend|csendet|legyen csend|kapcsold ki a hangot)").containsMatchIn(t)) return Intent.Volume("mute", 1)

        // --- Média -------------------------------------------------------------------------
        if (Regex("^(következő|következőt|a következőt|léptess|lépj|ugorj|ugord át|másik (zenét|számot|dalt)|ezt ne)( (zene|zenét|szám|számot|dal|dalt|egyet))?$").matches(t)) return Intent.Media("next")
        if (Regex("^(előző|előzőt|az előzőt|vissza|az előző)( (zene|zenét|szám|számot|dal|dalt))?$").matches(t)) return Intent.Media("prev")
        if (Regex("^(szünet|állj|stop|állítsd meg|állítsd le|kapcsold ki|ne szóljon|pause|elég)( a)?( zenét| zene)?$").matches(t)) return Intent.Media("pause")
        if (Regex("^(folytasd|folytatás|indítsd|indítsd el|kapcsold be|szóljon|játssz|lejátszás|play|mehet)( a| egy)?( valami)?( zenét| zene| zenéket)?$").matches(t)) return Intent.Media("play")

        // --- Zene keresésre --------------------------------------------------------------
        Regex("^(játssz|játsz|játszd le|játszd|játszál|tegyél be|tegyél fel|rakj be|rakj fel|indíts|keress|szóljon) (nekem |valamit |egy kis |valami )?(.+?)( zenét| számot| dalt| albumot)?( a youtube musicból| youtube musicon)?$")
            .find(t)?.let { m -> return Intent.PlayMusic(stripAccusative(m.groupValues[3])) }

        // --- Időjárás, idő, sebességkorlát ---------------------------------------------------
        if (Regex("(időjárás|milyen idő|milyen az idő|hány fok|esni fog|esik az eső|lesz eső|hideg van|meleg van|hőmérséklet)").containsMatchIn(t)) return Intent.Weather
        if (Regex("^(hány óra|mennyi az idő|mennyi idő van|hány óra van|mennyi az óra|milyen nap van|hányadika van)").containsMatchIn(t)) return Intent.Time
        if (Regex("(sebességkorlát|mennyivel mehetek|mennyi a korlát|mennyivel lehet|mennyi a megengedett|megengedett sebesség|hány km/h|mennyivel szabad)").containsMatchIn(t)) return Intent.SpeedLimit

        // --- App megnyitása ------------------------------------------------------------------
        Regex("^(nyisd meg|nyisd|indítsd el|indítsd|nyitsd meg|kapcsold be|mutasd) (a |az )?(.+?)( appot| alkalmazást| programot| app| alkalmazás)?$")
            .find(t)?.let { m -> return Intent.OpenApp(stripAccusative(m.groupValues[3])) }

        if (Regex("^(mit tudsz|mire vagy képes|segítség|súgó|mit csinálhatok|mit mondhatok)").containsMatchIn(t)) return Intent.Help
        return null
    }

    /** "Balatonfüredre" → "Balatonfüred", "Győrbe" → "Győr", "Pápára" → "Pápa" (csak az utolsó szón). */
    fun stripPlaceSuffix(s: String): String {
        val words = s.trim().split(" ").toMutableList()
        val last = words.last()
        val m = Regex("^(.{3,}?)(ra|re|ba|be|hoz|hez|höz|ig|ba|ná|né|nál|nél)$").find(last)
        if (m != null && words.size <= 4) words[words.lastIndex] = lengthenBack(m.groupValues[1])
        return words.joinToString(" ").replaceFirstChar { it.uppercase() }
    }

    /** "Metallicát" → "Metallica", "Coldplayt" → "Coldplay", "a rádiót" → "rádió". */
    fun stripAccusative(s: String): String {
        val words = s.trim().split(" ").toMutableList()
        val last = words.last()
        words[words.lastIndex] = when {
            last.length > 3 && (last.endsWith("át") || last.endsWith("ét")) -> lengthenBack(last.dropLast(1))
            // "Eminemet" → "Eminem" (kötőhangzós tárgyrag mássalhangzó után)
            last.length > 5 && Regex("[^aeiouáéíóöőúüűy][aeoö]t$").containsMatchIn(last) -> last.dropLast(2)
            last.length > 3 && Regex("[aeiouóőúűöüíy]t$").containsMatchIn(last) -> last.dropLast(1)
            // "Queent", "Rammsteint" → "Queen", "Rammstein"
            last.length > 4 && Regex("[aeiouy]nt$").containsMatchIn(last) -> last.dropLast(1)
            else -> last
        }
        return words.joinToString(" ")
    }

    // A rag előtt megnyúlt magánhangzó visszarövidítése: "Pápá" → "Pápa", "Metallicá" → "Metallica".
    private fun lengthenBack(w: String) = when {
        w.endsWith("á") -> w.dropLast(1) + "a"
        w.endsWith("é") -> w.dropLast(1) + "e"
        else -> w
    }

    const val HELP = "Ezeket ingyen, internet nélkül is értem: navigálj valahova vagy vigyél haza, " +
        "játssz egy előadót, következő, szünet, halkíts vagy hangosíts, nyisd meg valamelyik appot, " +
        "milyen idő van, hány óra van, és mennyivel mehetek. Ha megadsz egy Claude API-kulcsot, bármit kérdezhetsz."

    /** WMO időjárás-kódok magyarul (Open-Meteo). */
    fun wmo(code: Int): String = when (code) {
        0 -> "derült"
        1 -> "többnyire derült"
        2 -> "részben felhős"
        3 -> "borult"
        45, 48 -> "ködös"
        51, 53, 55 -> "szitál"
        56, 57 -> "ónos szitálás van"
        61, 80 -> "gyengén esik"
        63, 81 -> "esik"
        65, 82 -> "erősen esik"
        66, 67 -> "ónos eső esik"
        71, 85 -> "gyengén havazik"
        73, 75, 77, 86 -> "havazik"
        95, 96, 99 -> "zivatar van"
        else -> ""
    }
}
