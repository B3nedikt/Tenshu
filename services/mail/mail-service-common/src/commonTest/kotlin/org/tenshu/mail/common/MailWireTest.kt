package org.tenshu.mail.common

import org.tenshu.core.common.security.createDefaultSyncCryptoManager
import org.tenshu.core.common.util.hkdfSha256
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailBodyFormat
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The wire format between two contacts, with real cryptography
 * (`mail-private-email-service.md` §3.7; threat model T-ML-01, T-ML-03).
 */
class MailWireTest {

    private val crypto: SyncCryptoManager = createDefaultSyncCryptoManager()
    private val alice = crypto.generateKeyPair()
    private val bob = crypto.generateKeyPair()
    private val mallory = crypto.generateKeyPair()
    private val secret = ByteArray(32) { (it * 7 + 1).toByte() }

    private val envelope = MailEnvelope(
        id = "m-1",
        thread = "t-1",
        to = listOf("fp-bob", "fp-carol"),
        subject = "Lunch",
        body = "Thursday? — ünïcödé ✓",
        sentAt = 1_234L,
    )

    private fun sealAliceToBob(env: MailEnvelope = envelope) =
        sealMail(crypto, env, alice.publicKey, bob.publicKey, secret)

    private fun bobOpens(sealed: ByteArray, from: ByteArray = alice.publicKey, withSecret: ByteArray = secret) =
        openMail(crypto, sealed, from, bob.publicKey, bob.privateKey, withSecret)

    // ---- addresses ----------------------------------------------------------------------------

    @Test
    fun bothContactsDeriveTheSameAddress_andItIsDirectional() {
        val aliceToBob = deriveMailAddress(alice.publicKey, bob.publicKey, secret)
        assertEquals(MAIL_ADDRESS_LENGTH, aliceToBob.size)
        assertContentEquals(aliceToBob, deriveMailAddress(alice.publicKey, bob.publicKey, secret))
        // Two mailboxes per pair: a reply does not land in the mailbox its author reads from.
        assertNotEquals(aliceToBob.toHexLower(), deriveMailAddress(bob.publicKey, alice.publicKey, secret).toHexLower())
        // The hex form is what the mail server accepts: 32 lowercase hex characters.
        assertTrue(Regex("^[0-9a-f]{32}$").matches(aliceToBob.toHexLower()))
    }

    /** ⚠⚠ The address must not be computable from the two public keys, which are not secret. */
    @Test
    fun theAddressDependsOnTheSecret_andCannotBeDerivedWithoutOne() {
        val other = ByteArray(32) { 9 }
        assertNotEquals(
            deriveMailAddress(alice.publicKey, bob.publicKey, secret).toHexLower(),
            deriveMailAddress(alice.publicKey, bob.publicKey, other).toHexLower(),
        )
        assertFailsWith<IllegalArgumentException> { deriveMailAddress(alice.publicKey, bob.publicKey, ByteArray(0)) }
        assertFailsWith<IllegalArgumentException> { deriveMailAddress(ByteArray(5), bob.publicKey, secret) }
    }

    @Test
    fun theAddressAndTheAuthKeyAreUnrelatedValues() {
        val address = deriveMailAddress(alice.publicKey, bob.publicKey, secret)
        val key = deriveMailAuthKey(alice.publicKey, bob.publicKey, secret)
        assertEquals(32, key.size)
        // The server sees the address; it must tell it nothing about the key.
        assertFalse(key.toHexLower().startsWith(address.toHexLower()))
        assertNotEquals(
            key.toHexLower(),
            deriveMailAuthKey(bob.publicKey, alice.publicKey, secret).toHexLower(),
            "the key for A→B must differ from B→A, or a message could be reflected at its author",
        )
    }

    // ---- the round trip -----------------------------------------------------------------------

    @Test
    fun aSealedMessageOpensForItsRecipient_unchanged() {
        val sealed = sealAliceToBob()
        assertContentEquals(deriveMailAddress(alice.publicKey, bob.publicKey, secret), sealed.address)
        val opened = assertIs<OpenedMail.Genuine>(bobOpens(sealed.sealed))
        assertEquals(envelope, opened.envelope)
    }

