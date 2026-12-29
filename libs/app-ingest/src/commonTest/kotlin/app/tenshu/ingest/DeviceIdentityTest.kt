package app.tenshu.ingest

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [DeviceIdentity] is the fix for the "screen opened before sync identity was up, and stayed
 * on the defaults for the rest of the session" race — so what it must prove is that a
 * resolver which is blank *at first* still lands, and that a resolver which never lands
 * doesn't park a user gesture forever.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceIdentityTest {

    @Test
    fun awaitRetriesUntilTheProxyKnowsTheDeviceId() = runTest {
        var calls = 0
        val identity = DeviceIdentity {
            calls++
            if (calls < 3) null else "device-1"
        }

        assertEquals("device-1", identity.await())
        assertEquals(3, calls, "retried until resolved")
    }

    /** ⚠⚠ *Forget this device* mints a new id while the app beside Control keeps running. */
    @Test
    fun aNewPairingsIdIsSeenAtTheNextRead() = runTest {
        var id = "device-1"
        val identity = DeviceIdentity { id }
        assertEquals("device-1", identity.await())

        id = "device-2"

        assertEquals("device-2", identity.await())
    }

    @Test
    fun theLastKnownIdStandsInWhileTheProxyDoesNotAnswer() = runTest {
        var up = true
        val identity = DeviceIdentity { if (up) "device-1" else error("proxy not up") }
        identity.await()

        up = false

        assertEquals("device-1", identity.awaitOrNull(timeoutMs = 500))
    }

    @Test
    fun anOpenStreamMovesToTheNewDevicesRows() = runTest {
        var id = "device-1"
        val cues = MutableSharedFlow<Unit>()
        val rows = mapOf("device-1" to flow { emit("a"); awaitCancellation() }, "device-2" to flow { awaitCancellation() })
        val seen = mutableListOf<String>()
        backgroundScope.launch { DeviceIdentity(cues) { id }.observe("seed") { rows.getValue(it) }.collect { seen += it } }
        runCurrent()
        assertEquals(listOf("seed", "a"), seen)

        // A cue that moved nothing starts nothing again.
        cues.emit(Unit)
        runCurrent()
        assertEquals(listOf("seed", "a"), seen)

        // ⚠ The new device has no row yet, and its stream is silent: the old device's value must not stay.
        id = "device-2"
        cues.emit(Unit)
        runCurrent()
        assertEquals(listOf("seed", "a", "seed"), seen)
    }

    /** ⚠ With no cue at all: a write that lands on the new device's row must be seen by the open stream. */
    @Test
    fun aReadThatMeetsANewIdMovesTheOpenStream() = runTest {
        var id = "device-1"
        val seen = mutableListOf<String>()
        val identity = DeviceIdentity { id }
        backgroundScope.launch { identity.ids().collect { seen += it } }
        runCurrent()

        id = "device-2"
        identity.await()
        runCurrent()

        assertEquals(listOf("device-1", "device-2"), seen)
    }

    @Test
    fun aFailedCueStreamDoesNotEndTheRows() = runTest {
        val rows = MutableStateFlow("a")
        val seen = mutableListOf<String>()
        val identity = DeviceIdentity(flow<Unit> { error("proxy went away") }) { "device-1" }
        backgroundScope.launch { identity.observe("seed") { rows }.collect { seen += it } }
        runCurrent()

        rows.value = "b"
        runCurrent()

        assertEquals(listOf("seed", "a", "b"), seen)
    }

    @Test
    fun awaitOrNullGivesUpSoAWriteNeverHangs() = runTest {
        val identity = DeviceIdentity { null }

        assertNull(identity.awaitOrNull(timeoutMs = 500))
    }

    @Test
    fun aThrowingProxyIsTreatedAsUnresolvedAndRetried() = runTest {
        var calls = 0
        val identity = DeviceIdentity {
            calls++
            if (calls < 3) error("proxy not up") else "device-1"
        }

        // The old one-shot resolve let this escape into the collector's flow; an unreachable
        // proxy is exactly the state to keep retrying through.
        assertEquals("device-1", identity.await())
    }

    @Test
    fun awaitKeepsWaitingWhileIdentityIsUnresolved() = runTest {
        val identity = DeviceIdentity { null }

        // The unbounded form is for read flows, whose collector cancellation is the exit —
        // it must NOT fall through to a default the way the old one-shot resolve did.
        assertNull(withTimeoutOrNull(500) { identity.await() })
    }
}
