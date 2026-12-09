package org.tenshu.systemtest

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.entity.DataId
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelEntry
import org.tenshu.mail.MailLabelEntryValues
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.client.mailService
import org.tenshu.mail.proxy.impl.applyMailLabelAutomatically
import org.tenshu.mail.starMailMessage
import org.tenshu.mail.unstarMailMessage
import org.tenshu.mail.values
import org.tenshu.sync.approvePairingRequest
import org.tenshu.sync.client.syncService
import org.tenshu.sync.common.SyncBlockEmitterHolder
import org.tenshu.sync.getPairingStatus
import org.tenshu.sync.getPendingPairingRequests
import org.tenshu.sync.initiatePairing
import org.tenshu.sync.startPairing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * **One message's label changed on more than one device, through real sync**
 * (`docs/proposals/mail-private-email-service.md` §3.6, *Labels, starred and user folders*).
 *
 * `MailLabelMergersTest` hands `MailLabelEntryMerger` rows in every order. This file runs the real
 * operations on each device's own store, carries the blocks through the in-process relay, and
 * checks that every device ends on the same membership row whatever order the blocks reach the
 * relay in. The label is Starred throughout: a system label every device knows without a
 * definition row, so the only rows in flight are the membership row and the message.
 *
 * The harness is `MailMessageMergeSyncSystemTest`'s: stepped, and every change is followed by
 * [sealed] so "later" means the same by the register stamp and by the block HLC.
 */
class MailLabelSyncSystemTest {

    // ── user beats automatic ────────────────────────────────────────────────

    /**
     * ⚠⚠ The test that fails if a user's removal goes back to being a delete: the tablet's
     * automatic application is a later block than the phone's tombstone, so sync would accept it
     * as a recreate and the star the user took off would come back.
     */
    @Test
    fun aUsersRemovalBeatsALaterAutomaticApplication_inBothPushOrders() {
        for (laterFirst in listOf(false, true)) {
            devices("phone", "tablet") { (phone, tablet) ->
                aReceivedMessageOnEveryDevice(collectedBy = phone)
                phone.mail.starMailMessage(MESSAGE).orFail("star")
                sealed(phone)
                phone.mail.unstarMailMessage(MESSAGE).orFail("unstar")
                sealed(phone)
                assertTrue(tablet.sessionContext.applyMailLabelAutomatically(MESSAGE, MailLabel.STARRED), "the tablet had no row yet")
                sealed(tablet)

                if (laterFirst) system.sync(tablet, phone) else system.sync(phone, tablet)
                system.syncUntilQuiet()

                everyDevice { device ->
                    val row = entryOn(device)
                    assertFalse(row.applied, "[${device.deviceId}, laterFirst=$laterFirst] the user's removal stands")
                    assertTrue(row.byUser, "[${device.deviceId}, laterFirst=$laterFirst] the user's row won")
                }
                assertAllAgree()
            }
        }
    }

    /** The automatic writer leaves a user's row alone once it has arrived. */
    @Test
    fun anAutomaticApplicationWritesNothingOverAUsersRemovalItHasAlreadyPulled() =
        devices("phone", "tablet") { (phone, tablet) ->
            aReceivedMessageOnEveryDevice(collectedBy = phone)
            phone.mail.starMailMessage(MESSAGE).orFail("star")
            sealed(phone)
            phone.mail.unstarMailMessage(MESSAGE).orFail("unstar")
            sealed(phone)
            system.sync(phone, tablet)
            system.syncUntilQuiet()

            assertFalse(tablet.sessionContext.applyMailLabelAutomatically(MESSAGE, MailLabel.STARRED), "a row is there")
            everyDevice { assertFalse(entryOn(it).applied) }
        }

    // ── two user changes race ───────────────────────────────────────────────

    /** Starred everywhere; the phone takes the star off, then the tablet takes it off and puts it back. */
    @Test
    fun aLaterApplicationBeatsAnEarlierRemoval_inBothPushOrders() {
        for (laterFirst in listOf(false, true)) {
            devices("phone", "tablet") { (phone, tablet) ->
                aStarOnEveryDevice(phone)
                phone.mail.unstarMailMessage(MESSAGE).orFail("unstar on the phone")
                sealed(phone)
                tablet.mail.unstarMailMessage(MESSAGE).orFail("unstar on the tablet")
                sealed(tablet)
                tablet.mail.starMailMessage(MESSAGE).orFail("star on the tablet")
                sealed(tablet)

                if (laterFirst) system.sync(tablet, phone) else system.sync(phone, tablet)
                system.syncUntilQuiet()

                everyDevice { assertTrue(entryOn(it).applied, "[${it.deviceId}, laterFirst=$laterFirst] the later star stands") }
                assertAllAgree()
            }
        }
    }

