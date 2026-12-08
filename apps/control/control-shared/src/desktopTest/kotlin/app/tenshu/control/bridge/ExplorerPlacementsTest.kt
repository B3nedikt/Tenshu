package app.tenshu.control.bridge

import app.tenshu.control.bridge.ExplorerLocalOps.Op
import app.tenshu.control.bridge.ExplorerLocalOps.Step
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A member's placements in Explorer (`drive-shared-placements.md` PL4): the rules, without Windows. */
class ExplorerPlacementsTest {

    private val now = 1_000_000L
    private val settled = now - 10_000

    private fun source(fileId: String, root: Boolean = false) = SharedSource("r", fileId, "p-$fileId", root)

    private fun personal(path: String, folder: Boolean = false) =
        ExplorerMirror.Remote(path, isFolder = folder, size = if (folder) 0 else 10, modifiedAtMillis = 1, contentVersion = if (folder) "" else "v1", contentHash = "v1")

    private fun shared(path: String, fileId: String, folder: Boolean = false, root: Boolean = false) =
        ExplorerMirror.Remote(
            path, isFolder = folder, size = if (folder) 0 else 10, modifiedAtMillis = 1,
            contentVersion = if (folder) "" else "shared:r:c-$fileId", shared = source(fileId, root),
        )

    /** /Travel (personal) holding the placement /Travel/Trip; /Mine is a folder this account shares. */
    private val remote = listOf(
        personal("/Travel", folder = true),
        personal("/Mine", folder = true),
        personal("/Travel/notes.txt"),
        shared("/Travel/Trip", "w", folder = true, root = true),
        shared("/Travel/Trip/a.jpg", "a"),
    )
    private val ownerShared = setOf("/Mine")

    private fun placeholder(relative: String, folder: Boolean = false) =
        ExplorerMirror.Local(relative, isFolder = folder, isPlaceholder = true, size = if (folder) 0 else 10, modifiedAtMillis = 1, identityPath = "/$relative")

    private val placementId = ExplorerIdentity.Shared("r", "w", "p-w", root = true)
    private val insideId = ExplorerIdentity.Shared("r", "a", "p-a", root = false)

    private fun op(relative: String, target: String?, shared: ExplorerIdentity.Shared?, folder: Boolean = true) =
        Op(relative, target, "/$relative", if (folder) "" else "v1", folder, settled, shared)

    private fun plan(op: Op, local: List<ExplorerMirror.Local>) = ExplorerLocalOps.plan(listOf(op), remote, local, now, ownerShared)

    @Test
    fun theIdentityCarriesTheSharedFile_andAnOlderControlReadsItAsAStalePlaceholderOfItsOwn() {
        val identity = ExplorerIdentity("/Travel/Trip/a.jpg", "shared:r:c-a", insideId)
        assertEquals(identity, ExplorerIdentity.decode(identity.encode()))
        assertEquals(identity.copy(shared = placementId), ExplorerIdentity.decode(identity.copy(shared = placementId).encode()))
        // A personal identity is exactly what it was.
        assertEquals("1\n/a.txt\nv1", ExplorerIdentity("/a.txt", "v1").encode().decodeToString())
        // ⚠ A Control from before PL4 splits on the first two newlines only: the path is right, the version is not a
        // version of any personal row, so the mirror replaces or removes it, never takes it for the user's file.
        val parts = identity.encode().decodeToString().split('\n', limit = 3)
        assertEquals("1", parts[0])
        assertEquals("/Travel/Trip/a.jpg", parts[1])
        assertTrue(parts[2] != "shared:r:c-a")
        assertNull(ExplorerIdentity.decode("1\n/a\nv\u0000r".encodeToByteArray()))
    }

    @Test
    fun deletingThePlacementUnfilesIt() {
        val step = plan(op("Travel/Trip", null, placementId), emptyList()).steps.single() as Step.Place
        assertEquals(Step.Place(step.op, "r", "/Travel/Trip", null, null), step)
        // Undone (still there): nothing.
        assertTrue(plan(op("Travel/Trip", null, placementId), listOf(placeholder("Travel/Trip", folder = true))).steps.isEmpty())
    }

    @Test
    fun movingOrRenamingThePlacementPlacesItAgain() {
        val renamed = plan(op("Travel/Trip", "Travel/Italy", placementId), listOf(placeholder("Travel/Italy", folder = true)))
        val step = renamed.steps.single() as Step.Place
        assertEquals("/Travel" to "Italy", step.parentPath to step.name)
        val toTop = plan(op("Travel/Trip", "Trip", placementId), listOf(placeholder("Trip", folder = true)))
        assertEquals("/" to "Trip", (toTop.steps.single() as Step.Place).let { it.parentPath to it.name })
        // The folder's spelling is the realm's, not the one typed.
        val spelled = plan(op("Travel/Trip", "travel/Italy", placementId), listOf(placeholder("travel/Italy", folder = true)))
        assertEquals("/Travel", (spelled.steps.single() as Step.Place).parentPath)
    }

