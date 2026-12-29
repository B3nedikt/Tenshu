package org.tenshu.mail.common

import org.tenshu.core.common.security.createDefaultSyncCryptoManager
import org.tenshu.core.security.SyncCryptoManager
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertFailsWith

/**
 * The inbox format, with real cryptography (`mail-private-email-service.md` §3.10 *What the edge
 * stores*; threat model A52, T-ML-13).
 */
class MailInboxWireTest {

    private val crypto: SyncCryptoManager = createDefaultSyncCryptoManager()
    private val inboxKey = crypto.generateKeyPair()
    private val otherKey = crypto.generateKeyPair()
    private val inboxId = "00112233445566778899aabbccddeeff"
    private val keyId = "0011223344556677"
    private val envelope = InboxEnvelope(mailFrom = "a@example.org", rcptTo = "me@tenshu.example", spf = "pass", dkim = "pass", dmarc = "pass", spamScore = 1.5)

    private fun seal(raw: ByteArray, inbox: String = inboxId) =
        sealInboxDelivery(crypto, raw, inbox, keyId, inboxKey.publicKey, envelope, arrivedAt = 1_000L)

    private fun open(frame: ByteArray, inbox: String = inboxId, key: ByteArray? = inboxKey.privateKey) =
        openInboxHeader(crypto, frame, inbox) { id -> key.takeIf { id == keyId } }

    @Test
    fun aSealedDeliveryOpensToTheSameBytes_acrossChunks() {
        val raw = ByteArray(INBOX_CHUNK_BYTES * 2 + 17) { (it % 251).toByte() }
        val sealed = seal(raw)
        assertEquals(3, sealed.chunks.size)
        val header = assertIs<OpenedInboxHeader.Opened>(open(sealed.header)).header
        assertEquals(sealed.deliveryId, header.deliveryId)
        assertEquals("me@tenshu.example", header.rcptTo)
        assertEquals("pass", header.dmarc)
        assertEquals(1_000L, header.arrivedAt)
        assertContentEquals(raw, openInboxChunks(crypto, header, sealed.chunks))
    }

    @Test
    fun theRegisteredAddressIsSealedBesideRcptTo() {
        val withIt = InboxEnvelope(mailFrom = "a@example.org", rcptTo = "Ana.B+news@tenshu.example", registered = "anab@tenshu.example")
        val sealed = sealInboxDelivery(crypto, "x".encodeToByteArray(), inboxId, keyId, inboxKey.publicKey, withIt, arrivedAt = 1_000L)
        val header = assertIs<OpenedInboxHeader.Opened>(open(sealed.header)).header
        assertEquals("Ana.B+news@tenshu.example", header.rcptTo, "RCPT TO stays as the sender gave it")
        assertEquals("anab@tenshu.example", header.registered)
        // An envelope that names none (the M1a test edge's) seals an empty one, which opens.
        assertEquals("", assertIs<OpenedInboxHeader.Opened>(open(seal("x".encodeToByteArray()).header)).header.registered)
        val tooLong = InboxEnvelope(mailFrom = "a@b", rcptTo = "me@tenshu.example", registered = "a".repeat(250) + "@example.org")
        assertFailsWith<IllegalArgumentException> { sealInboxDelivery(crypto, "x".encodeToByteArray(), inboxId, keyId, inboxKey.publicKey, tooLong, arrivedAt = 1_000L) }
    }

    @Test
    fun aDmarcPass_holdsOnlyForTheDomainItWasGivenFor() {
        fun result(dmarc: String, domain: String, shown: String?): String {
            val sealed = sealInboxDelivery(crypto, "x".encodeToByteArray(), inboxId, keyId, inboxKey.publicKey, InboxEnvelope(mailFrom = "", rcptTo = "me@tenshu.example", dmarc = dmarc, dmarcDomain = domain), arrivedAt = 1_000L)
            return assertIs<OpenedInboxHeader.Opened>(open(sealed.header)).header.dmarcResultFor(shown)
        }
        assertEquals("pass", result("pass", "bank.example", "ceo@Bank.Example"))
        assertEquals("pass", result("pass", "bank.example", "ceo@mail.bank.example"), "a policy covers its subdomains")
        for (shown in listOf("ceo@bank.example", "ceo@notevil.example", "ceo@example", "evil.example", "", null)) {
            assertEquals("none", result("pass", "evil.example", shown), "$shown")
        }
        assertEquals("none", result("pass", "mail.bank.example", "ceo@bank.example"), "never upwards")
        assertEquals("none", result("pass", "", "ceo@bank.example"), "an edge that names no domain")
        assertEquals("fail", result("fail", "", "ceo@bank.example"))
        assertFailsWith<IllegalArgumentException> { result("pass", "a".repeat(254), "a@b") }
    }

