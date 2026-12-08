package org.tenshu.sync.common

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * What a *Stop sharing* record does to a member's copy (`shared-realm-lifecycle.md` §5.1 rule 4, §6.2). ⚠⚠ Only a
 * deletion the realm's own master signed, newer than this member key's capability, ends access.
 */
class MemberStandingStopTest {

    private val master = byteArrayOf(1, 1, 1)
    private val otherMaster = byteArrayOf(2, 2, 2)
    private val realmId = "realm-of-1"
    private val authority = byteArrayOf(7, 7, 7)

    private fun sign(key: ByteArray, message: ByteArray) = key + message

    private val verify = { key: ByteArray, message: ByteArray, signature: ByteArray ->
        signature.contentEquals(sign(key, message))
    }
    private val ownerIdOf = { key: ByteArray -> "realm-of-${key[0]}" }

    private fun deletion(at: Long = 100L, realm: String = realmId, signer: ByteArray = master) =
        RealmDeletion(realm, at, sign(signer, RealmDeletion.message(realm, at)))

    private fun verdict(
        deletion: RealmDeletion?,
        masterKey: ByteArray? = master,
        issuedAt: Long? = 50L,
        revocation: MembershipRevocation? = null,
    ) = MemberStanding(masterKey, revocation, erased = false, realmDeletion = deletion)
        .verdictFor(realmId, authority, verify, ownerIdOf, capabilityIssuedAt = issuedAt)

    @Test
    fun aDeletionNewerThanTheCapability_stopsTheShare() {
        assertEquals(MemberStanding.Verdict.STOPPED, verdict(deletion(at = 100L), issuedAt = 50L))
        assertEquals(MemberStanding.Verdict.STOPPED, verdict(deletion(at = 50L), issuedAt = 50L))
    }

    @Test
    fun aDeletionOlderThanTheCapability_endsNothing() {
        // A later re-invitation after a cancelled stop: the replayed old deletion must not end it.
        assertEquals(MemberStanding.Verdict.NOTHING, verdict(deletion(at = 40L), issuedAt = 50L))
    }

    @Test
    fun withoutTheCapabilityTime_aDeletionEndsNothing() {
        assertEquals(MemberStanding.Verdict.NOTHING, verdict(deletion(), issuedAt = null))
    }

    @Test
    fun aDeletionByAnotherKey_isForged() {
        assertEquals(MemberStanding.Verdict.FORGED, verdict(deletion(signer = otherMaster)))
        assertEquals(MemberStanding.Verdict.FORGED, verdict(deletion(signer = otherMaster), masterKey = otherMaster))
    }

    @Test
    fun aDeletionWithNoMasterKey_isForged() {
        assertEquals(MemberStanding.Verdict.FORGED, verdict(deletion(), masterKey = null))
    }

    @Test
    fun aDeletionOfAnotherRealm_isForged() {
        assertEquals(MemberStanding.Verdict.FORGED, verdict(deletion(realm = "realm-of-2")))
    }

    @Test
    fun aCancelSignatureNeverPassesAsADeletion() {
        val cancelSigned = RealmDeletion(realmId, 100L, sign(master, RealmDeletionCancel.message(realmId, 100L)))
        assertEquals(MemberStanding.Verdict.FORGED, verdict(cancelSigned))
    }

    @Test
    fun aRevocationOfThisKeyWins() {
        val revocation = MembershipRevocation(realmId, authority, 0L, 5L, sign(master, MembershipRevocation.message(realmId, authority, 0L, 5L)))
        assertEquals(MemberStanding.Verdict.REVOKED, verdict(deletion(), revocation = revocation))
    }

    @Test
    fun verifiedDeletion_returnsOnlyAGenuineOne() {
        assertNotNull(MemberStanding(master, null, false, deletion()).verifiedDeletion(realmId, verify, ownerIdOf))
        assertNull(MemberStanding(master, null, false, deletion(signer = otherMaster)).verifiedDeletion(realmId, verify, ownerIdOf))
        assertNull(MemberStanding(otherMaster, null, false, deletion(signer = otherMaster)).verifiedDeletion(realmId, verify, ownerIdOf))
        assertNull(MemberStanding(master, null, false, deletion(realm = "realm-of-2")).verifiedDeletion(realmId, verify, ownerIdOf))
    }
}
