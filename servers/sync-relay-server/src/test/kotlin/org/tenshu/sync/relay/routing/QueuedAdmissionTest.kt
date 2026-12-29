package org.tenshu.sync.relay.routing

import org.tenshu.core.common.util.HlcStamp
import org.tenshu.sync.relay.PairingResponseInbox.PendingRegistration
import org.tenshu.sync.relay.auth.DeviceRegistry
import org.tenshu.sync.relay.auth.KnownDevicesStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QueuedAdmissionTest {

    private val realm = "realm"
    private val device = "joiner"

    private fun admission(at: Long?) =
        PendingRegistration(realm, device, ByteArray(32) { 7 }, at?.let { HlcStamp(it, 0L, "approver") })

    /** ⚠⚠ The route asks whether the device was removed, then registers it: a removal in between finds no device. */
    @Test
    fun aRemovalWhileTheAdmissionIsDelivered_wins() {
        val store = KnownDevicesStore()
        val removedMeanwhile = object : DeviceRegistry by store {
            override fun register(ownerId: String, deviceId: String, publicKey: ByteArray, admittedAt: HlcStamp?) {
                store.revokeIfNotStale(ownerId, deviceId, null)
                store.register(ownerId, deviceId, publicKey, admittedAt)
            }
        }
        assertFalse(applyQueuedRegistration(removedMeanwhile, admission(1)))
        assertNull(store.getPublicKey(realm, device))

        val undisturbed = KnownDevicesStore()
        assertTrue(applyQueuedRegistration(undisturbed, admission(1)))
        assertNotNull(undisturbed.getPublicKey(realm, device))
    }

    /** Each question can verify a chain of signatures, and a realm can queue hundreds of admissions of one device. */
    @Test
    fun theNewestDeliverableStampCounts_andNoOlderAdmissionIsAskedAbout() {
        val asked = mutableListOf<Long?>()
        val stamp = queuedAdmissionStamp(listOf(5L, null, 9L, 7L, 1L).map(::admission), isRegistered = false) {
            asked += it.admittedAt?.physicalTime
            it.admittedAt?.physicalTime != 9L
        }
        assertEquals(7L, stamp?.physicalTime)
        assertEquals(listOf<Long?>(9L, 7L), asked)
    }
}
