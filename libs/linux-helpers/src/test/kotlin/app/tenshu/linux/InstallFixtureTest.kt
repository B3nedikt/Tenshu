package app.tenshu.linux

import org.junit.Assume.assumeTrue
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ⚠⚠⚠ The fixture is full of symbolic links, and removing it must never follow one. A fixture that
 * linked to `/` and was removed with a deleter that follows links deleted the machine it ran on.
 */
class InstallFixtureTest {

    @Test
    fun closingTheFixtureRemovesALinkAndLeavesWhatItPointsAtAlone() {
        assumeTrue("needs POSIX owners and modes", InstallFixture.supported)
        val outside = Files.createTempDirectory("tenshu-linux-fixture-outside")
        try {
            val kept = Files.writeString(outside.resolve("kept.txt"), "must survive")
            val fixture = InstallFixture()
            Files.createSymbolicLink(fixture.base.resolve("link-to-a-directory"), outside)
            Files.createSymbolicLink(fixture.procEntry.resolve("link-to-a-file"), kept)

            fixture.close()

            assertFalse(Files.exists(fixture.base), "the fixture is gone")
            assertTrue(Files.exists(kept), "what a link pointed at was not touched")
        } finally {
            InstallFixture.deleteTreeWithoutFollowingLinks(outside)
        }
    }

    @Test
    fun theFixtureHoldsNoLinkThatLeavesItsOwnTree() {
        assumeTrue("needs POSIX owners and modes", InstallFixture.supported)
        InstallFixture().use { fixture ->
            Files.walk(fixture.base).use { paths ->
                for (path in paths.filter { Files.isSymbolicLink(it) }) {
                    val target = Files.readSymbolicLink(path)
                    // Either a name that is no path at all (the namespace), or something inside the fixture.
                    assertTrue(!target.isAbsolute || target.startsWith(fixture.base), "$path -> $target")
                }
            }
        }
    }
}