    /** Starred everywhere; the phone takes the star off and puts it back, then the tablet takes it off. */
    @Test
    fun aLaterRemovalBeatsAnEarlierApplication_inBothPushOrders() {
        for (laterFirst in listOf(false, true)) {
            devices("phone", "tablet") { (phone, tablet) ->
                aStarOnEveryDevice(phone)
                phone.mail.unstarMailMessage(MESSAGE).orFail("unstar on the phone")
                sealed(phone)
                phone.mail.starMailMessage(MESSAGE).orFail("star on the phone")
                sealed(phone)
                tablet.mail.unstarMailMessage(MESSAGE).orFail("unstar on the tablet")
                sealed(tablet)

                if (laterFirst) system.sync(tablet, phone) else system.sync(phone, tablet)
                system.syncUntilQuiet()

                everyDevice { assertFalse(entryOn(it).applied, "[${it.deviceId}, laterFirst=$laterFirst] the later removal stands") }
                assertAllAgree()
            }
        }
    }

    // ── three devices ───────────────────────────────────────────────────────

    /**
     * ⚠ Three writers, every push order: the phone stars, the tablet applies automatically, the
     * laptop stars and then unstars. The laptop's removal is the latest user change, so it wins on
     * every device, and the tablet's automatic row loses to both user rows.
     */
    @Test
    fun threeDevicesConvergeOnTheLatestUserChange_inEveryPushOrder() {
        for (order in listOf(0, 1, 2).permutations()) {
            devices("phone", "tablet", "laptop") { devices ->
                val (phone, tablet, laptop) = devices
                aReceivedMessageOnEveryDevice(collectedBy = phone)
                phone.mail.starMailMessage(MESSAGE).orFail("star on the phone")
                sealed(phone)
                assertTrue(tablet.sessionContext.applyMailLabelAutomatically(MESSAGE, MailLabel.STARRED))
                sealed(tablet)
                laptop.mail.starMailMessage(MESSAGE).orFail("star on the laptop")
                sealed(laptop)
                laptop.mail.unstarMailMessage(MESSAGE).orFail("unstar on the laptop")
                sealed(laptop)

                order.forEach { system.sync(devices[it]) }
                system.syncUntilQuiet()

                everyDevice { device ->
                    val row = entryOn(device)
                    assertFalse(row.applied, "[${device.deviceId}, order=$order] the laptop's later removal stands")
                    assertTrue(row.byUser, "[${device.deviceId}, order=$order]")
                }
                assertAllAgree()
            }
        }
    }

    // ── harness ─────────────────────────────────────────────────────────────

    private lateinit var system: TestSystem

    /** A stepped system of paired devices; the first is the realm's host. */
    private fun devices(vararg names: String, block: suspend (List<TestClient>) -> Unit) = runBlocking {
        val system = TestSystem.builder().stepped().build()
        try {
            this@MailLabelSyncSystemTest.system = system
            val host = system.client(names.first(), TestClientRole.RealmHost)
            host.bootstrapAsHost(deviceName = names.first()).valueOrFail("bootstrapAsHost")
            val joiners = names.drop(1).map { name ->
                system.client(name, TestClientRole.JoiningDevice).also { join(host, it, name) }
            }
            block(listOf(host) + joiners)
        } finally {
            system.shutdown()
        }
    }

