package app.tenshu.ui.map

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Android photo map's tile seam over the bundled demo archive read as a stream
 * (`photos-places-map.md` §6.7, §6.8): the twin of the desktop seam's tests in
 * `PhotoMapStreamAfterGestureTest`. Robolectric only supplies the Context; no map is drawn.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidPhotoMapTilesTest {

    private val florence = BasemapCoord(43.7731, 11.2560)
    private val rome = BasemapCoord(41.9028, 12.4964)
    private val archive = File("src/androidMain/assets/tenshu_basemap.pmtiles")

    private fun tiles() = AndroidPhotoMapTiles(ApplicationProvider.getApplicationContext<Context>(), regionBundlePath = null)

    private fun firenze() = RegionStreamSource("firenze", archive.length()) { offset, length ->
        RandomAccessFile(archive, "r").use { f -> f.seek(offset); ByteArray(length).also(f::readFully) }
    }

    /**
     * ⚠⚠ An attached stream covers what its header says, not everywhere: otherwise a move off a regional
     * stream is never seen, and the world never replaces it.
     */
    @Test
    fun anAttachedStreamCoversWhatItsHeaderSays() = runTest {
        assertTrue("the demo archive this test reads", archive.isFile)
        val tiles = tiles()
        val url = tiles.stream(firenze(), florence)
        assertNotNull(url)
        assertTrue(tiles.covers(url!!, florence))
        assertFalse("off the attached stream, the gate may ask again", tiles.covers(url, rome))
    }

    @Test
    fun aStreamWhoseHeaderWasNeverReadCountsAsCovering() {
        assertTrue(tiles().covers("pmtiles://tenshu-region://unknown/archive.pmtiles", rome))
    }

    /** The catalog falls back to its first region: one elsewhere must not draw empty tiles. */
    @Test
    fun aStreamThatMissesThePointIsRefused() = runTest {
        val tiles = tiles()
        assertNull(tiles.stream(firenze(), rome))
        assertEquals(tiles.stream(firenze(), florence), tiles.stream(firenze(), florence))
    }

    /** A header that cannot be read is a failure the gate counts as one, never "no map data here". */
    @Test
    fun aHeaderThatCannotBeReadThrows() {
        val tiles = tiles()
        val gone = RegionStreamSource("gone", 1_000L) { _, _ -> null }
        assertThrows(IllegalStateException::class.java) { kotlinx.coroutines.runBlocking { tiles.stream(gone, florence) } }
        val failing = RegionStreamSource("failing", 1_000L) { _, _ -> throw java.io.IOException("no answer") }
        assertThrows(java.io.IOException::class.java) { kotlinx.coroutines.runBlocking { tiles.stream(failing, florence) } }
    }
}
