package app.tenshu.control.di

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Which Keychain item a Control's wrap key lives in. The item is replaced by whichever instance
 * fails to read it, so two installations on one Mac must never share one.
 */
class WrapKeyServiceTest {

    private val pkg = "app.tenshu.control.desktop"

    @Test
    fun theInstalledAppKeepsTheNameItAlwaysHad() {
        // ⚠ Changing this strands every existing installation's secrets under a key nothing reads.
        assertEquals("app.tenshu.control.desktop.master-key-store", wrapKeyServiceFor(pkg, explicitRoot = null))
    }

    @Test
    fun aControlWithItsOwnDataRootHasItsOwnItem() {
        val a = wrapKeyServiceFor(pkg, File("/tmp/tenshu-a"))
        val b = wrapKeyServiceFor(pkg, File("/tmp/tenshu-b"))
        assertNotEquals(wrapKeyServiceFor(pkg, null), a)
        assertNotEquals(a, b)
        assertTrue(a.startsWith("app.tenshu.control.desktop.master-key-store.root-"), a)
    }

    @Test
    fun theSameRootIsTheSameItemHoweverItIsSpelled() {
        // Or a restart from another working directory would lose the device its realm.
        assertEquals(wrapKeyServiceFor(pkg, File("/tmp/tenshu-a")), wrapKeyServiceFor(pkg, File("/tmp/x/../tenshu-a/")))
    }
}
