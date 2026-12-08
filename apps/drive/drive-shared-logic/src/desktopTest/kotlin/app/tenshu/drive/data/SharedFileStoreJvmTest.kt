package app.tenshu.drive.data

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The Android and desktop private file a shared file is written to. */
class SharedFileStoreJvmTest {

    @Test
    fun aFileIsPrivateExactAndDeletedWithItsDirectory() {
        val store = platformSharedFileStore()
        val bytes = ByteArray(300_000) { (it * 31).toByte() }

        val writer = assertNotNull(store.create("notes.txt"))
        assertTrue(writer.write(bytes))
        assertTrue(writer.close())
        assertTrue(writer.close(), "closing twice is harmless")

        val file = File(writer.path)
        assertEquals("notes.txt", file.name)
        assertContentEquals(bytes, file.readBytes())
        val directory = assertNotNull(file.parentFile)
        assertEquals(
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            ),
            Files.getPosixFilePermissions(directory.toPath()),
            "no other user can reach the plaintext",
        )

        store.delete(writer.path)

        assertFalse(file.exists())
        assertFalse(directory.exists())
    }

    /** ⚠⚠ Whatever its age: a viewer killed a minute ago left another account's plaintext. */
    @Test
    fun endingARealmDeletesItsFilesAtOnce_andNoOtherRealms() {
        val store = platformSharedFileStore()
        val realm = "realm-${System.nanoTime()}"
        val mine = assertNotNull(store.create("notes.txt", realm))
        assertTrue(mine.write(byteArrayOf(1)) && mine.close())
        val other = assertNotNull(store.create("other.txt", "$realm-other"))
        assertTrue(other.write(byteArrayOf(2)) && other.close())
        val untagged = assertNotNull(store.create("plain.txt"))
        assertTrue(untagged.write(byteArrayOf(3)) && untagged.close())
        try {
            assertFalse(File(mine.path).parentFile!!.name.contains(realm), "the folder id is not in the name")

            store.deleteRealm(realm)

            assertFalse(File(mine.path).exists())
            assertFalse(File(mine.path).parentFile!!.exists())
            assertTrue(File(other.path).exists(), "another folder's file stays")
            assertTrue(File(untagged.path).exists())
        } finally {
            store.delete(other.path)
            store.delete(untagged.path)
        }
    }

    /** ⚠⚠ A file made after the question was asked belongs to a session that may have rejoined. */
    @Test
    fun endingARealmKeepsWhatWasMadeAfterTheQuestion() {
        val store = platformSharedFileStore()
        val realm = "realm-${System.nanoTime()}"
        val before = assertNotNull(store.create("old.txt", realm))
        assertTrue(before.write(byteArrayOf(1)) && before.close())
        File(before.path).parentFile!!.setLastModified(System.currentTimeMillis() - 60_000)
        val askedAt = System.currentTimeMillis() - 30_000
        val after = assertNotNull(store.create("new.txt", realm))
        assertTrue(after.write(byteArrayOf(2)) && after.close())
        try {
            store.deleteRealm(realm, createdBefore = askedAt)

            assertFalse(File(before.path).exists(), "made before the question")
            assertTrue(File(after.path).exists(), "made after it")
        } finally {
            store.delete(after.path)
        }
    }

    /** ⚠⚠ The temp directory can be shared: a link named like one of a realm's directories is never followed. */
    @Test
    fun endingARealmNeverFollowsALink() {
        val store = platformSharedFileStore()
        val realm = "realm-${System.nanoTime()}"
        val mine = assertNotNull(store.create("notes.txt", realm))
        assertTrue(mine.write(byteArrayOf(1)) && mine.close())
        val directory = File(mine.path).parentFile!!
        val outside = Files.createTempDirectory("not-drive").toFile()
        File(outside, "keep").writeBytes(byteArrayOf(9))
        val planted = File(directory.parentFile, directory.name.substringBeforeLast('-') + "-planted")
        Files.createSymbolicLink(planted.toPath(), outside.toPath())
        Files.createSymbolicLink(File(directory, "inner").toPath(), outside.toPath())
        try {
            store.deleteRealm(realm)

            assertTrue(File(outside, "keep").exists(), "a link was followed out of Drive's directory")
            assertFalse(directory.exists())
        } finally {
            planted.delete()
            outside.deleteRecursively()
        }
    }

    @Test
    fun aLeftoverFromAKilledProcessIsSweptAndARecentFileIsNot() {
        val root = File(System.getProperty("java.io.tmpdir"))
        val old = File(root, "shared-open-test-old-${System.nanoTime()}").apply { mkdir() }
        File(old, "secret.txt").writeText("plaintext")
        old.setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000)
        val recent = File(root, "shared-open-test-recent-${System.nanoTime()}").apply { mkdir() }
        File(recent, "open-now.txt").writeText("in use")
        val unrelated = File(root, "not-ours-${System.nanoTime()}").apply { mkdir() }
        unrelated.setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000)

        try {
            sweepSharedFileLeftovers(olderThanMillis = 60 * 60 * 1000)

            assertFalse(old.exists(), "the plaintext a dead process left is gone")
            assertTrue(File(recent, "open-now.txt").exists(), "a file another window may be showing stays")
            assertTrue(unrelated.exists())
        } finally {
            old.deleteRecursively()
            recent.deleteRecursively()
            unrelated.deleteRecursively()
        }
    }

    @Test
    fun deletingLeavesADirectoryItDidNotCreate() {
        val outer = Files.createTempDirectory("not-ours").toFile()
        val file = File(outer, "keep-the-folder.txt").apply { writeText("x") }

        platformSharedFileStore().delete(file.path)

        assertTrue(outer.exists())
        outer.delete()
    }
}