    /** The pairing handshake for one more device of a realm [host] already bootstrapped. */
    private suspend fun join(host: TestClient, joiner: TestClient, name: String) {
        host.tenshuClient.syncService.startPairing().valueOrFail("startPairing")
        val uri = PairingUri.parse(assertNotNull(host.syncManager.getPairingString(), "no pairing string on the host"))
        joiner.tenshuClient.syncService.initiatePairing(
            ownerId = uri.ownerId,
            pairingSecret = uri.secret,
            deviceName = name,
            otherDevicePublicKey = uri.hostPairingPublicKey,
        ).valueOrFail("initiatePairing")
        val request = host.tenshuClient.syncService.getPendingPairingRequests()
            .valueOrFail("getPendingPairingRequests")!!.toList().single()
        host.tenshuClient.syncService.approvePairingRequest(request.deviceId.get()).valueOrFail("approvePairingRequest")
        system.syncUntil("$name is paired", devices = listOf(host, joiner)) {
            val status = joiner.tenshuClient.syncService.getPairingStatus(
                pairingSecret = uri.secret,
                otherDevicePublicKey = uri.hostPairingPublicKey,
            )
            status is TResult.Success && status.value?.get() == true
        }
    }

    private val TestClient.mail get() = tenshuClient.mailService

    /** The received message every case starts from, saved the way collecting saves it. */
    private suspend fun aReceivedMessageOnEveryDevice(collectedBy: TestClient) {
        collectedBy.sessionContext.saveData(
            MailMessage.create(
                collectedBy.sessionContext.context,
                MailMessageValues(
                    messageId = MESSAGE,
                    threadId = MESSAGE,
                    origin = MailOrigin.RECEIVED,
                    parties = listOf(MailParty(role = MailParty.Role.FROM, fingerprint = "c0ffee", displayName = "Carol")),
                    subject = "Hello",
                    preview = MailMessageValues.previewOf("Are you there?"),
                    body = "Are you there?",
                    sizeBytes = 14L,
                    security = MailSecurity.CONTACT_SEALED,
                    editedAtEpochMs = SENT,
                    sentAtEpochMs = SENT,
                    receivedAtEpochMs = RECEIVED,
                    folder = MailFolder.INBOX,
                ),
            ),
        )
        system.syncUntil("every device holds the received message") { system.clients.all { messageOn(it) } }
        system.syncUntilQuiet()
        aLaterMillisecond()
    }

    /** The message, starred by the user on [by], on every device. */
    private suspend fun aStarOnEveryDevice(by: TestClient) {
        aReceivedMessageOnEveryDevice(collectedBy = by)
        by.mail.starMailMessage(MESSAGE).orFail("star")
        sealed(by)
        system.syncUntil("every device holds the star") { system.clients.all { entryOrNull(it)?.applied == true } }
        system.syncUntilQuiet()
        aLaterMillisecond()
    }

    /** Returns once every change [device] has made is sealed, and the wall clock has moved on. */
    private suspend fun sealed(device: TestClient) {
        device.koinApp.koin.get<SyncBlockEmitterHolder>().emitter?.awaitEmitIdle()
        aLaterMillisecond()
    }

    private suspend fun aLaterMillisecond() {
        val now = System.currentTimeMillis()
        while (System.currentTimeMillis() <= now) delay(1)
    }

    private fun messageOn(client: TestClient): Boolean = client.sessionContext.database.getData(
        DataId.StringDataId.create(context = client.sessionContext.context, type = MailMessage.ID, keyValue = MESSAGE)
    ) != null

    private fun entryOrNull(client: TestClient): MailLabelEntryValues? = (
        client.sessionContext.database.getData(
            DataId.StringDataId.create(
                context = client.sessionContext.context,
                type = MailLabelEntry.ID,
                keyValue = MailLabelEntry.keyOf(MESSAGE, MailLabel.STARRED),
            )
        ) as? MailLabelEntry
        )?.values()

    private fun entryOn(client: TestClient): MailLabelEntryValues =
        assertNotNull(entryOrNull(client), "[${client.deviceId}] holds the membership row")

    private inline fun everyDevice(check: (TestClient) -> Unit) = system.clients.forEach(check)

    private fun assertAllAgree() {
        val rows = system.clients.map { entryOn(it) }
        assertEquals(1, rows.toSet().size, "every device holds the same membership row: $rows")
    }

    private fun TResult<*>.orFail(what: String) {
        assertTrue(this is TResult.Success<*>, "$what failed: $this")
    }

    private fun <T> List<T>.permutations(): List<List<T>> =
        if (size <= 1) listOf(this) else flatMap { first -> (this - first).permutations().map { listOf(first) + it } }

    private companion object {
        const val MESSAGE = "received-1"
        const val SENT = 1_700_000_000_000L
        const val RECEIVED = 1_700_000_100_000L
    }
}
