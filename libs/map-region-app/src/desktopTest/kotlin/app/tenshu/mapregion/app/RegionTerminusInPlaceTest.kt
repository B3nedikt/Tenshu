package app.tenshu.mapregion.app

import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.DefaultTenshuClient
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.mapregion.proxy.InstalledRegionData
import org.tenshu.mapregion.proxy.RegionCatalogData
import org.tenshu.mapregion.proxy.RegionEntryData
import org.tenshu.mapregion.proxy.RegionStore
import org.tenshu.mapregion.proxy.StreamingRegionSource
import org.tenshu.mapregion.test.FakeRegionCatalogSource
import org.tenshu.mapregion.test.FakeRegionRangeFetcher
import org.tenshu.mapregion.test.FakeRegionStore
import org.tenshu.mapregion.test.createMapRegionProxy
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ⚠⚠ The desktop reads an installed region in place (`maps-region-delivery.md` §7.2): over a real client and
 * an in-process proxy, the terminus with no stager hands out a handle whose reads are Control's installed-only
 * `readRegionRange`. Nothing is copied, and nothing reaches the tile host, even for a region the catalog has.
 */
class RegionTerminusInPlaceTest {

    private val bundle = ByteArray(1_000) { (it % 251).toByte() }
    private val bavaria = LatLng(48.14, 11.58)
    private val lisbon = LatLng(38.72, -9.14)

    private val catalog = RegionCatalogData(
        schemaVersion = 2,
        buildDate = "2026-12",
        regions = listOf(
            RegionEntryData("de-bayern", "Bayern", "8.97,47.27,13.84,50.56", bundle.size.toLong(), "sha", 4, PATH),
        ),
    )

    /** A store that stops answering, as Control does when it goes away. */
    private class GoneableStore(private val inner: FakeRegionStore) : RegionStore by inner {
        var gone = false
        override fun installed() = if (gone) error("Control is gone") else inner.installed()
        override fun readRange(regionId: String, offset: Long, length: Int) =
            if (gone) error("Control is gone") else inner.readRange(regionId, offset, length)
    }

    private class Rig(val client: TenshuClient, val store: GoneableStore, val fetcher: FakeRegionRangeFetcher)

    private fun rig(catalogUp: Boolean = true, installed: Boolean = true): Rig {
        val store = GoneableStore(
            FakeRegionStore(
                if (installed) listOf(InstalledRegionData("de-bayern", "Bayern", "/r/de-bayern.pmtiles", bundle.size.toLong(), "sha", "2026-12")) else emptyList(),
                bytes = if (installed) mapOf("de-bayern" to bundle) else emptyMap(),
            ),
        )
        val catalogSource = if (catalogUp) FakeRegionCatalogSource(catalog) else FakeRegionCatalogSource(failure = IllegalStateException("offline"))
        // The tile host has the same bundle: a read that reached it would succeed, so a test can tell.
        val fetcher = FakeRegionRangeFetcher(mapOf(PATH to bundle))
        val proxy = createMapRegionProxy(
            catalogSource = catalogSource,
            regionStore = store,
            streamingSource = StreamingRegionSource(catalogSource = catalogSource, store = store, fetcher = fetcher),
        )
        return Rig(clientOf(proxy), store, fetcher)
    }

    @Test
    fun anInstalledRegionIsReadInPlace_andNeverCopied() = runTest {
        val rig = rig()
        val terminus = RegionTerminus(rig.client, stager = null)
        assertTrue(terminus.readsInstalledInPlace)

        val handle = assertNotNull(terminus.installedStream(bavaria, requireCovering = true))
        assertEquals("de-bayern", handle.regionId)
        assertEquals(bundle.size.toLong(), handle.totalSize)
        assertContentEquals(bundle.copyOfRange(100, 164), handle.readRange(100, 64))
        assertNull(terminus.renderableRegionPathFor(bavaria), "no stager: nothing is staged")
        assertEquals(0, rig.fetcher.fetches, "an installed region never reaches the tile host")
    }

    @Test
    fun aPointNoInstalledRegionCoversHasNoInPlaceRegion_whenOneMustCoverIt() = runTest {
        val terminus = RegionTerminus(rig().client, stager = null)
        assertNull(terminus.installedStream(lisbon, requireCovering = true))
        assertEquals("de-bayern", terminus.installedStream(lisbon)?.regionId, "without requireCovering: the first one")
        assertEquals("de-bayern", terminus.installedStreamOf("de-bayern")?.regionId)
        assertNull(terminus.installedStreamOf("at"))
    }

