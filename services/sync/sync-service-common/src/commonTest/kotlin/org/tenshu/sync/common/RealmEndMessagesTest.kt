package org.tenshu.sync.common

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * The three messages that end a share are domain-separated (`shared-realm-lifecycle.md` §6, threat model T-GR-07). ⚠⚠ The
 * realm master signs deletions, cancels, capabilities and revocations, and A26 signs leaves, bindings and acceptances:
 * no two may share bytes, or posting one would act as another.
 */
class RealmEndMessagesTest {

    private val realmId = "realm"
    private val key = ByteArray(32) { 3 }

    @Test
    fun theTagsAreTheDesignsOwn() {
        assertEquals("tenshu-realm-delete-v1", RealmDeletion.DOMAIN_TAG)
        assertEquals("tenshu-realm-delete-cancel-v1", RealmDeletionCancel.DOMAIN_TAG)
        assertEquals("tenshu-member-leave-v1", MemberLeave.DOMAIN_TAG)
    }

    @Test
    fun aCancelIsNeverTheDeletionItUndoes() {
        assertFalse(RealmDeletion.message(realmId, 5L).contentEquals(RealmDeletionCancel.message(realmId, 5L)))
    }

    @Test
    fun noRealmMasterMessageSharesBytesWithAnother() {
        val messages = listOf(
            RealmDeletion.message(realmId, 5L),
            RealmDeletionCancel.message(realmId, 5L),
            MembershipCapability.message(realmId, key, 0L, 5L),
            MembershipRevocation.message(realmId, key, 0L, 5L),
        )
        assertEquals(messages.size, messages.map { it.toList() }.toSet().size)
    }

    @Test
    fun aLeaveIsNeitherAnAcceptanceNorABinding() {
        val leave = MemberLeave.message(realmId, key, 5L)
        assertFalse(leave.contentEquals(MembershipAcceptance.message(realmId, key, "", "", 5L)))
        assertFalse(leave.contentEquals(MemberDeviceBinding.message(realmId, "d", key, 5L)))
    }

    @Test
    fun theDeletionNamesItsRealmAndTime() {
        assertFalse(RealmDeletion.message(realmId, 5L).contentEquals(RealmDeletion.message(realmId, 6L)))
        assertFalse(RealmDeletion.message(realmId, 5L).contentEquals(RealmDeletion.message("other", 5L)))
    }
}
