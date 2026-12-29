package app.tenshu.control.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FileProviderReportedTest {

    private fun item(id: String, contentVersion: String) = BridgeFileItem(
        id = id, parentId = "root", name = id, isFolder = false, size = 1,
        createdAtMillis = null, modifiedAtMillis = null, category = null,
        contentVersion = contentVersion, path = "/$id",
    )

    @Test
    fun nothingIsCalledUnreported_beforeTheWholeRealmHasBeenHandedOver() {
        val reported = FileProviderReported()
        reported.one(item("a", "1"))
        // After a restart Finder knows far more than this process does.
        assertNull(reported.unreportedAmong(listOf(item("b", "1"))))
    }

    @Test
    fun anItemIsUnreported_whenNewOrChangedSinceItWasHandedOver() {
        val reported = FileProviderReported()
        reported.all(listOf(item("a", "1"), item("b", "1")))
        val now = listOf(item("a", "1"), item("b", "2"), item("c", "1"))
        assertEquals(listOf("b", "c"), reported.unreportedAmong(now)!!.map { it.id })

        // The answer to a write, or a listing, hands one over.
        reported.one(item("b", "2"))
        assertEquals(listOf("c"), reported.unreportedAmong(now)!!.map { it.id })
    }

    @Test
    fun aWholeListingForgetsWhatIsNoLongerThere() {
        val reported = FileProviderReported()
        reported.all(listOf(item("a", "1")))
        reported.all(emptyList())
        assertEquals(listOf("a"), reported.unreportedAmong(listOf(item("a", "1")))!!.map { it.id })
    }
}
