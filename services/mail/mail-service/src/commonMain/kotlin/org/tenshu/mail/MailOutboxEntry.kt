package org.tenshu.mail

import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.CompositeDataIdProvider
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.number.TInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.trait.SyncStrategy
import org.tenshu.core.trait.Syncable

/**
 * One delivery still owed: a sent [MailMessage] that has not yet reached one of its recipients'
 * mailboxes (`docs/proposals/mail-private-email-service.md` §3.7).
 *
 * Sending is two steps on purpose. `SendMailMessage` is a local write: it fixes the message and
 * writes one of these per recipient. `SyncMail` does the network part, and deletes an entry once
 * the mail server has stored that copy. So a message "sent" on a plane is delivered when the
 * device is next online, and a failed post is retried, not lost.
 *
 * A message with any entry left is still being delivered; one with a [State.FAILED] entry could
 * not be delivered to that recipient.
 *
 * `Syncable(Eager)`: any of the user's devices can finish a delivery another one started.
 * ⚠ Two devices may therefore post the same copy. That is harmless: the recipient files a message
 * under a key derived from its id, so the second copy overwrites nothing and adds nothing.
 */
interface MailOutboxEntry : Composite {

    override val schema: CompositeSchema get() = Schema

    /** [idFor] of the two fields below: one entry per message per recipient. */
    val entryId: TString get() = getField(Field.ENTRY_ID)

    val messageId: TString get() = getField(Field.MESSAGE_ID)

    /**
     * The recipient's contact key fingerprint; or, for mail sent from one of the user's accounts at
     * another provider, [forAccount] of that account: one entry for every recipient, since the
     * account's SMTP server takes them all in one transaction (§3.11 *Sending from an account*).
     */
    val recipientFingerprint: TString get() = getField(Field.RECIPIENT_FINGERPRINT)

    val queuedAtEpochMs: TInteger get() = getField(Field.QUEUED_AT_EPOCH_MS)

    /** One of [State]. */
    val state: TString get() = getField(Field.STATE)

    /** One of [Failure] when [state] is [State.FAILED], else `""`. */
    val failure: TString get() = getField(Field.FAILURE)

    companion object {
        const val ID = "tenshu/mail/outboxEntry"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            traits = listOf(MailOutboxEntryDataIdProvider.Schema, Syncable(SyncStrategy.Eager)),
            fields = {
                string(Field.ENTRY_ID)
                string(Field.MESSAGE_ID)
                string(Field.RECIPIENT_FINGERPRINT)
                int(Field.QUEUED_AT_EPOCH_MS)
                string(Field.STATE)
                string(Field.FAILURE)
            }
        )

        /** ⚠ A fingerprint is hex and cannot contain the separator, so the split is unambiguous. */
        fun idFor(messageId: String, recipientFingerprint: String): String = "$recipientFingerprint|$messageId"

        /**
         * What [recipientFingerprint] holds for mail sent from the account [accountId]: the device
         * holding that account's login sends it. ⚠ Never hex, so never a contact's fingerprint.
         */
        fun forAccount(accountId: String): String = "$ACCOUNT_PREFIX$accountId"

        /** The account [recipient] names, or `null` for a contact's fingerprint. */
        fun accountIdOf(recipient: String): String? = recipient.removePrefix(ACCOUNT_PREFIX).takeIf { recipient.startsWith(ACCOUNT_PREFIX) }

        private const val ACCOUNT_PREFIX = "ACCOUNT;"

        fun create(
            context: TContext,
            messageId: String,
            recipientFingerprint: String,
            queuedAtEpochMs: Long,
            state: String = State.PENDING,
            failure: String = "",
        ): MailOutboxEntry = context.create(
            type = ID,
            fields = listOf(
                idFor(messageId, recipientFingerprint),
                messageId,
                recipientFingerprint,
                queuedAtEpochMs,
                state,
                failure,
            ),
        )
    }

    object Field {
        const val ENTRY_ID = "$ID/entryId"
        const val MESSAGE_ID = "$ID/messageId"
        const val RECIPIENT_FINGERPRINT = "$ID/recipientFingerprint"
        const val QUEUED_AT_EPOCH_MS = "$ID/queuedAtEpochMs"
        const val STATE = "$ID/state"
        const val FAILURE = "$ID/failure"
    }

    object State {
        /** Not delivered yet; `SyncMail` will try, and try again. */
        const val PENDING = "PENDING"

        /** Will not be retried. The entry stays so the app can say which recipient was not reached. */
        const val FAILED = "FAILED"
    }

    /** Why a delivery was given up. Wire-stable codes; the app writes the sentence. */
    object Failure {
        /** The recipient is no longer a contact this user can mail. */
        const val NO_CONTACT = "no-contact"

        /** The mail server refused the message as too large. */
        const val TOO_LARGE = "too-large"

        /** The account's SMTP server refused the sender, a recipient or the message, for good. */
        const val REFUSED = "refused"

        /** The account it was to be sent from was removed, or cannot send. */
        const val NO_ACCOUNT = "no-account"

        /** The account's SMTP server did not take it after several tries. */
        const val GAVE_UP = "gave-up"

        /**
         * The session with the account's SMTP server broke after the message was handed over: it
         * may have been delivered, and is not sent again on its own.
         */
        const val UNKNOWN = "unknown"
    }
}

val Entity<out MailOutboxEntry>.entryId: TString get() = getFieldValue(MailOutboxEntry.Field.ENTRY_ID)

val Entity<out MailOutboxEntry>.messageId: TString get() = getFieldValue(MailOutboxEntry.Field.MESSAGE_ID)

val Entity<out MailOutboxEntry>.recipientFingerprint: TString
    get() = getFieldValue(MailOutboxEntry.Field.RECIPIENT_FINGERPRINT)

val Entity<out MailOutboxEntry>.queuedAtEpochMs: TInteger
    get() = getFieldValue(MailOutboxEntry.Field.QUEUED_AT_EPOCH_MS)

val Entity<out MailOutboxEntry>.state: TString get() = getFieldValue(MailOutboxEntry.Field.STATE)

val Entity<out MailOutboxEntry>.failure: TString get() = getFieldValue(MailOutboxEntry.Field.FAILURE)

interface MailOutboxEntryDataIdProvider : CompositeDataIdProvider<MailOutboxEntry> {

    override val schema: StringDataIdProviderSchema
        get() = Schema

    companion object {
        const val ID = "tenshu/mail/outboxEntry/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(
            id = ID,
            fieldRef = MailOutboxEntry.Field.ENTRY_ID,
        )
    }
}
