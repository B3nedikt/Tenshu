package app.tenshu.ui.map

import app.tenshu.basemap.BasemapBounds
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import java.awt.Window
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** Tile selection against the real bundled archive, read through the same range seam as the proxy. */
class DesktopStreamedTilesTest {

    private val archive = File("src/androidMain/assets/tenshu_basemap.pmtiles")
    private val florence = BasemapBounds(43.77, 11.25, 43.77, 11.25)
    private val munich = BasemapBounds(48.13, 11.57, 48.13, 11.57)

    private val source = RegionStreamSource(
        id = "test-firenze",
        totalSize = archive.length(),
        readRange = { offset, length ->
            RandomAccessFile(archive, "r").use { file ->
                file.seek(offset)
                ByteArray(length).also(file::readFully)
            }
        },
    )

    private class FakeLive(val prepare: () -> Unit = {}, val file: String? = null) : DesktopLiveBasemap {
        var prepared = 0
        var fallbacks = 0
        override fun isAvailable() = true
        override fun canPresentIn(window: Window) = true
        override fun prepareAssets() {
            prepared++
            prepare()
        }
        override fun resolveTiles(regionBundlePath: String?, target: BasemapBounds?): String? {
            fallbacks++
            return file
        }
        override fun streamTilesUrl(source: RegionStreamSource) = "stream:${source.id}"

        @Composable
        override fun Render(
            scene: DesktopBasemapScene,
            tilesUrl: String,
            window: Window,
            modifier: Modifier,
            onFailed: () -> Unit,
            onFirstFrame: () -> Unit,
            content: @Composable BoxScope.() -> Unit,
        ) = Unit
    }

    /** The catalog's fallback is its first region, which must not draw empty tiles under a credit. */
    @Test
    fun aStreamOnlyCountsWhenItCoversTheTarget() = runTest {
        assertTrue(streamCovers(source, florence))
        assertFalse(streamCovers(source, munich))
    }

    @Test
    fun aCoveringStreamWinsAndAssetsArePreparedEvenIfThatFails() = runTest {
        val live = FakeLive(prepare = { error("disk full") })

        assertEquals("stream:test-firenze", resolveLiveTiles(live, source, null, florence))
        assertEquals(1, live.prepared)
        assertEquals(0, live.fallbacks)
    }

    @Test
    fun anUncoveredStreamFallsBackToLocalTiles() = runTest {
        val live = FakeLive(file = "/maps/region.pmtiles")

        assertEquals("pmtiles://file:///maps/region.pmtiles", resolveLiveTiles(live, source, null, munich))
    }

    @Test
    fun noTilesAnywhereMeansNoMap() = runTest {
        assertNull(resolveLiveTiles(FakeLive(), source, null, munich))
    }
}
