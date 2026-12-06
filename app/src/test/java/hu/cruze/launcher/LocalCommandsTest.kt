package hu.cruze.launcher

import hu.cruze.launcher.LocalCommands.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalCommandsTest {
    private fun p(s: String) = LocalCommands.parse(s)

    @Test fun navigation() {
        assertEquals(Intent.Navigate("Balatonfüred"), p("Vigyél Balatonfüredre"))
        assertEquals(Intent.Navigate("Győr"), p("navigálj Győrbe"))
        assertEquals(Intent.Navigate("Pápa"), p("menjünk Pápára"))
        assertEquals(Intent.Navigate("Budapest, andrássy út 10"), p("navigálj Budapest, Andrássy út 10"))
        assertEquals(Intent.NavigatePlace("home"), p("Vigyél haza!"))
        assertEquals(Intent.NavigatePlace("home"), p("Hé Cruze, menjünk haza"))
        assertEquals(Intent.NavigatePlace("work"), p("vigyél munkába"))
    }

    @Test fun music() {
        assertEquals(Intent.PlayMusic("metallica"), p("játssz Metallicát"))
        assertEquals(Intent.PlayMusic("queen"), p("Játssz Queent"))
        assertEquals(Intent.PlayMusic("coldplay"), p("tegyél be Coldplayt"))
        assertEquals(Intent.PlayMusic("eminem"), p("játssz Eminemet"))
        assertEquals(Intent.PlayMusic("nyugis jazz"), p("játssz valami nyugis jazz zenét"))
        assertEquals(Intent.Media("next"), p("következő"))
        assertEquals(Intent.Media("next"), p("következő szám"))
        assertEquals(Intent.Media("prev"), p("előző"))
        assertEquals(Intent.Media("pause"), p("Állítsd meg a zenét"))
        assertEquals(Intent.Media("play"), p("indítsd el a zenét"))
        assertEquals(Intent.Media("play"), p("folytasd"))
    }

    @Test fun volume() {
        assertEquals(Intent.Volume("down", 2), p("halkíts"))
        assertEquals(Intent.Volume("down", 4), p("halkíts nagyon"))
        assertEquals(Intent.Volume("up", 2), p("hangosabban"))
        assertEquals(Intent.Volume("mute", 1), p("némítsd"))
    }

    @Test fun appsAndInfo() {
        assertEquals(Intent.OpenApp("rádió"), p("nyisd meg a rádiót"))
        assertEquals(Intent.OpenApp("rádió"), p("indítsd el a rádiót"))
        assertEquals(Intent.OpenApp("spotify"), p("nyisd meg a Spotifyt"))
        assertEquals(Intent.Weather, p("Milyen idő van?"))
        assertEquals(Intent.Weather, p("esni fog ma?"))
        assertEquals(Intent.Time, p("hány óra van"))
        assertEquals(Intent.SpeedLimit, p("mennyivel mehetek itt?"))
        assertEquals(Intent.Help, p("mit tudsz?"))
        assertEquals(Intent.Cancel, p("mégse"))
    }

    @Test fun unknownGoesToClaude() {
        assertNull(p("mi a legközelebbi nyitva tartó benzinkút"))
        assertNull(p("ki nyerte tegnap a meccset"))
    }
}
