package org.tenshu.mail

import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.number.TInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.string

/**
 * What one `SyncMail` run did. Transient: an operation's return value, never stored.
 *
 * ⚠ The two halves fail independently and report separately. Sending needs a credential and
 * collecting does not, so a device that cannot send can still receive.
 */
interface MailSyncResult : Composite {

    override val schema: CompositeSchema get() = Schema

    /** Copies the mail server stored in this run. */
    val delivered: TInteger get() = getField(Field.DELIVERED)

    /** Copies still owed after this run. */
    val pending: TInteger get() = getField(Field.PENDING)

    /** Copies given up in this run (`MailOutboxEntry.State.FAILED`). */
    val failed: TInteger get() = getField(Field.FAILED)

    /** New messages written to the inbox in this run. */
    val received: TInteger get() = getField(Field.RECEIVED)

    /**
     * Queued blobs that were not genuine mail from the contact whose mailbox they sat in, and
     * were dropped. ⚠ Not an error to show the user as one: it is what an attacker's attempt looks
     * like when it fails.
     */
    val rejected: TInteger get() = getField(Field.REJECTED)

    /** Genuine messages in a format newer than this app understands; left on the server. */
    val deferred: TInteger get() = getField(Field.DEFERRED)

    /**
     * Internet mail left on the server for another device or a later run (§3.10's failure table):
     * sealed to a key this device does not hold yet, unreadable, or with a chunk missing or a
     * wrong hash. ⚠ Not lost: it stays queued until a device can store it, or it expires.
     */
    val held: TInteger get() = getField(Field.HELD)

    /** Attachments whose bytes this device fetched in this run. */
    val attachmentsFetched: TInteger get() = getField(Field.ATTACHMENTS_FETCHED)

    /** One of [Outcome]: how far the send half got. */
    val sendOutcome: TString get() = getField(Field.SEND_OUTCOME)

    /** One of [Outcome]: how far the collect half got. */
    val collectOutcome: TString get() = getField(Field.COLLECT_OUTCOME)

    companion object {
        const val ID = "tenshu/mail/syncResult"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            fields = {
                int(Field.DELIVERED)
                int(Field.PENDING)
                int(Field.FAILED)
                int(Field.RECEIVED)
                int(Field.REJECTED)
                int(Field.DEFERRED)
                int(Field.HELD)
                int(Field.ATTACHMENTS_FETCHED)
                string(Field.SEND_OUTCOME)
                string(Field.COLLECT_OUTCOME)
            }
        )

        fun create(
            context: TContext,
            delivered: Int,
            pending: Int,
            failed: Int,
            received: Int,
            rejected: Int,
            deferred: Int,
            held: Int,
            attachmentsFetched: Int,
            sendOutcome: String,
            collectOutcome: String,
        ): MailSyncResult = context.create(
            type = ID,
            fields = listOf(
                delivered.toLong(),
                pending.toLong(),
                failed.toLong(),
                received.toLong(),
                rejected.toLong(),
                deferred.toLong(),
                held.toLong(),
                attachmentsFetched.toLong(),
                sendOutcome,
                collectOutcome,
            ),
        )
    }

    object Field {
        const val DELIVERED = "$ID/delivered"
        const val PENDING = "$ID/pending"
        const val FAILED = "$ID/failed"
        const val RECEIVED = "$ID/received"
        const val REJECTED = "$ID/rejected"
        const val DEFERRED = "$ID/deferred"
        const val HELD = "$ID/held"
        const val ATTACHMENTS_FETCHED = "$ID/attachmentsFetched"
        const val SEND_OUTCOME = "$ID/sendOutcome"
        const val COLLECT_OUTCOME = "$ID/collectOutcome"
    }

    /** Wire-stable codes; the app writes the sentence. */
    object Outcome {
        /** Ran to the end. */
        const val COMPLETE = "complete"

        /** The mail server could not be reached; what was not done stays owed. */
        const val OFFLINE = "offline"

        /** The mail server refused this device's sending credential. */
        const val NOT_ENTITLED = "not-entitled"

        /**
         * This device has no sending credential to present, so it posted nothing; another of the
         * user's devices that has one delivers what is owed. Reported only when a sent message's
         * copy is still owed after the run: a device with nothing to send reports [COMPLETE].
         *
         * ⚠ "No credential" is all a host's token provider says. It is the lasting state of a
         * paired device with no account session, and also the passing one of a signed-in device
         * whose account server could not be reached before it held a token. The app's sentence
         * must cover both.
         */
        const val NOT_SIGNED_IN = "not-signed-in"

        /** This device's keys are locked or absent, so nothing could be sealed or opened. */
        const val LOCKED = "locked"

        /**
         * Another exchange is already running on this device, and is doing this work. Nothing was
         * done by this call; it is not a failure.
         */
        const val BUSY = "busy"

        /** This host has no mail server configured. */
        const val NOT_CONFIGURED = "not-configured"
    }
}
