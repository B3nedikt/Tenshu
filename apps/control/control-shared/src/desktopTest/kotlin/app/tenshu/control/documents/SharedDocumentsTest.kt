package app.tenshu.control.documents

import app.tenshu.control.bridge.MemberPlacements
import kotlinx.coroutines.runBlocking
import org.tenshu.core.file.GetStoredThumbnail
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileMetadata
import org.tenshu.core.file.shared.SharedFileRow
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A member's placements in the Android picker (`drive-shared-placements.md` PL5): the rules, over a fake realm. */
class SharedDocumentsTest {

    private class FakeAccess : SharedDocumentsAccess {
        var inputs = PlacementInputs(
            placements = listOf(
                MemberPlacements.Placement("r", "/Travel", "Trip"),
                MemberPlacements.Placement("gone", "/Old", "Lost"),
                MemberPlacements.Placement("mine", "/", "Mine"),
                MemberPlacements.Placement("ended", "/", "Over"),
            ),
            memberRealms = setOf("r", "gone", "ended"),
            ownerRealms = setOf("mine"),
            ended = setOf("ended"),
        )
        var reads = 0
        val opened = mutableListOf<String>()
        val rows = mapOf(
            SharedFile.ROOT_PARENT to listOf(row("w", SharedFile.ROOT_PARENT, "Trip", folder = true)),
            "w" to listOf(
                row("a", "w", "a.jpg", thumbnails = listOf(GetStoredThumbnail.CLASS_LIST, GetStoredThumbnail.CLASS_LARGE)),
                row("d", "w", "Day 1", folder = true),
                row("z", "w", "a.jpg"), // a sibling with a taken name: not drawn
                row("x", "w", ".."),
            ),
            "d" to listOf(row("b", "d", "b.txt")),
        )

        override suspend fun placements(): PlacementInputs = inputs.also { reads++ }

        override suspend fun list(realmId: String, parentFileId: String): List<SharedFileRow> = rows[parentFileId].orEmpty()

        override suspend fun open(realmId: String, fileId: String): DriveDocumentContent {
            opened += fileId
            return LocalContent(byteArrayOf(7, 8, 9))
        }

        override suspend fun thumbnail(realmId: String, fileId: String, thumbnailClass: String): ByteArray? =
            thumbnailClass.encodeToByteArray()

        companion object {
            fun row(id: String, parent: String, name: String, folder: Boolean = false, thumbnails: List<String> = emptyList()) =
                SharedFileRow(id, parent, name, folder, "c-$id", SharedFileMetadata(if (folder) null else 3L, 1_700L), thumbnails)
        }
    }

    private var clock = 0L
    private val access = FakeAccess()
    private val shared = SharedDocuments(access, now = { clock })

    private fun folder(path: String) = DriveDocument(path, path.substringAfterLast('/'), true, 0, null, false)

    private val exists = mapOf("/Travel" to true)

    private fun inFolder(path: String, personal: List<DriveDocument>) =
        runBlocking { shared.inFolder(path, personal) { exists[it] ?: false } }

    @Test
    fun aPlacementIsInItsFolder_orAtTheTopWhenItsFolderIsGone_andOnlyAMembersLiveOnes() {
        assertEquals(listOf("shared:r"), inFolder("/Travel", emptyList()).map { it.documentId })
        val top = inFolder("/", listOf(folder("/Travel")))
        // "/Old" is gone: "Lost" is drawn at the top. The owner's and the ended one never are.
        assertEquals(listOf("Lost"), top.map { it.name })
        assertTrue(top.single().isFolder)
        // A personal entry at its path wins.
        assertTrue(inFolder("/Travel", listOf(folder("/Travel/Trip"))).isEmpty())
    }

    @Test
    fun thePlacementOpensIntoItsRealmsTree() = runBlocking {
        val children = shared.children("shared:r")
        assertEquals(listOf("shared:r/w/a", "shared:r/w/d"), children.map { it.documentId })
        val (photo, day) = children
        assertEquals(3L, photo.size)
        assertEquals(1_700L, photo.modifiedAtMillis)
        assertTrue(photo.hasStillThumbnail)
        assertTrue(day.isFolder)
        assertEquals(listOf("b.txt"), shared.children("shared:r/w/d").map { it.name })
        assertEquals(photo, shared.document("shared:r/w/a"))
        assertEquals("Trip", shared.document("shared:r").name)
    }

    @Test
    fun aFileOpensFromItsRealmAndItsThumbnailIsAStoredClass() = runBlocking {
        val content = shared.openContent("shared:r/w/a")
        assertContentEquals(byteArrayOf(7, 8, 9), content.read(0, 10))
        assertEquals(listOf("a"), access.opened)
        assertEquals(GetStoredThumbnail.CLASS_LIST, shared.thumbnail("shared:r/w/a", 64)?.decodeToString())
        assertEquals(GetStoredThumbnail.CLASS_LARGE, shared.thumbnail("shared:r/w/a", 1024)?.decodeToString())
        assertNull(shared.thumbnail("shared:r/d/b", 64), "no class held: no picture, never the original")
        assertKind(DriveDocumentsException.Kind.NOT_FOUND) { shared.openContent("shared:r/w/d") }
        assertKind(DriveDocumentsException.Kind.NOT_FOUND) { shared.openContent("shared:r") }
    }

    @Test
    fun aGrantStopsWorkingWhenTheShareIsNoLongerAMembersPlacement() = runBlocking {
        shared.document("shared:r/w/a")
        access.inputs = access.inputs.copy(ended = access.inputs.ended + "r")
        clock += SharedDocuments.CACHE_MILLIS
        assertKind(DriveDocumentsException.Kind.NOT_FOUND) { shared.document("shared:r/w/a") }
        assertKind(DriveDocumentsException.Kind.NOT_FOUND) { shared.openContent("shared:r/w/a") }
        // Never for a realm this account owns, or one it holds no placement of.
        assertKind(DriveDocumentsException.Kind.NOT_FOUND) { shared.children("shared:mine") }
        assertKind(DriveDocumentsException.Kind.NOT_FOUND) { shared.children("shared:other") }
    }

    @Test
    fun malformedIdsAreNotFound_andANameNoFolderCanHoldIsNotDrawn() = runBlocking {
        for (bad in listOf("shared:", "shared:r/w", "shared:r//a", "shared:r/w/a/b", "shared:r/../a")) {
            assertKind(DriveDocumentsException.Kind.NOT_FOUND) { shared.document(bad) }
        }
        assertKind(DriveDocumentsException.Kind.NOT_FOUND) { shared.document("shared:r/w/x") }
        // The sibling whose name was taken is hidden from the listing, and so by id too.
        assertKind(DriveDocumentsException.Kind.NOT_FOUND) { shared.openContent("shared:r/w/z") }
    }

    @Test
    fun thePlacementsAreReadOnceForAFolderOfRows() = runBlocking {
        shared.document("shared:r/w/a")
        shared.thumbnail("shared:r/w/a", 64)
        shared.children("shared:r")
        assertEquals(1, access.reads)
        clock += SharedDocuments.CACHE_MILLIS
        shared.document("shared:r/w/a")
        assertEquals(2, access.reads)
    }

    private suspend fun assertKind(kind: DriveDocumentsException.Kind, block: suspend () -> Unit) {
        val e = assertFailsWith<DriveDocumentsException> { block() }
        assertEquals(kind, e.kind, e.message)
    }
}
