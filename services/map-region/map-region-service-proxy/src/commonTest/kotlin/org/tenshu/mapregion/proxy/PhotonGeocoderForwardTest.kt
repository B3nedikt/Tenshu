package org.tenshu.mapregion.proxy

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Photon's forward answer as [ForwardPlace]s (`photos-feature-onboarding.md` §19.1): every candidate
 * carries a box. Pure, like [PhotonGeocoderPlaceTest], for the same virtual-clock reason.
 */
class PhotonGeocoderForwardTest {

    private fun feature(
        name: String? = "Lisbon",
        type: String? = "city",
        osmKey: String? = "place",
        osmValue: String? = "city",
        countryCode: String? = "pt",
        country: String? = "Portugal",
        extent: List<Double>? = null,
        lng: Double = -9.1365919,
        lat: Double = 38.7077507,
    ) = PhotonFeature(
        geometry = PhotonGeometry(listOf(lng, lat)),
        properties = PhotonProperties(
            name = name, type = type, osmKey = osmKey, osmValue = osmValue,
            countryCode = countryCode, country = country, extent = extent,
        ),
    )

    @Test
    fun anExtentIsTheBox() {
        // Photon's extent is [west, north, east, south].
        val place = PhotonGeocoder.forwardPlaces(listOf(feature(extent = listOf(-9.23, 38.79, -9.09, 38.69)))).single()
        assertEquals(38.69, place.minLat)
        assertEquals(-9.23, place.minLng)
        assertEquals(38.79, place.maxLat)
        assertEquals(-9.09, place.maxLng)
    }

    /** ⚠ Fiji spans the antimeridian: west 177 > east -178 must survive, or the box rings the world. */
    @Test
    fun anExtentAcrossTheAntimeridianKeepsItsOrder() {
        val place = PhotonGeocoder.forwardPlaces(
            listOf(feature(name = "Fiji", type = "country", osmValue = "country", extent = listOf(177.0, -12.4, -178.0, -21.0))),
        ).single()
        assertEquals(177.0, place.minLng)
        assertEquals(-178.0, place.maxLng)
        assertEquals(-21.0, place.minLat)
        assertEquals(-12.4, place.maxLat)
    }

    @Test
    fun aPointBoxNearTheAntimeridianWraps() {
        val place = PhotonGeocoder.forwardPlaces(listOf(feature(name = "Taveuni", lng = 179.95, lat = -16.8))).single()
        assertTrue(place.minLng > place.maxLng, "the box crosses: ${place.minLng}..${place.maxLng}")
        assertTrue(place.minLng < 179.95 && place.maxLng < -179.0)
    }

    @Test
    fun aPointOnlyCityGetsABoxAroundThePoint() {
        val place = PhotonGeocoder.forwardPlaces(listOf(feature())).single()
        assertTrue(place.minLat < 38.7077507 && place.maxLat > 38.7077507)
        assertTrue(place.minLng < -9.1365919 && place.maxLng > -9.1365919)
        // A city's half side is 15 km: ~0.135° of latitude each way.
        assertTrue(abs((place.maxLat - place.minLat) / 2 - 15_000.0 / 111_320.0) < 1e-9)
    }

    @Test
    fun aStreetGetsASmallerBoxThanACity() {
        val street = PhotonGeocoder.forwardPlaces(listOf(feature(type = "street", osmKey = "highway", osmValue = "residential"))).single()
        val city = PhotonGeocoder.forwardPlaces(listOf(feature())).single()
        assertEquals("street", street.kind)
        assertTrue(street.maxLat - street.minLat < city.maxLat - city.minLat)
    }

    @Test
    fun aCountryWithoutAnExtentIsDropped() {
        val places = PhotonGeocoder.forwardPlaces(
            listOf(feature(name = "Portugal", type = "country", osmValue = "country")),
        )
        assertTrue(places.isEmpty(), "a country's point says nothing about where in it a photo was taken")
    }

    @Test
    fun aCountryWithAnExtentIsKept() {
        val places = PhotonGeocoder.forwardPlaces(
            listOf(feature(name = "Portugal", type = "country", osmValue = "country", extent = listOf(-31.5, 42.2, -6.2, 29.8))),
        )
        assertEquals("country", places.single().kind)
    }

    @Test
    fun theCountryCodeIsUpperCased() {
        assertEquals("PT", PhotonGeocoder.forwardPlaces(listOf(feature())).single().countryCode)
    }

    @Test
    fun aTownOrVillageIsNamedAsSuchThoughPhotonSaysCity() {
        assertEquals("town", PhotonGeocoder.forwardPlaces(listOf(feature(osmValue = "town"))).single().kind)
        assertEquals("village", PhotonGeocoder.forwardPlaces(listOf(feature(osmValue = "hamlet"))).single().kind)
        assertEquals("other", PhotonGeocoder.forwardPlaces(listOf(feature(type = "weird", osmKey = "amenity"))).single().kind)
    }

    @Test
    fun aNamelessFeatureIsDropped() {
        assertTrue(PhotonGeocoder.forwardPlaces(listOf(feature(name = " "))).isEmpty())
    }

    @Test
    fun theLanguageIsOneOfPhotonsOrOmitted() {
        assertEquals("de", PhotonGeocoder.photonLanguage("de-AT"))
        assertEquals("fr", PhotonGeocoder.photonLanguage("FR"))
        assertEquals("it", PhotonGeocoder.photonLanguage("it_IT"))
        assertEquals("en", PhotonGeocoder.photonLanguage("en"))
        assertNull(PhotonGeocoder.photonLanguage("pt-PT"))
        assertNull(PhotonGeocoder.photonLanguage(""))
    }
}
