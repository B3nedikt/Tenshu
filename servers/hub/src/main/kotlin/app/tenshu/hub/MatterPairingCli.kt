package app.tenshu.hub

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Where [MatterPairingCli] talks to the person at the node. */
interface PairingTerminal {
    fun line(text: String)

    /** `null` when there is nothing to read from. */
    fun ask(prompt: String): String?

    /** As [ask], without echoing what is typed. `null` when [hidesSecrets] is false. */
    fun askSecret(prompt: String): String?

    /** Whether [askSecret] can read without echo. Without it nothing secret is asked for. */
    val hidesSecrets: Boolean get() = true
}

/** The process's own terminal. Secrets are read from a console only, never from plain standard input. */
object SystemPairingTerminal : PairingTerminal {
    override fun line(text: String) = println(text)

    override fun ask(prompt: String): String? {
        print(prompt)
        System.out.flush()
        return System.console()?.readLine() ?: readlnOrNull()
    }

    override val hidesSecrets: Boolean get() = System.console() != null

    override fun askSecret(prompt: String): String? =
        System.console()?.readPassword("%s", prompt)?.let { String(it) }
}

/**
 * `tenshu-hub matter pair` (`home-device-matter.md` MT-D5, first step):
 * commission one Matter device from a terminal on the node. The setup code
 * and the Wi-Fi passphrase are typed here and go to the local controller
 * only — neither is an argument, neither is printed, neither enters the
 * realm.
 *
 * It needs no hub runtime and no realm keys: it is a client of the
 * controller and nothing else, so it runs while the hub service is up.
 */
class MatterPairingCli(
    private val client: MatterServerClient,
    private val terminal: PairingTerminal = SystemPairingTerminal,
    private val commissionTimeoutMs: Long = COMMISSION_TIMEOUT_MS,
) {

    /** Returns whether a device was commissioned. */
    suspend fun run(setWifi: Boolean): Boolean {
        if (!terminal.hidesSecrets) {
            terminal.line("[error] This needs a terminal, so that the setup code and the Wi-Fi password are not shown.")
            terminal.line("        Over SSH: ssh -t <node> tenshu-hub matter pair")
            return false
        }
        val info = try {
            client.connect()
            withTimeoutOrNull(SERVER_INFO_TIMEOUT_MS) {
                client.unsolicited().mapNotNull { Matter.parseServerInfo(it.body) }.first()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            null
        }
        if (info == null) {
            runCatching { client.close() }
            terminal.line("[error] No Matter controller answered. Is the matter-server service running?")
            return false
        }
        try {
            if (!info.bluetoothEnabled) {
                terminal.line("[warn] The controller has no Bluetooth; a device that is not on the network yet cannot be reached.")
            }
            if (setWifi || !info.wifiCredentialsSet) {
                if (!askWifi()) return false
            } else {
                terminal.line("New Wi-Fi devices are sent to the network \"${info.wifiSsid}\" (--set-wifi changes it).")
            }
            val code = terminal.askSecret("Setup code from the device (11 or 21 digits, or the MT:… text of its QR code; not shown): ")
                ?.let { Matter.normaliseSetupCode(it) }
            if (code == null) {
                terminal.line("[error] That is not a Matter setup code.")
                return false
            }
            terminal.line("Pairing… keep the device powered and near this hub. This can take up to four minutes.")
            val reply = client.call(
                "commission_with_code",
                buildJsonObject {
                    put("code", code)
                    put("network_only", false)
                },
                commissionTimeoutMs,
            )
            return when (reply) {
                is MatterReply.Result -> {
                    val node = Matter.parseNode(reply.value)
                    terminal.line(
                        "[paired] Node ${node?.nodeId ?: "?"} joined. It appears in Home once the hub has synced.",
                    )
                    true
                }

                is MatterReply.Error -> {
                    failed("the controller reported ${reply.code}: ${BridgeText.sanitise(reply.details, 300)}")
                    false
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            failed(t.message ?: t.toString())
            return false
        } finally {
            runCatching { client.close() }
        }
    }

    private suspend fun askWifi(): Boolean {
        val ssid = terminal.ask("Wi-Fi name new devices should join (2.4 GHz): ")?.trim().orEmpty()
        val passphrase = terminal.askSecret("Wi-Fi password (not shown): ").orEmpty()
        if (ssid.isEmpty() || passphrase.isEmpty()) {
            terminal.line("[error] A Wi-Fi name and password are both needed.")
            return false
        }
        val reply = client.call(
            "set_wifi_credentials",
            buildJsonObject {
                put("ssid", ssid)
                put("credentials", passphrase)
            },
        )
        if (reply is MatterReply.Error) {
            terminal.line("[error] The controller refused the Wi-Fi details (${reply.code}).")
            return false
        }
        terminal.line("Wi-Fi details stored in the controller.")
        return true
    }

    private fun failed(reason: String) {
        terminal.line("[failed] Pairing did not complete: $reason")
        terminal.line("         A wrong Wi-Fi password shows up only as a long wait and then this message.")
        terminal.line("         Before trying again, restart the controller so that no half-open Bluetooth")
        terminal.line("         connection is left behind:  sudo systemctl restart matter-server")
    }

    companion object {
        /** Commissioning over Bluetooth and Wi-Fi took ~90 s on a Pi; a wrong passphrase fails after ~4 min. */
        const val COMMISSION_TIMEOUT_MS = 6L * 60 * 1000
        private const val SERVER_INFO_TIMEOUT_MS = 5_000L
    }
}
