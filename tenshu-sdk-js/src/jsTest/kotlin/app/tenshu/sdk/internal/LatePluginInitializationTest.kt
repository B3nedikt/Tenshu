package app.tenshu.sdk.internal

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A plugin registered after the runtime was built is initialised once: by the proxy's attempt when
 * reading the caller runs it (no session minted yet, so the attempt sees the plugin already
 * registered), and by the augment hook otherwise.
 */
class LatePluginInitializationTest {

    private val registered = mutableListOf<String>()
    private val initialized = mutableListOf<String>()
    private var attemptsRun = 0
    private var proxyInitialised = false

    /** The proxy caller's read: the first one runs the attempt, which initialises every registered plugin. */
    private fun readCaller(): String {
        if (!proxyInitialised) {
            attemptsRun++
            registered.forEach { initialized += it }
            proxyInitialised = true
        }
        return "caller"
    }

    private fun registerLate(id: String) {
        registered += id
        initializeLatePlugin(
            attemptsRun = { attemptsRun },
            caller = ::readCaller,
            initialize = { _ -> initialized += id },
        )
    }

    @Test
    fun aPluginRegisteredBeforeAnySession_isInitialisedOnce_byTheAttemptItsReadRuns() {
        registerLate("late")

        assertEquals(listOf("late"), initialized)
        assertEquals(1, attemptsRun)
    }

    @Test
    fun aPluginRegisteredAfterTheProxyInitialised_isInitialisedOnce_byTheHook() {
        readCaller()
        registerLate("late")

        assertEquals(listOf("late"), initialized)
        assertEquals(1, attemptsRun)
    }
}
