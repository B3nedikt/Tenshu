package org.tenshu.systemtest

import kotlinx.coroutines.runBlocking
import org.tenshu.contact.CompleteContactHandshake
import org.tenshu.contact.ContactInvite
import org.tenshu.contact.ContactService
import org.tenshu.contact.TenshuIdentity
import org.tenshu.contact.awaitInviteAck
import org.tenshu.contact.client.contactService
import org.tenshu.contact.completeContactHandshake
import org.tenshu.contact.createContactInvite
import org.tenshu.contact.redeemContactInvite
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.util.InviteLinkPayload
import org.tenshu.core.common.util.sha256
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.identity.Member
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.sync.acceptSharedRealmGrant
import org.tenshu.sync.client.syncService
import org.tenshu.sync.createSharedRealm
import org.tenshu.sync.grantSharedRealmMembership
import org.tenshu.sync.pollPendingGrants
import org.tenshu.sync.proxy.RealmRegistryHolder
import org.tenshu.sync.removeSharedRealmMember
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

/**
 * The grant mailbox is read by the sync cycle, so a device acts on it with no sharing screen open
 * (`shared-realm-lifecycle.md` SL-1). Stepped, so nothing here polls except the tick under test: after
 * the explicit share actions, neither device calls `pollPendingGrants` again.
 */
@OptIn(ExperimentalStdlibApi::class)
class SharedRealmBackgroundPollSystemTest {

    @Test
    fun anOwnerWithNoScreenOpen_processesAWaitingAcceptance(): Unit = runBlocking {
        val system = TestSystem.builder().stepped().build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost)
            val member = system.client("member", TestClientRole.RealmHost)
            owner.bootstrapAsHost(deviceName = "Owner")
            member.bootstrapAsHost(deviceName = "Member")
            handshake(system, owner, member)
            val realmId = createRealm(owner)

            val memberId = grant(owner, member, realmId)
            accept(owner, member)

