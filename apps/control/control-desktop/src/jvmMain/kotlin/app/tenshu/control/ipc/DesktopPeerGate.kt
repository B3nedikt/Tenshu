package app.tenshu.control.ipc

import app.tenshu.control.data.FirstPartyDesktopPeers
import org.tenshu.core.common.transport.PeerCredential
import org.tenshu.core.common.transport.PeerCredentialVerifier
import java.nio.channels.SocketChannel

/** The desktop operating systems the peer gate has a verifier for, and everything else. */
internal enum class DesktopHost {
    MACOS,
    WINDOWS,
    LINUX,

    /** An OS with no verifier. Nothing attests there. */
    OTHER;

    companion object {
        fun of(osName: String): DesktopHost = when {
            osName.startsWith("Mac", ignoreCase = true) -> MACOS
            osName.startsWith("Windows", ignoreCase = true) -> WINDOWS
            osName.startsWith("Linux", ignoreCase = true) -> LINUX
            else -> OTHER
        }

        val current: DesktopHost get() = of(System.getProperty("os.name").orEmpty())
    }
}

/**
 * Whether `bridge.sock` serves the file methods (list, read, create, modify, move, delete), which
 * hand out and accept the user's file plaintext.
 *
 * ⚠⚠ Not on Linux. They were built for the macOS File Provider extension. Linux has no file-manager
 * extension to call them, and its peer gate does not keep a same-user process from borrowing a genuine
 * launcher (threat model T-C-11, T-C-15). A surface nobody calls behind the weakest gate is only risk.
 * Windows is left as it was.
 */
internal fun bridgeServesFileMethods(host: DesktopHost): Boolean = host != DesktopHost.LINUX

/** The verifier of each of Control's two sockets. */
internal class DesktopPeerVerifiers(
    /** `ipc.sock`: apps. Logs every decision. */
    val ipc: PeerCredentialVerifier,
    /**
     * `bridge.sock`: apps, helpers and Control itself. Quiet, because the native bridge opens a fresh
     * connection per call and a per-connection line would be per-call spam.
     *
     * ⚠ It also admits Control's own identity: a second Control refused by the instance guard asks
     * this one to show its window over the bridge. That grants nothing new, since that copy could
     * already open the data root. `ipc.sock` does not admit it (Control is not an app).
     */
    val bridge: PeerCredentialVerifier,
)

/**
 * The peer verifiers for [host], behind the one strict policy and the one chokepoint.
 *
 * ⚠⚠ **Each OS names its own branch, and an OS without one gets a verifier that attests nothing.**
 * How a peer is identified differs per platform: a code signature on macOS, an MSIX package identity
 * on Windows, a root-owned install path on Linux. An `if (windows) … else …` here would send Linux to
 * the macOS verifier, which cannot attest anything there, so a packaged Linux Control would refuse
 * every app while looking configured (`desktop-linux-port.md` §1).
 */
internal fun desktopPeerVerifiers(host: DesktopHost, log: (String) -> Unit): DesktopPeerVerifiers = when (host) {
    DesktopHost.MACOS -> DesktopPeerVerifiers(
        ipc = AttestedPeerCredentialVerifier(
            policy = FirstPartyTeamPolicy(PeerTrustAnchor.FIRST_PARTY_TEAM_IDS),
            log = log,
        ),
        bridge = AttestedPeerCredentialVerifier(
            policy = FirstPartyTeamPolicy(
                PeerTrustAnchor.FIRST_PARTY_TEAM_IDS,
                knownIdentifiers = FirstPartyDesktopPeers.BRIDGE_IDENTIFIERS,
            ),
        ),
    )
    // Windows attests by MSIX package identity, not by signature (desktop-windows-port.md §3.2, D1).
    DesktopHost.WINDOWS -> DesktopPeerVerifiers(
        ipc = WindowsPeerCredentialVerifier(
            policy = FirstPartyPublisherPolicy(PeerTrustAnchor.FIRST_PARTY_WINDOWS_PUBLISHER_IDS),
            log = log,
        ),
        bridge = WindowsPeerCredentialVerifier(
            policy = FirstPartyPublisherPolicy(
                PeerTrustAnchor.FIRST_PARTY_WINDOWS_PUBLISHER_IDS,
                knownPackages = FirstPartyDesktopPeers.WINDOWS_BRIDGE_PACKAGES,
            ),
        ),
    )
    // Linux attests by the root-owned install path of the peer's binary (desktop-linux-port.md §3.1, D4).
    DesktopHost.LINUX -> DesktopPeerVerifiers(
        ipc = LinuxPeerCredentialVerifier(policy = FirstPartyInstallPolicy(), log = log),
        bridge = LinuxPeerCredentialVerifier(
            policy = FirstPartyInstallPolicy(knownDirectories = FirstPartyDesktopPeers.LINUX_BRIDGE_DIRS),
        ),
    )
    DesktopHost.OTHER -> DesktopPeerVerifiers(
        ipc = UnsupportedHostPeerVerifier(log),
        bridge = UnsupportedHostPeerVerifier(),
    )
}

/**
 * The verifier of an OS the gate cannot identify a peer on. Every peer is unverified, so the strict
 * policy refuses it and only developer mode admits it, with a warning.
 */
internal class UnsupportedHostPeerVerifier(private val log: (String) -> Unit = {}) : PeerCredentialVerifier {

    override fun verify(channel: SocketChannel): PeerCredential {
        val reason = "no peer verifier exists for this operating system (${System.getProperty("os.name")})"
        log("[ipc] peer unattested: $reason")
        return PeerCredential(verified = false, appId = null, reason = reason)
    }
}
