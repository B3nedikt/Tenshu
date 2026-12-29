package app.tenshu.hub

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

/**
 * `tenshu-hub matter pair` against the fake controller: what it asks for,
 * what it sends, and that neither secret it handles is ever printed.
 */
class MatterPairingCliTest {

    private class ScriptedTerminal(vararg answers: String?) : PairingTerminal {
        private val answers = ArrayDeque(answers.toList())
        val lines = mutableListOf<String>()
        val prompts = mutableListOf<String>()
        val secretPrompts = mutableListOf<String>()

        override fun line(text: String) {
            lines += text
        }

        override fun ask(prompt: String): String? {
            prompts += prompt
            return answers.removeFirstOrNull()
        }

        override fun askSecret(prompt: String): String? {
            secretPrompts += prompt
            return answers.removeFirstOrNull()
        }

        fun everythingShown(): String = (lines + prompts + secretPrompts).joinToString("\n")
    }

    @Test
    fun withoutATerminalThatHidesInputNothingSecretIsAskedFor() = runBlocking<Unit> {
        val client = FakeMatterServerClient().also(::paired)
        val terminal = object : PairingTerminal {
            val lines = mutableListOf<String>()
            var asked = 0
            override val hidesSecrets = false
            override fun line(text: String) { lines += text }
            override fun ask(prompt: String): String? { asked += 1; return "34970112332" }
            override fun askSecret(prompt: String): String? { asked += 1; return "34970112332" }
        }

        assertFalse(MatterPairingCli(client, terminal).run(setWifi = true))

        assertEquals(0, terminal.asked)
        assertTrue(client.calls.isEmpty())
        assertEquals(0, client.connectCount)
        assertTrue(terminal.lines.first().startsWith("[error]"))
    }

    private val noWifiYet = MatterFixtures.SERVER_INFO
        .replace("\"wifi_credentials_set\": true", "\"wifi_credentials_set\": false")

    private fun paired(client: FakeMatterServerClient) {
        client.handlers["commission_with_code"] = {
            MatterReply.Result(Json.parseToJsonElement(MatterFixtures.LIGHT_NODE))
        }
    }

    @Test
    fun withANetworkAlreadySetItAsksOnlyForTheCode() = runBlocking<Unit> {
        val client = FakeMatterServerClient().also(::paired)
        val terminal = ScriptedTerminal("3497-011-2332")

        assertTrue(MatterPairingCli(client, terminal).run(setWifi = false))

        assertEquals(listOf("commission_with_code"), client.calls.map { it.first })
        assertEquals(
            """{"code":"34970112332","network_only":false}""",
            client.callsTo("commission_with_code").single().toString(),
        )
        assertTrue(terminal.prompts.isEmpty(), "the code is asked for without echo")
        assertTrue(terminal.lines.any { it.contains("HomeNetwork") })
        assertTrue(terminal.lines.any { it.startsWith("[paired] Node 3") })
        assertFalse(terminal.everythingShown().contains("34970112332"))
        assertFalse(client.connected().value, "the session is closed when it is done")
    }

    @Test
    fun withoutANetworkItStoresTheWifiDetailsFirstAndShowsNeitherSecret() = runBlocking<Unit> {
        val client = FakeMatterServerClient(serverInfo = noWifiYet).also(::paired)
        val terminal = ScriptedTerminal(" Home ", "correct horse", "34970112332")

        assertTrue(MatterPairingCli(client, terminal).run(setWifi = false))

        assertEquals(listOf("set_wifi_credentials", "commission_with_code"), client.calls.map { it.first })
        assertEquals(
            """{"ssid":"Home","credentials":"correct horse"}""",
            client.callsTo("set_wifi_credentials").single().toString(),
        )
        assertEquals(1, terminal.prompts.size, "only the network name is echoed")
        assertFalse(terminal.everythingShown().contains("correct horse"))
        assertFalse(terminal.everythingShown().contains("34970112332"))
    }

    @Test
    fun setWifiAsksAgainEvenWhenANetworkIsSet() = runBlocking<Unit> {
        val client = FakeMatterServerClient().also(::paired)
        val terminal = ScriptedTerminal("Other", "pass phrase", "34970112332")

        assertTrue(MatterPairingCli(client, terminal).run(setWifi = true))

        assertEquals("""{"ssid":"Other","credentials":"pass phrase"}""", client.callsTo("set_wifi_credentials").single().toString())
    }

    @Test
    fun somethingThatIsNotASetupCodeNeverReachesTheController() = runBlocking<Unit> {
        val client = FakeMatterServerClient().also(::paired)
        val terminal = ScriptedTerminal("hello")

        assertFalse(MatterPairingCli(client, terminal).run(setWifi = false))

        assertTrue(client.calls.isEmpty())
        assertFalse(terminal.everythingShown().contains("hello"))
    }

    @Test
    fun aRefusalAndASilentControllerBothEndWithTheRetryAdvice() = runBlocking<Unit> {
        val refusing = FakeMatterServerClient()
        refusing.handlers["commission_with_code"] = { MatterReply.Error(1, "Commissioning failed\u001b[2J") }
        val refused = ScriptedTerminal("34970112332")
        assertFalse(MatterPairingCli(refusing, refused).run(setWifi = false))
        assertTrue(refused.lines.any { it.contains("restart matter-server") })
        assertTrue(refused.lines.none { line -> line.any { it.isISOControl() } }, "the controller's text is not trusted with the terminal")

        val silent = FakeMatterServerClient()
        silent.handlers["commission_with_code"] = { null }
        val waited = ScriptedTerminal("34970112332")
        assertFalse(MatterPairingCli(silent, waited, commissionTimeoutMs = 100).run(setWifi = false))
        assertTrue(waited.lines.any { it.contains("restart matter-server") })
    }

    @Test
    fun noControllerIsSaidPlainly() = runBlocking<Unit> {
        val client = FakeMatterServerClient(failConnectTimes = 1)
        val terminal = ScriptedTerminal()

        assertFalse(MatterPairingCli(client, terminal).run(setWifi = false))

        assertTrue(terminal.lines.single().contains("No Matter controller answered"))
        assertTrue(terminal.secretPrompts.isEmpty(), "no code is asked for when there is nowhere to send it")
    }
}