            system.syncClock!!.advance(BEYOND_THE_POLL_INTERVAL)
            system.syncUntil("the owner's sync cycle never processed the acceptance") {
                owner.memberRow(realmId, memberId) != null
            }
        } finally {
            system.shutdown()
        }
    }

    @Test
    fun aMemberWithNoScreenOpen_adoptsARotatedKey(): Unit = runBlocking {
        val system = TestSystem.builder().stepped().build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost)
            val staying = system.client("staying", TestClientRole.RealmHost)
            val leaving = system.client("leaving", TestClientRole.RealmHost)
            owner.bootstrapAsHost(deviceName = "Owner")
            staying.bootstrapAsHost(deviceName = "Staying")
            leaving.bootstrapAsHost(deviceName = "Leaving")
            handshake(system, owner, staying)
            handshake(system, owner, leaving)
            val realmId = createRealm(owner)

            val stayingId = grant(owner, staying, realmId)
            accept(owner, staying)
            val leavingId = grant(owner, leaving, realmId)
            accept(owner, leaving)
            system.syncClock!!.advance(BEYOND_THE_POLL_INTERVAL)
            system.syncUntil("the owner never processed both acceptances") {
                owner.memberRow(realmId, stayingId) != null && owner.memberRow(realmId, leavingId) != null
            }
            val keyBefore = assertNotNull(staying.wrappedRealmKey(realmId))

            (owner.tenshuClient.syncService.removeSharedRealmMember(realmId, leavingId) as TResult.Success)

            system.syncClock!!.advance(BEYOND_THE_POLL_INTERVAL)
            system.syncUntil("the remaining member's sync cycle never picked up the re-key") {
                staying.wrappedRealmKey(realmId)?.contentEquals(keyBefore) == false
            }
            assertFalse(staying.wrappedRealmKey(realmId).contentEquals(keyBefore))
        } finally {
            system.shutdown()
        }
    }

    /** Control polls on its own loop, so the cycle has to see that poll or every device polls twice. */
    @Test
    fun anExplicitPoll_isCounted(): Unit = runBlocking {
        val system = TestSystem.builder().stepped().build()
        try {
            val device = system.client("device", TestClientRole.RealmHost)
            device.bootstrapAsHost(deviceName = "Device")
            val registry = assertNotNull(device.koinApp.koin.get<RealmRegistryHolder>().realmRegistry)
            val before = registry.grantPollsRun

            device.tenshuClient.syncService.pollPendingGrants()

            assertEquals(before + 1, registry.grantPollsRun)
        } finally {
            system.shutdown()
        }
    }

    /**
     * ⚠⚠ iOS route 1 runs one runtime per app over one shared store. A rotation by one app changes the stored key,
     * and no observer fires in the others, so an owner's would go on sealing under the key a removed member holds.
     */
    @Test
    fun aKeyAnotherAppChanged_isAdoptedOnThePoll(): Unit = runBlocking {
        val system = TestSystem.builder().stepped().build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost)
            owner.bootstrapAsHost(deviceName = "Owner")
            val realmId = createRealm(owner)
            val registry = assertNotNull(owner.koinApp.koin.get<RealmRegistryHolder>().realmRegistry)
            val keysBefore = assertNotNull(registry.runtimeFor(realmId)).context.derivedKeys
            val crypto = owner.koinApp.koin.get<SyncCryptoManager>()
            val otherAppsKey = crypto.wrapKeyForIdentity(
                ByteArray(32) { 7 },
                owner.syncManager.getRealmEncryptionKeyPair()!!.publicKey,
            )

            // Straight into the store: the write another process made, which fires nothing here.
            owner.executionContext.database.saveData(
                SharedRealmMembership.create(
                    context = owner.executionContext.context,
                    sharedRealmId = realmId,
                    wrappedMasterKey = otherAppsKey,
                    role = SharedRealmMembership.Role.OWNER,
                ),
            )
            assertEquals(keysBefore, registry.runtimeFor(realmId)?.context?.derivedKeys)

            owner.tenshuClient.syncService.pollPendingGrants()

            assertEquals(crypto.deriveSharedRealmKeys(ByteArray(32) { 7 }), registry.runtimeFor(realmId)?.context?.derivedKeys)
        } finally {
            system.shutdown()
        }
    }

    private suspend fun createRealm(owner: TestClient): String =
        ((owner.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()

    private suspend fun grant(owner: TestClient, member: TestClient, realmId: String): String {
        val fingerprint = sha256(member.syncManager.getRealmEncryptionKeyPair()!!.publicKey).toHexString()
        val personId = owner.rows(ContactService.Relations.TENSHU_IDENTITIES, TenshuIdentity.ID)
            .first { it.text(TenshuIdentity.Field.FINGERPRINT) == fingerprint }
            .text(TenshuIdentity.Field.PERSON_ID)!!
        val authorityHex = ((owner.tenshuClient.syncService
            .grantSharedRealmMembership(realmId, personId, label = "Trip") as TResult.Success).value!!).get()
        return sha256(authorityHex.hexToByteArray()).toHexString()
    }

    /** The member's own taps: look at the card, accept it. */
    private suspend fun accept(owner: TestClient, member: TestClient) {
        member.tenshuClient.syncService.pollPendingGrants()
        val ownerFingerprint = sha256(owner.syncManager.getRealmEncryptionKeyPair()!!.publicKey).toHexString()
        member.tenshuClient.syncService.acceptSharedRealmGrant(ownerFingerprint) as TResult.Success
    }

    private suspend fun handshake(system: TestSystem, owner: TestClient, other: TestClient) {
        val link = ((owner.tenshuClient.contactService.createContactInvite() as TResult.Success).value as TString).get()
        val inviteId = InviteLinkPayload.parse(link).inviteIdHex
        other.tenshuClient.contactService.redeemContactInvite(link, selfAssertedName = "Other")
        system.syncUntil("the invite was never redeemed", devices = listOf(owner, other)) {
            owner.invite(inviteId)?.text(ContactInvite.Field.STATUS) == ContactInvite.Status.REDEEMED
        }
        owner.tenshuClient.contactService.completeContactHandshake(
            inviteId = inviteId,
            decision = CompleteContactHandshake.Decision.ACCEPT,
            shownFingerprint = owner.invite(inviteId)?.text(ContactInvite.Field.CLAIMED_FINGERPRINT).orEmpty(),
            newPersonName = "Other",
            selfAssertedName = "Owner",
        )
        other.tenshuClient.contactService.awaitInviteAck(inviteId).await()
        system.syncUntil("the contact never arrived", devices = listOf(owner, other)) {
            other.rows(ContactService.Relations.TENSHU_IDENTITIES, TenshuIdentity.ID).isNotEmpty()
        }
    }

    private fun TestClient.memberRow(realmId: String, memberId: String): Data? =
        executionContext.database.getData(
            DataId.StringDataId.create(executionContext.context, Member.ID, Member.compositeKey(realmId, memberId)),
        )

    private fun TestClient.wrappedRealmKey(realmId: String): ByteArray? {
        val row = executionContext.database.getData(
            DataId.StringDataId.create(executionContext.context, SharedRealmMembership.ID, realmId),
        ) as? Composite ?: return null
        return row.getField<TByteArray>(SharedRealmMembership.Fields.WRAPPED_MASTER_KEY).get()
    }

    private fun TestClient.invite(inviteId: String): Data? =
        rows(ContactService.Relations.CONTACT_INVITES, ContactInvite.ID)
            .firstOrNull { it.text(ContactInvite.Field.INVITE_ID) == inviteId }

    private fun TestClient.rows(relationId: String, schemaId: String): List<Data> {
        val ref = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(executionContext.context, type = TList.ID, relationId = relationId),
            isEntity = false,
            elementSchemaId = schemaId,
        )
        return executionContext.database.getArrayData(ref)?.toList() ?: emptyList()
    }

    private fun Data.text(fieldId: String): String? = when (this) {
        is Entity<*> -> runCatching { getFieldValue<TString>(fieldId).get() }.getOrNull()
        is Composite -> runCatching { getField<TString>(fieldId).get() }.getOrNull()
        else -> null
    }

    private companion object {
        val BEYOND_THE_POLL_INTERVAL = 31.seconds
    }
}