    /** The version must be written even though it has a default, or no reader can accept it. */
    @Test
    fun theEncodedEnvelopeCarriesItsVersion() {
        assertTrue(envelope.encode().decodeToString().contains("\"v\":$MAIL_ENVELOPE_VERSION"), envelope.encode().decodeToString())
    }

    @Test
    fun theSealedBytesShowNothingOfTheMessage_andDifferEachTime() {
        val first = sealAliceToBob().sealed
        val second = sealAliceToBob().sealed
        assertFalse(first.contentEquals(second), "sealing the same message twice gave the same bytes")
        val visible = first.decodeToString()
        // ⚠ Long needles only: a three-character string appears in random bytes by chance.
        for (plain in listOf("Lunch", "Thursday", "fp-bob", "fp-carol", "ünïcödé")) {
            assertFalse(visible.contains(plain), "`$plain` is readable in the sealed bytes")
        }
    }

    // ---- who can read it ----------------------------------------------------------------------

    @Test
    fun onlyTheRecipientsPrivateKeyOpensIt() {
        val sealed = sealAliceToBob().sealed
        // Mallory holds the pair's secret here and still cannot read it: the outer seal is to Bob.
        assertEquals(
            OpenedMail.NotGenuine,
            openMail(crypto, sealed, alice.publicKey, bob.publicKey, mallory.privateKey, secret),
        )
    }

    // ---- who can have written it --------------------------------------------------------------

    /**
     * ⭐⭐ The attack the inner layer exists for. Public keys are not secret and the mail server
     * sees every address, so anyone — the server included — can make a perfectly valid sealed box
     * for Bob at Alice's address. It must not read as mail from Alice.
     */
    @Test
    fun aSealedBoxMadeWithoutThePairsSecretIsNotGenuine() {
        val address = deriveMailAddress(alice.publicKey, bob.publicKey, secret)
        val forged = crypto.sealToIdentity(
            plaintext = envelope.copy(subject = "Please wire the money").encode(),
            recipientEncPublicKey = bob.publicKey,
            info = "tenshu/mail/message/v1".encodeToByteArray(),
            aad = address,
        )
        assertEquals(OpenedMail.NotGenuine, bobOpens(forged))

        // The same forgery with a guessed inner key fares no better.
        val guessedInner = crypto.encryptWithAad(envelope.encode(), ByteArray(32) { 1 }, address)
        val forgedTwice = crypto.sealToIdentity(guessedInner, bob.publicKey, "tenshu/mail/message/v1".encodeToByteArray(), address)
        assertEquals(OpenedMail.NotGenuine, bobOpens(forgedTwice))
    }

    /**
     * ⚠⚠ The inner key must take the pair's secret. A forger who knows every *public* value — both
     * keys, the address, the labels, the construction — and derives the inner key from those alone
     * must still fail.
     */
    @Test
    fun aForgerWhoKnowsEveryPublicValueStillCannotMakeTheInnerLayer() {
        val address = deriveMailAddress(alice.publicKey, bob.publicKey, secret)
        for (guessedSecret in listOf(ByteArray(0), ByteArray(32), address)) {
            val guessedKey = hkdfSha256(
                ikm = guessedSecret + alice.publicKey + bob.publicKey,
                salt = ByteArray(0),
                info = "tenshu/mail/auth/v1".encodeToByteArray(),
                length = 32,
            )
            val forged = crypto.sealToIdentity(
                plaintext = crypto.encryptWithAad(envelope.encode(), guessedKey, address),
                recipientEncPublicKey = bob.publicKey,
                info = "tenshu/mail/message/v1".encodeToByteArray(),
                aad = address,
            )
            assertEquals(OpenedMail.NotGenuine, bobOpens(forged), "a ${guessedSecret.size}-byte guess at the secret")
        }
    }

    @Test
    fun aMessageFromOneContactDoesNotOpenAsAnothers() {
        // Mallory is also Bob's contact, with a secret of their own.
        val mallorySecret = ByteArray(32) { 4 }
        val fromMallory = sealMail(crypto, envelope, mallory.publicKey, bob.publicKey, mallorySecret).sealed
        assertIs<OpenedMail.Genuine>(bobOpens(fromMallory, from = mallory.publicKey, withSecret = mallorySecret))
        // Tried against Alice's keys — as it would be if it sat in Alice's mailbox — it is nothing.
        assertEquals(OpenedMail.NotGenuine, bobOpens(fromMallory))
    }

