package org.tenshu.sync.common

import kotlin.test.Test
import kotlin.test.assertEquals

/** What decides whether a member's copy gets deleted (`shared-realm-lifecycle.md` §5.1). */
class MemberStandingTest {

    private val master = byteArrayOf(1, 1, 1)
    private val otherMaster = byteArrayOf(2, 2, 2)
    private val realmId = "realm-of-1"
    private val authority = byteArrayOf(7, 7, 7)
    private val otherAuthority = byteArrayOf(8, 8, 8)

    private fun sign(key: ByteArray, message: ByteArray) = key + message

    private val verify = { key: ByteArray, message: ByteArray, signature: ByteArray ->
        signature.contentEquals(sign(key, message))
    }
    private val ownerIdOf = { key: ByteArray -> "realm-of-${key[0]}" }

    private fun record(
        realm: String = realmId,
        about: ByteArray = authority,
        signer: ByteArray = master,
    ) = MembershipRevocation(realm, about, 1L, 5L, sign(signer, MembershipRevocation.message(realm, about, 1L, 5L)))

    private fun verdict(masterKey: ByteArray?, revocation: MembershipRevocation?) =
        MemberStanding(masterKey, revocation, erased = false).verdictFor(realmId, authority, verify, ownerIdOf)

    @Test
    fun theRealmsOwnMasterRevokingThisKey_isARevocation() {
        assertEquals(MemberStanding.Verdict.REVOKED, verdict(master, record()))
    }

    @Test
    fun noRecordIsNothing() {
        assertEquals(MemberStanding.Verdict.NOTHING, verdict(master, null))
        assertEquals(MemberStanding.Verdict.NOTHING, verdict(null, null))
    }

    @Test
    fun aRecordWithNoMasterKeyIsForged() {
        assertEquals(MemberStanding.Verdict.FORGED, verdict(null, record()))
    }

    @Test
    fun aMasterKeyThatIsNotTheRealmsIsForged_evenIfItSignedTheRecord() {
        assertEquals(MemberStanding.Verdict.FORGED, verdict(otherMaster, record(signer = otherMaster)))
    }

    @Test
    fun aWrongSignatureIsForged() {
        assertEquals(MemberStanding.Verdict.FORGED, verdict(master, record(signer = otherMaster)))
    }

    @Test
    fun aRecordForAnotherRealmIsForged() {
        assertEquals(MemberStanding.Verdict.FORGED, verdict(master, record(realm = "realm-of-2")))
    }

    @Test
    fun aRecordNamingAnotherMemberKeyIsForged() {
        assertEquals(MemberStanding.Verdict.FORGED, verdict(master, record(about = otherAuthority)))
    }

    @Test
    fun aVerifierThatThrowsIsForged() {
        val throwing = { _: ByteArray, _: ByteArray, _: ByteArray -> error("bad key") }
        val answer = MemberStanding(master, record(), erased = false)
        assertEquals(MemberStanding.Verdict.FORGED, answer.verdictFor(realmId, authority, throwing, ownerIdOf))
    }
}
