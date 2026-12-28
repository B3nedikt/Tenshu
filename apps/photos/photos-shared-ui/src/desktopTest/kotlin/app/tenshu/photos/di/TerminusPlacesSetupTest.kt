package app.tenshu.photos.di

import app.tenshu.mapregion.app.RegionTerminus
import app.tenshu.photos.ui.setup.PlacesRegions
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TenshuClient
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals

/** `photos-feature-onboarding.md` §24: the *Places* step is there from the start. */
class TerminusPlacesSetupTest {

    /** A client nothing may ask: without a located photo there is no region to look up. */
    private val untouched = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TenshuClient::class.java)) { _, method, _ ->
        error("asked the client for ${method.name}")
    } as TenshuClient

    @Test
    fun aLibraryThatCannotBeReadYetIsAPageWithNoRegions() = runTest {
        val places = TerminusPlacesSetup(RegionTerminus(untouched, stager = null), repository = { null })

        assertEquals(PlacesRegions(emptyList(), ready = false), places.regions())
    }
}
