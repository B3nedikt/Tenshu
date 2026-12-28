package org.tenshu.mail

import org.tenshu.core.Composite
import org.tenshu.core.TByteArray
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.CompositeDataIdProvider
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.number.TInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.byteArray
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.trait.SyncStrategy
import org.tenshu.core.trait.Syncable

/**
 * One of the user's **inbox keys** (`docs/proposals/mail-private-email-service.md` §3.4, §3.10
 * *The inbox*; threat model A51): the X25519 keypair the mail edge seals internet mail to, and the
 * inbox it was made for.
 *
 * Personal-realm `Syncable(Eager)`, so every device of the user can open mail sealed to any of
 * them. One row per key, keyed by [keyId], written once and never changed:
 *
 *  - ⚠⚠ **A key row is never deleted.** A rotated-out key still opens the mail sealed to it while
 *    that mail waits in the inbox, and the edge names the key by its id in each header.
 *  - The **current** key is the newest ([createdAtEpochMs], then [keyId]): the one a device
 *    registers. Two devices that each made a first key before either synced both keep theirs;
 *    both agree on the newest, and every device drains the inbox of every key row
 *    (`MailInboxKey.inboxIdsOf`), so mail sealed to either is read.
 *
 * ⚠⚠ [inboxId] is a random capability, **never the `ownerId`** (§3.2): whoever knows it may read
 * and ack the inbox, and the edge's address registry names it next to a real address.
 */
interface MailInboxKey : Composite {

    override val schema: CompositeSchema get() = Schema

    /** The row key: random, [isValidKeyId], named in every header sealed to this key. */
    val keyId: TString get() = getField(Field.KEY_ID)

    /** The inbox this key was made for: 32 lower-case hex characters, [isValidInboxId]. */
    val inboxId: TString get() = getField(Field.INBOX_ID)

    /** The X25519 public half, 32 bytes: what the edge seals to. */
    val publicKey: TByteArray get() = getField(Field.PUBLIC_KEY)

    /** ⚠⚠ The X25519 private half, 32 bytes. Realm data: ciphertext to every server. */
    val privateKey: TByteArray get() = getField(Field.PRIVATE_KEY)

    /** When the key was made, by the making device's clock. Orders the keys; the newest is current. */
    val createdAtEpochMs: TInteger get() = getField(Field.CREATED_AT_EPOCH_MS)

    companion object {
        const val ID = "tenshu/mail/inboxKey"

        /** Raw length of an inbox id; hex on the wire, as the mail server expects. */
        const val INBOX_ID_BYTES = 16

        /** Raw length of a key id; hex. */
        const val KEY_ID_BYTES = 8

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            // Last writer wins is enough: a row is written once, under a key no other row has.
            traits = listOf(MailInboxKeyDataIdProvider.Schema, Syncable(SyncStrategy.Eager)),
            fields = {
                string(Field.KEY_ID)
                string(Field.INBOX_ID)
                byteArray(Field.PUBLIC_KEY)
                byteArray(Field.PRIVATE_KEY)
                int(Field.CREATED_AT_EPOCH_MS)
            }
        )

        fun create(
            context: TContext,
            keyId: String,
            inboxId: String,
            publicKey: ByteArray,
            privateKey: ByteArray,
            createdAtEpochMs: Long,
        ): MailInboxKey {
            require(isValidKeyId(keyId) && isValidInboxId(inboxId)) { "malformed inbox key id or inbox id" }
            require(publicKey.size == 32 && privateKey.size == 32) { "an inbox key is an X25519 keypair" }
            return context.create(
                type = ID,
                fields = listOf(keyId, inboxId, publicKey, privateKey, createdAtEpochMs),
            )
        }

        /** 32 lower-case hex characters: the form the mail server's routes accept. */
        fun isValidInboxId(inboxId: String): Boolean = isHex(inboxId, INBOX_ID_BYTES * 2)

        /** 16 lower-case hex characters. */
        fun isValidKeyId(keyId: String): Boolean = isHex(keyId, KEY_ID_BYTES * 2)

        private fun isHex(value: String, length: Int): Boolean =
            value.length == length && value.all { it in '0'..'9' || it in 'a'..'f' }

        /** The current key of [keys]: the newest, ties broken by id so every device agrees. */
        fun currentOf(keys: Collection<MailInboxKey>): MailInboxKey? =
            keys.filter { isValidKeyId(it.keyId.get()) && isValidInboxId(it.inboxId.get()) }
                .maxWithOrNull(compareBy<MailInboxKey> { it.createdAtEpochMs.get() }.thenBy { it.keyId.get() })

        /** Every inbox any of [keys] was made for, sorted, so a drain reads each once. */
        fun inboxIdsOf(keys: Collection<MailInboxKey>): List<String> =
            keys.map { it.inboxId.get() }.filter(::isValidInboxId).distinct().sorted()
    }

    object Field {
        const val KEY_ID = "$ID/keyId"
        const val INBOX_ID = "$ID/inboxId"
        const val PUBLIC_KEY = "$ID/publicKey"
        const val PRIVATE_KEY = "$ID/privateKey"
        const val CREATED_AT_EPOCH_MS = "$ID/createdAtEpochMs"
    }
}

interface MailInboxKeyDataIdProvider : CompositeDataIdProvider<MailInboxKey> {

    override val schema: StringDataIdProviderSchema
        get() = Schema

    companion object {
        const val ID = "tenshu/mail/inboxKey/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(
            id = ID,
            fieldRef = MailInboxKey.Field.KEY_ID,
        )
    }
}
