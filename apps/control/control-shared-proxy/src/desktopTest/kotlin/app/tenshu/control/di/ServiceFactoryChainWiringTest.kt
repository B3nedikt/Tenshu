package app.tenshu.control.di

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Source-text audit: **every service in `coreSchemaConfigurations()` has an entry in the operation
 * factory chain of all three `PlatformProxyModule`s** (`docs/how-to/add-a-feature-service.md` §3).
 *
 * ⚠⚠ The schema list is common and the factory chain is per platform, so the two go out of step
 * one platform at a time. A service that is in the list but missing from one chain compiles, passes
 * its own tests (each builds a `TestProxy` with its own factory) and passes the other two
 * platforms' smoke runs — and on the third, every one of its operations ends in the chain's
 * `error("No executor found for operation …")`.
 *
 * ⚠ Presence only. Whether the factory was handed the right components is each service's own
 * wiring test ([MoveFenceWiringTest], [RoutineExecutionWiringTest], …).
 */
class ServiceFactoryChainWiringTest {

    @Test
    fun `every service in the schema list has a factory entry on every platform`() {
        val services = servicesInTheSchemaList()
        // ⚠ Anti-vacuity: a parse that finds nothing passes for the wrong reason.
        assertTrue("file" in services && services.size >= 20, "the schema-list scan is stale; found $services")

        val missing = MODULES.flatMap { (platform, path) -> missingFactories(platform, File(path), services) }
        assertTrue(
            missing.isEmpty(),
            "Registered in coreSchemaConfigurations() but absent from a platform's factory chain:\n" +
                missing.joinToString("\n") +
                "\nAdd the `?: <service>ServiceProxyImplementationFactory(...)` arm, or — for a service " +
                "that has no operations — add it to NO_OPERATIONS with the reason.",
        )
    }

    /** The control: the scan above is only worth something if an unwired service fails it. */
    @Test
    fun `a service with no chain entry is reported, once per platform`() {
        val reported = MODULES.flatMap { (platform, path) -> missingFactories(platform, File(path), setOf("file", "noSuch")) }
        assertEquals(MODULES.map { (platform, _) -> "$platform: noSuch" }, reported)
    }

    @Test
    fun `every service is listed as a common and client pair`() {
        // The common module lets the proxy build the composites; the client module builds the
        // operations' request objects. One without the other registers a service nobody can call.
        val body = schemaListBody()
        val common = Regex("""(\w+)ServiceCommonModule""").findAll(body).map { it.groupValues[1] }.toSet()
        val client = Regex("""(\w+)ServiceClientModule""").findAll(body).map { it.groupValues[1] }.toSet()
        assertEquals(common, client, "common-only: ${common - client}, client-only: ${client - common}")
    }

    private companion object {
        val MODULES = listOf(
            "Android" to "src/androidMain/kotlin/app/tenshu/control/di/PlatformProxyModule.kt",
            "desktop" to "src/desktopMain/kotlin/app/tenshu/control/di/PlatformProxyModule.kt",
            "iOS" to "src/iosMain/kotlin/app/tenshu/control/di/PlatformProxyModule.kt",
        )

        /**
         * Services with no operation to dispatch, so no arm in the chain. ⚠ Logging's factory is
         * the `errorEventRecorder`'s, called from the initialization hook instead.
         */
        val NO_OPERATIONS = setOf("logging")

        fun withoutComments(text: String): String =
            text.lineSequence().joinToString("\n") { it.substringBefore("//") }

        fun schemaListBody(): String {
            val source = File("src/commonMain/kotlin/app/tenshu/control/di/ProxyModule.kt")
            assertTrue(source.isFile, "ProxyModule.kt moved; this test is no longer guarding.")
            return withoutComments(source.readText())
                .substringAfter("fun coreSchemaConfigurations()", "")
                .substringBefore("\n)")
        }

        fun servicesInTheSchemaList(): Set<String> =
            Regex("""(\w+)ServiceCommonModule""").findAll(schemaListBody()).map { it.groupValues[1] }.toSet()

        /** `"<platform>: <service>"` for each of [services] with no `?: …Factory(` arm in [module]. */
        fun missingFactories(platform: String, module: File, services: Set<String>): List<String> {
            assertTrue(module.isFile, "the $platform PlatformProxyModule moved; this test is no longer guarding.")
            val text = withoutComments(module.readText())
            return services.sorted().filterNot { service ->
                if (service in NO_OPERATIONS) return@filterNot "${service}ServiceProxyImplementationFactory(" in text
                // `identity` and `sync` name theirs without `Service`; map-region's is fully qualified.
                Regex("""\?:\s*(?:[\w.]+\.)?$service(?:Service)?ProxyImplementationFactory\(""").containsMatchIn(text)
            }.map { "$platform: $it" }
        }
    }
}
