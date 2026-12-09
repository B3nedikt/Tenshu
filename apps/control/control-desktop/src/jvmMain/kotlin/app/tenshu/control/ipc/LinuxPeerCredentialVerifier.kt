package app.tenshu.control.ipc

import app.tenshu.control.data.FirstPartyDesktopPeers
import app.tenshu.linux.LinuxPeerAttestation
import app.tenshu.linux.LinuxPeerIdentity
import app.tenshu.linux.PeerInstallPolicy
import org.tenshu.core.common.transport.PeerCredential
import org.tenshu.core.common.transport.PeerCredentialVerifier
import java.nio.channels.SocketChannel

/**
 * The Linux twin of [AttestedPeerCredentialVerifier] and [WindowsPeerCredentialVerifier]: a
 * connecting peer's identity comes from **where the binary of the process that connected is
 * installed**, never from anything the peer says (`docs/proposals/desktop-linux-port.md` §3.1, D4).
 *
 * [LinuxPeerAttestation] does the work: `SO_PEERCRED`, a pin on the process, its `/proc` entry and
 * the root-owned `/opt/tenshu/<app>/bin/<launcher>` it must be running. The attested
 * [PeerCredential.appId] is that `<app>` directory name, the `clientId` of a
 * `ClientBinding.LinuxInstallDir`, so registration resolves it through the same catalogue as every
 * other platform.
 *
 * ⚠⚠ Weaker than the other two, by the platform: it stops an impostor binary, not a process of the
 * same user that injects into, or execs, a genuine one. `LinuxPeerDecision` lists what is left open
 * and the threat model (A14, T-C-11) accepts it.
 */
internal class LinuxPeerCredentialVerifier(
    /** Which installed apps this socket admits. Readable so a test can pin which socket got which. */
    internal val policy: PeerInstallPolicy,
    private val log: (String) -> Unit = {},
    private val attestation: LinuxPeerAttestation = LinuxPeerAttestation(),
) : PeerCredentialVerifier {

    override fun verify(channel: SocketChannel): PeerCredential =
        when (val outcome = attestation.attest(channel, policy)) {
            is LinuxPeerIdentity.Attested -> {
                val how = "installed at ${outcome.launcher}, pinned by ${outcome.pin.name.lowercase()}"
                log("[ipc] peer attested: ${outcome.app} ($how)")
                PeerCredential(verified = true, appId = outcome.app, reason = "attested as ${outcome.app} ($how)")
            }
            is LinuxPeerIdentity.Unattested -> {
                log("[ipc] peer unattested: ${outcome.reason}")
                // ⚠ appId stays null: fail closed into anonymous, never into a fallback identity.
                PeerCredential(verified = false, appId = null, reason = outcome.reason)
            }
        }
}

/**
 * Which of our installed apps a socket admits: the Linux [FirstPartyTeamPolicy]. Narrowed to
 * directories we ship, so something else installed under `/opt/tenshu` is unattested rather than
 * admitted-and-never-registered (`control-app-catalogue.md` C2).
 */
internal class FirstPartyInstallPolicy(
    private val knownDirectories: Set<String> = FirstPartyDesktopPeers.LINUX_INSTALL_DIRS,
) : PeerInstallPolicy {

    override fun admits(app: String): Boolean = app in knownDirectories
}
