package app.tenshu.control.bridge

import kotlinx.coroutines.runBlocking
import org.tenshu.core.common.proxy.BridgeException
import org.tenshu.core.file.GetStoredThumbnail
import java.io.OutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A member's placements in Finder (`drive-shared-placements.md` PL3): the File Provider's shared half. */
class FileProviderSharedTest {

    private class FakeAccess(var snapshot: LinuxDrivePlacements.Snapshot) : SharedRealmAccess {
        var failReads = false
        val placed = mutableListOf<Triple<String, String?, String?>>()
        var refusePlace = false

        override suspend fun read(personal: Map<String, Boolean>, previous: LinuxDrivePlacements.Snapshot): LinuxDrivePlacements.Snapshot {
            if (failReads) throw IllegalStateException("memberships: offline")
            return snapshot
        }

        override suspend fun place(realmId: String, parentPath: String?, name: String?) {
            if (refusePlace) throw FileProviderShared.notPermitted("refused")
            placed += Triple(realmId, parentPath, name)
        }

        override suspend fun copy(row: LinuxDriveMount.Row, sink: OutputStream, isCancelled: () -> Boolean): Long = 0

        override suspend fun readRange(row: LinuxDriveMount.Row, offset: Long, end: Long, chunk: Int, deliver: (Long, ByteArray) -> Unit) {}

        override suspend fun thumbnail(row: LinuxDriveMount.Row, maxEdge: Int): ByteArray? = null
    }

    private fun source(fileId: String, root: Boolean = false) = SharedSource("r", fileId, "p", root)

    private fun folder(path: String, fileId: String, root: Boolean = false) =
        LinuxDriveMount.Row(path, true, 0, 1L, "", "", null, source(fileId, root))

    private fun file(path: String, fileId: String) =
        LinuxDriveMount.Row(path, false, 10, 1L, "shared:r:c-$fileId", "", "c-$fileId", source(fileId))

    private val trip = listOf(
        folder("/Travel/Trip", "w", root = true),
        file("/Travel/Trip/a.jpg", "a"),
        folder("/Travel/Trip/Day 1", "d"),
        file("/Travel/Trip/Day 1/b.jpg", "b"),
    )

    private val personal = mapOf("/Travel" to true, "/Mine" to true, "/Mine/x.txt" to false, "/Trash" to true)

    private fun shared(access: FakeAccess) = FileProviderShared(access, log = {})

    private fun fake() = FakeAccess(LinuxDrivePlacements.Snapshot(mapOf("r" to trip), ownerShared = setOf("/Mine")))

    @Test
    fun aPlacementIsListedInItsPersonalFolderAndItsTreeUnderIt() = runBlocking<Unit> {
        val s = shared(fake()).apply { refresh(personal) }
        assertEquals(listOf("/Travel/Trip"), s.childrenOf("/Travel").map { it.path })
        assertEquals(setOf("/Travel/Trip/a.jpg", "/Travel/Trip/Day 1"), s.childrenOf("/Travel/Trip").map { it.path }.toSet())
        assertTrue(s.childrenOf("/").isEmpty())
        assertNull(s.at("/Travel"))
        assertNotNull(s.at("/Travel/Trip/Day 1/b.jpg"))
    }

    @Test
    fun itemsSayWhatTheyAre() = runBlocking<Unit> {
        val ids = FileProviderIds(null)
        val s = shared(fake()).apply { refresh(personal) }
        val placement = s.item(s.at("/Travel/Trip")!!, ids)
        assertEquals(BridgeFileItem.ACCESS_PLACEMENT, placement.access)
        assertEquals(ids.idFor("/Travel"), placement.parentId)
        val inside = s.item(s.at("/Travel/Trip/a.jpg")!!, ids)
        assertEquals(BridgeFileItem.ACCESS_READ_ONLY, inside.access)
        assertEquals("c-a", inside.contentVersion)
        assertEquals("image", inside.category)
        // The owner's own shared folder is a personal item, marked shared.
        assertEquals(BridgeFileItem.ACCESS_SHARED, s.accessOfPersonal("/Mine"))
        assertNull(s.accessOfPersonal("/Mine/x.txt"))
    }

    @Test
    fun aReadThatFailsKeepsWhatWasShown() = runBlocking<Unit> {
        val access = fake()
        val s = shared(access).apply { refresh(personal) }
        access.failReads = true
        s.refresh(personal)
        assertNotNull(s.at("/Travel/Trip/a.jpg"))
        // Laid against the new listing even so: its parent gone, the placement moves to the top level.
        s.refresh(personal - "/Travel")
        assertNotNull(s.at("/Trip/a.jpg"))
        assertNull(s.at("/Travel/Trip"))
    }

    @Test
    fun nothingIsWrittenInsideAndNoPersonalItemTakesAPlacementsPath() = runBlocking<Unit> {
        val s = shared(fake()).apply { refresh(personal) }
        assertEquals("read_only", assertFailsWith<BridgeException> { s.refuseWriteAt("/Travel/Trip", "createFile") }.code)
        assertEquals("read_only", assertFailsWith<BridgeException> { s.refuseWriteAt("/Travel/Trip/Day 1/b.jpg", "modifyContents") }.code)
        s.refuseWriteAt("/Travel", "createFile")
        assertEquals("already_exists", assertFailsWith<BridgeException> { s.refuseTaken("/Travel/Trip") }.code)
        s.refuseTaken("/Travel/Other")
    }

