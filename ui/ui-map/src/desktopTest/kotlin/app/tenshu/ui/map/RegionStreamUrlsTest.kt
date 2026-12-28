package app.tenshu.ui.map

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * The private scheme Android's photo map streams through (`photos-places-map.md` §6.4): the engine reads
 * a region one range at a time through Control, never a host of its own.
 */
class RegionStreamUrlsTest {

    private val data = ByteArray(700_000) { (it % 251).toByte() }

    private fun source(id: String = "lazio", reads: MutableList<Int> = mutableListOf()) =
        RegionStreamSource(id, data.size.toLong()) { offset, length ->
            reads += length
            data.copyOfRange(offset.toInt(), minOf(data.size, offset.toInt() + length))
        }

    @Test
    fun theUrlIsPmtilesOverThePrivateSchemeAndNamesNoHost() {
        val url = RegionStreamUrls().urlFor(source())
        assertTrue(Regex("pmtiles://tenshu-region://[A-Za-z0-9_-]+/archive\\.pmtiles").matches(url), url)
    }

    @Test
    fun twoRegionsNeverShareAUrl() {
        val urls = RegionStreamUrls()
        assertNotEquals(urls.urlFor(source("a/b")), urls.urlFor(source("a_b")))
    }

    @Test
    fun onlyThePrivateSchemeIsServed() {
        val urls = RegionStreamUrls()
        assertTrue(urls.accepts("tenshu-region://x/archive.pmtiles"))
        assertFalse(urls.accepts("https://tiles.example/archive.pmtiles"))
        assertFalse(urls.accepts("file:///data/region.pmtiles"))
    }

    @Test
    fun aRequestWithNoRangeOrTooLargeIsRefusedWithoutAnyRead() = runTest {
        val urls = RegionStreamUrls(maxRead = 100_000)
        val reads = mutableListOf<Int>()
        val url = urls.urlFor(source(reads = reads)).removePrefix("pmtiles://")
        assertNull(urls.read(url, null, null))
        assertNull(urls.read(url, 0L, 100_000L))
        assertEquals(100_000, urls.read(url, 0L, 99_999L)?.size)
        assertEquals(listOf(100_000), reads)
    }

    @Test
    fun aRangeIsReadThroughTheSourceInProxySizedReads() = runTest {
        val urls = RegionStreamUrls()
        val reads = mutableListOf<Int>()
        val url = urls.urlFor(source(reads = reads)).removePrefix("pmtiles://")
        val bytes = urls.read(url, 10L, 600_009L)
        assertContentEquals(data.copyOfRange(10, 600_010), bytes)
        assertTrue(reads.all { it <= 256 * 1024 }, "$reads")
        assertEquals(600_000, reads.sum())
    }

    @Test
    fun aRangePastTheEndIsEmpty_andAnUnknownRegionIsNothing() = runTest {
        val urls = RegionStreamUrls()
        val url = urls.urlFor(source()).removePrefix("pmtiles://")
        assertEquals(0, urls.read(url, data.size.toLong() + 5, null)?.size)
        assertNull(urls.read("tenshu-region://nobody-1/archive.pmtiles", 0L, 10L))
    }
}
