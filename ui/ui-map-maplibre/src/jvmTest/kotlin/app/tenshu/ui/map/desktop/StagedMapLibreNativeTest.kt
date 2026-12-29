package app.tenshu.ui.map.desktop

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class StagedMapLibreNativeTest {
    @Test
    fun anUnstagedRunLeavesTheEngineToItsOwnLoader() {
        val loaded = mutableListOf<Path>()
        StagedMapLibreNative.load(null) { loaded.add(it) }
        StagedMapLibreNative.load("") { loaded.add(it) }
        assertTrue(loaded.isEmpty())
    }

    @Test
    fun aStagedLibraryIsHandedToTheEngineByItsPath() {
        val file = Files.createTempFile("libmaplibre-native-c", ".so")
        try {
            val loaded = mutableListOf<Path>()
            StagedMapLibreNative.load(file.toString()) { loaded.add(it) }
            assertEquals(listOf(file), loaded)
        } finally {
            Files.deleteIfExists(file)
        }
    }

    /** A package that names a file it does not carry fails, rather than loading a library from elsewhere. */
    @Test
    fun aMissingStagedLibraryFails() {
        val missing = Files.createTempDirectory("staged").resolve("libmaplibre-native-c.so")
        val loaded = mutableListOf<Path>()
        assertFailsWith<IllegalStateException> { StagedMapLibreNative.load(missing.toString()) { loaded.add(it) } }
        assertTrue(loaded.isEmpty())
    }
}
