package app.tenshu.ui.window

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LinuxWindowClassTest {

    @Test
    fun theClassIsTheMainClassWithDashesForDots() {
        assertEquals("app-tenshu-drive-MainKt", LinuxWindowClass.of("app.tenshu.drive.MainKt"))
    }

    @Test
    fun onLinuxTheToolkitIsTouched() {
        var touched = 0
        LinuxWindowClass.claim(osName = "Linux") { touched++ }
        assertEquals(1, touched)
    }

    /** ⚠ On macOS, touching AWT this early is not harmless: it is where the app's activation is decided. */
    @Test
    fun offLinuxTheToolkitIsNotTouched() {
        var touched = 0
        for (os in listOf("Mac OS X", "Windows 11", "")) LinuxWindowClass.claim(osName = os) { touched++ }
        assertEquals(0, touched)
    }

    /** An `AWTError` is an Error. It must not end `main` before the app has said anything. */
    @Test
    fun aToolkitThatCannotStartIsNotThrown() {
        LinuxWindowClass.claim(osName = "Linux") { throw java.awt.AWTError("Can't connect to X11 window server") }
    }

    private val repository = File("../..").canonicalFile
    // Every app's modules live in apps/<app>/ (settings.gradle.kts).
    private val mains = File(repository, "apps").listFiles().orEmpty()
        .flatMap { app -> app.listFiles { file -> file.isDirectory && file.name.endsWith("-desktop") }.orEmpty().asList() }
        .also { check(it.size >= 10) { "found only ${it.map(File::getName)} under apps/*/; this test is no longer guarding" } }
        .map { module -> module to File(module, "src/jvmMain/kotlin/app/tenshu/${module.name.removeSuffix("-desktop")}/Main.kt") }
        .sortedBy { it.first.name }

    /** Statements of [source]'s `main`, from its first line on, without comments and blank lines. */
    private fun mainBody(source: String): List<String> =
        source.substringAfter("\nfun main(").substringAfter("{\n").lines()
            .map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("//") }

    /**
     * ⚠⚠ The class is decided by whichever thread touches the toolkit first. A `claim()` that has
     * slid down `main` still compiles, still runs, and the windows are `java-lang-Thread` again.
     */
    @Test
    fun everyDesktopAppClaimsItsWindowClassFirstInMain() {
        assertTrue(mains.size >= 11, "found only ${mains.map { it.first.name }}")
        for ((module, main) in mains) {
            assertTrue(main.isFile, "${module.name} has no ${main.path}")
            val body = mainBody(main.readText())
            if (module.name == "control-desktop") {
                // Control first decides whether another Control already runs; a copy that defers opens no display.
                val claim = body.indexOf("LinuxWindowClass.claim()")
                assertTrue(claim >= 0, "control-desktop does not claim its window class")
                val before = body.take(claim).joinToString("\n")
                for (tooLate in listOf("Dispatchers.setMain", "ensureTrayRunning", "startKoin", "application(")) {
                    assertTrue(tooLate !in before, "control-desktop: $tooLate comes before LinuxWindowClass.claim()")
                }
            } else {
                assertEquals("LinuxWindowClass.claim()", body.firstOrNull(), "${module.name}: the first statement of main")
            }
        }
    }

    /**
     * An app without the notice only says it cannot reach Control after an upgrade, with no way out.
     * Control restarts itself and has none.
     */
    @Test
    fun everyDesktopAppButControlWrapsItsWindowInTheUpgradeNotice() {
        for ((module, main) in mains.filter { it.first.name != "control-desktop" }) {
            val source = main.readText()
            // Mail can refuse to quit, so its way out is the request, not the exit itself.
            val wayOut = if (module.name == "mail-desktop") "{ exitRequested = true }" else "::exitApplication"
            assertTrue(
                Regex("""TenshuTheme \{\s*UpgradedAppNotice\(onExit = ${Regex.escape(wayOut)}\) \{""").containsMatchIn(source),
                "${module.name}: TenshuTheme { UpgradedAppNotice(onExit = $wayOut) { … } }",
            )
        }
    }

    /** A packaged app's desktop entry has to name the class its windows will have. */
    @Test
    fun everyPackagedAppsDesktopEntryNamesItsWindowClass() {
        // An app's directory is the one with a desktop entry; `keyring` is the repository key's package.
        val packaged = File(repository, "packaging/linux").listFiles { file ->
            file.isDirectory && file.listFiles { entry -> entry.name.endsWith(".desktop") }.orEmpty().isNotEmpty()
        }.orEmpty()
        assertTrue(packaged.size >= 10)
        for (directory in packaged) {
            val build = File(repository, "apps/${directory.name}/${directory.name}-desktop/build.gradle.kts").readText()
            val mainClass = Regex("""mainClass = "([^"]+)"""").find(build)?.groupValues?.get(1)
            assertTrue(mainClass != null, "${directory.name}-desktop declares no mainClass")
            val entry = directory.listFiles { file -> file.name.endsWith(".desktop") }.orEmpty().single()
            assertTrue(
                "StartupWMClass=${LinuxWindowClass.of(mainClass!!)}" in entry.readLines(),
                "${entry.name} does not name the window class of $mainClass",
            )
        }
    }
}
