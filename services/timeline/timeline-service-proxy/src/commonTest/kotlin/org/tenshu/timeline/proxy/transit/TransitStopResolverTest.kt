package org.tenshu.timeline.proxy.transit

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [TransitStopResolver] is what keeps `resolveTransitStops` from re-sending every leg's endpoints on
 * every re-projection (`timeline-home-load-performance.md` §6). Real dispatchers throughout: the
 * timeouts and the resolver's own scope are real.
 */
class TransitStopResolverTest {

    private val leg = TransitLeg("trace-1", 481_272_000L, 116_045_000L, 481_425_000L, 115_775_000L)

    private class CountingLookups(
        private val stop: suspend (Long) -> String = { lat -> if (lat > 481_300_000L) "Odeonsplatz" else "München Ost" },
        private val line: suspend () -> String = { "U5" },
    ) : TransitStopLookups {
        val stops = MutableStateFlow(0)
        val lines = MutableStateFlow(0)

        override suspend fun stopNear(latE7: Long, lngE7: Long): String {
            stops.update { it + 1 }
            return stop(latE7)
        }

        override suspend fun lineServing(fromLatE7: Long, fromLngE7: Long, toLatE7: Long, toLngE7: Long): String {
            lines.update { it + 1 }
            return line()
        }
    }

    private class MemoryBackend : TransitStopNameBackend {
        val entries = linkedMapOf<String, String>()
        override fun payloads() = entries.values.toList()
        override fun put(id: String, payload: String) { entries[id] = payload }
    }

    private fun real(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = runTest {
        withContext(Dispatchers.Default) { withTimeout(10_000) { block() } }
    }

    @Test
    fun aNamedLegIsAskedOnceNoMatterHowOftenItIsRead() = real {
        val resolver = TransitStopResolver()
        val lookups = CountingLookups()

        val first = resolver.resolve(leg, allowGeocoding = true, lookups)
        repeat(5) { resolver.resolve(leg, allowGeocoding = true, lookups) }

        assertEquals("München Ost", first.originStop)
        assertEquals("Odeonsplatz", first.destinationStop)
        assertEquals("U5", first.line)
        assertEquals(2, lookups.stops.value)
        assertEquals(1, lookups.lines.value)
    }

    @Test
    fun withTheOptInOffNoStopIsAskedButTheLineIs() = real {
        val resolver = TransitStopResolver()
        val lookups = CountingLookups()

        val names = resolver.resolve(leg, allowGeocoding = false, lookups)

        assertEquals(0, lookups.stops.value, "a coordinate went to the geocoder with the opt-in off")
        assertEquals("", names.originStop)
        assertEquals("U5", names.line)
    }

    @Test
    fun optingInLaterIsNotChargedForTheAttemptsMadeWhileOff() = real {
        // ⚠ Keyed on the opt-in: off, the budget is spent on the line alone, and a user who opts in
        // later must still get their stops named.
        val resolver = TransitStopResolver()
        val lookups = CountingLookups(line = { "" })
        repeat(StopLookup.MAX_ATTEMPTS) { resolver.resolve(leg, allowGeocoding = false, lookups) }

        val names = resolver.resolve(leg, allowGeocoding = true, lookups)

        assertEquals("München Ost", names.originStop)
    }

    @Test
    fun aHungLookupCostsOneAttemptAndKeepsWhatTheOthersAnswered() = real {
        val resolver = TransitStopResolver(timeoutMs = 100)
        val lookups = CountingLookups(stop = { lat -> if (lat > 481_300_000L) "Odeonsplatz" else awaitCancellation() })

        val names = resolver.resolve(leg, allowGeocoding = true, lookups)

        assertEquals("", names.originStop)
        assertEquals("Odeonsplatz", names.destinationStop)
        assertEquals("U5", names.line)
        assertEquals(1, names.attempts)
    }

    @Test
    fun aLookupWhoseAskerWentAwayStillFinishesAndCounts() = real {
        // ⚠⚠ A deferred resolution is cancelled whenever its stream closes or the list re-projects.
        // A lookup cancelled there had already sent its coordinates and was never counted, so the
        // same legs went to the geocoder again and again.
        val release = CompletableDeferred<Unit>()
        val resolver = TransitStopResolver()
        val lookups = CountingLookups(stop = { lat ->
            release.await()
            if (lat > 481_300_000L) "Odeonsplatz" else "München Ost"
        })

        val asker = launch { resolver.resolve(leg, allowGeocoding = true, lookups) }
        lookups.stops.first { it >= 2 }
        asker.cancelAndJoin()
        release.complete(Unit)

        val names = resolver.resolve(leg, allowGeocoding = true, lookups)
        assertEquals("München Ost", names.originStop, "the lookup the cancelled asker started was lost")
        assertEquals(2, lookups.stops.value, "a lookup already sent was asked again")
    }

    @Test
    fun twoAskersAtOnceShareOneLookup() = real {
        val release = CompletableDeferred<Unit>()
        val resolver = TransitStopResolver()
        val lookups = CountingLookups(stop = { lat ->
            release.await()
            if (lat > 481_300_000L) "Odeonsplatz" else "München Ost"
        })

        coroutineScope {
            val a = async { resolver.resolve(leg, allowGeocoding = true, lookups) }
            val b = async { resolver.resolve(leg, allowGeocoding = true, lookups) }
            lookups.stops.first { it >= 2 }
            release.complete(Unit)
            assertEquals(a.await().originStop, b.await().originStop)
        }
        assertEquals(2, lookups.stops.value)
    }

    @Test
    fun aRestartedControlReadsTheNamesItSavedAndAsksNothing() = real {
        val backend = MemoryBackend()
        TransitStopResolver(TransitStopNameStore(backend)).resolve(leg, allowGeocoding = true, CountingLookups())

        val lookups = CountingLookups()
        val names = TransitStopResolver(TransitStopNameStore(backend)).resolve(leg, allowGeocoding = true, lookups)

        assertEquals("München Ost", names.originStop)
        assertEquals(0, lookups.stops.value + lookups.lines.value, "a saved, fully named leg was asked again")
    }

    @Test
    fun aRestartRetriesOnlyThePartStillMissing() = real {
        val backend = MemoryBackend()
        TransitStopResolver(TransitStopNameStore(backend))
            .resolve(leg, allowGeocoding = true, CountingLookups(line = { "" }))

        val lookups = CountingLookups(line = { "" })
        TransitStopResolver(TransitStopNameStore(backend)).resolve(leg, allowGeocoding = true, lookups)

        assertEquals(0, lookups.stops.value, "a stop it had saved was sent to the geocoder again")
        assertTrue(lookups.lines.value <= 1)
    }
}
