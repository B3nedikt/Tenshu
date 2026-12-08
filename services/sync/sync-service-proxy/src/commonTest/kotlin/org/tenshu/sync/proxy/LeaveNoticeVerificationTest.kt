package org.tenshu.sync.proxy

import org.tenshu.contact.common.LeavePayload
import org.tenshu.contact.common.sealLeave
import org.tenshu.contact.common.unsealLeave
import org.tenshu.core.common.util.deriveLeaveAddress
import org.tenshu.core.common.util.deriveAcceptanceAddress
import org.tenshu.core.security.BootstrapSyncCryptoManager
import org.tenshu.sync.common.MemberLeave
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * §6.1: an owner removes a member on a leave notice, so the notice must be the member's own: right realm, the A26 the
 * owner kept, and signed by it. ⚠⚠ Nobody else, the relay included, may make an owner remove someone.
 */
class LeaveNoticeVerificationTest {

    private val crypto = BootstrapSyncCryptoManager()
    private val authority = crypto.generateDeviceSigningKeyPair()
    private val other = crypto.generateDeviceSigningKeyPair()
    private val realmId = "shared-realm-1"

    private fun notice(
        realm: String = realmId,
        authorityPub: ByteArray = authority.publicKey,
        signer: ByteArray = authority.privateKey,
        signedAt: Long = 1_000L,
        claimedAt: Long = 1_000L,
    ) = LeavePayload(
        realmId = realm,
        memberAuthorityPublicKey = authorityPub,
        leftAt = claimedAt,
        signature = crypto.signEd25519(signer, MemberLeave.message(realm, authorityPub, signedAt)),
    )

    private fun genuine(n: LeavePayload, rosterRealm: String = realmId, granted: ByteArray = authority.publicKey) =
        isGenuineLeave(n, realmId, rosterRealm, granted, crypto::verifyEd25519)

    @Test
    fun theMembersOwnNotice_isGenuine() = assertTrue(genuine(notice()))

    @Test
    fun aNoticeSignedByAnotherKey_isRefused() = assertFalse(genuine(notice(signer = other.privateKey)))

    @Test
    fun aNoticeForAnotherAuthority_isRefused() =
        assertFalse(genuine(notice(authorityPub = other.publicKey, signer = other.privateKey)))

    @Test
    fun aNoticeForAnotherRealm_isRefused() = assertFalse(genuine(notice(realm = "another-realm")))

    @Test
    fun aRosterRowOfAnotherRealm_isRefused() = assertFalse(genuine(notice(), rosterRealm = "another-realm"))

    @Test
    fun anAlteredTime_doesNotVerify() = assertFalse(genuine(notice(signedAt = 1_000L, claimedAt = 2_000L)))

    @Test
    fun anAcceptanceSignature_isNotALeave() {
        val acceptanceSigned = LeavePayload(
            realmId = realmId,
            memberAuthorityPublicKey = authority.publicKey,
            leftAt = 1_000L,
            signature = crypto.signEd25519(
                authority.privateKey,
                org.tenshu.sync.common.MembershipAcceptance.message(realmId, authority.publicKey, "", "", 1_000L),
            ),
        )
        assertFalse(genuine(acceptanceSigned))
    }

    @Test
    fun aNoticeOpensOnlyAtItsOwnAddress_withTheOwnersKey() {
        val owner = crypto.generateDeviceSigningKeyPair()
        val member = crypto.generateDeviceSigningKeyPair()
        val seed = ByteArray(32) { 9 }
        val address = deriveLeaveAddress(owner.publicKey, member.publicKey, seed, realmId)
        val sealed = sealLeave(crypto, notice(), owner.publicKey, address)
        assertTrue(genuine(unsealLeave(crypto, sealed, owner.privateKey, address)))
        // ⚠ Its own HKDF info: never the acceptance slot of the same realm, which the one-slot mailbox would overwrite.
        val acceptanceAddress = deriveAcceptanceAddress(owner.publicKey, member.publicKey, seed, realmId)
        assertFalse(address.contentEquals(acceptanceAddress))
        assertFailsWith<Exception> { unsealLeave(crypto, sealed, owner.privateKey, acceptanceAddress) }
        assertFailsWith<Exception> { unsealLeave(crypto, sealed, member.privateKey, address) }
    }
}
