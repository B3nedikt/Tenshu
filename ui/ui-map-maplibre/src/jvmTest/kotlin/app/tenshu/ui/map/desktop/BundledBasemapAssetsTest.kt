package app.tenshu.ui.map.desktop

import app.tenshu.basemap.BasemapBounds
import app.tenshu.ui.map.DesktopLiveBasemap
import java.io.File
import java.nio.file.Files
import java.util.ServiceLoader
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BundledBasemapAssetsTest {

    private val source = File("../ui-map/src/androidMain/assets")

    @Test
    fun theExtractedSetIsEveryShippedAsset() {
        val shipped = source.walkTopDown().filter { it.isFile }.map { it.relativeTo(source).invariantSeparatorsPath }.toSet()
        assertEquals(shipped, BundledBasemapAssets.RESOURCES.toSet())
    }

    @Test
    fun extractionIsCompleteAndBoundsAreReadable() {
        val root = Files.createTempDirectory("basemap assets").toFile()
        val assets = BundledBasemapAssets(root)

        assets.ensure()

        BundledBasemapAssets.RESOURCES.forEach { name ->
            assertEquals(File(source, name).length(), File(root, name).length(), name)
        }
        assertTrue(root.walkTopDown().none { it.name.endsWith(".part") })
        assertNotNull(assets.archiveBounds())
    }

    /** Two instances stand in for two apps: `@Synchronized` alone would not cover them. */
    @Test
    fun concurrentFirstRunsAllSucceed() {
        val root = Files.createTempDirectory("basemap race").toFile()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val runs = List(8) { pool.submit { BundledBasemapAssets(root).ensure() } }
            runs.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        BundledBasemapAssets.RESOURCES.forEach { name ->
            assertEquals(File(source, name).length(), File(root, name).length(), name)
        }
        assertTrue(root.walkTopDown().none { it.name.endsWith(".part") })
    }

    @Test
    fun aStaleAssetOfTheSameSizeIsReplaced() {
        val root = Files.createTempDirectory("basemap stale").toFile()
        BundledBasemapAssets(root).ensure()
        val glyph = File(root, "glyphs/OFL.txt")
        val expected = glyph.readBytes()
        glyph.writeBytes(ByteArray(expected.size))

        BundledBasemapAssets(root).ensure()

        assertTrue(glyph.readBytes().contentEquals(expected))
    }

    /** The installed-region lookup can name a region elsewhere, which must not draw empty tiles. */
    @Test
    fun aDownloadedRegionThatMissesTheTargetIsNotUsed() {
        val root = Files.createTempDirectory("basemap region").toFile()
        val renderer = MapLibreDesktopBasemap { root }
        val region = File(source, "tenshu_basemap.pmtiles").absolutePath
        val florence = BasemapBounds(43.77, 11.25, 43.77, 11.25)
        val munich = BasemapBounds(48.13, 11.57, 48.13, 11.57)

        assertEquals(region, renderer.resolveTiles(region, florence))
        assertNull(renderer.resolveTiles(region, munich))
    }

    @Test
    fun theRendererIsDiscoverable() {
        val found = ServiceLoader.load(DesktopLiveBasemap::class.java).firstOrNull()
        assertIs<MapLibreDesktopBasemap>(found)
    }
}
