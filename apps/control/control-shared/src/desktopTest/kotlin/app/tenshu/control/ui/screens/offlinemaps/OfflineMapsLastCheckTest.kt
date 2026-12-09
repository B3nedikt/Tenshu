package app.tenshu.control.ui.screens.offlinemaps

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import org.tenshu.core.common.delegate.SecureStorageDelegate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * With no readable catalog, Offline maps lists the last catalog this device read rather than only
 * what is installed (`control-settings-topics.md` §15's device run: fully offline, nothing could be pinned).
 */
@OptIn(ExperimentalTestApi::class)
class OfflineMapsLastCheckTest {

    private val toscana = RegionFacts("it-toscana", "Toscana", 133_000_000L, "sha-to-v2", coverage = "9.6,42.2,12.4,44.5")
    private val idf = RegionFacts("fr-idf", "Ile-de-France", 90_000_000L, "sha-idf", coverage = "1.4,48.1,3.6,49.3")

    @Test
    fun anUnreadableCatalogListsTheLastKnownOneJoinedWithWhatIsInstalled() {
        val residentIdf = idf.copy(sha256 = "sha-idf-old")
        val snapshot = offlineMapsSnapshot(
            installed = listOf(residentIdf),
            catalog = null,
            lastKnownCatalog = listOf(toscana, idf),
        )

        assertTrue(snapshot.catalogUnavailable, "the catalog was still not read: the page must say so")
        assertTrue(snapshot.listFromLastCheck)
        assertEquals(listOf("it-toscana", "fr-idf"), snapshot.regions.map { it.regionId })
        assertFalse(snapshot.regions[0].installed, "a region never downloaded is listed, so it can be pinned")
        assertTrue(snapshot.regions[1].installed)
        assertTrue(
            snapshot.regions.none { it.updateAvailable },
            "an old list proves nothing about updates, even where its sha differs from the resident one",
        )
        assertEquals(toscana.coverage, snapshot.regions[0].coverage, "kept coverage is what lets the list group")
    }

    @Test
    fun aResidentRegionMissingFromTheOldListIsStillShown() {
        val resident = RegionFacts("ch", "Schweiz", 120_000_000L, "sha-ch")
        val snapshot = offlineMapsSnapshot(installed = listOf(resident), catalog = null, lastKnownCatalog = listOf(toscana))
        assertEquals(listOf("it-toscana", "ch"), snapshot.regions.map { it.regionId })
        assertTrue(snapshot.regions.last().installed)
    }

    @Test
    fun aReadableCatalogIgnoresTheKeptCopy() {
        val snapshot = offlineMapsSnapshot(installed = emptyList(), catalog = listOf(idf), lastKnownCatalog = listOf(toscana))
        assertFalse(snapshot.catalogUnavailable)
        assertFalse(snapshot.listFromLastCheck)
        assertEquals(listOf("fr-idf"), snapshot.regions.map { it.regionId })
    }

    @Test
    fun theStoreRoundTripsAndTreatsGarbageAsNoCopy() {
        val storage = MapStorage()
        val store = SecureStorageLastRegionCatalogStore(storage)
        assertNull(store.read())

        store.write(listOf(toscana, idf.copy(coverage = null)))
        assertEquals(listOf(toscana, idf.copy(coverage = null)), store.read())

        storage.storeString(storage.strings.keys.single(), "{not json")
        assertNull(store.read(), "a corrupt copy must fall back to the install index, not throw")
    }

    @Test
    fun theOfflinePageNamesTheOldListAndStillPinsARegionNeverDownloaded() = runComposeUiTest {
        val snapshot = offlineMapsSnapshot(installed = emptyList(), catalog = null, lastKnownCatalog = listOf(toscana, idf))
        setContent {
            OfflineMapsScreenContent(
                state = OfflineMapsUiState(
                    loading = false,
                    regions = snapshot.regions,
                    catalogUnavailable = snapshot.catalogUnavailable,
                    listFromLastCheck = snapshot.listFromLastCheck,
                ),
                onDownload = {},
                onDelete = {},
                onBack = {},
                focusRegionId = "it-toscana",
            )
        }
        onNodeWithText("Showing the list from the last check", substring = true).assertExists()
        onNodeWithText("Try again").assertExists()
        onNodeWithTag(OFFLINE_MAPS_PINNED_TAG).assertExists()
    }

    private class MapStorage : SecureStorageDelegate {
        val strings = mutableMapOf<String, String>()
        override fun storeSecret(key: String, value: String) = error("the catalog is not a secret")
        override fun getSecret(key: String): String? = error("the catalog is not a secret")
        override fun storeString(key: String, value: String) { strings[key] = value }
        override fun getString(key: String): String? = strings[key]
        override fun remove(key: String) { strings.remove(key) }
    }
}
