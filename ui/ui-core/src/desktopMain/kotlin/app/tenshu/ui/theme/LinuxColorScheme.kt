package app.tenshu.ui.theme

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The Linux desktop's light/dark preference, from the XDG desktop portal's
 * `org.freedesktop.appearance color-scheme` setting (GNOME, KDE and others publish it there).
 *
 * Read through the `gdbus` tool rather than a D-Bus library: every app links `:ui-core`, and a D-Bus
 * library would need each app's packaged runtime to carry `jdk.security.auth` (see control-desktop's
 * build script). One read at first use, then one `gdbus monitor` process for the app's lifetime,
 * which reports `SettingChanged` so a switch in the system settings applies at once.
 *
 * ⚠ The read tries `ReadOne`, then the older `Read`: `ReadOne` is Settings v2 (xdg-desktop-portal
 * 1.17+), so Ubuntu 22.04 (1.14) and Debian 12 (1.16) answer it with an error and only `Read` works.
 * `Read` wraps the value one level deeper (`(<<uint32 1>>,)`), which [colorSchemePreference] reads too.
 *
 * ⚠ No portal, no `gdbus`, or "no preference" (0) leaves [prefersDark] null, and the caller falls
 * back to Compose's own reading: light, as before.
 */
internal object LinuxColorScheme {
    val isLinux: Boolean = System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true)

    private val state = MutableStateFlow<Boolean?>(null)

    /** True = dark, false = light, null = no stated preference. Starts the reader on first use. */
    val prefersDark: StateFlow<Boolean?> by lazy {
        if (isLinux) start()
        state
    }

    private const val DEST = "org.freedesktop.portal.Desktop"
    private const val PATH = "/org/freedesktop/portal/desktop"

    private fun start() {
        val gdbus = listOf("/usr/bin/gdbus", "/bin/gdbus").firstOrNull { File(it).canExecute() } ?: return
        Thread({
            runCatching {
                for (method in listOf("ReadOne", "Read")) {
                    val read = ProcessBuilder(
                        gdbus, "call", "--session", "--dest", DEST, "--object-path", PATH,
                        "--method", "org.freedesktop.portal.Settings.$method", "org.freedesktop.appearance", "color-scheme",
                    ).redirectErrorStream(true).start()
                    val answer = read.inputStream.bufferedReader().readText()
                    if (!read.waitFor(5, TimeUnit.SECONDS) || read.exitValue() != 0) continue
                    state.value = colorSchemePreference(answer)
                    break
                }
            }
            runCatching {
                val monitor = ProcessBuilder(gdbus, "monitor", "--session", "--dest", DEST, "--object-path", PATH)
                    .redirectErrorStream(true).start()
                Runtime.getRuntime().addShutdownHook(Thread { monitor.destroy() })
                monitor.inputStream.bufferedReader().forEachLine { line ->
                    if ("SettingChanged" in line && "'org.freedesktop.appearance'" in line && "'color-scheme'" in line) {
                        state.value = colorSchemePreference(line)
                    }
                }
            }
        }, "linux-color-scheme").apply { isDaemon = true }.start()
    }
}

private val UINT32 = Regex("""uint32 (\d+)""")

/**
 * The preference in a `gdbus` answer or `SettingChanged` line: the `uint32` the portal sends, where
 * 1 is dark, 2 is light and 0 (or anything unreadable) is no preference.
 */
internal fun colorSchemePreference(gdbusOutput: String): Boolean? =
    when (UINT32.find(gdbusOutput)?.groupValues?.get(1)) {
        "1" -> true
        "2" -> false
        else -> null
    }
