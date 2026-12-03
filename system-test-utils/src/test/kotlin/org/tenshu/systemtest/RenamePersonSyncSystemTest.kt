package org.tenshu.systemtest

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.entity.DataId
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.MediaLabel
import org.tenshu.inference.client.inferenceService
import org.tenshu.inference.nameFaceGroup
import org.tenshu.inference.renamePerson
import org.tenshu.preference.client.preferenceService
import org.tenshu.preference.client.set
import org.tenshu.preference.client.setForDevice
import org.tenshu.sync.approvePairingRequest
import org.tenshu.sync.client.syncService
import org.tenshu.sync.getPairingStatus
import org.tenshu.sync.getPendingPairingRequests
import org.tenshu.sync.initiatePairing
import org.tenshu.sync.startPairing
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * **A rename's old names leave the peer, and stay gone** (IN-6 F6c-1, `photos-people-and-pets.md`
 * §6a F6c.4, the gate's two-device test).
 *
 * ⚠⚠ The defect this exists for is invisible to a single store: `deleteData` alone removes the local
 * row, `SyncObserver.onDataDeleted` is a no-op, and the relay's echo of the earlier save brings the
 * name back. Only tombstones reach the peer, so the tablet must first hold the old name, then lose
 * it, then still not hold it after a settle period.
 */
class RenamePersonSyncSystemTest {

    @Test
    fun aRenamedPersonsOldNameLeavesThePeerAndTheNewOneArrives() = runBlocking {
        val system = TestSystem.builder().build()
        try {
            val phone = system.client("phone", TestClientRole.RealmHost, pollingIntervalMs = 200)
            val tablet = system.client("tablet", TestClientRole.JoiningDevice, pollingIntervalMs = 200)
            pair(system, host = phone, joiner = tablet)

            val face = InferenceCapability.FACE_CLUSTERING
            phone.tenshuClient.preferenceService.set(face.realmConsent, true).orFail("realm consent")
            phone.tenshuClient.preferenceService
                .setForDevice(face.deviceConsent, true, phone.syncManager.currentDeviceId).orFail("device consent")

            val inference = phone.tenshuClient.inferenceService
            inference.nameFaceGroup(PATHS, "Ana").orFail("nameFaceGroup")
            awaitOrFail(system, "the tablet holds the old name first") { PATHS.all { labelOn(tablet, it, "Ana") != null } }

            val left = inference.renamePerson("Ana", "Anna")
            assertTrue(left is TResult.Success && left.value?.get() == 0L, "the rename finished on the phone: $left")

            awaitOrFail(system, "the new name reached the tablet and the old one left it") {
                PATHS.all { labelOn(tablet, it, "Anna") != null && labelOn(tablet, it, "Ana") == null }
            }
            // ⚠ And stays gone: a resurrection by the relay's echo is a later tick's event.
            delay(SETTLE)
            PATHS.forEach { path ->
                assertNull(labelOn(tablet, path, "Ana"), "[tablet] $path no longer carries the old name")
                assertNotNull(labelOn(tablet, path, "Anna"), "[tablet] $path carries the new name")
                assertNull(labelOn(phone, path, "Ana"), "[phone] $path did not get the old name back")
            }
        } finally {
            system.shutdown()
        }
    }

    // ── harness ─────────────────────────────────────────────────────────────

    private fun labelOn(client: TestClient, path: String, name: String) =
        client.executionContext.database.getData(
            DataId.StringDataId.create(
                context = client.executionContext.context,
                type = MediaLabel.ID,
                keyValue = MediaLabel.labelKey(path, InferenceCapability.FACE_CLUSTERING, name),
            )
        )

    private suspend fun awaitOrFail(system: TestSystem, what: String, condition: suspend () -> Boolean) {
        try {
            system.advanceUntil(timeout = 30.seconds) { condition() }
        } catch (_: TimeoutCancellationException) {
            fail("Timed out waiting until $what")
        }
    }

    private fun TResult<*>.orFail(what: String) {
        assertTrue(this is TResult.Success<*>, "$what failed: $this")
    }

    private suspend fun pair(system: TestSystem, host: TestClient, joiner: TestClient) {
        host.bootstrapAsHost(deviceName = "Phone")
        host.tenshuClient.syncService.startPairing()
        val parsed = PairingUri.parse(host.syncManager.getPairingString()!!)
        joiner.tenshuClient.syncService.initiatePairing(
            ownerId = parsed.ownerId,
            pairingSecret = parsed.secret,
            deviceName = "Tablet",
            otherDevicePublicKey = parsed.hostPairingPublicKey,
        )
        val request = host.tenshuClient.syncService.getPendingPairingRequests()
            .let { it.valueOrFail("getPendingPairingRequests")!!.toList().single() }
        host.tenshuClient.syncService.approvePairingRequest(request.deviceId.get())
        system.advanceUntil(timeout = 60.seconds) {
            val status = joiner.tenshuClient.syncService.getPairingStatus(
                pairingSecret = parsed.secret,
                otherDevicePublicKey = parsed.hostPairingPublicKey,
            )
            status is TResult.Success && status.value?.get() == true
        }
    }

    private companion object {
        val PATHS = listOf("/Photos/a.jpg", "/Photos/b.jpg")

        /** How long a state must hold before it is believed. ~15 ticks at 200 ms. */
        val SETTLE = 3.seconds
    }
}
