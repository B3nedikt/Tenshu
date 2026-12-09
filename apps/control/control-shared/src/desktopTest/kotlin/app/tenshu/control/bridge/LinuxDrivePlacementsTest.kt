package app.tenshu.control.bridge

import kotlinx.coroutines.runBlocking
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileMetadata
import org.tenshu.core.file.shared.SharedFileRow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A member's placements in the Linux mount (`drive-shared-placements.md` PL2, §4.1, §4.8). */
class LinuxDrivePlacementsTest {

    private fun placement(realm: String, parent: String = "/", name: String = "Trip") = MemberPlacements.Placement(realm, parent, name)

    @Test
    fun onlyAMembersPlacementOfALiveShareIsDrawn() {
        val shown = MemberPlacements.shown(
            placements = listOf(placement("member"), placement("owned", name = "Mine"), placement("ended", name = "Old"), placement("stranger", name = "X")),
            memberRealms = setOf("member", "ended"),
            ownerRealms = setOf("owned"),
            ended = setOf("ended"),
            personalPaths = mapOf("/Mine" to true),
        )
        assertEquals(listOf("/Trip"), shown.member.keys.toList())
        // The owner's placement names its real folder: drawn as itself, with the shared emblem.
        assertEquals(setOf("/Mine"), shown.ownerShared)
    }

    @Test
    fun aPlacementWhoseParentIsGoneIsDrawnAtTheTopLevel() {
        val shown = MemberPlacements.shown(
            placements = listOf(placement("a", "/Travel", "Italy"), placement("b", "/Gone", "Spain")),
            memberRealms = setOf("a", "b"), ownerRealms = emptySet(), ended = emptySet(),
            personalPaths = mapOf("/Travel" to true, "/Notes.txt" to false),
        )
        assertEquals(setOf("/Travel/Italy", "/Spain"), shown.member.keys)
    }

    @Test
    fun aPersonalEntryAtThePlacementsPathWinsAndTheClashIsReported() {
        val clashes = mutableListOf<String>()
        val shown = MemberPlacements.shown(
            placements = listOf(placement("a")),
            memberRealms = setOf("a"), ownerRealms = emptySet(), ended = emptySet(),
            personalPaths = mapOf("/Trip" to false),
        ) { _, path -> clashes += path }
        assertTrue(shown.member.isEmpty())
        assertEquals(listOf("/Trip"), clashes)
    }

    @Test
    fun aParentThatIsAFileIsNoParent() {
        val shown = MemberPlacements.shown(
            placements = listOf(placement("a", "/report.pdf", "Trip")),
            memberRealms = setOf("a"), ownerRealms = emptySet(), ended = emptySet(),
            personalPaths = mapOf("/report.pdf" to false),
        )
        assertEquals(setOf("/Trip"), shown.member.keys)
    }

    private fun row(id: String, parent: String, name: String, folder: Boolean = false, content: String = "c-$id", size: Long? = 10, thumbs: List<String> = emptyList()) =
        SharedFileRow(id, parent, name, folder, if (folder) "" else content, SharedFileMetadata(size, 1_000L), thumbs)

    private val realm = mapOf(
        SharedFile.ROOT_PARENT to listOf(row("w", SharedFile.ROOT_PARENT, "Trip", folder = true)),
        "w" to listOf(row("f1", "w", "a.jpg", thumbs = listOf("list", "large")), row("d1", "w", "Day 1", folder = true)),
        "d1" to listOf(row("f2", "d1", "b.jpg", size = null)),
    )

    @Test
    fun theRealmsTreeIsDrawnUnderThePlacementParentsFirst() = runBlocking {
        val rows = LinuxDrivePlacements.rows("r", "/Travel/Italy", 5L) { realm[it] }!!
        assertEquals("/Travel/Italy", rows.first().path)
        assertEquals(setOf("/Travel/Italy", "/Travel/Italy/a.jpg", "/Travel/Italy/Day 1", "/Travel/Italy/Day 1/b.jpg"), rows.map { it.path }.toSet())
        val top = rows.first()
        assertTrue(top.isFolder && top.shared!!.root && top.shared!!.fileId == "w")
        val a = rows.single { it.path.endsWith("a.jpg") }
        assertEquals(SharedSource("r", "f1", "w", root = false, thumbnails = listOf("list", "large")), a.shared)
        assertEquals(10L, a.size)
        // Not in the personal realm: no version, so the conflict rule never compares one.
        assertEquals("", a.version)
        // No size yet (a row from before PL1b): drawn empty rather than not at all.
        assertEquals(0L, rows.single { it.path.endsWith("b.jpg") }.size)
        assertTrue(rows.indexOfFirst { it.path.endsWith("Day 1") } < rows.indexOfFirst { it.path.endsWith("b.jpg") })
    }

