package hu.cruze.launcher

import android.util.Log
import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.models.messages.CacheControlEphemeral
import com.anthropic.models.messages.ContentBlockParam
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.MessageParam
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.StopReason
import com.anthropic.models.messages.TextBlockParam
import com.anthropic.models.messages.Tool
import com.anthropic.models.messages.ToolResultBlockParam
import com.anthropic.models.messages.WebSearchTool20260209
import org.json.JSONObject

/** Amit az asszisztens az autóban megtehet. A VoiceAssistant valósítja meg. */
interface CarActions {
    fun navigate(destination: String): String
    fun playMusic(query: String): String
    fun mediaControl(action: String): String
    fun setVolume(direction: String, steps: Int): String
    fun openApp(name: String): String
    fun weather(): String
}

/**
 * Claude-alapú hangasszisztens: a kimondott szöveget elküldi a Claude-nak, a kért
 * eszközöket (navigáció, zene, hangerő…) helyben végrehajtja, és rövid, felolvasható
 * magyar választ ad vissza. Hálózati hívás: csak háttérszálról hívd.
 */
class ClaudeAgent(
    apiKey: String,
    private val model: String,
    private val actions: CarActions,
) {
    private val client: AnthropicClient = AnthropicOkHttpClient.builder()
        .apiKey(apiKey)
        .build()

    // Rövid beszélgetés-memória: 3 perc csend után új témát kezdünk.
    private val history = mutableListOf<MessageParam>()
    private var lastUse = 0L

    fun ask(userText: String, context: String): String {
        val now = System.currentTimeMillis()
        if (now - lastUse > CONVERSATION_TIMEOUT_MS) history.clear()
        lastUse = now

        history += userMessage("$context\n\n$userText")

        repeat(MAX_STEPS) {
            val response = client.messages().create(buildParams())
            history += response.toParam()

            val stop = response.stopReason().orElse(null)
            when (stop) {
                StopReason.REFUSAL -> return "Ebben sajnos nem tudok segíteni."
                StopReason.PAUSE_TURN -> return@repeat   // szerveroldali eszköz (webkeresés) folytatódik
                StopReason.TOOL_USE -> {
                    val results = response.content().mapNotNull { it.toolUse().orElse(null) }.map { tu ->
                        val (text, isError) = runTool(tu.name(), inputOf(tu._input()))
                        ContentBlockParam.ofToolResult(
                            ToolResultBlockParam.builder()
                                .toolUseId(tu.id())
                                .content(text)
                                .isError(isError)
                                .build()
                        )
                    }
                    history += MessageParam.ofUserOfContentBlockParams(results)
                }
                else -> {
                    val reply = response.content()
                        .mapNotNull { it.text().orElse(null)?.text() }
                        .joinToString(" ")
                        .trim()
                    return reply.ifBlank { "Rendben." }
                }
            }
        }
        return "Ez most túl bonyolult volt, próbáld egyszerűbben."
    }

    fun reset() = history.clear()

    // --- Kérés összeállítása ------------------------------------------------------

    private fun buildParams(): MessageCreateParams {
        val b = MessageCreateParams.builder()
            .model(model)
            .maxTokens(4000L)
            // Gyors válasz kell vezetés közben: alacsony erőfeszítés.
            .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.LOW).build())
            // A rendszerprompt állandó, így gyorsítótárazható (olcsóbb, gyorsabb).
            .systemOfTextBlockParams(listOf(
                TextBlockParam.builder()
                    .text(SYSTEM_PROMPT)
                    .cacheControl(CacheControlEphemeral.builder().build())
                    .build()
            ))
            .messages(history)
        TOOLS.forEach { b.addTool(it) }
        b.addTool(WebSearchTool20260209.builder().maxUses(2L).build())

        // Ha a modell elutasítaná a kérést, a szerver automatikusan másik modellel próbálja.
        if (model.startsWith("claude-opus") || model.startsWith("claude-sonnet")) {
            b.putAdditionalHeader("anthropic-beta", "server-side-fallback-2026-07-01")
            b.putAdditionalBodyProperty("fallbacks", JsonValue.from("default"))
        }
        return b.build()
    }

    private fun userMessage(text: String): MessageParam =
        MessageParam.ofUserOfContentBlockParams(listOf(
            ContentBlockParam.ofText(TextBlockParam.builder().text(text).build())
        ))

    @Suppress("UNCHECKED_CAST")
    private fun inputOf(v: JsonValue): JSONObject = try {
        JSONObject((v.convert(Map::class.java) as Map<String, Any?>?) ?: emptyMap<String, Any?>())
    } catch (e: Exception) {
        JSONObject()
    }

    private fun runTool(name: String, input: JSONObject): Pair<String, Boolean> = try {
        val out = when (name) {
            "navigate" -> actions.navigate(input.getString("destination"))
            "play_music" -> actions.playMusic(input.getString("query"))
            "media_control" -> actions.mediaControl(input.getString("action"))
            "set_volume" -> actions.setVolume(input.getString("direction"), input.optInt("steps", 1))
            "open_app" -> actions.openApp(input.getString("name"))
            "get_weather" -> actions.weather()
            else -> return "Ismeretlen eszköz: $name" to true
        }
        out to false
    } catch (e: Exception) {
        Log.w(MainActivity.TAG, "Eszközhiba: $name", e)
        "Hiba: ${e.message}" to true
    }

    companion object {
        const val DEFAULT_MODEL = "claude-opus-5-5"
        private const val MAX_STEPS = 6
        private const val CONVERSATION_TIMEOUT_MS = 3 * 60 * 1000L

        private val SYSTEM_PROMPT = """
            Te a "Cruze" vagy, egy Chevrolet Cruze fejegységén futó hangasszisztens. A sofőrrel magyarul beszélsz.
            A válaszodat a rendszer felolvassa, miközben a sofőr vezet, ezért:
            - Egy-két rövid, természetes mondatban válaszolj. Ne használj listát, felsorolásjelet, markdownt vagy emojit.
            - A számokat és mértékegységeket úgy írd, ahogy kimondanád (pl. "huszonkét fok" helyett is jó a "22 fok").
            - Ha a kérés egy eszközzel teljesíthető, használd az eszközt, utána röviden erősítsd meg ("Indítom a navigációt Balatonfüredre.").
            - Navigációhoz mindig a navigate eszközt használd (Waze-t indít). Zenéhez a play_music-ot (YouTube Music).
            - Ha valamit nem tudsz megtenni az autóban (például klíma, ablak, ülésfűtés), mondd meg röviden, hogy ehhez nincs hozzáférésed.
            - Ha nem érted a kérést, kérdezz vissza egy rövid kérdéssel.
            - Friss információhoz (hírek, nyitvatartás, eredmények) használhatod a webkeresést; az eredményt egy mondatban foglald össze.
            Minden üzenet elején kapsz egy [Állapot] sort az aktuális időről, sebességről és helyzetről; ezt használd, de ne olvasd fel szó szerint.
        """.trimIndent()

        private fun tool(name: String, description: String, props: Map<String, Map<String, Any>>, required: List<String>): Tool =
            Tool.builder()
                .name(name)
                .description(description)
                .inputSchema(
                    Tool.InputSchema.builder()
                        .properties(Tool.InputSchema.Properties.builder().apply {
                            props.forEach { (k, v) -> putAdditionalProperty(k, JsonValue.from(v)) }
                        }.build())
                        .required(required)
                        .build()
                )
                .build()

        private val TOOLS = listOf(
            tool("navigate", "Navigáció indítása Waze-zel egy célhoz (cím, város vagy hely neve).",
                mapOf("destination" to mapOf("type" to "string", "description" to "A cél, pl. \"Balatonfüred\" vagy \"Budapest, Andrássy út 10\"")),
                listOf("destination")),
            tool("play_music", "Zene lejátszása YouTube Musicban keresés alapján (előadó, dal, album, műfaj vagy hangulat).",
                mapOf("query" to mapOf("type" to "string", "description" to "Keresőkifejezés, pl. \"Queen\" vagy \"nyugis jazz\"")),
                listOf("query")),
            tool("media_control", "A most szóló zene vezérlése.",
                mapOf("action" to mapOf("type" to "string", "enum" to listOf("play", "pause", "next", "prev"))),
                listOf("action")),
            tool("set_volume", "Hangerő állítása.",
                mapOf(
                    "direction" to mapOf("type" to "string", "enum" to listOf("up", "down", "mute")),
                    "steps" to mapOf("type" to "integer", "minimum" to 1, "maximum" to 8, "description" to "Hány lépés (alapból 2)"),
                ),
                listOf("direction")),
            tool("open_app", "Egy telepített alkalmazás megnyitása a neve alapján (pl. Spotify, Rádió, Beállítások).",
                mapOf("name" to mapOf("type" to "string")),
                listOf("name")),
            tool("get_weather", "Az aktuális időjárás az autó jelenlegi helyén.", emptyMap(), emptyList()),
        )
    }
}