    @Test
    fun thePlacementMovesAsThePlacementAndKeepsItsIdentifiers() = runBlocking<Unit> {
        val access = fake()
        val ids = FileProviderIds(null)
        val s = shared(access).apply { refresh(personal) }
        val rootId = ids.idFor("/Travel/Trip")
        val fileId = ids.idFor("/Travel/Trip/a.jpg")
        val moved = s.move("/Travel/Trip", "/Holiday", personalTaken = false, ids = ids)
        assertEquals("/Holiday", moved.path)
        assertEquals(listOf(Triple<String, String?, String?>("r", "/", "Holiday")), access.placed)
        assertEquals(rootId, ids.idFor("/Holiday"))
        assertEquals(fileId, ids.idFor("/Holiday/a.jpg"))
        assertNotNull(s.at("/Holiday/Day 1/b.jpg"))
        assertNull(s.at("/Travel/Trip"))
        // A failed read before Control's own placements catch up does not put it back.
        access.failReads = true
        s.refresh(personal)
        assertNotNull(s.at("/Holiday"))
    }

    @Test
    fun aPlacementGoesNowhereItMayNot() = runBlocking<Unit> {
        val access = fake()
        val ids = FileProviderIds(null)
        val s = shared(access).apply { refresh(personal) }
        fun code(block: suspend () -> Unit) = assertFailsWith<BridgeException> { runBlocking<Unit> { block() } }.code
        assertEquals("read_only", code { s.move("/Travel/Trip/a.jpg", "/a.jpg", false, ids) })
        assertEquals("read_only", code { s.move("/Travel/Trip", "/Travel/Trip/Day 1/Trip", false, ids) })
        assertEquals("not_permitted", code { s.move("/Travel/Trip", "/Trash/Trip", false, ids) })
        assertEquals("not_permitted", code { s.move("/Travel/Trip", "/Mine/Trip", false, ids) })
        assertEquals("already_exists", code { s.move("/Travel/Trip", "/Travel", true, ids) })
        assertTrue(access.placed.isEmpty())
        // Control's own refusal is a refusal too, and changes nothing here.
        access.refusePlace = true
        assertEquals("not_permitted", code { s.move("/Travel/Trip", "/Holiday", false, ids) })
        assertNotNull(s.at("/Travel/Trip"))
    }

    @Test
    fun deletingThePlacementUnfilesItAndNothingInsideIsDeleted() = runBlocking<Unit> {
        val access = fake()
        val ids = FileProviderIds(null)
        val s = shared(access).apply { refresh(personal) }
        val id = ids.idFor("/Travel/Trip")
        assertEquals("read_only", assertFailsWith<BridgeException> { runBlocking<Unit> { s.unplace("/Travel/Trip/a.jpg", ids) } }.code)
        s.unplace("/Travel/Trip", ids)
        assertEquals(listOf(Triple<String, String?, String?>("r", null, null)), access.placed)
        assertNull(s.at("/Travel/Trip"))
        assertNull(s.at("/Travel/Trip/a.jpg"))
        assertTrue(s.childrenOf("/Travel").isEmpty())
        assertNull(ids.pathFor(id))
    }

    @Test
    fun withoutTheClientOnlyThePersonalRealmIsServed() = runBlocking<Unit> {
        val s = FileProviderShared(null, log = {}).apply { refresh(personal) }
        assertTrue(s.rows.isEmpty())
        s.refuseWriteAt("/Travel/Trip", "createFile")
    }

    @Test
    fun thePlacementMovesIntoAFolderMadeSinceTheLastListing() = runBlocking<Unit> {
        val access = fake()
        val ids = FileProviderIds(null)
        val s = shared(access).apply { refresh(personal) }
        // "/New" was made a moment ago: the listing last seen does not have it yet.
        val moved = s.move("/Travel/Trip", "/New/Trip", personalTaken = false, ids = ids)
        assertEquals("/New/Trip", moved.path)
        assertNotNull(s.at("/New/Trip/a.jpg"))
    }

    @Test
    fun theFeedWaitsUntilEveryPlacementHasBeenRead() = runBlocking<Unit> {
        var now = 0L
        val access = fake()
        val s = FileProviderShared(access, log = {}, now = { now })
        // Before any read, or while the first one fails: the shares are not known to be gone.
        assertTrue(!s.settled())
        access.failReads = true
        s.refresh(personal)
        assertTrue(!s.settled())
        // A realm drawn but not listed, with nothing earlier to keep.
        access.failReads = false
        access.snapshot = LinuxDrivePlacements.Snapshot(mapOf("r" to trip), emptySet(), unread = setOf("q"))
        s.refresh(personal)
        assertTrue(!s.settled())
        // Bounded: a realm that cannot be listed at all does not hold the feed for good.
        now = FileProviderShared.SETTLE_LIMIT_MILLIS + 1
        assertTrue(s.settled())
        now = 0L
        access.snapshot = LinuxDrivePlacements.Snapshot(mapOf("r" to trip), emptySet())
        s.refresh(personal)
        assertTrue(s.settled())
        // Without the client there is nothing to wait for.
        assertTrue(FileProviderShared(null, log = {}).settled())
    }

    @Test
    fun aSharedThumbnailComesFromTheSmallestClassThatCovers() {
        val all = listOf(GetStoredThumbnail.CLASS_LIST, GetStoredThumbnail.CLASS_LARGE, GetStoredThumbnail.CLASS_XLARGE)
        assertEquals(GetStoredThumbnail.CLASS_LIST, sharedThumbnailClass(64, all))
        assertEquals(GetStoredThumbnail.CLASS_LARGE, sharedThumbnailClass(200, all))
        assertEquals(GetStoredThumbnail.CLASS_XLARGE, sharedThumbnailClass(512, all))
        assertEquals(GetStoredThumbnail.CLASS_XLARGE, sharedThumbnailClass(4000, all))
        assertEquals(GetStoredThumbnail.CLASS_LIST, sharedThumbnailClass(512, listOf(GetStoredThumbnail.CLASS_LIST)))
        assertNull(sharedThumbnailClass(64, emptyList()))
    }
}
