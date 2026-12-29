package org.tenshu.mapregion.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.DefaultTenshuClient
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.getOrNull
import org.tenshu.core.mapregion.ForwardGeocode
import org.tenshu.core.TResult
import org.tenshu.core.fold
import org.tenshu.core.mapregion.PlaceSearchUnavailableError
import org.tenshu.core.mapregion.forwardGeocode
import org.tenshu.mapregion.client.mapRegionService
import org.tenshu.mapregion.test.createMapRegionProxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `forwardGeocode` driven end-to-end through a real client over an in-process proxy
 * (`photos-feature-onboarding.md` §19): the gate refuses **before** the geocoder is asked, and an
 * answer arrives as materialised [org.tenshu.core.mapregion.PlaceCandidate]s.
 *
 * ⚠⚠ Reading the fields is the point, as in [ReverseGeocodePlaceOpTest]: a composite with no
 * common-module factory fails every call as an opaque `error/internal`, and a list that merely
 * succeeded would not show it.
 */
class ForwardGeocodeOpTest {

    private class RecordingGeocoder(
        private val answer: List<ForwardPlace>? = listOf(LISBON),
    ) : ProxyReverseGeocoderEgress {
        val searches = mutableListOf<Triple<String, String, Int>>()
        override suspend fun label(lat: Double, lng: Double): String? = null
        override suspend fun search(words: String, language: String, limit: Int): List<ForwardPlace>? {
            searches += Triple(words, language, limit)
            return answer
        }
    }

    private fun clientFor(
        geocoder: ProxyReverseGeocoderEgress?,
        allowed: (suspend (SessionContext) -> Boolean)?,
    ): TenshuClient {
        val proxy = createMapRegionProxy(reverseGeocoder = geocoder, placeSearchAllowed = allowed)
        return DefaultTenshuClient(
            TenshuEnvironment(
                taskExecutor = proxy.localTaskExecutor,
                schemaRegistry = proxy.schemaRegistry,
                tContext = proxy.tContext,
                requestChainFactory = { ctx -> LocalRequestChain(proxy.localTaskExecutor, ctx) },
            ),
        )
    }

    @Test
    fun anAllowedCallerGetsMaterialisedCandidates() = runTest {
        val geocoder = RecordingGeocoder()
        val places = clientFor(geocoder, allowed = { true }).mapRegionService
            .forwardGeocode("Lisbon", "de", 5)
            .getOrNull()?.toList() ?: error("forwardGeocode() returned a failure")

        assertEquals(listOf(Triple("Lisbon", "de", 5)), geocoder.searches)
        val lisbon = places.single()
        assertEquals("Lisbon", lisbon.name.get(), "the composite never materialised")
        assertEquals("city", lisbon.kind.get())
        assertEquals("PT", lisbon.countryCode.get())
        assertEquals("Portugal", lisbon.country.get())
        assertEquals(386_000_000L, lisbon.minLatE7.get())
        assertEquals(-92_500_000L, lisbon.minLngE7.get())
        assertEquals(388_000_000L, lisbon.maxLatE7.get())
        assertEquals(-90_000_000L, lisbon.maxLngE7.get())
    }

    @Test
    fun aRefusingGateNeverReachesTheGeocoder() = runTest {
        val geocoder = RecordingGeocoder()
        val result = clientFor(geocoder, allowed = { false }).mapRegionService
            .forwardGeocode("Lisbon", "en", 5)

        assertReason(PlaceSearchUnavailableError.REFUSED, result)
        assertTrue(geocoder.searches.isEmpty(), "the words left without the switch")
    }

    @Test
    fun anUnwiredGateRefusesToo() = runTest {
        // A platform that wires no gate (iOS Control, the JS SDK, Maps' in-process proxy) never sends.
        val geocoder = RecordingGeocoder()
        val result = clientFor(geocoder, allowed = null).mapRegionService
            .forwardGeocode("Lisbon", "en", 5)

        assertReason(PlaceSearchUnavailableError.REFUSED, result)
        assertTrue(geocoder.searches.isEmpty())
    }

    @Test
    fun blankWordsAreNotSentEvenWhenAllowed() = runTest {
        val geocoder = RecordingGeocoder()
        var asked = false
        val places = clientFor(geocoder, allowed = { asked = true; true }).mapRegionService
            .forwardGeocode("   ", "en", 5)
            .getOrNull() ?: error("forwardGeocode() returned a failure")

        assertTrue(places.toList().isEmpty())
        assertTrue(geocoder.searches.isEmpty())
        assertTrue(!asked, "blank words are answered before the switch is even read")
    }

    @Test
    fun wordsAreTrimmedAndCappedAndTheLimitClamped() = runTest {
        val geocoder = RecordingGeocoder()
        val client = clientFor(geocoder, allowed = { true })
        client.mapRegionService.forwardGeocode("  ${"a".repeat(150)}  ", "en", 500).getOrNull()
        client.mapRegionService.forwardGeocode("Porto", "en", 0).getOrNull()

        assertEquals("a".repeat(100), geocoder.searches[0].first)
        assertEquals(ForwardGeocode.MAX_LIMIT.toInt(), geocoder.searches[0].third)
        assertEquals(1, geocoder.searches[1].third)
    }

    @Test
    fun anUnreachableHostIsAFailureNotNothingFound() = runTest {
        val result = clientFor(RecordingGeocoder(answer = null), allowed = { true }).mapRegionService
            .forwardGeocode("Lisbon", "en", 5)

        assertReason(PlaceSearchUnavailableError.UNREACHABLE, result)
    }

    /** ⚠ Could-not-look must reach the app as this typed error, its field readable, never as `[]`. */
    private fun assertReason(reason: String, result: TResult<*>) {
        val error = result.fold(onSuccess = { null }, onFailure = { it })
        assertTrue(error is PlaceSearchUnavailableError, "got ${error?.let { it::class.simpleName }}")
        assertEquals(reason, error.reason.get())
    }

    private companion object {
        val LISBON = ForwardPlace(
            name = "Lisbon",
            kind = "city",
            countryCode = "PT",
            country = "Portugal",
            minLat = 38.6,
            minLng = -9.25,
            maxLat = 38.8,
            maxLng = -9.0,
        )
    }
}