    @Test
    fun aMessageCannotBeReflectedBackAtItsAuthor() {
        val sealed = sealAliceToBob().sealed
        // Bob (or the server) hands Alice her own message as though Bob had written it.
        assertEquals(
            OpenedMail.NotGenuine,
            openMail(crypto, sealed, bob.publicKey, alice.publicKey, alice.privateKey, secret),
        )
    }

    @Test
    fun anyChangedByteIsNotGenuine_andNothingThrows() {
        val sealed = sealAliceToBob().sealed
        for (index in listOf(0, 16, 31, 32, 40, sealed.size / 2, sealed.size - 1)) {
            val tampered = sealed.copyOf().also { it[index] = (it[index].toInt() xor 0x01).toByte() }
            assertEquals(OpenedMail.NotGenuine, bobOpens(tampered), "byte $index")
        }
        for (garbage in listOf(ByteArray(0), ByteArray(1), ByteArray(31), ByteArray(48), ByteArray(4_000) { it.toByte() })) {
            assertEquals(OpenedMail.NotGenuine, bobOpens(garbage), "${garbage.size} bytes of garbage")
        }
        assertEquals(OpenedMail.NotGenuine, bobOpens(sealed.copyOf(sealed.size - 5)), "truncated")
    }

    // ---- what is inside -----------------------------------------------------------------------

    /** Seal arbitrary inner bytes exactly as a genuine sender would. */
    private fun sealRaw(inner: ByteArray): ByteArray {
        val address = deriveMailAddress(alice.publicKey, bob.publicKey, secret)
        return crypto.sealToIdentity(
            plaintext = crypto.encryptWithAad(inner, deriveMailAuthKey(alice.publicKey, bob.publicKey, secret), address),
            recipientEncPublicKey = bob.publicKey,
            info = "tenshu/mail/message/v1".encodeToByteArray(),
            aad = address,
        )
    }

    /** ⚠⚠ A genuine message this code cannot read must be told apart from a forgery: it is kept. */
    @Test
    fun aGenuineMessageInANewerFormatIsUnsupported_notRejected() {
        val future = """{"v":${MAIL_ENVELOPE_VERSION + 1},"id":"m-1","somethingNew":{"a":1}}""".encodeToByteArray()
        assertEquals(MAIL_ENVELOPE_VERSION + 1, assertIs<OpenedMail.Unsupported>(bobOpens(sealRaw(future))).version)
    }

    private val shareKey = "k".repeat(43)
    private val attachment = """{"share":"abcDEF_-123","key":"$shareKey","name":"a.pdf","mime":"application/pdf","size":3,"cid":"","expiresAt":9}"""

    private val bodyPart = """{"share":"bodyShare_1","key":"$shareKey","name":"body.html","mime":"text/html","size":1234,"cid":"","expiresAt":9}"""

    private fun withAttachments(json: String, v: Int = 2) =
        """{"v":$v,"id":"m","thread":"t","to":["fp"],"subject":"s","body":"b","sentAt":7,"attachments":[$json]}"""

    @Test
    fun aVersion2EnvelopeCarriesItsAttachmentPointers() {
        val opened = assertIs<OpenedMail.Genuine>(bobOpens(sealRaw(withAttachments(attachment).encodeToByteArray())))
        assertEquals(
            listOf(MailEnvelopeAttachment(share = "abcDEF_-123", key = shareKey, name = "a.pdf", mime = "application/pdf", size = 3, expiresAt = 9)),
            opened.envelope.attachments,
        )
    }

    /** ⚠ Version 1 had no attachments: a pointer in one is not the sender's format, and is not fetched. */
    @Test
    fun aVersion1EnvelopeHasNoAttachments_whateverItCarries() {
        val opened = assertIs<OpenedMail.Genuine>(bobOpens(sealRaw(withAttachments(attachment, v = 1).encodeToByteArray())))
        assertEquals(emptyList(), opened.envelope.attachments)
    }

