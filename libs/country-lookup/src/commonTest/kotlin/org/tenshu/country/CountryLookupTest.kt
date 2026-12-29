package org.tenshu.country

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Known points against the bundled table (`photos-places-map.md` PS-2). Each pair across a border
 * sits a few kilometres from it: land borders are simplified to 0.001 degree (about 110 m) and coasts
 * to 0.02 degree (the doc's as-built section), so a point nearer than that is not something it promises.
 */
class CountryLookupTest {
    private val lookup = CountryLookup.default

    private fun at(lat: Double, lng: Double): String? =
        lookup.countryAt((lat * 1e7).toInt(), (lng * 1e7).toInt())?.alpha2

    @Test fun lisbonAndPorto() {
        assertEquals("PT", at(38.7223, -9.1393))
        assertEquals("PT", at(41.1579, -8.6291))
    }

    /** A second part of a multi-part country: the islands, far from the mainland's polygon. */
    @Test fun madeiraIsPortugal() {
        assertEquals("PT", at(32.6669, -16.9241)) // Funchal
        assertEquals("PT", at(37.7412, -25.6756)) // Ponta Delgada, Azores
    }

    @Test fun strasbourgAndKehlAcrossTheRhine() {
        assertEquals("FR", at(48.5818, 7.7509)) // Strasbourg cathedral
        assertEquals("DE", at(48.5700, 7.8180)) // Kehl town centre
    }

    @Test fun genevaAndAnnemasse() {
        assertEquals("CH", at(46.2044, 6.1432))
        assertEquals("FR", at(46.1934, 6.2342))
    }

    /** Enclaves are holes in the surrounding country: the parity count, not the first hit. */
    @Test fun enclavesAreNotTheirSurroundings() {
        assertEquals("VA", at(41.9033, 12.4534)) // St Peter's, north aisle
        assertEquals("IT", at(41.8902, 12.4922)) // Colosseum
        assertEquals("SM", at(43.9356, 12.4473))
        assertEquals("IT", at(43.9900, 12.6500)) // Rimini, off San Marino
        assertEquals("LS", at(-29.3151, 27.4869)) // Maseru
        assertEquals("ZA", at(-29.0852, 26.1596)) // Bloemfontein
    }

    @Test fun monacoAndNice() {
        assertEquals("MC", at(43.7397, 7.4277)) // Monte Carlo
        assertEquals("FR", at(43.7102, 7.2620)) // Nice
    }

    /**
     * ⚠ Natural Earth draws the Vatican as a dot about 110 m by 130 m over the basilica, not the
     * city's 0.44 km²: St Peter's Square and the Vatican Gardens answer IT. Pinned so a dataset
     * that draws it properly is noticed.
     */
    @Test fun theVaticanIsADot() {
        assertEquals("IT", at(41.9022, 12.4572)) // St Peter's Square
        assertEquals("IT", at(41.9045, 12.4490)) // Vatican Gardens
    }

    /** A point just off the drawn coast takes the coast's country; the open sea does not. */
    @Test fun aBeachOrAHarbourIsTheCoastsCountry() {
        val offCascais = Pair(386_850_000, -94_300_000) // a boat off Cascais
        assertEquals("PT", lookup.countryAt(offCascais.first, offCascais.second)?.alpha2)
        assertNull(lookup.countryAt(offCascais.first, offCascais.second, shoreMetres = 0))
        assertNull(at(38.6700, -9.6000)) // 20 km out
    }

    @Test fun theOpenSeaIsNoCountry() {
        assertNull(at(40.0, -30.0)) // mid-Atlantic
        assertNull(at(-40.0, 90.0)) // Indian Ocean
        assertNull(at(0.0, 0.0))
    }

    /** Fiji and Chukotka straddle the antimeridian: Natural Earth splits them at ±180. */
    @Test fun eitherSideOfTheAntimeridian() {
        assertEquals("FJ", at(-18.1416, 178.4419)) // Suva
        assertEquals("FJ", at(-16.6900, -179.8700)) // Rabi, east of 180
        assertEquals("RU", at(64.7337, 177.5089)) // Anadyr
        assertEquals("RU", at(64.4232, -173.2258)) // Provideniya, east of 180
        assertEquals("US", at(64.5011, -165.4064)) // Nome, across the strait
    }

    @Test fun thePoles() {
        assertNull(at(90.0, 0.0))
        assertEquals("AQ", at(-90.0, 0.0))
        assertEquals("AQ", at(-89.9, 123.0))
        assertEquals("AQ", lookup.countryAt(-900_000_000, -1_800_000_000)?.alpha2)
    }

    @Test fun theFullCoordinateRangeIsSafe() {
        for (lat in listOf(-900_000_000, -1, 0, 1, 899_999_999, 900_000_000)) {
            for (lng in listOf(-1_800_000_000, -1, 0, 1, 1_800_000_000)) {
                lookup.countryAt(lat, lng) // must not throw
            }
        }
    }

    /**
     * ⚠ Baarle-Hertog's Belgian enclaves inside the Netherlands are a few hundred metres across:
     * Natural Earth does not draw them, so the town answers NL. Pinned so a dataset change that
     * does draw them is noticed.
     */
    @Test fun baarleIsNotRepresented() {
        assertEquals("NL", at(51.4404, 4.9283))
    }

    @Test fun namesInManyLanguagesFindTheCountry() {
        assertEquals(setOf(CountryCode("PT")), lookup.countriesNamed("Portugal"))
        assertEquals(setOf(CountryCode("PT")), lookup.countriesNamed("  PORTUGAL "))
        assertEquals(setOf(CountryCode("AT")), lookup.countriesNamed("Österreich"))
        assertEquals(setOf(CountryCode("AT")), lookup.countriesNamed("osterreich"))
        assertEquals(setOf(CountryCode("DE")), lookup.countriesNamed("Deutschland"))
        assertEquals(setOf(CountryCode("DE")), lookup.countriesNamed("allemagne"))
        assertEquals(setOf(CountryCode("DE")), lookup.countriesNamed("Германия"))
        assertEquals(setOf(CountryCode("JP")), lookup.countriesNamed("日本"))
        assertEquals(setOf(CountryCode("CI")), lookup.countriesNamed("cote d'ivoire"))
        assertEquals(setOf(CountryCode("MX")), lookup.countriesNamed("México"))
        assertEquals(setOf(CountryCode("US")), lookup.countriesNamed("United States of America"))
    }

    /** Text typed in decomposed form (a base letter, then a combining mark) folds the same way. */
    @Test fun decomposedAccentsFold() {
        assertEquals(setOf(CountryCode("AT")), lookup.countriesNamed("Österreich"))
    }

    @Test fun anUnknownNameIsEmptyNotAnError() {
        assertTrue(lookup.countriesNamed("Atlantis").isEmpty())
        assertTrue(lookup.countriesNamed("").isEmpty())
        assertTrue(lookup.countriesNamed("port").isEmpty()) // whole names only
    }

    @Test fun everyCountryHasAnEnglishName() {
        assertTrue(lookup.countries.size > 200)
        for (c in lookup.countries) assertTrue(lookup.namesOf(c).isNotEmpty(), "$c has no name")
    }

    /** +180 and -180 are the same meridian: Taveuni lies across it. */
    @Test
    fun plusAndMinus180AreTheSameMeridian() {
        val lookup = CountryLookup.default
        assertEquals(CountryCode("FJ"), lookup.countryAt(-168_000_000, -1_800_000_000, shoreMetres = 0))
        assertEquals(CountryCode("FJ"), lookup.countryAt(-168_000_000, 1_800_000_000, shoreMetres = 0))
    }

    /** Land no state is given answers null, never the nearest neighbour (Bir Tawil, the Siachen Glacier). */
    @Test
    fun landNoStateIsGivenIsNoCountry() {
        val lookup = CountryLookup.default
        assertNull(lookup.countryAt(219_700_000, 336_000_000), "Bir Tawil, 3 km in")
        assertNull(lookup.countryAt(353_000_000, 771_000_000), "the Siachen Glacier")
        assertTrue(CountryCode("--") !in lookup.countries)
    }

    /** A territory carrying its state's code lends it no names: "Akrotiri" is not the United Kingdom. */
    @Test
    fun aTerritorysNameDoesNotFindItsState() {
        val lookup = CountryLookup.default
        for (name in listOf("Akrotiri", "Dhekelia", "Guantanamo Bay", "Clipperton Island", "Coral Sea Islands")) {
            assertEquals(emptySet(), lookup.countriesNamed(name), name)
        }
        assertEquals("United Kingdom", lookup.namesOf(CountryCode("GB")).first())
        assertEquals("Cuba", lookup.namesOf(CountryCode("CU")).first())
    }

    /** Vowel signs are letters' parts, not accents: Togo and Tonga stay apart in Hindi. */
    @Test
    fun indicVowelSignsAreNotFolded() {
        val lookup = CountryLookup.default
        val togo = lookup.namesOf(CountryCode("TG")).first { it.any { c -> c.code in 0x0900..0x097F } }
        assertEquals(setOf(CountryCode("TG")), lookup.countriesNamed(togo))
    }

    /** The generator's aliases (§3.2.6): names people use that Natural Earth lacks. */
    @Test
    fun aliasesFindTheirCountry() {
        val gb = setOf(CountryCode("GB"))
        for (name in listOf("UK", "Great Britain", "England", "Scotland", "Wales", "Northern Ireland", "uk", "england")) {
            assertEquals(gb, lookup.countriesNamed(name), name)
        }
        assertEquals(setOf(CountryCode("NL")), lookup.countriesNamed("Holland"))
        assertEquals(setOf(CountryCode("US")), lookup.countriesNamed("America"))
        assertEquals(setOf(CountryCode("US")), lookup.countriesNamed("USA"))
        assertEquals(setOf(CountryCode("KR")), lookup.countriesNamed("Korea"))
        assertEquals(setOf(CountryCode("MK")), lookup.countriesNamed("Macedonia"))
        // ⚠ Both Congos: NE's "Congo" is the Republic alone.
        assertEquals(setOf(CountryCode("CG"), CountryCode("CD")), lookup.countriesNamed("Congo"))
    }

    /** An alias is a search word, never a name to show. */
    @Test
    fun anAliasIsNeverShown() {
        assertEquals("United Kingdom", lookup.nameIn(CountryCode("GB"), "en"))
        assertEquals("United Kingdom", lookup.namesOf(CountryCode("GB")).first())
        assertEquals("Netherlands", lookup.nameIn(CountryCode("NL"), "en"))
        assertTrue("Holland" in lookup.namesOf(CountryCode("NL")))
    }

    @Test
    fun nameInTheAsksLanguageWithAnEnglishFallback() {
        val pt = CountryCode("PT")
        val de = CountryCode("DE")
        assertEquals("Deutschland", lookup.nameIn(de, "de"))
        assertEquals("Deutschland", lookup.nameIn(de, "de-AT"))
        assertEquals("Deutschland", lookup.nameIn(de, "DE_ch"))
        assertEquals("Allemagne", lookup.nameIn(de, "fr"))
        assertEquals("Germany", lookup.nameIn(de, "en-GB"))
        assertEquals("Portugal", lookup.nameIn(pt, "pt-BR"))
        assertEquals("Schweiz", lookup.nameIn(CountryCode("CH"), "de"))
        // A language Natural Earth has no column for: English.
        assertEquals("Germany", lookup.nameIn(de, "fi"))
        assertEquals("Germany", lookup.nameIn(de, ""))
        // ⚠ English, not merely the first name: Natural Earth's first name for CI is "Côte d'Ivoire".
        assertEquals("Côte d'Ivoire", lookup.namesOf(CountryCode("CI")).first())
        assertEquals("Ivory Coast", lookup.nameIn(CountryCode("CI"), "fi"))
        // Chinese by script and region.
        val simplified = lookup.nameIn(CountryCode("TW"), "zh")
        val traditional = lookup.nameIn(CountryCode("TW"), "zh-Hant")
        assertEquals(traditional, lookup.nameIn(CountryCode("TW"), "zh-TW"))
        assertEquals(simplified, lookup.nameIn(CountryCode("TW"), "zh-Hans-CN"))
        assertTrue(simplified != null && traditional != null)
        assertNull(lookup.nameIn(CountryCode("ZZ"), "en"))
        assertTrue("en" in lookup.nameLanguages && "zh-Hant" in lookup.nameLanguages)
    }

    /** Every country has a name in every language the table carries, falling back to English. */
    @Test
    fun everyCountryHasANameInEveryLanguage() {
        for (c in lookup.countries) for (l in lookup.nameLanguages) {
            assertTrue(!lookup.nameIn(c, l).isNullOrBlank(), "$c in $l")
        }
    }

    /** The boxes cover the land they come from, one per part. */
    @Test
    fun boundsCoverEveryPart() {
        val pt = lookup.boundsOf(CountryCode("PT"))
        fun covered(lat: Double, lng: Double) = pt.any {
            val la = (lat * 1e7).toInt(); val ln = (lng * 1e7).toInt()
            la in it.minLatE7..it.maxLatE7 && ln in it.minLngE7..it.maxLngE7
        }
        assertTrue(covered(38.72, -9.14), "Lisbon")
        assertTrue(covered(32.65, -16.91), "Funchal, Madeira")
        assertTrue(covered(37.74, -25.67), "Ponta Delgada, the Azores")
        assertTrue(pt.size > 3, "the mainland and the islands are separate parts")
        for (b in pt) assertTrue(b.minLatE7 <= b.maxLatE7 && b.minLngE7 <= b.maxLngE7)
        assertTrue(lookup.boundsOf(CountryCode("ZZ")).isEmpty())
        for (c in lookup.countries) assertTrue(lookup.boundsOf(c).isNotEmpty(), "$c has no land")
    }
}
