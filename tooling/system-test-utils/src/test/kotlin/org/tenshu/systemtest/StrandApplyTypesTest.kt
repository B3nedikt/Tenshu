package org.tenshu.systemtest

import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.schema.hasTrait
import org.tenshu.core.trait.Syncable
import org.tenshu.sync.proxy.StrandApplyTypes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The stored types `StrandApply` may delete rows of ([StrandApplyTypes.ELIGIBLE]), checked against
 * the whole service graph, which `:sync-service-proxy` cannot see.
 *
 * ⚠⚠ Every registered `Syncable` type is on exactly one of two lists here. A new one fails
 * [everySyncableTypeIsClassified] until someone puts it on a list, and it goes on
 * [StrandApplyTypes.ELIGIBLE] only after its delete observers and the rows that refer to it have
 * been read (that object's KDoc says what qualifies). When in doubt it goes on [NOT_LISTED].
 */
class StrandApplyTypesTest {

    private val syncableTypes: Set<String> by lazy {
        val registry = createCoreTestRegistry().apply { serviceGraphConfigs().forEach { registerConfig(it) } }
        registry.allSchemas().filter { it.hasTrait(Syncable.ID) }.map { it.id.get() }.toSet()
    }

    @Test
    fun everyListedTypeIsARegisteredSyncableType() {
        // A walk whose input can silently shrink goes green by covering less: name a floor.
        assertTrue(syncableTypes.size > 80, "the graph looks truncated: only ${syncableTypes.size} syncable types")
        assertEquals(emptySet(), StrandApplyTypes.ELIGIBLE - syncableTypes, "listed, but not a registered Syncable type")
    }

    @Test
    fun everySyncableTypeIsClassified() {
        assertEquals(emptySet(), StrandApplyTypes.ELIGIBLE intersect NOT_LISTED, "on both lists")
        assertEquals(
            emptySet(),
            syncableTypes - StrandApplyTypes.ELIGIBLE - NOT_LISTED,
            "a Syncable type nobody has classified: read StrandApplyTypes' KDoc, then put it on one list",
        )
        assertEquals(emptySet(), NOT_LISTED - syncableTypes, "pinned as not listed, but no longer a registered Syncable type")
    }

    private companion object {
        /** Every `Syncable` type the pass must leave alone. */
        val NOT_LISTED: Set<String> = setOf(
            // Tombstoned with their parent, which is not listed: see `StrandApplyTypes.ELIGIBLE`.
            "tenshu/mail/attachment",
            // A label's membership rows, and the label they point at: a label delete tombstones both.
            "tenshu/mail/label",
            "tenshu/mail/labelEntry",
            // An inbox key: its loss would leave queued mail no device can open (threat model A51).
            "tenshu/mail/inboxKey",
            // An account at another provider: the device holding its login reads a missing row as a
            // removal and forgets the login (`mail-private-email-service.md` §3.11).
            "tenshu/mail/account",
            // A change waiting for the login device: deleted only once made on the server.
            "tenshu/mail/accountChange",
            "tenshu/photo/albumEntry",
            "tenshu/contact/contactSource",
            "tenshu/calendar/eventOverride",
            "tenshu/calendar/reminderState",
            "tenshu/app/grant",
            "tenshu/app/registration",
            "tenshu/calendar/calendar",
            "tenshu/calendar/event",
            "tenshu/calendar/eventSource",
            "tenshu/calendar/mirror",
            "tenshu/calendar/mirrorStamp",
            "tenshu/calendar/reminder",
            "tenshu/calendar/subscription",
            "tenshu/contact/contactInvite",
            "tenshu/contact/contactSource/photos",
            "tenshu/contact/person",
            "tenshu/contact/personAvatar",
            "tenshu/contact/tenshuIdentity",
            "tenshu/file",
            "tenshu/file/data",
            "tenshu/file/folder",
            "tenshu/file/modification",
            "tenshu/file/modification/contentChanged",
            "tenshu/file/modification/created",
            "tenshu/file/modification/moved",
            "tenshu/file/modification/renamed",
            "tenshu/file/placement",
            "tenshu/file/share",
            "tenshu/file/sharedFile",
            "tenshu/file/textLayer",
            "tenshu/file/textOcr",
            "tenshu/file/thumbnail",
            "tenshu/file/thumbnailLarge",
            "tenshu/file/thumbnailMotion",
            "tenshu/file/thumbnailXLarge",
            "tenshu/file/thumbnailXXLarge",
            "tenshu/health/dailyActivity",
            "tenshu/health/dailyNutrition",
            "tenshu/health/healthSample",
            "tenshu/health/medicalRecord",
            "tenshu/health/menstruationDay",
            "tenshu/health/sleepSession",
            "tenshu/health/source",
            "tenshu/health/workout/streams",
            "tenshu/home/device/command",
            "tenshu/home/device/homeDevice",
            "tenshu/home/device/state",
            "tenshu/hub/management/command",
            "tenshu/hub/management/status",
            "tenshu/identity/admissionCertGrant",
            "tenshu/identity/admissionKeyAnnouncement",
            "tenshu/identity/awaitedAcceptance",
            "tenshu/identity/device",
            "tenshu/identity/deviceHardware",
            "tenshu/identity/deviceRecord",
            "tenshu/identity/entitlement",
            "tenshu/identity/grantedMembership",
            "tenshu/identity/member",
            "tenshu/identity/memberAuthorityKey",
            "tenshu/identity/membershipRecord",
            "tenshu/identity/outboundAcceptance",
            "tenshu/identity/outboundLeave",
            "tenshu/identity/ownedRealmMaster",
            "tenshu/identity/pendingGrant",
            "tenshu/identity/realmGrantor",
            "tenshu/identity/realmKeyDelivery",
            "tenshu/identity/realmKeyGeneration",
            "tenshu/identity/realmReclaim",
            "tenshu/identity/realmRewrap",
            "tenshu/identity/realmStop",
            "tenshu/identity/receivedLeave",
            "tenshu/identity/retainedRealmKey",
            "tenshu/identity/sharePublication",
            "tenshu/identity/sharedRealmMembership",
            "tenshu/inference/amountMention",
            "tenshu/inference/documentFacts",
            "tenshu/inference/extractedTextMark",
            "tenshu/inference/mediaLabel",
            "tenshu/ingest/source",
            "tenshu/logging/error-event",
            "tenshu/mail/attachment/bytes",
            "tenshu/mail/message",
            "tenshu/notifications/dismissedRequest",
            "tenshu/photo/album",
            "tenshu/photo/flags",
            "tenshu/place/networkFingerprint",
            "tenshu/place/place",
            "tenshu/place/placeMerge",
            "tenshu/place/placeRole",
            "tenshu/preference/deviceSetting",
            "tenshu/preference/realmSetting",
            "tenshu/routine/presenceState",
            "tenshu/routine/routine",
            "tenshu/routine/run",
            "tenshu/sync/compactionReceipt",
            "tenshu/sync/deviceSchemaVersion",
            "tenshu/sync/realmSchemaEpoch",
            "tenshu/timeline/moment",
            "tenshu/timeline/movementTrace",
            "tenshu/timeline/snappedRoute",
            "tenshu/timeline/trip",
        )
    }
}
