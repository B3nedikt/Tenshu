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
