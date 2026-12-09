package app.tenshu.ui.ipc

import app.tenshu.linux.LinuxPeerAttestation
import app.tenshu.linux.LinuxPeerIdentity
import app.tenshu.linux.PeerInstallPolicy
import app.tenshu.macos.MacPeerAttestation
import app.tenshu.macos.PeerAttestation
import app.tenshu.macos.PeerTeamPolicy
import app.tenshu.windows.PeerPublisherPolicy
import app.tenshu.windows.WindowsPeerAttestation
import app.tenshu.windows.WindowsPeerDecision
import app.tenshu.windows.WindowsPeerProcess
import org.tenshu.core.common.parser.BinaryParser
import org.tenshu.core.common.transport.PeerCredential
import org.tenshu.core.common.transport.PeerCredentialVerifier
import org.tenshu.core.common.transport.UnixSocketTaskTransport
import java.nio.channels.SocketChannel

/**
 * The client side of the desktop IPC gate (threat model A14; `desktop-ipc-client-identity.md` §11):
 * every desktop app checks that the process serving `ipc.sock` is Tenshu Control, signed by one of
 * our teams, before it sends a byte.
 *
 * Control already checks each client (`AttestedPeerCredentialVerifier`). Without this direction a
 * substituted Control (a replaced `.dmg`, threat model T-MD-01, or any process that bound the socket
 * first) is served by every genuine app on the Mac.
 *
 * The cryptography is [MacPeerAttestation], the same code the server side runs: the peer's audit
 * token, then `SecCodeCheckValidity` against `anchor apple generic` + our team + this identifier, or
 * the Mac App Store route for a store copy. On a connected client socket, `LOCAL_PEERTOKEN` names the
 * process that listened, which is Control's own launcher.
 *
 * Windows and Linux have no code signature to ask the OS about, so each has its own arm
 * ([windowsVerifier], [linuxVerifier]): the listener's MSIX package identity, and the root-owned
 * directory its binary is installed in.
 */
object ControlServerCheck {

    /** Control's bundle identifier on macOS (C4): the identifier its code signature carries. */
    const val CONTROL_IDENTIFIER = "app.tenshu.control.ios"

    /** The policy: only [CONTROL_IDENTIFIER] is vouched for, and only by [teams]. */
    fun policy(teams: Set<String>): PeerTeamPolicy =
        PeerTeamPolicy { identifier -> if (identifier == CONTROL_IDENTIFIER) teams else emptySet() }

    /**
     * Control's MSIX package name on Windows (`desktop-windows-port.md` §3.2, D1).
     *
     * ⚠⚠ Spelled twice on purpose — here and in `FirstPartyDesktopPeers.WINDOWS_CONTROL_PACKAGES`
     * (`:control-shared-logic`, which this module cannot depend on) — Partner Center's reserved
     * Package/Identity/Name. They must move together; a mismatch fails closed.
     */
    const val WINDOWS_CONTROL_PACKAGE = "62647B3nedikt.TenshuControl"

    /** On Windows: only [WINDOWS_CONTROL_PACKAGE] is vouched for, and only by [publishers]. */
    fun windowsPolicy(publishers: Set<String>): PeerPublisherPolicy =
        PeerPublisherPolicy { name -> if (name == WINDOWS_CONTROL_PACKAGE) publishers else emptySet() }

    /**
     * The directory Control is installed in on Linux, under `/opt/tenshu` (`desktop-linux-port.md` §3.1, D4).
     *
     * ⚠⚠ Spelled twice on purpose, here and in `FirstPartyDesktopPeers.LINUX_CONTROL_DIRS`
     * (`:control-shared-logic`, which this module cannot depend on). They must move together; a
     * mismatch fails closed. `ControlServerCheckTest` reads the other file.
     */
    const val LINUX_CONTROL_DIRECTORY = "control"

    /** On Linux: only the app installed in [LINUX_CONTROL_DIRECTORY] may serve `ipc.sock`. */
    val linuxPolicy: PeerInstallPolicy = PeerInstallPolicy { app -> app == LINUX_CONTROL_DIRECTORY }

    /**
     * The verifier for [UnixSocketTaskTransport]'s `serverVerifier`.
     *
     * ⚠⚠ Windows checks the server's **package identity**, as Control checks its clients': on a connected
     * AF_UNIX socket `SIO_AF_UNIX_GETPEERPID` names the process that listened, which for an MSIX Control is
     * the packaged JVM. Without this arm every packaged Windows app refused every Control (measured
     * 2026-11-10: a side-loaded Drive never sent a byte to a side-loaded Control).
     */
    fun verifier(teams: Set<String> = ClientPeerTrust.FIRST_PARTY_TEAM_IDS): PeerCredentialVerifier =
        verifierFor(System.getProperty("os.name").orEmpty(), teams)

    /**
     * ⚠⚠ One branch per OS, and none for an OS without a check. Each platform identifies the server
     * differently, and a two-way branch would send Linux to the macOS check, which can attest
     * nothing there: every packaged Linux app would refuse the genuine Control.
     */
    internal fun verifierFor(osName: String, teams: Set<String>): PeerCredentialVerifier = when {
        osName.startsWith("Mac", ignoreCase = true) -> macVerifier(teams)
        osName.startsWith("Windows", ignoreCase = true) -> windowsVerifier(ClientPeerTrust.FIRST_PARTY_WINDOWS_PUBLISHER_IDS)
        osName.startsWith("Linux", ignoreCase = true) -> linuxVerifier()
        else -> UncheckableServer(osName)
    }

