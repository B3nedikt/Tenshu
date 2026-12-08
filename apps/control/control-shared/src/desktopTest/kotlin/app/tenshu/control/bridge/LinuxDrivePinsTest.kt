package app.tenshu.control.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What *Keep on this device* keeps (`desktop-linux-file-manager.md` F4). */
class LinuxDrivePinsTest {

    @Test
    fun aFolderKeepsEverythingUnderItAndNothingBeside() {
        val pins = LinuxDrivePins()
        assertTrue(pins.pin("/Photos"))
        assertTrue(pins.isKept("/Photos"))
        assertTrue(pins.isKept("/Photos/2026/a.jpg"))
        assertFalse(pins.isKept("/Photos2/a.jpg"), "a sibling with the same prefix is not under it")
        assertFalse(pins.isKept("/"))
        assertEquals("/Photos", pins.keeper("/Photos/2026/a.jpg"))
        assertNull(pins.keeper("/Docs/a.txt"))
    }

    @Test
    fun pinningAFolderAbsorbsPinsUnderItAndUnpinningTakesThemAll() {
        val pins = LinuxDrivePins(listOf("/A/b.txt", "/A/C"))
        assertTrue(pins.pin("/A"))
        assertEquals(setOf("/A"), pins.all)
        assertFalse(pins.pin("/A/d.txt"), "already kept by its folder")
        assertTrue(pins.unpin("/A"))
        assertEquals(emptySet(), pins.all)
        pins.pin("/A/C/x")
        pins.pin("/B")
        assertTrue(pins.unpin("/A"), "everything under it goes")
        assertEquals(setOf("/B"), pins.all)
    }

    @Test
    fun theRootKeepsEverything() {
        val pins = LinuxDrivePins()
        pins.pin("/")
        assertTrue(pins.isKept("/x/y"))
        assertEquals("/", pins.keeper("/x/y"))
    }

    @Test
    fun theRootTakesEveryPinUnderIt() {
        val pins = LinuxDrivePins(listOf("/A", "/B/c.txt"))
        pins.pin("/")
        assertEquals(setOf("/"), pins.all, "the root covers them")
        pins.pin("/A")
        assertTrue(pins.unpin("/"))
        assertEquals(emptySet(), pins.all, "freeing the root frees everything under it")
        pins.pin("/A")
        assertTrue(pins.unpin("/"))
        assertEquals(emptySet(), pins.all)
    }

    @Test
    fun aRenameCarriesThePinsUnderIt() {
        val pins = LinuxDrivePins(listOf("/Old/a.txt", "/Old/Sub", "/Other"))
        pins.move("/Old", "/New")
        assertEquals(setOf("/New/a.txt", "/New/Sub", "/Other"), pins.all)
        pins.move("/New/a.txt", "/b.txt")
        assertTrue(pins.isKept("/b.txt"))
        assertFalse(pins.isKept("/New/a.txt"))
    }
}
