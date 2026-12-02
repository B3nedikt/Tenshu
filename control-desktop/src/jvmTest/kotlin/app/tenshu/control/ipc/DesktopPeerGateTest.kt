package app.tenshu.control.ipc

import org.junit.Assume.assumeTrue
import org.tenshu.core.common.transport.PeerCredentialPolicy
import org.tenshu.core.common.transport.admit
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Which verifier each OS gets. The selection used to be a two-way branch on "is this Windows", which
 * sent Linux to the macOS verifier.
 */
class DesktopPeerGateTest {

    @Test
    fun theHostIsReadFromTheOsName() {
        assertEquals(DesktopHost.MACOS, DesktopHost.of("Mac OS X"))
        assertEquals(DesktopHost.WINDOWS, DesktopHost.of("Windows 11"))
        assertEquals(DesktopHost.LINUX, DesktopHost.of("Linux"))
        assertEquals(DesktopHost.OTHER, DesktopHost.of("FreeBSD"))
        assertEquals(DesktopHost.OTHER, DesktopHost.of(""))
    }

    @Test
    fun eachOsGetsItsOwnVerifier_onBothSockets() {
        val mac = desktopPeerVerifiers(DesktopHost.MACOS) {}
        assertIs<AttestedPeerCredentialVerifier>(mac.ipc)
        assertIs<AttestedPeerCredentialVerifier>(mac.bridge)

        val windows = desktopPeerVerifiers(DesktopHost.WINDOWS) {}
        assertIs<WindowsPeerCredentialVerifier>(windows.ipc)
        assertIs<WindowsPeerCredentialVerifier>(windows.bridge)

        val linux = desktopPeerVerifiers(DesktopHost.LINUX) {}
        assertIs<LinuxPeerCredentialVerifier>(linux.ipc)
        assertIs<LinuxPeerCredentialVerifier>(linux.bridge)
    }

    /** No OS falls into another's branch: one the gate does not know attests nobody, and says why. */
    @Test
    fun anUnknownOsAttestsNobody() {
        val lines = mutableListOf<String>()
        val other = desktopPeerVerifiers(DesktopHost.OTHER) { lines += it }
        SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
            for (verifier in listOf(other.ipc, other.bridge)) {
                val credential = verifier.verify(channel)
                assertFalse(credential.verified)
                assertNull(credential.appId)
                assertTrue("no peer verifier exists" in credential.reason)
            }
        }
        assertEquals(1, lines.size, "ipc.sock logs each decision, the bridge is quiet")
    }

    /**
     * A developer-mode `run` on Linux, end to end through the chokepoint: the peer is this JVM, which is
     * installed nowhere under `/opt/tenshu`, so it is unattested. Developer mode admits it with a
     * warning and no identity, exactly as before Linux had a verifier; a packaged Control refuses it.
     */
    @Test
    fun onLinuxADevRunStillAdmitsAnUninstalledPeer_andAPackagedControlRefusesIt() {
        assumeTrue("needs Linux: SO_PEERCRED and a real /proc", DesktopHost.current == DesktopHost.LINUX)
        val strict = PeerCredentialPolicy(strict = true)
        val directory = Files.createTempDirectory("gate")
        try {
            val address = UnixDomainSocketAddress.of(directory.resolve("ipc.sock"))
            ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
                server.bind(address)
                for (developerMode in listOf(true, false)) {
                    val lines = mutableListOf<String>()
                    val verifier = desktopPeerVerifiers(DesktopHost.LINUX) { lines += it }.ipc
                    SocketChannel.open(StandardProtocolFamily.UNIX).use { client ->
                        client.connect(address)
                        val accepted = server.accept()
                        val credential = verifier.admit(accepted, strict, developerMode = developerMode) { lines += it }
                        if (developerMode) {
                            assertFalse(credential!!.verified)
                            assertNull(credential.appId, "an unattested peer gets no identity, never a fallback one")
                            assertTrue(lines.any { "admitted under developer mode" in it }, lines.toString())
                            assertTrue(accepted.isOpen)
                        } else {
                            assertNull(credential)
                            assertFalse(accepted.isOpen, "a refused peer's channel is closed")
                        }
                        assertTrue(lines.any { "peer unattested" in it && "is not under /opt/tenshu" in it }, lines.toString())
                        accepted.close()
                    }
                }
            }
        } finally {
            // One socket file and no link: deleted by name, never through a recursive delete.
            Files.deleteIfExists(directory.resolve("ipc.sock"))
            Files.deleteIfExists(directory)
        }
    }

    /**
     * ⚠⚠ What is wired, not only what the policies are: with the two swapped, `ipc.sock` would admit
     * Control as if it were an app, and every type in the selection would still be right.
     */
    @Test
    fun onLinuxEachSocketGetsItsOwnPolicy_notTheOthers() {
        val linux = desktopPeerVerifiers(DesktopHost.LINUX) {}
        val ipc = assertIs<LinuxPeerCredentialVerifier>(linux.ipc).policy
        val bridge = assertIs<LinuxPeerCredentialVerifier>(linux.bridge).policy
        assertTrue(ipc.admits("drive"))
        assertFalse(ipc.admits("control"), "ipc.sock is wired with the bridge's policy")
        assertTrue(bridge.admits("drive"))
        assertTrue(bridge.admits("control"), "bridge.sock is wired with ipc.sock's policy")
    }

    /** ⚠⚠ The plaintext file methods have no caller on Linux, and its gate is the weakest: they are not served there. */
    @Test
    fun theBridgesFileMethodsAreNotServedOnLinux() {
        assertFalse(bridgeServesFileMethods(DesktopHost.LINUX))
        assertTrue(bridgeServesFileMethods(DesktopHost.MACOS))
        assertTrue(bridgeServesFileMethods(DesktopHost.WINDOWS))
    }

    @Test
    fun theLinuxPolicyAdmitsOurInstallDirectories_andControlOnTheBridgeOnly() {
        val ipc = FirstPartyInstallPolicy()
        assertTrue(ipc.admits("drive"))
        assertFalse(ipc.admits("control"), "Control is not an app and must not register as one")
        assertFalse(ipc.admits("somebody-else"))
        assertFalse(ipc.admits(""))

        val bridge = FirstPartyInstallPolicy(knownDirectories = app.tenshu.control.data.FirstPartyDesktopPeers.LINUX_BRIDGE_DIRS)
        assertTrue(bridge.admits("drive"))
        assertTrue(bridge.admits("control"))
        assertFalse(bridge.admits("somebody-else"))
    }
}
