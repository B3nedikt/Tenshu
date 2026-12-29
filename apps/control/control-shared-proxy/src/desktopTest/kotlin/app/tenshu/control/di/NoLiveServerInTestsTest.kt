package app.tenshu.control.di

import kotlin.test.Test
import kotlin.test.assertEquals
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication

/**
 * Pins the server addresses root `build.gradle.kts` gives every test JVM. The platform module
 * defaults to the live relay, and a harness that fakes `SyncRelay` still builds the real content
 * store on that address, so without the override an ordinary test run sends requests to production.
 *
 * ⚠ If this goes red, the build-side setting stopped applying: do not weaken the test.
 */
class NoLiveServerInTestsTest {

    @Test
    fun theRealPlatformModuleNamesNoLiveRelay() {
        val app = koinApplication { modules(platformProxyModule) }
        try {
            assertEquals(NOWHERE, app.koin.get<String>(named("syncRelayUrl")))
        } finally {
            app.close()
        }
    }

    @Test
    fun theCommerceSeamNamesNoLiveIssuer() {
        assertEquals(NOWHERE, desktopCommerceOrigin())
    }

    private companion object {
        /** Refuses every connection; the value root `build.gradle.kts` sets. */
        const val NOWHERE = "http://127.0.0.1:9"
    }
}
