package app.tenshu.control.di

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Source-text audit: **no route-1 iOS runtime reads the shared `SchemaFenceStatus` row.**
 *
 * ⚠⚠ On route 1 every app's runtime writes that one singleton row into the shared replica, each
 * judged against its own declared versions, so it holds whichever sibling wrote last
 * (`mia-query-layer.md` §26.1). An app that reads it says "update to keep syncing" on a sibling's
 * behalf, or stays silent while it is itself behind. `FirstPartyLocalRuntime.Base.ownSchemaFence`
 * reads this process's own verdict; `SchemaFenceSharedReplicaTest` proves it on a simulator. What
 * neither can see is a runtime going back to `syncService.schemaFence()`, which compiles, links and
 * passes every test of that app: hence the scan.
 */
class RouteOneOwnSchemaFenceWiringTest {

    @Test
    fun `no route-1 runtime reads the shared fence row`() {
        val sources = iosSdkSources()
        // ⚠ Anti-vacuity: a scan that finds nothing passes for the wrong reason.
        assertTrue(sources.size > 20, "found only ${sources.size} tenshu-sdk-ios-* sources; this test is no longer guarding.")
        val violations = sources.filter { "syncService.schemaFence()" in withoutComments(it.readText()) }
        assertTrue(
            violations.isEmpty(),
            "route-1 code reads the shared SchemaFenceStatus row; use `base.ownSchemaFence()`:\n" +
                violations.joinToString("\n") { it.path },
        )
    }

    /** The hold's twin of the two above: the shared `SchemaHoldStatus` row has the same fault. */
    @Test
    fun `no route-1 runtime reads the shared hold row, and each feeds its banner its own`() {
        val shared = iosSdkSources().filter {
            val text = withoutComments(it.readText())
            "syncService.heldServices(" in text || "syncService.schemaHold()" in text
        }
        assertTrue(shared.isEmpty(), "route-1 code reads the shared SchemaHoldStatus row:\n" + shared.joinToString("\n") { it.path })
        val silent = RUNTIMES.filter { (app, _) -> app != "mia" }.mapNotNull { (app, file) ->
            val runtime = File("../../../ios/tenshu-sdk-ios-$app/src/iosMain/kotlin/org/tenshu/sdk/ios/$file")
            if ("base.ownSchemaHold(" in withoutComments(runtime.readText())) null
            else "$app: $file does not feed its hold surface from `base.ownSchemaHold`"
        }
        assertTrue(silent.isEmpty(), silent.joinToString("\n"))
    }

    /**
     * The Swift strip every iOS app mounts says a hold only for the services its runtime names
     * (`FirstPartyLocalRuntime.Config.heldServicesShown`); the default names none, which compiles
     * and shows nothing while the app's writes are refused.
     */
    @Test
    fun `every route-1 app names the services its strip speaks for`() {
        val silent = STRIP_RUNTIMES.mapNotNull { (app, file) ->
            val runtime = File("../../../ios/tenshu-sdk-ios-$app/src/iosMain/kotlin/org/tenshu/sdk/ios/$file")
            assertTrue(runtime.isFile, "$file moved; this test is no longer guarding.")
            if ("heldServicesShown =" in withoutComments(runtime.readText())) null else "$app: $file names no `heldServicesShown`"
        }
        assertTrue(silent.isEmpty(), silent.joinToString("\n"))
    }

    /** Control on iOS shares the replica too: its repository answers from its own holder. */
    @Test
    fun `Control on iOS reads its own fence and hold`() {
        val surface = File("../../../ios/tenshu-sdk-ios-control/src/iosMain/kotlin/org/tenshu/sdk/ios/ControlSurface.kt")
        assertTrue(surface.isFile, "ControlSurface.kt moved; this test is no longer guarding.")
        val text = withoutComments(surface.readText())
        assertTrue("ownSchemaFence = " in text && "observeSchemaFence()" in text, "Control on iOS does not hand its repository its own fence")
        assertTrue("ownSchemaHold = " in text && "observeSchemaHold()" in text, "Control on iOS does not hand its repository its own hold")
    }

    @Test
    fun `every route-1 runtime with a fence surface reads its own verdict`() {
        val violations = RUNTIMES.mapNotNull { (app, file) ->
            val runtime = File("../../../ios/tenshu-sdk-ios-$app/src/iosMain/kotlin/org/tenshu/sdk/ios/$file")
            assertTrue(runtime.isFile, "$file moved; this test is no longer guarding.")
            if ("base.ownSchemaFence()" in withoutComments(runtime.readText())) null
            else "$app: $file does not feed its fence surface from `base.ownSchemaFence()`"
        }
        assertTrue(violations.isEmpty(), violations.joinToString("\n"))
    }

    /**
     * ⚠⚠ The link the simulator test cannot see: the holder `ownSchemaFence` reads is filled only
     * because the iOS module hands the scheduler the graph's own `SyncHealthHolder`. Dropped,
     * `initSyncService` builds a private one (`syncHealthHolder ?: SyncHealthHolder()`), and every
     * route-1 banner goes silent for good while every test stays green.
     */
    @Test
    fun `the iOS scheduler reports its fence to the graph's own holder`() {
        val module = File("src/iosMain/kotlin/app/tenshu/control/di/PlatformProxyModule.kt")
        assertTrue(module.isFile, "the iOS PlatformProxyModule moved; this test is no longer guarding.")
        val text = withoutComments(module.readText())
        val start = text.indexOf("initSyncService(")
        assertTrue(start >= 0, "no initSyncService call in the iOS PlatformProxyModule")
        var depth = 0
        var end = start + "initSyncService".length
        do {
            when (text[end]) {
                '(' -> depth++
                ')' -> depth--
            }
            end++
        } while (depth > 0 && end < text.length)
        val args = text.substring(start, end)
        assertTrue(
            Regex("""syncHealthHolder\s*=\s*get(<SyncHealthHolder>)?\(\)""").containsMatchIn(args),
            "the iOS initSyncService call must pass `syncHealthHolder = get()`",
        )
    }

    private companion object {
        val RUNTIMES = listOf(
            "fit" to "FitLocalRuntime.kt",
            "maps" to "MapsLocalRuntime.kt",
            "contacts" to "ContactsLocalRuntime.kt",
            "timeline" to "TimelineLocalRuntime.kt",
            "mia" to "MiaLocalRuntime.kt",
        )

        /** Every route-1 app whose data can be held. Home has none of its own. */
        val STRIP_RUNTIMES = RUNTIMES + listOf(
            "drive" to "DriveLocalRuntime.kt",
            "photos" to "PhotosLocalRuntime.kt",
            "calendar" to "CalendarLocalRuntime.kt",
            "mail" to "MailLocalRuntime.kt",
        )

        fun iosSdkSources(): List<File> =
            File("../../../ios").listFiles { f -> f.isDirectory && f.name.startsWith("tenshu-sdk-ios") }.orEmpty()
                .map { File(it, "src/iosMain") }
                .filter { it.isDirectory }
                .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }

        /**
         * Comments stripped (line comments and KDoc / block lines), so a note that names the call
         * cannot trip or satisfy the scan: the helper's own KDoc names it as the thing not to do.
         */
        fun withoutComments(text: String): String =
            text.lineSequence()
                .filterNot { it.trimStart().let { line -> line.startsWith("*") || line.startsWith("/*") } }
                .joinToString("\n") { it.substringBefore("//") }
    }
}