    @Test
    fun aLowOrderPoint_isNoUsableKey() {
        assertEquals(true, isUsableInboxKey(crypto, inboxKey.publicKey))
        for (bad in listOf(ByteArray(32), ByteArray(32).also { it[0] = 1 }, ByteArray(0), inboxKey.publicKey.copyOf(31))) {
            assertEquals(false, isUsableInboxKey(crypto, bad))
        }
    }

    @Test
    fun eachDeliveryHasItsOwnIdAndKey() {
        val raw = "hello".encodeToByteArray()
        val a = seal(raw)
        val b = seal(raw)
        assertNotEquals(a.deliveryId, b.deliveryId)
        assertNotEquals(deliveredMailMessageId(a.deliveryId), deliveredMailMessageId(b.deliveryId))
        val ha = assertIs<OpenedInboxHeader.Opened>(open(a.header)).header
        // B's chunk does not open under A's header: another key and another delivery id.
        assertNull(openInboxChunks(crypto, ha, b.chunks))
    }

    @Test
    fun whatEveryDeviceWouldRefuse_isRefusedWhenSealing() {
        val raw = "x".encodeToByteArray()
        val long = "a".repeat(250) + "@example.org"
        for (bad in listOf(InboxEnvelope(mailFrom = long, rcptTo = "me@tenshu.example"), InboxEnvelope(mailFrom = "a@b", rcptTo = long), InboxEnvelope(mailFrom = "a@b", rcptTo = "me@tenshu.example", dkim = "temperror (dns) x"))) {
            assertFailsWith<IllegalArgumentException> { sealInboxDelivery(crypto, raw, inboxId, keyId, inboxKey.publicKey, bad, arrivedAt = 1_000L) }
        }
        assertFailsWith<IllegalArgumentException> { sealInboxDelivery(crypto, raw, inboxId, keyId, inboxKey.publicKey, envelope, arrivedAt = 0L) }
    }

    @Test
    fun aFrameVersionOf128OrMore_isNewer() {
        val sealed = seal("x".encodeToByteArray())
        assertEquals(OpenedInboxHeader.Newer, open(sealed.header.copyOf().also { it[0] = 0x80.toByte() }))
    }

    @Test
    fun anUnknownKeyIdIsNoKey() {
        val sealed = seal("x".encodeToByteArray())
        val opened = openInboxHeader(crypto, sealed.header, inboxId) { null }
        assertEquals(keyId, assertIs<OpenedInboxHeader.NoKey>(opened).keyId)
    }

    @Test
    fun theWrongKeyOrInboxIsUnreadable() {
        val sealed = seal("x".encodeToByteArray())
        assertEquals(OpenedInboxHeader.Unreadable, open(sealed.header, key = otherKey.privateKey))
        // A header moved to another inbox does not open there: the inbox id is in its AAD.
        assertEquals(OpenedInboxHeader.Unreadable, open(sealed.header, inbox = "ffeeddccbbaa99887766554433221100"))
        assertEquals(OpenedInboxHeader.Unreadable, open(ByteArray(0)))
        assertEquals(OpenedInboxHeader.Unreadable, open(byteArrayOf(1)))
        val tampered = sealed.header.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertEquals(OpenedInboxHeader.Unreadable, open(tampered))
    }

    @Test
    fun aNewerFrameIsNewer() {
        val sealed = seal("x".encodeToByteArray())
        val newer = sealed.header.copyOf().also { it[0] = (INBOX_FRAME_VERSION + 1).toByte() }
        assertEquals(OpenedInboxHeader.Newer, open(newer))
    }

    @Test
    fun aMissingReorderedOrTamperedChunkFails() {
        val raw = ByteArray(INBOX_CHUNK_BYTES + 5) { it.toByte() }
        val sealed = seal(raw)
        val header = assertIs<OpenedInboxHeader.Opened>(open(sealed.header)).header
        assertNull(openInboxChunks(crypto, header, listOf(sealed.chunks[0], null)))
        assertNull(openInboxChunks(crypto, header, sealed.chunks.take(1)))
        assertNull(openInboxChunks(crypto, header, sealed.chunks.reversed()))
        val bad = sealed.chunks[1].copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        assertNull(openInboxChunks(crypto, header, listOf(sealed.chunks[0], bad)))
    }

    @Test
    fun theDeliveredIdIsStableAndNotTheDeliveryId() {
        val id = "0123456789abcdef0123456789abcdef"
        assertEquals(deliveredMailMessageId(id), deliveredMailMessageId(id))
        assertNotEquals(id, deliveredMailMessageId(id))
        assertEquals(64, deliveredMailMessageId(id).length)
    }
}
