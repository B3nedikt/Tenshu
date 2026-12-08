package app.tenshu.linux

import org.junit.Assume.assumeTrue
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `/proc/<pid>` parsing against a fixture tree, including the shapes that must read as "unreadable". */
class LinuxProcTest {

    private val fixture: InstallFixture? = if (InstallFixture.supported) InstallFixture() else null

    /** Skips the test, by name, on a host without POSIX owners and modes (Windows). */
    private fun posixFixture(): InstallFixture {
        assumeTrue("needs POSIX owners and modes", fixture != null)
        return fixture!!
    }

    @AfterTest
    fun cleanUp() {
        fixture?.close()
    }

    @Test
    fun exeIsTheLinksTarget_andTheRunningImageIsTheLinkItself() {
        val f = posixFixture()
        assertEquals(f.launcher, f.proc().exe(f.pid))
        assertEquals(f.procEntry.resolve("exe"), f.proc().runningImage(f.pid))
        assertNull(f.proc().exe(9999), "no such process")
    }

    @Test
    fun theMountNamespaceIsItsLinksText_andUnreadableWhenMissing() {
        val f = posixFixture()
        assertEquals(InstallFixture.MOUNT_NAMESPACE, f.proc().mountNamespace(f.pid))
        assertEquals(InstallFixture.MOUNT_NAMESPACE, f.proc().ownMountNamespace())
        f.mountNamespace(of = f.pid.toString(), name = null)
        assertNull(f.proc().mountNamespace(f.pid))
        assertNull(f.proc().mountNamespace(9999))
    }

    /**
     * The fixture serves the root directory as a value (see [InstallFixture]), so the reader itself
     * is checked where there is no link to read, and on this process's real entry below.
     */
    @Test
    fun aMissingRootLinkIsUnreadable() {
        val f = posixFixture()
        assertNull(LinuxProc(f.procRoot).rootDirectory(f.pid))
    }

    /** ⚠ An environment holds tokens and passwords: only the values the decision needs may leave the reader. */
    @Test
    fun theEnvironmentIsItsNames_andTheValuesOfTheJudgedVariablesOnly() {
        val f = posixFixture()
        f.environ("HOME=/home/u", "LD_PRELOAD=/tmp/evil.so", "EMPTY=", "WITH_EQUALS=a=b=c", "NOVALUE", "GTK_MODULES=gail:atk-bridge", "TOKEN=secret")
        val environment = assertNotNull(f.proc().environment(f.pid))
        assertEquals(setOf("HOME", "LD_PRELOAD", "EMPTY", "WITH_EQUALS", "NOVALUE", "GTK_MODULES", "TOKEN"), environment.names)
        assertEquals(mapOf("GTK_MODULES" to listOf("gail:atk-bridge")), environment.judgedValues)
        assertTrue("secret" !in environment.toString() && "/tmp/evil.so" !in environment.toString())
    }

    /** ⚠ Both, in order: the C library reads the first of two entries of one name. */
    @Test
    fun aJudgedVariableSetTwiceKeepsBothValues() {
        val f = posixFixture()
        f.environ("GTK_MODULES=evil", "HOME=/home/u", "GTK_MODULES=gail", "GTK3_MODULES", "GTK3_MODULES=a=b")
        val environment = assertNotNull(f.proc().environment(f.pid))
        assertEquals(listOf("evil", "gail"), environment.judgedValues["GTK_MODULES"])
        assertEquals(listOf("", "a=b"), environment.judgedValues["GTK3_MODULES"])
    }

    @Test
    fun anEmptyEnvironmentIsEmpty_butAMissingOneIsUnreadable() {
        val f = posixFixture()
        f.environ()
        assertEquals(LinuxEnvironment(emptySet()), f.proc().environment(f.pid))
        Files.delete(f.procEntry.resolve("environ"))
        assertNull(f.proc().environment(f.pid))
    }

    /** The file's size is the peer's choice, and it is read on the accept path. */
    @Test
    fun anEnvironmentTooLargeToCheckIsUnreadable_notTruncated() {
        val f = posixFixture()
        val padding = "P=" + "x".repeat(1 shl 20)
        f.environ("HOME=/home/u", padding, "LD_PRELOAD=/tmp/evil.so")
        assertNull(f.proc().environment(f.pid), "a truncated read would have missed the variable behind the padding")
    }

    @Test
    fun tracerPidIsReadFromStatus() {
        val f = posixFixture()
        assertEquals(0, f.proc().tracerPid(f.pid))
        f.status(tracerPid = 31337)
        assertEquals(31337, f.proc().tracerPid(f.pid))
    }

    @Test
    fun aStatusWithoutATracerLineOrWithoutAFileIsUnreadable_neverZero() {
        val f = posixFixture()
        Files.writeString(f.procEntry.resolve("status"), "Name:\tx\nPid:\t${f.pid}\n")
        assertNull(f.proc().tracerPid(f.pid))
        Files.writeString(f.procEntry.resolve("status"), "TracerPid:\tnot-a-number\n")
        assertNull(f.proc().tracerPid(f.pid))
        Files.delete(f.procEntry.resolve("status"))
        assertNull(f.proc().tracerPid(f.pid))
    }

    @Test
    fun startTimeIsField22_evenWhenTheCommandNameHoldsSpacesAndBrackets() {
        val f = posixFixture()
        f.stat(startTicks = 123_456, state = 'S')
        assertEquals(LinuxProcEntries.ProcessStart(123_456, running = true), f.proc().startOf(f.pid))
        f.stat(startTicks = 777, state = 'R', comm = "evil) R 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 999999 (x")
        assertEquals(LinuxProcEntries.ProcessStart(777, running = true), f.proc().startOf(f.pid))
    }

    @Test
    fun aZombieOrDeadProcessIsNotRunning_andAMalformedStatIsUnreadable() {
        val f = posixFixture()
        f.stat(startTicks = 5, state = 'Z')
        assertEquals(false, f.proc().startOf(f.pid)?.running)
        f.stat(startTicks = 5, state = 'X')
        assertEquals(false, f.proc().startOf(f.pid)?.running)
        Files.writeString(f.procEntry.resolve("stat"), "4242 (short) S 1 2\n")
        assertNull(f.proc().startOf(f.pid))
        Files.delete(f.procEntry.resolve("stat"))
        assertNull(f.proc().startOf(f.pid))
    }

    /** The real thing, where there is one: this JVM's own entry parses, and it is not being traced. */
    @Test
    fun thisProcessesOwnEntryParsesOnLinux() {
        assumeTrue("needs a real /proc (Linux)", System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true))
        val proc = LinuxProc()
        val pid = ProcessHandle.current().pid().toInt()
        assertEquals(true, proc.startOf(pid)?.running)
        assertEquals(true, proc.exe(pid)?.isAbsolute)
        assertEquals(true, proc.environment(pid) != null)
        assertEquals(true, proc.tracerPid(pid) != null)
        assertEquals(true, proc.ownMountNamespace() != null)
        assertEquals(proc.ownMountNamespace(), proc.mountNamespace(pid))
        assertEquals("/", proc.rootDirectory(pid).toString())
    }
}
