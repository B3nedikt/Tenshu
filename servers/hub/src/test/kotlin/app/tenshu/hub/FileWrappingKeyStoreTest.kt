package app.tenshu.hub

import app.tenshu.control.data.KeyWitness
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileWrappingKeyStoreTest {

    private val dir = createTempDirectory("hub-wrapkey-test").toFile()

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun createsA32ByteKeyAndReturnsTheSameKeyOnSubsequentLoads() {
        val file = File(dir, "wrap.key")
        val store = FileWrappingKeyStore(file)

        val first = assertNotNull(store.loadOrCreate())
        assertEquals(32, first.size)
        assertTrue(file.exists(), "wrapping key must be persisted")

        // Same store instance and a FRESH instance (a hub restart) both read it back.
        assertContentEquals(first, store.loadOrCreate())
        assertContentEquals(first, FileWrappingKeyStore(file).loadOrCreate())
    }

    @Test
    fun clearRemovesTheKeySoTheNextLoadMintsAFreshOne() {
        val file = File(dir, "wrap.key")
        val store = FileWrappingKeyStore(file)
        val first = assertNotNull(store.loadOrCreate())

        store.clear()
        val second = assertNotNull(store.loadOrCreate())
        assertEquals(32, second.size)
        assertTrue(!first.contentEquals(second), "cleared store must mint a fresh key")
    }

    /** ⚠⚠ A new key would start a paired hub as a device that nobody knows. */
    @Test
    fun aKeyThatDoesNotOpenTheSavedSecrets_isNeverReplaced() {
        val file = File(dir, "wrap.key")
        val key = assertNotNull(FileWrappingKeyStore(file).loadOrCreate())
        val saved = KeyWitness(exists = true) { it.contentEquals(key) }
        assertContentEquals(key, FileWrappingKeyStore(file).loadOrCreate(saved))

        val whole = file.readText()
        for (damaged in listOf("", whole.take(10), "not a key", whole.reversed())) {
            file.writeText(damaged)
            assertNull(FileWrappingKeyStore(file).loadOrCreate(saved))
            assertEquals(damaged, file.readText(), "left as it was found")
        }
        file.delete()
        assertNull(FileWrappingKeyStore(file).loadOrCreate(saved))
        assertFalse(file.exists())

        file.writeText(whole)
        assertNull(FileWrappingKeyStore(file).loadOrCreate(KeyWitness(exists = true, readable = false) { true }))
    }

    /** A power cut during the very first start: nothing was sealed with it yet. */
    @Test
    fun aDamagedKeyWithNothingSavedUnderIt_makesWayForANewOne() {
        val file = File(dir, "wrap.key").apply { writeText("AAAA") }
        val key = assertNotNull(FileWrappingKeyStore(file).loadOrCreate())
        assertContentEquals(key, FileWrappingKeyStore(file).loadOrCreate())
        assertEquals(1, dir.listFiles().orEmpty().count { it.name.startsWith("wrap.key.unreadable-") })
    }
}