    @Test
    fun thePlacementGoesNowhereItMayNot_andTheMirrorPutsItBack() {
        fun dropped(target: String) = plan(op("Travel/Trip", target, placementId), listOf(placeholder(target, folder = true))).let {
            it.steps.isEmpty() && it.dropped.size == 1
        }
        assertTrue(dropped("Mine/Trip"), "into a folder this account shares")
        assertTrue(dropped("Trash/Trip"), "into the Trash")
        assertTrue(dropped("Travel/notes.txt"), "onto a personal file")
        assertTrue(dropped("Nowhere/Trip"), "into a folder the realm does not have")
    }

    @Test
    fun nothingInsideAPlacementIsCarriedAnywhere() {
        val file = op("Travel/Trip/a.jpg", null, insideId, folder = false)
        assertTrue(plan(file, emptyList()).steps.isEmpty())
        val renamed = op("Travel/Trip/a.jpg", "Travel/a.jpg", insideId, folder = false)
        assertTrue(plan(renamed, listOf(placeholder("Travel/a.jpg"))).steps.isEmpty())
    }

    @Test
    fun nothingPersonalMovesIntoAPlacement() {
        val moved = op("Travel/notes.txt", "Travel/Trip/notes.txt", shared = null, folder = false)
        val plan = plan(moved, listOf(placeholder("Travel/Trip/notes.txt")))
        assertTrue(plan.steps.isEmpty())
        assertEquals(1, plan.dropped.size)
        // Elsewhere it moves as before.
        val elsewhere = op("Travel/notes.txt", "Mine/notes.txt", shared = null, folder = false)
        assertEquals("/Mine/notes.txt", (plan(elsewhere, listOf(placeholder("Mine/notes.txt"))).steps.single() as Step.Move).to)
    }

    @Test
    fun nothingInAPlacementIsUploaded_andTheFolderSaysSo() {
        val old = now - 60_000
        val made = ExplorerMirror.Local("Travel/Trip/mine.txt", isFolder = false, isPlaceholder = false, size = 3, modifiedAtMillis = old, ours = false)
        val edited = ExplorerMirror.Local(
            "Travel/Trip/a.jpg", isFolder = false, isPlaceholder = false, size = 11, modifiedAtMillis = old,
            ours = true, contentVersion = "shared:r:c-a", identityPath = "/Travel/Trip/a.jpg", sharedRealm = "r",
        )
        val folder = ExplorerMirror.Local("Travel/Trip/New", isFolder = true, isPlaceholder = false, size = 0, modifiedAtMillis = old, ours = false)
        val personalNew = ExplorerMirror.Local("Travel/new.txt", isFolder = false, isPlaceholder = false, size = 3, modifiedAtMillis = old, ours = false)
        val local = listOf(placeholder("Travel", folder = true), placeholder("Travel/Trip", folder = true), made, edited, folder, personalNew)
        assertEquals(listOf("Travel/new.txt"), ExplorerWrites.candidates(remote, local, emptyMap(), now).map { it.relative })
        assertEquals(setOf("Travel/Trip/mine.txt", "Travel/Trip/a.jpg", "Travel/Trip/New"), ExplorerWrites.readOnly(remote, local).toSet())
    }

    @Test
    fun aPlacementDifferingFromAPersonalFolderOnlyInCaseIsNotDrawn() {
        val personalRows = listOf(personal("/photos", folder = true), personal("/photos/x.jpg"))
        val sharedRows = listOf(shared("/Photos", "w", folder = true, root = true), shared("/Photos/a.jpg", "a"), shared("/Trip", "t", folder = true, root = true).copy(shared = SharedSource("q", "t", "p", true)))
        val drawn = ExplorerMirror.sharedBeside(personalRows, sharedRows)
        assertEquals(listOf("/Trip"), drawn.map { it.path })
        assertEquals(sharedRows, ExplorerMirror.sharedBeside(listOf(personal("/other", folder = true)), sharedRows))
    }

    @Test
    fun theMirrorDrawsTheSharedRowsLikeAnyOther() {
        val actions = ExplorerMirror.plan(remote, emptyList())
        val created = actions.filterIsInstance<ExplorerMirror.Action.Create>().associate { it.relative to it.remote.shared }
        assertEquals(source("w", root = true), created["Travel/Trip"])
        assertEquals(source("a"), created["Travel/Trip/a.jpg"])
        assertNull(created["Travel/notes.txt"])
        assertEquals("shared:r:c-a", ExplorerIdentity.of(remote.last()).contentVersion)
        assertEquals(insideId.copy(parentFileId = "p-a"), ExplorerIdentity.of(remote.last()).shared)
    }
}
