package org.tenshu.sync.relay

import org.tenshu.sync.relay.mailbox.PairingOfferRegistry
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * F7: the join flow's response mailbox is bounded in time the way the offer flow's is — a
 * seven-minute serving TTL and a 24-hour consumed marker after the ack. Before this a response
 * nobody acked held an encrypted master-key blob until the relay restarted.
 */
class PairingResponseInboxTest {

    private var now = 5_000_000L
    private val inbox = PairingResponseInbox(nowMs = { now })
    private val hash = "a".repeat(64)
    private val blob = byteArrayOf(1, 2, 3)

    @Test
    fun aPeekCarriesTheQueuedRegistration_soTheRouteRegistersOnDelivery() {
        val reg = PairingResponseInbox.PendingRegistration("owner", "device", byteArrayOf(9, 9), admittedAt = null)
        inbox.post(hash, blob, reg)
        val delivery = inbox.peek(hash)!!
        assertContentEquals(blob, delivery.encryptedKey)
        assertEquals("device", delivery.registration!!.deviceId)
        assertContentEquals(byteArrayOf(9, 9), delivery.registration!!.publicKey)

        now += PAIRING_REQUEST_TTL_MS
        assertNull(inbox.peek(hash), "an expired response hands out no registration either")
    }

    @Test
    fun accountErasure_dropsTheOwnersQueuedResponses_soAPeekCannotReRegisterIntoAnErasedRealm() {
        // Codex review: the queued registration names an owner, so a peek inside the TTL after
        // erasure would otherwise recreate a device registration `DeviceRegistry.eraseOwner` never
        // saw (it was not in the registry yet). Through the mailbox, as AccountErasure calls it.
        val mailbox = SyncMailbox(pairingResponses = inbox)
        val other = "b".repeat(64)
        inbox.post(hash, blob, PairingResponseInbox.PendingRegistration("owner-closed", "joiner", byteArrayOf(1), null))
        inbox.post(other, blob, PairingResponseInbox.PendingRegistration("owner-open", "joiner", byteArrayOf(1), null))

        assertEquals(1, mailbox.eraseOwner("owner-closed"))

        assertNull(inbox.peek(hash), "the erased owner's response — and its registration — is gone")
        assertEquals("owner-open", inbox.peek(other)?.registration?.ownerId, "another owner's is untouched")
    }

    @Test
    fun theTtlIsTheOfferFlows() {
        assertEquals(RelayConfig.PAIRING_OFFER_RESPONSE_TTL_MS, PAIRING_REQUEST_TTL_MS)
    }

    @Test
    fun aResponseIsServedUntilItsTtl_thenNeverAgain() {
        assertEquals(PairingResponseInbox.PostResult.STORED, inbox.post(hash, blob))
        now += PAIRING_REQUEST_TTL_MS - 1
        assertContentEquals(blob, inbox.get(hash), "peek is non-destructive inside the window")
        assertContentEquals(blob, inbox.get(hash))

        now += 1
        assertNull(inbox.get(hash), "at the TTL the response is gone")
        assertEquals(0, inbox.liveCount(), "and reading it dropped the entry")
    }

    @Test
    fun anUnackedResponseIsSweptOnTheWritePath() {
        inbox.post(hash, blob)
        now += PAIRING_REQUEST_TTL_MS + PairingRequestInbox.SWEEP_INTERVAL_MS
        inbox.post("b".repeat(64), blob) // the next write sweeps
        assertEquals(1, inbox.liveCount(), "the abandoned response must not survive to the next restart")
    }

    @Test
    fun anAck_removesTheResponse_andRetiresTheHashFor24h() {
        inbox.post(hash, blob)
        inbox.ack(hash)

        assertNull(inbox.get(hash))
        assertTrue(inbox.isConsumed(hash))
        assertEquals(PairingResponseInbox.PostResult.CONSUMED, inbox.post(hash, blob), "an acked hash cannot be refilled")

        now += PairingOfferRegistry.CONSUMED_RETENTION_MS
        assertFalse(inbox.isConsumed(hash), "the marker lapses with the offer flow's retention")
        inbox.sweep()
        assertEquals(0, inbox.consumedCount())
    }