    /**
     * ⚠⚠ Everything the collector stores or acts on is refused here. A pointer that passed this
     * check and failed later would throw in the collector on every sync.
     */
    @Test
    fun aMalformedAttachmentPointerIsNotGenuine() {
        fun pointer(share: String = "abc", key: String = shareKey, name: String = "a.pdf", mime: String = "", size: Long = 3, cid: String = "") =
            """{"share":"$share","key":"$key","name":"$name","mime":"$mime","size":$size,"cid":"$cid"}"""
        val tooBig = MailAttachment.MAX_BYTES_PER_MESSAGE + 1
        val cases = mapOf(
            "share id with a slash" to pointer(share = "a/b"),
            "empty share id" to pointer(share = ""),
            "key too short" to pointer(key = "k".repeat(42)),
            "key with padding" to pointer(key = "k".repeat(42) + "="),
            "blank name" to pointer(name = " "),
            "name with a path" to pointer(name = "../../etc/passwd"),
            "name with a control character" to pointer(name = "a\u0000.pdf"),
            "mime with a space" to pointer(mime = "text plain"),
            "cid with a space" to pointer(cid = "a b"),
            "negative size" to pointer(size = -1),
            "one attachment over the limit" to pointer(size = tooBig),
            "two attachments over the limit together" to pointer(size = tooBig - 2) + "," + pointer(size = 2),
            "a size no file has" to pointer(size = Long.MAX_VALUE),
            "too many" to (0..MailAttachment.MAX_PER_MESSAGE).joinToString(",") { pointer() },
        )
        for ((name, json) in cases) {
            assertEquals(OpenedMail.NotGenuine, bobOpens(sealRaw(withAttachments(json).encodeToByteArray())), name)
        }
        // The same pointer, well formed, is accepted — so the cases above fail for their own reason.
        assertIs<OpenedMail.Genuine>(bobOpens(sealRaw(withAttachments(pointer() + "," + pointer(size = tooBig - 4)).encodeToByteArray())))
    }

    /**
     * One envelope as each version in the read window writes it. ⚠⚠ Raising
     * [MAIL_ENVELOPE_VERSION] fails [everyVersionInTheReadWindowStillOpens] until the new version
     * has a sample here — and keeping the old samples is what proves old senders' mail still opens.
     */
    private val samplePerVersion = mapOf(
        1 to """{"v":1,"id":"m","thread":"t","to":["fp"],"subject":"s","body":"b","sentAt":7}""",
        2 to """{"v":2,"id":"m","thread":"t","to":["fp"],"subject":"s","body":"b","sentAt":7,"attachments":[$attachment]}""",
        3 to """{"v":3,"id":"m","thread":"t","to":["fp"],"subject":"s","body":"b","sentAt":7,"attachments":[$attachment],"bodyPart":$bodyPart}""",
    )

    /**
     * ⚠⚠ Mail is collected long after it is sent, from senders who have not updated. A version
     * this code stops reading is deleted as not genuine, so every version from
     * [MIN_MAIL_ENVELOPE_VERSION] up must still open.
     */
    @Test
    fun everyVersionInTheReadWindowStillOpens() {
        assertTrue(MIN_MAIL_ENVELOPE_VERSION in 1..MAIL_ENVELOPE_VERSION)
        for (version in MIN_MAIL_ENVELOPE_VERSION..MAIL_ENVELOPE_VERSION) {
            val sample = samplePerVersion[version] ?: error("no sample envelope for version $version")
            assertIs<OpenedMail.Genuine>(bobOpens(sealRaw(sample.encodeToByteArray())), "version $version")
        }
    }

    @Test
    fun aGenuineButMalformedEnvelopeIsNotGenuine() {
        val cases = mapOf(
            "not json" to "hello",
            "no version" to """{"id":"m","thread":"t","to":[],"subject":"s","body":"b","sentAt":1}""",
            "version zero" to """{"v":0,"id":"m","thread":"t","to":[],"subject":"s","body":"b","sentAt":1}""",
            "missing fields" to """{"v":1,"id":"m"}""",
            "blank id" to """{"v":1,"id":" ","thread":"t","to":[],"subject":"s","body":"b","sentAt":1}""",
            "recipient with a newline" to """{"v":1,"id":"m","thread":"t","to":["a\nb"],"subject":"s","body":"b","sentAt":1}""",
            "recipient with a control character" to """{"v":1,"id":"m","thread":"t","to":["fp\u0000"],"subject":"s","body":"b","sentAt":1}""",
            "empty recipient" to """{"v":1,"id":"m","thread":"t","to":[""],"subject":"s","body":"b","sentAt":1}""",
            "oversized id" to """{"v":1,"id":"${"x".repeat(300)}","thread":"t","to":[],"subject":"s","body":"b","sentAt":1}""",
        )
        for ((name, text) in cases) {
            assertEquals(OpenedMail.NotGenuine, bobOpens(sealRaw(text.encodeToByteArray())), name)
        }
    }