    @Test
    fun aPlacementWhoseRealmHasNotSyncedInIsDrawnEmpty() = runBlocking {
        val rows = LinuxDrivePlacements.rows("r", "/Trip", 5L) { emptyList() }!!
        assertEquals(listOf("/Trip"), rows.map { it.path })
        assertEquals("", rows.single().shared!!.fileId)
    }

    @Test
    fun aFolderThatCannotBeListedFailsTheWholeRead() = runBlocking {
        // Never a share with files missing: the caller keeps what it drew before.
        assertNull(LinuxDrivePlacements.rows("r", "/Trip", 5L) { if (it == "d1") null else realm[it] })
    }

    @Test
    fun namesAFileSystemCannotHoldOrThatASiblingTookAreNotDrawn() = runBlocking {
        val odd = mapOf(
            SharedFile.ROOT_PARENT to listOf(row("w", SharedFile.ROOT_PARENT, "Trip", folder = true)),
            "w" to listOf(row("1", "w", "same"), row("2", "w", "same"), row("3", "w", ".."), row("4", "w", "a/b"), row("5", "x", "elsewhere")),
        )
        val rows = LinuxDrivePlacements.rows("r", "/Trip", 5L) { odd[it] }!!
        assertEquals(listOf("/Trip", "/Trip/same"), rows.map { it.path })
        assertEquals("1", rows[1].shared!!.fileId)
    }

    @Test
    fun aCycleInTheRealmsRowsEnds() = runBlocking {
        val cyclic = mapOf(
            SharedFile.ROOT_PARENT to listOf(row("w", SharedFile.ROOT_PARENT, "Trip", folder = true)),
            "w" to listOf(row("d", "w", "d", folder = true)),
            "d" to listOf(row("w", "d", "back", folder = true)),
        )
        assertEquals(listOf("/Trip", "/Trip/d"), LinuxDrivePlacements.rows("r", "/Trip", 5L) { cyclic[it] }!!.map { it.path })
    }

    @Test
    fun aSharedFilesCacheKeyIsItsOwnAndMovesWithItsContent() {
        val shared = LinuxDrivePlacements.identityOf("r", row("f", "w", "a"))
        // Never the personal key of the same content: dropping a personal row must not drop a shared file's bytes.
        assertNotEquals("id:c-f", shared)
        assertNotEquals(shared, LinuxDrivePlacements.identityOf("r", row("f", "w", "a", content = "c-new")))
        assertNotEquals(shared, LinuxDrivePlacements.identityOf("other", row("f", "w", "a")))
    }

    private fun personal(path: String, folder: Boolean = true) = LinuxDriveMount.Row(path, folder, 0, 1L, "", if (folder) "" else "v", null)

    private fun placed(at: String) = runBlocking { LinuxDrivePlacements.rows("r", at, 5L) { realm[it] }!! }

    @Test
    fun besideKeepsAPlacementWhoseParentIsStillThere() {
        val shared = placed("/Travel/Italy")
        assertEquals(shared, LinuxDrivePlacements.beside(listOf(personal("/Travel")), shared))
    }

    @Test
    fun besideDrawsAPlacementWhoseParentHasGoneAtTheTopLevel() {
        // The parent was renamed or deleted since the placements were read: never dropped until the next read.
        val beside = LinuxDrivePlacements.beside(listOf(personal("/Travel2")), placed("/Travel/Italy"))
        assertEquals(setOf("/Italy", "/Italy/a.jpg", "/Italy/Day 1", "/Italy/Day 1/b.jpg"), beside.map { it.path }.toSet())
        assertEquals("/Italy", beside.first().path)
    }

    @Test
    fun besideDropsAPlacementWhosePathAPersonalEntryNowHolds() {
        // Else both share one inode, and the personal files show inside the read-only folder.
        assertTrue(LinuxDrivePlacements.beside(listOf(personal("/Trip")), placed("/Trip")).isEmpty())
        assertTrue(LinuxDrivePlacements.beside(listOf(personal("/Italy", folder = false)), placed("/Gone/Italy")).isEmpty())
    }

    @Test
    fun aParentThatBecameAFileIsNoParentBeside() {
        val beside = LinuxDrivePlacements.beside(listOf(personal("/Travel", folder = false)), placed("/Travel/Italy"))
        assertEquals("/Italy", beside.first().path)
    }

    @Test
    fun rootOfAnswersThePlacementAPathIsAtOrUnder() {
        val roots = listOf("/Trip", "/Travel/Italy")
        assertEquals("/Trip", LinuxDrivePlacements.rootOf("/Trip", roots))
        assertEquals("/Travel/Italy", LinuxDrivePlacements.rootOf("/Travel/Italy/a/b.jpg", roots))
        assertNull(LinuxDrivePlacements.rootOf("/Trip2/a", roots))
        assertNull(LinuxDrivePlacements.rootOf("/Travel", roots))
    }
}
