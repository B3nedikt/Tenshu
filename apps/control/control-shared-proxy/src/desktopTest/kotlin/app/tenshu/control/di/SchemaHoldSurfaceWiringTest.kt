package app.tenshu.control.di

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Source-text audit: **every surface that shows the fence is also fed the hold**
 * (`core-schema-fence-relaxation.md` §4.6).
 *
 * Each feed is one line of DI with a defaulted parameter behind it, so an app that drops the
 * line compiles, passes its own tests and shows nothing for a held service: the silent failure
 * the banner exists to end. The banner logic itself is tested where it lives; this is the link
 * those tests cannot see.
 */
class SchemaHoldSurfaceWiringTest {

    private fun appSources(): List<File> =
        File("../../../apps").walkTopDown()
            .onEnter { it.name != "build" }
            .filter { it.isFile && it.extension == "kt" && "/commonMain/" in it.invariantSeparatorsPath }
            .toList()

    @Test
    fun everyAppThatBindsTheFenceBindsTheHold() {
        val binders = appSources().filter { ".bindFence(" in withoutComments(it.readText()) }
        // ⚠ Anti-vacuity: a scan that finds nothing passes for the wrong reason.
        assertTrue(binders.size >= 8, "found only ${binders.size} apps binding the fence; this test is no longer guarding.")
        val silent = binders.filter { ".bindHold(" !in withoutComments(it.readText()) }
        assertTrue(silent.isEmpty(), "binds the fence and not the hold:\n" + silent.joinToString("\n") { it.path })
    }

    @Test
    fun everyReachabilityGivenTheFenceIsGivenTheHold() {
        val fed = appSources().filter { "schemaFence = get<MutableSchemaSkewSource>().fence" in withoutComments(it.readText()) }
        assertTrue(fed.size >= 8, "found only ${fed.size} reachability bindings; this test is no longer guarding.")
        val silent = fed.filter { "schemaHold = get<MutableSchemaSkewSource>().hold" !in withoutComments(it.readText()) }
        assertTrue(silent.isEmpty(), "passes the fence and not the hold:\n" + silent.joinToString("\n") { it.path })

        // The factories in between: one that takes the hold and does not hand it on is the same gap.
        val factories = appSources().filter { "schemaHold: StateFlow<List<String>>? = null" in it.readText() }
        assertTrue(factories.size >= 8, "found only ${factories.size} reachability factories; this test is no longer guarding.")
        val dropped = factories.filter { "schemaHold = schemaHold" !in withoutComments(it.readText()) }
        assertTrue(dropped.isEmpty(), "takes the hold and drops it:\n" + dropped.joinToString("\n") { it.path })
    }

    /**
     * A banner that names a kind of data reacts to the services it speaks for, never to every
     * service the app registers: Drive reads timeline and health rows, and "files can't be
     * changed" over a held Timeline would be false. Only Mia's words cover everything it reads.
     */
    @Test
    fun onlyMiaShowsAHoldForEveryServiceItRegisters() {
        val byRegistry = appSources()
            .filter { "heldServices(get<SchemaRegistry>())" in withoutComments(it.readText()) }
            .map { it.name }
        assertEquals(listOf("MiaClientModule.kt"), byRegistry)
    }

    /** Drive has its own banner path: the bind, and the ViewModel's input. */
    @Test
    fun driveFeedsItsOwnBanner() {
        val di = File("../../../apps/drive/drive-shared-ui/src/commonMain/kotlin/app/tenshu/drive/di")
        assertTrue(".bindHold(" in withoutComments(File(di, "TenshuClientModule.kt").readText()))
        assertTrue("schemaHold = get<MutableSchemaSkewSource>().hold" in withoutComments(File(di, "ViewModelsModule.kt").readText()))
    }

    /** The desktop tray's state code is derived in one place, from the holder the scheduler fills. */
    @Test
    fun theTrayStateIsGivenTheHold() {
        val bridge = File("../control-shared/src/desktopMain/kotlin/app/tenshu/control/bridge/ControlBridge.kt")
        assertTrue(bridge.isFile, "ControlBridge moved; this test is no longer guarding.")
        assertTrue("servicesHeld = !syncHealthHolder.observeSchemaHold().value.isNullOrEmpty()" in withoutComments(bridge.readText()))
    }

    /** Comments stripped, so a note that names a call can neither trip nor satisfy the scan. */
    private fun withoutComments(text: String): String =
        text.lineSequence()
            .filterNot { it.trimStart().let { line -> line.startsWith("*") || line.startsWith("/*") } }
            .joinToString("\n") { it.substringBefore("//") }
}