    @Test
    fun anAckForAHashWithNoResponse_retiresNothing() {
        // The ack route is unauthenticated; an ack must not pre-empt a response yet to come.
        inbox.ack(hash)
        assertFalse(inbox.isConsumed(hash))
        assertEquals(PairingResponseInbox.PostResult.STORED, inbox.post(hash, blob))
    }

    @Test
    fun aRepostBeforeTheAck_replaces() {
        // The host's self-heal retry posts the same response twice.
        inbox.post(hash, byteArrayOf(1))
        assertEquals(PairingResponseInbox.PostResult.STORED, inbox.post(hash, blob))
        assertContentEquals(blob, inbox.get(hash))
    }

    @Test
    fun aRetryRacingTheAck_neverLeavesAConsumedHashServingARefill() {
        // A host retry overlapping the joiner's ack: the retry has read "not consumed" and is about
        // to insert when the ack arrives. Forced, not stressed: the ack is started inside `post`'s
        // window between its consumed check and its insert (`afterConsumedCheck`), and must not be
        // able to finish there. Without the post/ack lock it runs to the end inside the window, the
        // hash is retired, and the retry's insert then serves a refill under a consumed hash.
        val inbox = PairingResponseInbox()
        val hash = "e".repeat(64)
        inbox.post(hash, byteArrayOf(1))
        var ackStateInsideTheWindow: Thread.State? = null
        val ack = Thread { inbox.ack(hash) }
        inbox.afterConsumedCheck = {
            inbox.afterConsumedCheck = null
            ack.start()
            // ⚠ A state, not a time: the ack either parks on the transition's monitor (BLOCKED) or,
            // with nothing to stop it, runs to the end (TERMINATED). Both are reached; neither is guessed.
            while (ack.state != Thread.State.BLOCKED && ack.state != Thread.State.TERMINATED) Thread.onSpinWait()
            ackStateInsideTheWindow = ack.state
        }
        assertEquals(PairingResponseInbox.PostResult.STORED, inbox.post(hash, byteArrayOf(2)), "the retry read \"not consumed\"")
        ack.join()

        assertEquals(
            Thread.State.BLOCKED,
            ackStateInsideTheWindow,
            "an ack completed between a retry's consumed check and its insert: the two are not one transition",
        )
        // The ack ran after the retry's insert, so it retired the refill too.
        assertTrue(inbox.isConsumed(hash))
        assertNull(inbox.get(hash), "consumed, yet still serving a refill")
    }

    /** ⚠ A realm's device can post for a hash it makes up. The oldest goes, so the pairing under way always has room. */
    @Test
    fun oneRealm_holdsOnlySoManyLiveResponses_theOldestGoingFirst() {
        fun hashOf(n: Int) = n.toString().padStart(64, '0')
        fun registration(owner: String) = PairingResponseInbox.PendingRegistration(owner, "device", byteArrayOf(9), null)
        inbox.post("f".repeat(64), blob, registration("someone-else"))
        val most = PairingResponseInbox.MAX_LIVE_RESPONSES_PER_OWNER
        repeat(most + 1) { i ->
            now++
            inbox.post(hashOf(i), blob, registration("owner"))
        }
        assertNull(inbox.get(hashOf(0)))
        assertContentEquals(blob, inbox.get(hashOf(1)))
        assertContentEquals(blob, inbox.get(hashOf(most)))
        assertContentEquals(blob, inbox.get("f".repeat(64)), "another realm's is untouched")

        // Posting one again replaces it, and pushes no other out.
        inbox.post(hashOf(most), blob, registration("owner"))
        assertContentEquals(blob, inbox.get(hashOf(1)))
    }
}
