package app.tenshu.linux

import org.junit.Assume.assumeTrue
import java.net.StandardProtocolFamily
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The attestation's order of operations, with the kernel's answers scripted and `/proc` and the
 * install root as fixture trees. What the kernel really answers is `LinuxPeerSocketTest`'s subject.
 */
class LinuxPeerAttestationTest {

    private val fixture: InstallFixture? = if (InstallFixture.supported) InstallFixture() else null
    private val channel: SocketChannel = SocketChannel.open(StandardProtocolFamily.UNIX)
    private val anyApp = PeerInstallPolicy { true }

    /** Skips the test, by name, on a host without POSIX owners and modes (Windows). */
    private fun posixFixture(): InstallFixture {
        assumeTrue("needs POSIX owners and modes", fixture != null)
        return fixture!!
    }

    @AfterTest
    fun cleanUp() {
        channel.close()
        fixture?.close()
    }

    /** A pin that records when it was asked, relative to the `/proc` reads. */
    private class ScriptedPin(private val holds: Boolean, private val events: MutableList<String>) : LinuxPeerPin {
        var closed = false
        override val kind = LinuxPeerPin.Kind.PIDFD
        override fun stillHolds(): Boolean {
            events += "pin.stillHolds"
            return holds
        }
        override fun close() {
            closed = true
        }
    }

    private class ScriptedLookup(
        private val ownUid: Int?,
        private val credentials: LinuxPeerLookup.Credentials,
        private val pin: LinuxPeerLookup.Pin,
    ) : LinuxPeerLookup {
        var pinsTaken = 0
        override fun ownUid(): Int? = ownUid
        override fun credentials(channel: SocketChannel) = credentials
        override fun pin(channel: SocketChannel): LinuxPeerLookup.Pin {
            pinsTaken++
            return pin
        }
    }

    /** Wraps a [LinuxProcEntries] to record each read by pid number. */
    private class RecordingProc(private val inner: LinuxProcEntries, private val events: MutableList<String>) : LinuxProcEntries {
        override fun exe(pid: Int) = inner.exe(pid).also { events += "proc.exe" }
        // Asked for when the install layout is about to compare the running image with the file on disk.
        override fun runningImage(pid: Int) = inner.runningImage(pid).also { events += "proc.image" }
        override fun mountNamespace(pid: Int) = inner.mountNamespace(pid).also { events += "proc.ns" }
        override fun ownMountNamespace() = inner.ownMountNamespace()
        override fun rootDirectory(pid: Int) = inner.rootDirectory(pid).also { events += "proc.root" }
        override fun environment(pid: Int) = inner.environment(pid).also { events += "proc.environ" }
        override fun tracerPid(pid: Int) = inner.tracerPid(pid).also { events += "proc.status" }
        override fun startOf(pid: Int) = inner.startOf(pid).also { events += "proc.stat" }
    }

    private fun InstallFixture.read(uid: Int = 1000) =
        LinuxPeerLookup.Credentials.Read(LinuxPeerCredentials(pid = pid, uid = uid, gid = 1000))

    private fun InstallFixture.attest(
        lookup: LinuxPeerLookup,
        proc: LinuxProcEntries = proc(),
        policy: PeerInstallPolicy = anyApp,
    ): LinuxPeerIdentity = LinuxPeerAttestation(lookup, proc, layout()).attest(channel, policy)

    private fun refusal(identity: LinuxPeerIdentity): String = assertIs<LinuxPeerIdentity.Unattested>(identity).reason

    @Test
    fun aPinnedPeerRunningTheInstalledLauncherIsAttested() {
        val f = posixFixture()
        val pin = ScriptedPin(holds = true, events = mutableListOf())
        val attested = assertIs<LinuxPeerIdentity.Attested>(
            f.attest(ScriptedLookup(1000, f.read(), LinuxPeerLookup.Pin.Held(pin))),
        )
        assertEquals("drive", attested.app)
        assertEquals(f.launcher.toString(), attested.launcher)
        assertEquals(LinuxPeerPin.Kind.PIDFD, attested.pin)
        assertTrue(pin.closed, "the pidfd must not outlive the check")
    }