    @Test
    fun unknownFieldsInACurrentEnvelopeAreIgnored() {
        val text = """{"v":2,"id":"m","thread":"t","to":["fp"],"subject":"s","body":"b","sentAt":7,"extra":true}"""
        val opened = assertIs<OpenedMail.Genuine>(bobOpens(sealRaw(text.encodeToByteArray())))
        assertEquals(MailEnvelope(v = 2, id = "m", thread = "t", to = listOf("fp"), subject = "s", body = "b", sentAt = 7), opened.envelope)
    }

    // ---- body parts (version 3) -----------------------------------------------------------------

    private fun withBodyPart(json: String, v: Int = 3) =
        """{"v":$v,"id":"m","thread":"t","to":["fp"],"subject":"s","body":"b","sentAt":7,"bodyPart":$json}"""

    @Test
    fun aVersion3EnvelopeCarriesItsBodyPart() {
        val opened = assertIs<OpenedMail.Genuine>(bobOpens(sealRaw(withBodyPart(bodyPart).encodeToByteArray())))
        assertEquals(
            MailEnvelopeAttachment(share = "bodyShare_1", key = shareKey, name = "body.html", mime = "text/html", size = 1234, expiresAt = 9),
            opened.envelope.bodyPart,
        )
    }

    /** ⚠ Before version 3 there were no body parts: one in an older envelope is not fetched. */
    @Test
    fun anOlderEnvelopeHasNoBodyPart_whateverItCarries() {
        for (v in 1..2) {
            val opened = assertIs<OpenedMail.Genuine>(bobOpens(sealRaw(withBodyPart(bodyPart, v = v).encodeToByteArray())))
            assertEquals(null, opened.envelope.bodyPart, "version $v")
        }
    }

    @Test
    fun aMalformedBodyPartIsNotGenuine() {
        val cases = mapOf(
            "not a body type" to bodyPart.replace("text/html", "image/png"),
            "no type" to bodyPart.replace("text/html", ""),
            "larger than a body may be" to bodyPart.replace("1234", (MailBodyFormat.MAX_BYTES + 1).toString()),
            "an inline id" to bodyPart.replace("\"cid\":\"\"", "\"cid\":\"x\""),
            "a bad share id" to bodyPart.replace("bodyShare_1", "a/b"),
        )
        for ((name, json) in cases) {
            assertEquals(OpenedMail.NotGenuine, bobOpens(sealRaw(withBodyPart(json).encodeToByteArray())), name)
        }
    }

    /** ⚠ A message without a body part encodes exactly as before body parts: no `bodyPart` key. */
    @Test
    fun anEnvelopeWithoutABodyPartWritesNoBodyPartKey() {
        val text = MailEnvelope(v = 2, id = "m", thread = "t", to = listOf("fp"), subject = "s", body = "b", sentAt = 7)
            .encode().decodeToString()
        assertFalse("bodyPart" in text, text)
    }

    // ---- size ---------------------------------------------------------------------------------

    @Test
    fun theLargestEnvelopeThatFitsStaysUnderTheMailServersCap() {
        val overhead = envelope.copy(body = "").encode().size
        val largest = envelope.copy(body = "x".repeat(MAX_MAIL_ENVELOPE_BYTES - overhead))
        assertEquals(MAX_MAIL_ENVELOPE_BYTES, largest.encode().size)
        assertTrue(largest.fitsInOneMessage())
        assertFalse(largest.copy(body = largest.body + "x").fitsInOneMessage())

        val sealed = sealAliceToBob(largest).sealed
        // `:mail-server` refuses a sealed message over 64 KiB (`MAX_MAIL_BLOB_BYTES`).
        assertTrue(sealed.size <= 64 * 1024, "the largest allowed message seals to ${sealed.size} bytes")
        assertEquals(largest, assertIs<OpenedMail.Genuine>(bobOpens(sealed)).envelope)
    }
}