    /** The macOS server check; [teams] is the compiled-in anchor in production. */
    fun macVerifier(teams: Set<String>): PeerCredentialVerifier {
        val policy = policy(teams)
        return MacServerVerifier { channel ->
            when (val outcome = MacPeerAttestation.attest(channel, policy)) {
                is PeerAttestation.Attested -> PeerCredential(
                    verified = true,
                    appId = outcome.identifier,
                    reason = "server attested as ${outcome.identifier} (team ${outcome.teamId})",
                )
                is PeerAttestation.Unattested -> PeerCredential(
                    verified = false,
                    appId = null,
                    reason = "the server is not Tenshu Control: ${outcome.reason}",
                )
            }
        }
    }

    /**
     * The Linux server check: the process that listened on `ipc.sock` must be running the launcher in
     * the root-owned `/opt/tenshu/control/bin` (`SO_PEERCRED` on a connected socket names the
     * listener). The same [LinuxPeerAttestation] Control runs on its clients, with the same limits.
     */
    fun linuxVerifier(attestation: LinuxPeerAttestation = LinuxPeerAttestation()): PeerCredentialVerifier =
        LinuxServerVerifier(attestation)

    /** The macOS check under a name of its own, so the per-OS selection can be told apart in a test. */
    internal class MacServerVerifier(private val check: PeerCredentialVerifier) : PeerCredentialVerifier by check

    /** The Windows check under a name of its own, for the same reason. */
    internal class WindowsServerVerifier(private val check: PeerCredentialVerifier) : PeerCredentialVerifier by check

    internal class LinuxServerVerifier(private val attestation: LinuxPeerAttestation) : PeerCredentialVerifier {
        override fun verify(channel: SocketChannel): PeerCredential =
            when (val outcome = attestation.attest(channel, linuxPolicy)) {
                is LinuxPeerIdentity.Attested -> PeerCredential(
                    verified = true,
                    appId = outcome.app,
                    reason = "server attested as ${outcome.app} (installed at ${outcome.launcher})",
                )
                is LinuxPeerIdentity.Unattested -> PeerCredential(
                    verified = false,
                    appId = null,
                    reason = "the server is not Tenshu Control: ${outcome.reason}",
                )
            }
    }

    /** An OS with no server check: nothing is verified, so only a developer-mode run connects. */
    internal class UncheckableServer(private val osName: String) : PeerCredentialVerifier {
        override fun verify(channel: SocketChannel): PeerCredential = PeerCredential(
            verified = false,
            appId = null,
            reason = "the server cannot be verified: no check exists for this operating system ($osName)",
        )
    }

    /** The Windows server check; [publishers] is the compiled-in anchor in production. */
    fun windowsVerifier(publishers: Set<String>): PeerCredentialVerifier {
        val policy = windowsPolicy(publishers)
        return WindowsServerVerifier { channel ->
            // ⚠ The clock starts before the read — the decision rejects a process created after it.
            val startedAt = System.currentTimeMillis()
            val outcome = when (val read = WindowsPeerProcess.read(channel)) {
                is WindowsPeerProcess.Result.Unavailable -> WindowsPeerAttestation.Unattested(read.reason)
                is WindowsPeerProcess.Result.Facts -> WindowsPeerDecision.decide(read.facts, startedAt, policy)
            }
            when (outcome) {
                is WindowsPeerAttestation.Attested -> PeerCredential(
                    verified = true,
                    appId = outcome.packageName,
                    reason = "server attested as ${outcome.packageName} (publisher ${outcome.publisherId})",
                )
                is WindowsPeerAttestation.Unattested -> PeerCredential(
                    verified = false,
                    appId = null,
                    reason = "the server is not Tenshu Control: ${outcome.reason}",
                )
            }
        }
    }

    /**
     * A16 developer mode, from the flag each app's dev `run` task sets (`-Dtenshu.release=false`),
     * as on Control's side. It lets a dev run reach a dev-run Control, an unsigned `java` process.
     *
     * ⚠⚠ Never inside a packaged app, whatever the flag says: `JAVA_TOOL_OPTIONS` can put any `-D`
     * into a packaged JVM. The jpackage launcher sets [JPACKAGE_APP_PATH] on its own command line,
     * which an injected option cannot remove, so its presence means "packaged" and enforces.
     */
    fun developerMode(): Boolean =
        System.getProperty("tenshu.release") == "false" && System.getProperty(JPACKAGE_APP_PATH) == null

    /** Set by every jpackage launcher (Compose Desktop's packaged apps) to the app's executable. */
    const val JPACKAGE_APP_PATH = "jpackage.app-path"

    /** The transport every desktop app uses to reach Control. */
    fun transport(parser: BinaryParser): UnixSocketTaskTransport =
        UnixSocketTaskTransport(parser, serverVerifier = verifier(), serverDeveloperMode = developerMode())
}
