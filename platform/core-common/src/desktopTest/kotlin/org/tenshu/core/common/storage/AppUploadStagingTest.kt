package org.tenshu.core.common.storage

import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppUploadStagingTest {

    private val posix = java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
    private val base: Path = Files.createTempDirectory("app-staging-test")
    private val dir = File(base.toFile(), "staging")

    private fun source(bytes: ByteArray): Path = Files.createTempFile(base, "src", ".bin").also { Files.write(it, bytes) }

    private fun AppUploadStaging.read(name: String): ByteArray? = open(name)?.use { channel ->
        ByteBuffer.allocate(channel.size().toInt()).also { while (it.hasRemaining() && channel.read(it) >= 0) Unit }.array()
    }

    @Test
    fun aStagedFile_isReadBackByItsName_andGoneOnceDiscarded() {
        val staging = AppUploadStaging(dir)
        val bytes = ByteArray(100_000) { (it % 251).toByte() }

        val name = staging.stage(source(bytes))

        assertTrue(AppUploadStaging.NAME.matches(name))
        assertTrue(bytes.contentEquals(staging.read(name)))
        staging.discard(name)
        assertNull(staging.open(name))
        assertEquals(emptyList(), dir.list().orEmpty().toList())
    }

    /** What the proxy does with it: a second instance over the same directory. */
    @Test
    fun whatOneProcessStages_anotherOpens() {
        val name = AppUploadStaging(dir).stage(source(byteArrayOf(1, 2, 3)))

        assertTrue(byteArrayOf(1, 2, 3).contentEquals(AppUploadStaging(dir).read(name)))
    }

    @Test
    fun theDirectoryAndTheStagedFile_areTheUsersAlone() {
        if (!posix) return
        val staging = AppUploadStaging(dir)
        val name = staging.stage(source(byteArrayOf(1)))

        assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.toPath())))
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.toPath().resolve(name))))
    }

    /** ⚠⚠ Every admitted app can send a name: none may reach a file outside the directory. */
    @Test
    fun aPath_aTraversal_orAnUnknownName_opensNothing() {
        val staging = AppUploadStaging(dir)
        val outside = source(byteArrayOf(9))

        for (name in listOf(outside.toString(), "../${outside.fileName}", "..", "", "a/b", "00000000-0000-0000-0000-000000000000")) {
            assertNull(staging.open(name), "'$name'")
            staging.discard(name)
        }
        assertTrue(Files.exists(outside), "a discard by such a name removes nothing either")
    }

    @Test
    fun aLinkPlantedUnderATokenName_isNotFollowed() {
        if (!posix) return
        val staging = AppUploadStaging(dir)
        val outside = source(byteArrayOf(9))
        val planted = "11111111-1111-1111-1111-111111111111"
        Files.createSymbolicLink(dir.toPath().resolve(planted), outside)

        assertNull(staging.open(planted))
        staging.discard(planted)
        assertTrue(Files.exists(outside), "the link is removed, not its target")
    }

    @Test
    fun aDirectoryReplacedByALink_switchesStagingOff() {
        if (!posix) return
        val staging = AppUploadStaging(dir)
        val name = staging.stage(source(byteArrayOf(1)))
        val elsewhere = Files.createTempDirectory(base, "elsewhere")
        Files.write(elsewhere.resolve(name), byteArrayOf(7))
        Files.move(dir.toPath(), base.resolve("moved"))
        Files.createSymbolicLink(dir.toPath(), elsewhere)

        assertNull(staging.open(name))
        assertFails { staging.stage(source(byteArrayOf(2))) }
        assertEquals(listOf(name), elsewhere.toFile().list().orEmpty().toList(), "nothing was written or swept through the link")
    }

    /** ⚠ Two processes share the path: the one that did not remake it must not refuse until restarted. */
    @Test
    fun aDirectoryRemovedAndMadeAgain_isTakenUpAgain_andPrivate() {
        val proxys = AppUploadStaging(dir)
        proxys.stage(source(byteArrayOf(1)))
        dir.deleteRecursively()
        dir.mkdirs()
        if (posix) Files.setPosixFilePermissions(dir.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"))

        val name = AppUploadStaging(dir).stage(source(byteArrayOf(4, 5)))

        assertTrue(byteArrayOf(4, 5).contentEquals(proxys.read(name)))
        if (posix) {
            assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.toPath())))
        }
    }

    /** A package (`.key`, `.pages`) is a directory: refused here, not staged as an empty one. */
    @Test
    fun aDirectory_isNotStaged() {
        val staging = AppUploadStaging(dir)

        assertFails { staging.stage(Files.createTempDirectory(base, "Deck.key")) }
        assertEquals(emptyList(), dir.list().orEmpty().toList())
    }

    @Test
    fun aFileOverTheLimit_isNotStaged() {
        val staging = AppUploadStaging(dir)

        assertFails { staging.stage(source(ByteArray(11)), maxBytes = 10) }
        assertEquals(emptyList(), dir.list().orEmpty().toList())
    }

    @Test
    fun aSourceThatCannotBeRead_leavesNothingStaged() {
        val staging = AppUploadStaging(dir)

        assertFails { staging.stage(base.resolve("no-such-file")) }
        assertEquals(emptyList(), dir.list().orEmpty().toList())
    }

    /** ⚠ By when the entry arrived: the staged copy of an old document is not old. */
    @Test
    fun whatACrashLeft_isSweptAfterADay_andNothingYounger() {
        val arrivals = mutableMapOf<String, Long>()
        val staging = AppUploadStaging(dir, arrivedAt = { arrivals[it.fileName.toString()] })
        val old = staging.stage(source(byteArrayOf(1)))
        val young = staging.stage(source(byteArrayOf(2)))
        // The real time: opening sweeps again when the last sweep is an hour old by the clock.
        val now = System.currentTimeMillis()
        arrivals[old] = now - AppUploadStaging.MAX_AGE_MILLIS - 1
        arrivals[young] = now - AppUploadStaging.MAX_AGE_MILLIS + 1

        staging.sweep(now)

        assertNull(staging.open(old))
        assertNotNull(staging.open(young)).close()
    }

    /** ⚠ The proxy stays up for days: a copy whose app crashed before naming it is found on a later open. */
    @Test
    fun anOpenLongAfterTheLastSweep_sweeps_butNeverTheEntryAskedFor() {
        val arrivals = mutableMapOf<String, Long>()
        val staging = AppUploadStaging(dir, arrivedAt = { arrivals[it.fileName.toString()] })
        val orphan = staging.stage(source(byteArrayOf(1)))
        val asked = staging.stage(source(byteArrayOf(2)))
        // The last sweep was two hours ago and found both young; both are a day old by now.
        arrivals[orphan] = System.currentTimeMillis()
        arrivals[asked] = System.currentTimeMillis()
        staging.sweep(System.currentTimeMillis() - 2 * AppUploadStaging.SWEEP_INTERVAL_MILLIS)
        arrivals[orphan] = 0L
        arrivals[asked] = 0L

        assertNotNull(staging.open(asked)).close()

        assertEquals(listOf(asked), dir.list().orEmpty().toList())
    }

    @Test
    fun withNoDirectory_nothingIsStagedOrOpened() {
        val staging = AppUploadStaging(null)

        assertFails { staging.stage(source(byteArrayOf(1))) }
        assertNull(staging.open("00000000-0000-0000-0000-000000000000"))
    }
}
