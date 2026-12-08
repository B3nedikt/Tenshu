package org.tenshu.sync.common

import org.tenshu.core.common.security.AccountClosureClaims
import org.tenshu.core.common.security.AccountClosureScope
import org.tenshu.core.common.security.encodeAccountClosureToken
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * SL-7 (`shared-realm-lifecycle.md` §7.2): a member shows an end date only for a current shared-realm closure record
 * for this realm that the A29 issuer signed. ⚠⚠ The relay hands back whatever it holds; a device that trusted it
 * would show a stranger's or a forged end date.
 */
class MemberStandingClosureTest {
    private val issuer = byteArrayOf(9, 9, 9)
    private val stranger = byteArrayOf(4, 4, 4)
    private val realmId = "realm-1"
    private val nowMs = 2_000_000L

    private fun sign(key: ByteArray, message: ByteArray) = key + message
    private val verify = { key: ByteArray, message: ByteArray, signature: ByteArray ->
        signature.contentEquals(sign(key, message))
    }

    private fun record(
        ownerId: String = realmId,
        scope: String? = AccountClosureScope.SHARED_REALM_NOTICE,
        closedAtSec: Long = 1_000,
        expiresAtSec: Long = nowMs / 1_000 + 3_600,
        signer: ByteArray = issuer,
    ) = encodeAccountClosureToken(
        AccountClosureClaims(
            ownerId = ownerId, closedAtSec = closedAtSec, issuedAtSec = closedAtSec, expiresAtSec = expiresAtSec, scope = scope,
        ),
    ) { sign(signer, it) }

    private fun closure(token: String?, erasesAt: Long? = null, trusted: List<ByteArray> = listOf(issuer)) =
        MemberStanding(null, null, erased = false, accountClosure = token, closureErasesAt = erasesAt)
            .verifiedClosure(realmId, nowMs, trusted, verify)

    @Test
    fun aCurrentSharedRealmRecordTheIssuerSigned_givesTheRelaysEndDate() {
        val verified = assertNotNull(closure(record(), erasesAt = 5_000_000L))
        assertEquals(1_000_000L, verified.closedAt)
        assertEquals(5_000_000L, verified.erasesAt)
    }

    @Test
    fun withoutTheRelaysTime_theEndDateIs30DaysAfterTheClosure() {
        assertEquals(1_000_000L + MemberStanding.DEFAULT_CLOSURE_GRACE_MS, closure(record())?.erasesAt)
    }

    /** ⚠ An advisory time before the closure itself is not believed. */
    @Test
    fun aRelayTimeBeforeTheClosure_isReplacedBy30Days() {
        assertEquals(1_000_000L + MemberStanding.DEFAULT_CLOSURE_GRACE_MS, closure(record(), erasesAt = 999_999L)?.erasesAt)
    }

    @Test
    fun noRecord_isNothing() = assertNull(closure(null))

    @Test
    fun anUnsignedRecord_isNothing() = assertNull(closure("not.a.record"))

    @Test
    fun aRecordSignedByAnyoneButTheIssuer_isNothing() = assertNull(closure(record(signer = stranger)))

    @Test
    fun noTrustedKey_isNothing() = assertNull(closure(record(), trusted = emptyList()))

    /** ⚠ Commerce stops re-posting when the account reopens: the last record must stop counting. */
    @Test
    fun anExpiredRecord_isNothing() = assertNull(closure(record(expiresAtSec = nowMs / 1_000)))

    @Test
    fun aRecordForAnotherRealm_isNothing() = assertNull(closure(record(ownerId = "realm-2")))

    /** A personal realm's closure (no scope) says nothing about a share, nor does a scope this build does not know. */
    @Test
    fun aPersonalOrUnknownScope_isNothing() {
        assertNull(closure(record(scope = null)))
        assertNull(closure(record(scope = "something_new")))
        assertNull(closure(record(scope = AccountClosureScope.SHARED_REALM)), "the actionable record is not a notice")
    }
}
