package org.tenshu.core.common.proxy

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a removed member's cleanup relies on: the whole namespace goes, and nothing beside it. */
class FileDatabaseDeleteTreeTest {

    private val directory: File = Files.createTempDirectory("delete-tree").toFile()

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private fun stores(): List<FileDatabase> = listOf(InMemoryFileDatabase(), JvmFileDatabase(File(directory, "store")))

    @Test
    fun theDirectoryGoes_includingAPartialDownload() {
        stores().forEach { store ->
            store.writeRawByteArray("/.shared/realm/file", byteArrayOf(1))
            store.writeRawByteArray("/.shared/realm/file.tenshu-partial", byteArrayOf(2))

            assertTrue(store.deleteTree("/.shared/realm"))

            assertNull(store.readBytes("/.shared/realm/file"))
            assertNull(store.readBytes("/.shared/realm/file.tenshu-partial"))
        }
    }

    @Test
    fun aSiblingWithTheSamePrefixStays() {
        stores().forEach { store ->
            store.writeRawByteArray("/.shared/realm/file", byteArrayOf(1))
            store.writeRawByteArray("/.shared/realm-2/file", byteArrayOf(2))
            store.writeRawByteArray("/Photos/mine.jpg", byteArrayOf(3))

            assertTrue(store.deleteTree("/.shared/realm"))

            assertNotNull(store.readBytes("/.shared/realm-2/file"))
            assertNotNull(store.readBytes("/Photos/mine.jpg"))
        }
    }

    @Test
    fun anAbsentDirectoryCountsAsDone() {
        stores().forEach { assertTrue(it.deleteTree("/.shared/never-there")) }
    }

    @Test
    fun theRootIsRefused() {
        stores().forEach { store ->
            store.writeRawByteArray("/Photos/mine.jpg", byteArrayOf(3))

            assertFalse(store.deleteTree("/"))

            assertEquals(1, store.readBytes("/Photos/mine.jpg")?.get()?.size)
        }
    }

    /** ⚠⚠ A link inside the realm's directory, or the directory itself, is removed, never followed. */
    @Test
    fun aLinkIsRemovedAndItsTargetKept() {
        val outside = File(directory, "outside").apply { mkdirs() }
        File(outside, "keep").writeBytes(byteArrayOf(9))
        val store = JvmFileDatabase(File(directory, "store"))
        store.writeRawByteArray("/.shared/realm/file", byteArrayOf(1))
        val realm = File(File(directory, "store"), ".shared/realm").takeIf { it.isDirectory }
            ?: File(directory, "store").walkTopDown().first { it.isDirectory && it.name == "realm" }
        Files.createSymbolicLink(File(realm, "link").toPath(), outside.toPath())
        val linkedRealm = File(realm.parentFile, "linked")
        Files.createSymbolicLink(linkedRealm.toPath(), outside.toPath())

        assertTrue(store.deleteTree("/.shared/realm"))
        assertTrue(store.deleteTree("/.shared/linked"))

        assertTrue(File(outside, "keep").exists(), "a link was followed out of the store")
        assertFalse(realm.exists())
        assertFalse(Files.isSymbolicLink(linkedRealm.toPath()))
    }

    @Test
    fun aPathOutsideTheStoreIsRefused() {
        val outside = File(directory, "outside").apply { mkdirs() }
        File(outside, "keep").writeBytes(byteArrayOf(9))
        val store = JvmFileDatabase(File(directory, "store"))

        val refused = runCatching { store.deleteTree("/../outside") }

        assertTrue(refused.isFailure || refused.getOrNull() == false)
        assertTrue(File(outside, "keep").exists())
    }
}
