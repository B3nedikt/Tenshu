package app.tenshu.ui.map.desktop

import app.tenshu.ui.map.RegionStreamSource
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class RegionStreamResourcesTest {

    private val data = ByteArray(700 * 1024) { (it % 251).toByte() }

    private fun source(onRead: (Int) -> Unit = {}, readLimit: Int = Int.MAX_VALUE, failAt: Long = -1) =
        RegionStreamSource("region/é 1", data.size.toLong()) { offset, length ->
            onRead(length)
            if (offset == failAt) null
            else data.copyOfRange(offset.toInt(), (offset + minOf(length, readLimit)).toInt().coerceAtMost(data.size))
        }

    @Test
    fun aRangeLargerThanOneProxyReadIsAssembled() = runTest {
        val lengths = mutableListOf<Int>()

        val bytes = readStreamRange(source(onRead = { lengths += it }), 10L, 600_009L)

        assertContentEquals(data.copyOfRange(10, 600_010), bytes)
        assertTrue(lengths.size > 1 && lengths.all { it <= 256 * 1024 })
    }

    @Test
    fun shortReadsContinueFromWhereTheyStopped() = runTest {
        assertContentEquals(data.copyOfRange(5, 5_005), readStreamRange(source(readLimit = 512), 5L, 5_004L))
    }

    @Test
    fun aFailedReadFailsTheWholeRange() = runTest {
        assertNull(readStreamRange(source(failAt = 256L * 1024), 0L, 300_000L))
    }

    @Test
    fun theTileUrlIsPMTilesOverThePrivateScheme() {
        val resources = RegionStreamResources()
        val url = resources.urlFor(source())

        assertTrue(Regex("pmtiles://tenshu-region://[A-Za-z0-9_-]+/archive\\.pmtiles").matches(url), url)
        val other = RegionStreamSource("region-é-1", data.size.toLong()) { _, _ -> null }
        assertTrue(url != resources.urlFor(other), "two regions must not share a URL")
    }
}
