package app.tenshu.linux

import org.junit.Assume.assumeTrue
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Far longer than a probe JVM takes to start: reached only by a hang. */
private const val PROBE_HANG_GUARD_SECONDS = 60L

/**
 * The kernel's real answers, over real AF_UNIX sockets and a real `/proc`, on a Linux host. Skipped
 * elsewhere: there is nothing to ask.
 *
 * ⚠ On Linux availability is asserted **hard**. A binding that silently failed to resolve would make
 * every peer unattested, and a strict Control would refuse every app with no visible cause.
 *
 * The peers are separate JVMs ([PeerProbe]). No packaged app exists to connect from
 * `/opt/tenshu/<app>/bin`, so a peer that must look installed connects first and then `exec`s a
 * fixture launcher (a copy of `cat`), which keeps its pid and its socket.
 *
 * ⚠⚠ That harness is itself the gate's known limit, stated in [LinuxPeerDecision]: the kernel's
 * credentials follow a process through `exec`, so the gate attests what the connecting process has
 * *become*. [aPeerThatExecsTheInstalledLauncherAfterConnectingIsAttested] is both the positive path
 * and the record of that residual.
 */
class LinuxPeerSocketTest {

    private val linux = System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true)
    private val fixture: InstallFixture? = if (linux) InstallFixture() else null
    private val started = mutableListOf<Process>()
    private val anyApp = PeerInstallPolicy { true }

    /** Skips the test, by name, off Linux. */
    private fun linuxOnly() = assumeTrue("needs Linux: SO_PEERCRED, SO_PEERPIDFD and a real /proc", linux)

    @AfterTest
    fun cleanUp() {
        started.forEach { it.destroyForcibly().waitFor() }
        fixture?.close()
    }

    /** Whether this kernel has `SO_PEERPIDFD` (Linux 6.5 and later). */
    private val kernelHasPeerPidfd: Boolean by lazy {
        val (major, minor) = System.getProperty("os.version").orEmpty().split('.', '-').mapNotNull { it.toIntOrNull() } + listOf(0, 0)
        major > 6 || (major == 6 && minor >= 5)
    }

    /**
     * From 6.5 on the pin must be the pidfd. An older version string does not rule one out (a vendor
     * kernel may carry `SO_PEERPIDFD`), so there either kind is right.
     */
    private fun assertExpectedPin(kind: LinuxPeerPin.Kind) {
        if (kernelHasPeerPidfd) assertEquals(LinuxPeerPin.Kind.PIDFD, kind)
    }

    /** One line from [process], or `null` when none came: a stuck probe fails its test, it does not hang the suite. */
    private fun lineFrom(process: Process): String? =
        runCatching { CompletableFuture.supplyAsync { process.inputReader().readLine() }.get(PROBE_HANG_GUARD_SECONDS, TimeUnit.SECONDS) }
            .getOrNull()

    /** The fixture's launcher as a real executable: `cat`, which echoes stdin so a test can tell it is running. */
    private fun InstallFixture.installRealLauncher() {
        Files.delete(launcher)
        Files.copy(Path.of("/bin/cat").toRealPath(), launcher)
        chmod(launcher, "rwxr-xr-x")
        Files.delete(procEntry.resolve("exe"))
    }

    /** Everything real: the kernel's lookups, the real `/proc`, and the fixture's install tree. */
    private fun InstallFixture.realAttestation() = LinuxPeerAttestation(LinuxPeerSocket, LinuxProc(), layout())

    private fun startProbe(vararg arguments: String): Process =
        startProbeOrNull(emptyList(), *arguments) ?: error("the probe did not come up")

    /** Starts the probe behind [prefix] (a wrapper command); `null` when it never reported ready. */
    private fun startProbeOrNull(prefix: List<String>, vararg arguments: String): Process? {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val command = prefix + listOf(
            java, "--enable-native-access=ALL-UNNAMED",
            "-cp", System.getProperty("java.class.path"),
            "app.tenshu.linux.PeerProbe",
        ) + arguments
        val builder = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD)
        // The probe's environment is the test's subject, so it starts from nothing.
        builder.environment().clear()
        val process = runCatching { builder.start() }.getOrNull() ?: return null
        started += process
        return process.takeIf { lineFrom(it) == "ready" }
    }

    /** Returns once [process] has become the launcher: `cat` echoes the line, the probe JVM never reads stdin. */
    private fun awaitLauncher(process: Process) {
        process.outputWriter().apply { write("launched\n"); flush() }
        assertEquals("launched", lineFrom(process), "the probe did not exec the launcher")
    }

    private fun withServer(block: (ServerSocketChannel, String) -> Unit) {
        val path = fixture!!.base.resolve("peer.sock")
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
            server.bind(UnixDomainSocketAddress.of(path))
            block(server, path.toString())
        }
    }

    @Test
    fun availableExactlyOnLinux() {
        assertEquals(linux, LinuxPeerSocket.isAvailable())
    }

    @Test
    fun theCredentialsOfAConnectedSocketNameThePeerProcess_onBothEnds() {
        linuxOnly()
        val ownUid = Files.getAttribute(Path.of("/proc/self"), "unix:uid") as Int
        assertEquals(ownUid, LinuxPeerSocket.ownUid())
        withServer { server, path ->
            SocketChannel.open(StandardProtocolFamily.UNIX).use { client ->
                client.connect(UnixDomainSocketAddress.of(path))
                server.accept().use { accepted ->
                    for (end in listOf(accepted, client)) {
                        val read = assertIs<LinuxPeerLookup.Credentials.Read>(LinuxPeerSocket.credentials(end)).credentials
                        assertEquals(ProcessHandle.current().pid().toInt(), read.pid, "both ends of this socket are this JVM")
                        assertEquals(ownUid, read.uid)
                    }
                }
            }
        }
    }

    @Test
    fun theCredentialsNameAnotherProcessWhenAnotherProcessConnected() {
        linuxOnly()
        withServer { server, path ->
            val peer = startProbe("connect", path)
            server.accept().use { accepted ->
                val read = assertIs<LinuxPeerLookup.Credentials.Read>(LinuxPeerSocket.credentials(accepted)).credentials
                assertEquals(peer.pid().toInt(), read.pid)
            }
        }
    }

    @Test
    fun aSocketThatWasNeverConnectedIsNotAttested() {
        linuxOnly()
        SocketChannel.open(StandardProtocolFamily.UNIX).use { unconnected ->
            assertIs<LinuxPeerIdentity.Unattested>(fixture!!.realAttestation().attest(unconnected, anyApp))
        }
    }

    /** ⚠⚠ A process that is not dumpable cannot be read by the gate on the other end. Ours must be. */
    @Test
    fun thisProcessIsDumpable() {
        linuxOnly()
        assertEquals(true, LinuxPeerSocket.isDumpable())
    }

    @Test
    fun thePinHoldsWhileThePeerLives_andNoLongerOnceItHasExited() {
        linuxOnly()
        withServer { server, path ->
            val peer = startProbe("connect", path)
            server.accept().use { accepted ->
                when (val taken = LinuxPeerSocket.pin(accepted)) {
                    is LinuxPeerLookup.Pin.Held -> taken.pin.use { pin ->
                        assertTrue(kernelHasPeerPidfd, "a pidfd on a kernel that should not have SO_PEERPIDFD")
                        assertEquals(LinuxPeerPin.Kind.PIDFD, pin.kind)
                        assertTrue(pin.stillHolds(), "the peer is running")
                        peer.destroyForcibly().waitFor()
                        assertEquals(false, pin.stillHolds(), "the peer has exited and been reaped")
                    }
                    LinuxPeerLookup.Pin.Unsupported ->
                        assertEquals(false, kernelHasPeerPidfd, "Linux ${System.getProperty("os.version")} must support SO_PEERPIDFD")
                    is LinuxPeerLookup.Pin.Unavailable -> error("the pin failed: ${taken.reason}")
                }
            }
        }
    }

    /**
     * The whole path on real parts: `SO_PEERCRED`, the pin, the real `/proc` entry, a launcher on disk.
     *
     * ⚠⚠ The process that called `connect()` was a JVM somewhere else. It is attested because of what
     * it turned into afterwards, which is the residual `LinuxPeerDecision` documents.
     */
    @Test
    fun aPeerThatExecsTheInstalledLauncherAfterConnectingIsAttested() {
        linuxOnly()
        val f = fixture!!
        f.installRealLauncher()
        withServer { server, path ->
            val peer = startProbe("connect", path, f.launcher.toString(), "HOME=/nonexistent")
            awaitLauncher(peer)
            server.accept().use { accepted ->
                val attested = assertIs<LinuxPeerIdentity.Attested>(f.realAttestation().attest(accepted, anyApp))
                assertEquals("drive", attested.app)
                assertEquals(f.launcher.toString(), attested.launcher)
                assertExpectedPin(attested.pin)
            }
        }
    }

    /** The other direction: an app's connected socket names the process that listened. */
    @Test
    fun theProcessThatListenedIsAttestedFromTheClientSide() {
        linuxOnly()
        val f = fixture!!
        f.installRealLauncher()
        val path = f.base.resolve("listener.sock")
        val listener = startProbe("listen", path.toString(), f.launcher.toString())
        awaitLauncher(listener)
        SocketChannel.open(StandardProtocolFamily.UNIX).use { client ->
            client.connect(UnixDomainSocketAddress.of(path))
            val read = assertIs<LinuxPeerLookup.Credentials.Read>(LinuxPeerSocket.credentials(client)).credentials
            assertEquals(listener.pid().toInt(), read.pid, "the peer of a client socket is the listener")
            val attested = assertIs<LinuxPeerIdentity.Attested>(f.realAttestation().attest(client, anyApp))
            assertEquals("drive", attested.app)
        }
    }

    @Test
    fun aPeerStartedWithAnInjectionVariableIsRefused_fromItsRealEnvironment() {
        linuxOnly()
        val f = fixture!!
        f.installRealLauncher()
        withServer { server, path ->
            val peer = startProbe("connect", path, f.launcher.toString(), "HOME=/nonexistent", "GTK_PATH=/nonexistent")
            awaitLauncher(peer)
            server.accept().use { accepted ->
                val reason = assertIs<LinuxPeerIdentity.Unattested>(f.realAttestation().attest(accepted, anyApp)).reason
                assertTrue("GTK_PATH" in reason, reason)
            }
        }
    }

    /**
     * ⚠⚠ The installed launcher itself, the very inode, run in a mount namespace of the peer's own. What
     * it would load from "its" directory there is the peer's choice, so it is refused.
     *
     * `unshare` execs the probe in a new mount namespace: as root directly, otherwise through a user
     * namespace, which the host may forbid. Skipped, by name, where neither works.
     */
    @Test
    fun aPeerRunningTheInstalledLauncherInItsOwnMountNamespaceIsRefused() {
        linuxOnly()
        val f = fixture!!
        f.installRealLauncher()
        val unshare = if (LinuxPeerSocket.ownUid() == 0) listOf("unshare", "-m") else listOf("unshare", "-U", "-r", "-m")
        withServer { server, path ->
            val peer = startProbeOrNull(unshare, "connect", path, f.launcher.toString())
            assumeTrue("needs a new mount namespace: root, or unprivileged user namespaces", peer != null)
            awaitLauncher(peer!!)
            server.accept().use { accepted ->
                val reason = assertIs<LinuxPeerIdentity.Unattested>(f.realAttestation().attest(accepted, anyApp)).reason
                assertTrue("another mount namespace" in reason, reason)
            }
        }
    }

    /** Any process of the same user that is not our launcher: here, a JVM. */
    @Test
    fun aPeerRunningAnyOtherBinaryIsRefused() {
        linuxOnly()
        val f = fixture!!
        withServer { server, path ->
            startProbe("connect", path)
            server.accept().use { accepted ->
                val reason = assertIs<LinuxPeerIdentity.Unattested>(f.realAttestation().attest(accepted, anyApp)).reason
                assertTrue("is not under ${f.installRoot}" in reason, reason)
            }
        }
    }

    /** With the production defaults nothing in a test run is installed under a root-owned /opt/tenshu. */
    @Test
    fun withTheProductionDefaultsThisTestsOwnPeersAreRefused() {
        linuxOnly()
        val f = fixture!!
        f.installRealLauncher()
        withServer { server, path ->
            val peer = startProbe("connect", path, f.launcher.toString())
            awaitLauncher(peer)
            server.accept().use { accepted ->
                val reason = assertIs<LinuxPeerIdentity.Unattested>(LinuxPeerAttestation().attest(accepted, anyApp)).reason
                assertTrue("is not under /opt/tenshu" in reason, reason)
            }
        }
    }

    @Test
    fun aPeerThatHasExitedIsRefused() {
        linuxOnly()
        val f = fixture!!
        f.installRealLauncher()
        withServer { server, path ->
            val peer = startProbe("connect", path, f.launcher.toString())
            awaitLauncher(peer)
            server.accept().use { accepted ->
                assertIs<LinuxPeerIdentity.Attested>(f.realAttestation().attest(accepted, anyApp))
                peer.destroyForcibly().waitFor()
                assertIs<LinuxPeerIdentity.Unattested>(f.realAttestation().attest(accepted, anyApp))
            }
        }
    }
}