    @Test
    fun nothingInstalledIsNoInPlaceRegion() = runTest {
        val terminus = RegionTerminus(rig(installed = false).client, stager = null)
        assertNull(terminus.installedStream(bavaria))
    }

    /** ⚠⚠ A region deleted under an open map reads as failures: never as a fetch from the tile host. */
    @Test
    fun aRegionDeletedUnderAnOpenHandleFails_andIsNeverFetched() = runTest {
        val rig = rig()
        val handle = assertNotNull(RegionTerminus(rig.client, stager = null).installedStream(bavaria))
        rig.store.remove("de-bayern")
        assertNull(handle.readRange(0, 16))
        assertEquals(0, rig.fetcher.fetches)
    }

    /** Control gone: the handle's reads fail, and a new lookup finds nothing, rather than throwing. */
    @Test
    fun controlGoneFailsReads_andLookups() = runTest {
        val rig = rig()
        val terminus = RegionTerminus(rig.client, stager = null)
        val handle = assertNotNull(terminus.installedStream(bavaria))
        rig.store.gone = true
        assertNull(handle.readRange(0, 16))
        assertNull(terminus.installedStream(bavaria))
        rig.store.gone = false
        assertContentEquals(bundle.copyOfRange(0, 16), handle.readRange(0, 16), "and read again once it is back")
    }

    /** A stream says whether its region is downloaded: the proxy then serves it from disk, never the tile host. */
    @Test
    fun aStreamSaysWhetherItsRegionIsOnTheDevice() = runTest {
        val downloaded = rig()
        val handle = assertNotNull(RegionTerminus(downloaded.client, stager = null).renderableStream(bavaria))
        assertTrue(handle.onDevice)
        assertContentEquals(bundle.copyOfRange(0, 8), handle.readRange(0, 8))
        assertEquals(0, downloaded.fetcher.fetches)

        val streamed = assertNotNull(RegionTerminus(rig(installed = false).client, stager = null).renderableStream(bavaria))
        assertFalse(streamed.onDevice)
        assertTrue(assertNotNull(RegionTerminus(downloaded.client, stager = null).installedStream(bavaria)).onDevice)
    }

    /** With no catalog (offline, nothing cached), a downloaded region still draws where it is read in place. */
    @Test
    fun anUnreachableCatalogFallsBackToTheInstalledRegion_onlyWhereReadInPlace() = runTest {
        val rig = rig(catalogUp = false)
        val inPlace = assertNotNull(RegionTerminus(rig.client, stager = null).renderableStream(bavaria))
        assertContentEquals(bundle.copyOfRange(0, 8), inPlace.readRange(0, 8))
        assertEquals(0, rig.fetcher.fetches)
        // A caller that must know the stream failed (Photos' after-gesture stream) gets no stand-in.
        assertNull(RegionTerminus(rig.client, stager = null).renderableStream(bavaria, installedWithoutCatalog = false))

        // A platform that stages (Android) is unchanged: no stream, and its staged copy is the fallback.
        val staging = RegionTerminus(rig.client, stager = NoStager)
        assertFalse(staging.readsInstalledInPlace)
        assertNull(staging.renderableStream(bavaria))
        assertNull(staging.installedStream(lisbon, requireCovering = true))
    }

    /** With the catalog up, the stream is the catalog's (installed-first in Control), as before. */
    @Test
    fun aReachableCatalogStillStreams() = runTest {
        val rig = rig()
        val handle = assertNotNull(RegionTerminus(rig.client, stager = null).renderableStream(bavaria))
        assertContentEquals(bundle.copyOfRange(0, 8), handle.readRange(0, 8))
        assertEquals(0, rig.fetcher.fetches, "installed-first: Control serves it from its store")
    }

    private object NoStager : RegionBundleStager {
        override fun stagedPath(regionId: String) = "/nowhere/$regionId.pmtiles"
        override fun isStaged(regionId: String, expectedSize: Long) = false
        override fun writeChunk(regionId: String, offset: Long, bytes: ByteArray) = Unit
        override fun commit(regionId: String) = Unit
        override fun discard(regionId: String) = Unit
    }

    private fun clientOf(proxy: TestProxy): TenshuClient = DefaultTenshuClient(
        TenshuEnvironment(
            taskExecutor = proxy.localTaskExecutor,
            schemaRegistry = proxy.schemaRegistry,
            tContext = proxy.tContext,
            requestChainFactory = { ctx -> LocalRequestChain(proxy.localTaskExecutor, ctx) },
        ),
    )

    private companion object {
        const val PATH = "regions/2026-12/de-bayern.pmtiles"
    }
}