    /**
     * ⚠⚠ The step the design turns on: the pin is asked only after the last read by pid number,
     * the comparison of the running image included. Asked before them it would say the process was
     * there *then*, and nothing about what was read after.
     */
    @Test
    fun thePinIsConfirmedAfterEveryProcRead() {
        val f = posixFixture()
        val events = mutableListOf<String>()
        val lookup = ScriptedLookup(1000, f.read(), LinuxPeerLookup.Pin.Held(ScriptedPin(true, events)))
        assertIs<LinuxPeerIdentity.Attested>(f.attest(lookup, proc = RecordingProc(f.proc(), events)))
        assertEquals(
            listOf("proc.exe", "proc.image", "proc.ns", "proc.root", "proc.environ", "proc.status", "pin.stillHolds"),
            events,
        )
    }

    @Test
    fun aPeerThatDiesDuringTheReadsIsRefused_thoughEveryReadWasGood() {
        val f = posixFixture()
        val pin = ScriptedPin(holds = false, events = mutableListOf())
        val reason = refusal(f.attest(ScriptedLookup(1000, f.read(), LinuxPeerLookup.Pin.Held(pin))))
        assertTrue("exited while it was being verified" in reason, reason)
        assertTrue(pin.closed)
    }

    @Test
    fun aPeerOfAnotherUserIsRefused_beforeAnythingOfItsIsRead() {
        val f = posixFixture()
        val events = mutableListOf<String>()
        val lookup = ScriptedLookup(1000, f.read(uid = 1001), LinuxPeerLookup.Pin.Held(ScriptedPin(true, events)))
        val reason = refusal(f.attest(lookup, proc = RecordingProc(f.proc(), events)))
        assertTrue("runs as uid 1001, not as this user (uid 1000)" in reason, reason)
        assertEquals(emptyList(), events)
        assertEquals(0, lookup.pinsTaken)
    }

    /** What the kernel reports for a peer in a pid namespace this process cannot see into. */
    @Test
    fun aPeerWithNoVisiblePidIsRefused() {
        val f = posixFixture()
        for (pid in listOf(0, -1)) {
            val credentials = LinuxPeerLookup.Credentials.Read(LinuxPeerCredentials(pid, 1000, 1000))
            val lookup = ScriptedLookup(1000, credentials, LinuxPeerLookup.Pin.Unsupported)
            assertTrue("another pid namespace" in refusal(f.attest(lookup)))
        }
    }

    @Test
    fun unavailableCredentialsOrPinOrOwnUidRefuse_withTheirReason() {
        val f = posixFixture()
        val held = LinuxPeerLookup.Pin.Held(ScriptedPin(true, mutableListOf()))
        assertEquals(
            "no FFM here",
            refusal(f.attest(ScriptedLookup(1000, LinuxPeerLookup.Credentials.Unavailable("no FFM here"), held))),
        )
        assertEquals(
            "the peer process has exited",
            refusal(f.attest(ScriptedLookup(1000, f.read(), LinuxPeerLookup.Pin.Unavailable("the peer process has exited")))),
        )
        assertTrue("own uid" in refusal(f.attest(ScriptedLookup(null, f.read(), held))))
    }

    @Test
    fun eachBadReadRefuses_throughTheRealReaders() {
        val f = posixFixture()
        fun attest() = f.attest(ScriptedLookup(1000, f.read(), LinuxPeerLookup.Pin.Held(ScriptedPin(true, mutableListOf()))))

        f.environ("HOME=/home/u", "JAVA_TOOL_OPTIONS=-javaagent:/tmp/a.jar")
        assertTrue("JAVA_TOOL_OPTIONS" in refusal(attest()))
        f.environ("HOME=/home/u")
        assertIs<LinuxPeerIdentity.Attested>(attest())

        f.status(tracerPid = 99)
        assertTrue("traced by pid 99" in refusal(attest()))
        f.status(tracerPid = 0)

        f.chmod(f.binDir, "rwxrwxrwx")
        assertTrue("writable by group or others" in refusal(attest()))
        f.chmod(f.binDir, "rwxr-xr-x")
        assertIs<LinuxPeerIdentity.Attested>(attest())

        f.mountNamespace(of = f.pid.toString(), name = "mnt:[4026532999]")
        assertTrue("another mount namespace" in refusal(attest()))
        f.mountNamespace(of = f.pid.toString(), name = null)
        assertTrue("mount namespace could not be read" in refusal(attest()))
        f.mountNamespace(of = f.pid.toString(), name = InstallFixture.MOUNT_NAMESPACE)

        f.rootDirectory = "/home/u/jail"
        assertTrue("another root directory" in refusal(attest()))
        f.rootDirectory = null
        assertTrue("root directory could not be read" in refusal(attest()))
        f.rootDirectory = "/"
        assertIs<LinuxPeerIdentity.Attested>(attest())
    }

