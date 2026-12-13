package app.tenshu.drive

import org.freedesktop.dbus.types.Variant
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LinuxFolderPickerTest {

    @Test
    fun aPickNamesItsFolderAsALocalPath() {
        val results = mapOf<String, Variant<*>>("uris" to Variant(listOf("file:///home/ana/Pets%20and%20dogs"), "as"))
        assertEquals(
            LinuxFolderPicker.Outcome.Picked("/home/ana/Pets and dogs"),
            LinuxFolderPicker.outcomeOf(0, results),
        )
    }

    @Test
    fun aCancelIsACancelAndAnythingElseIsAFailure() {
        assertEquals(LinuxFolderPicker.Outcome.Cancelled, LinuxFolderPicker.outcomeOf(1, emptyMap()))
        assertEquals(LinuxFolderPicker.Outcome.Failed, LinuxFolderPicker.outcomeOf(2, emptyMap()))
    }

    @Test
    fun aPickWithoutAUsableFolderIsAFailureNotAGuess() {
        assertEquals(LinuxFolderPicker.Outcome.Failed, LinuxFolderPicker.outcomeOf(0, emptyMap()))
        assertNull(LinuxFolderPicker.pathOf(listOf("https://example.test/folder")))
        assertNull(LinuxFolderPicker.pathOf(listOf("file:///a", "file:///b")))
        assertNull(LinuxFolderPicker.pathOf(emptyList<String>()))
        assertNull(LinuxFolderPicker.pathOf("file:///not-a-list"))
    }

    @Test
    fun urisArriveAsAListOrAnArray() {
        assertEquals("/srv/photos", LinuxFolderPicker.pathOf(arrayOf("file:///srv/photos")))
        assertEquals("/srv/photos", LinuxFolderPicker.pathOf(listOf("file:///srv/photos")))
    }

    @Test
    fun theBusIsTheFirstUnixPathAddressElseTheUserBus() {
        val env = mapOf("DBUS_SESSION_BUS_ADDRESS" to "unix:abstract=/tmp/x;unix:path=/run/user/7/bus,guid=1")
        assertEquals("unix:path=/run/user/7/bus,guid=1", LinuxFolderPicker.sessionBusAddress(env::get))

        val runtime = Files.createTempDirectory("xdg-runtime").toFile()
        try {
            val noSocket = mapOf("XDG_RUNTIME_DIR" to runtime.path)
            assertNull(LinuxFolderPicker.sessionBusAddress(noSocket::get))
            runtime.resolve("bus").createNewFile()
            assertEquals("unix:path=${runtime.resolve("bus").path}", LinuxFolderPicker.sessionBusAddress(noSocket::get))
        } finally {
            runtime.deleteRecursively()
        }
        assertNull(LinuxFolderPicker.sessionBusAddress { null })
    }

    @Test
    fun withoutASessionBusNothingIsShown() {
        assertEquals(LinuxFolderPicker.Outcome.Unavailable, LinuxFolderPicker.pickFolder("Pick") { null })
    }
}