    @Test
    fun thePolicyDecidesWhichInstalledAppThisSocketServes() {
        val f = posixFixture()
        val lookup = ScriptedLookup(1000, f.read(), LinuxPeerLookup.Pin.Held(ScriptedPin(true, mutableListOf())))
        assertTrue("'drive' is not admitted" in refusal(f.attest(lookup, policy = { it == "control" })))
    }

    /** A reader that throws must not take down the accept loop. */
    @Test
    fun aThrowingReaderIsARefusal_neverAnException() {
        val f = posixFixture()
        val throwing = object : LinuxProcEntries by f.proc() {
            override fun exe(pid: Int): Path? = throw IllegalStateException("boom")
        }
        val lookup = ScriptedLookup(1000, f.read(), LinuxPeerLookup.Pin.Held(ScriptedPin(true, mutableListOf())))
        assertTrue("attestation failed: IllegalStateException" in refusal(f.attest(lookup, proc = throwing)))
    }

    // ── A kernel without SO_PEERPIDFD (before 6.5): the start-time pin ──────────────────────────────

    @Test
    fun withoutAPidfd_thePeerIsPinnedByItsStartTime_andSaysSo() {
        val f = posixFixture()
        val events = mutableListOf<String>()
        val lookup = ScriptedLookup(1000, f.read(), LinuxPeerLookup.Pin.Unsupported)
        val attested = assertIs<LinuxPeerIdentity.Attested>(f.attest(lookup, proc = RecordingProc(f.proc(), events)))
        assertEquals(LinuxPeerPin.Kind.START_TIME, attested.pin)
        // Start time first, the reads, then the start time again.
        assertEquals(
            listOf("proc.stat", "proc.exe", "proc.image", "proc.ns", "proc.root", "proc.environ", "proc.status", "proc.stat"),
            events,
        )
    }

    /** The pid now belongs to a process that started later: a recycled pid. */
    @Test
    fun withoutAPidfd_aStartTimeThatChangedDuringTheReadsRefuses() {
        val f = posixFixture()
        val recycling = object : LinuxProcEntries by f.proc() {
            override fun tracerPid(pid: Int): Int? {
                f.stat(startTicks = 9_999, state = 'S') // the last read; the pid changes hands here
                return 0
            }
        }
        val reason = refusal(f.attest(ScriptedLookup(1000, f.read(), LinuxPeerLookup.Pin.Unsupported), proc = recycling))
        assertTrue("exited while it was being verified" in reason, reason)
    }

    @Test
    fun withoutAPidfd_aPeerThatBecameAZombieDuringTheReadsRefuses() {
        val f = posixFixture()
        val dying = object : LinuxProcEntries by f.proc() {
            override fun tracerPid(pid: Int): Int? {
                f.stat(startTicks = 5_000, state = 'Z') // same start time, no longer running
                return 0
            }
        }
        assertTrue(
            "exited while it was being verified" in
                refusal(f.attest(ScriptedLookup(1000, f.read(), LinuxPeerLookup.Pin.Unsupported), proc = dying)),
        )
    }

    @Test
    fun withoutAPidfd_aPeerAlreadyGoneOrAlreadyAZombieCannotBePinned() {
        val f = posixFixture()
        f.stat(startTicks = 5_000, state = 'Z')
        assertTrue("has exited" in refusal(f.attest(ScriptedLookup(1000, f.read(), LinuxPeerLookup.Pin.Unsupported))))
        Files.delete(f.procEntry.resolve("stat"))
        assertTrue("has exited" in refusal(f.attest(ScriptedLookup(1000, f.read(), LinuxPeerLookup.Pin.Unsupported))))
    }
}
