package org.tenshu.mail

import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.CompositeDataIdProvider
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
 * A change the user made in Mail to mail of an **account at another provider**, waiting for the
 * device that holds the account's login to make it on the server (`mail-private-email-service.md`
 * §3.11 *Mail's changes on the server*).
 *
 * Written by the operation that made the change, on whichever device the user was on; that device
 * may hold no login. The login device applies it on its next mirror run and deletes the row. Rows
 * never change once written, so last writer wins is enough.
 *
 * ⚠ Only the user's own operations write one: the mirror copying the server's state into Mail, and
 * removing an account, write none, or Mail would write the server's own changes back to it.
 */
interface MailAccountChange : Composite {

    override val schema: CompositeSchema get() = Schema

    /** The row key: random, [MailAccount.isValidAccountId]'s form. */
    val changeId: TString get() = getField(Field.CHANGE_ID)

    /** The account whose server is to change. */
    val accountId: TString get() = getField(Field.ACCOUNT_ID)

    /** One of [Kind]. */
    val kind: TString get() = getField(Field.KIND)

    /** The messages changed, by their row ids, separated by single spaces; at most [MAX_MESSAGES]. */
    val messageIds: TString get() = getField(Field.MESSAGE_IDS)

    /** For [Kind.MOVE], the folder moved to; empty otherwise. */
    val folder: TString get() = getField(Field.FOLDER)

    /** When the user made the change, by that device's clock: the order they are applied in. */
    val createdAtEpochMs: TInteger get() = getField(Field.CREATED_AT_EPOCH_MS)

    /** What the user did. An unknown kind, from a newer version, is left for a device that knows it. */
    object Kind {
        const val READ = "read"
        const val UNREAD = "unread"
        const val STAR = "star"
        const val UNSTAR = "unstar"
        const val MOVE = "move"

        /** Deleted for good: deleted on the server too, as its own app's "delete forever" would. */
        const val DELETE = "delete"

        val ALL: Set<String> = setOf(READ, UNREAD, STAR, UNSTAR, MOVE, DELETE)
    }

    companion object {
        const val ID = "tenshu/mail/accountChange"

        /** The most messages one row names: as many as one `SetMailMessageRead` takes. */
        const val MAX_MESSAGES = SetMailMessageRead.MAX_MESSAGE_IDS

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            traits = listOf(MailAccountChangeDataIdProvider.Schema, Syncable(SyncStrategy.Eager)),
            fields = {
                string(Field.CHANGE_ID)
                string(Field.ACCOUNT_ID)
                string(Field.KIND)
                string(Field.MESSAGE_IDS)
                string(Field.FOLDER)
                int(Field.CREATED_AT_EPOCH_MS)
            }
        )

        fun create(
            context: TContext,
            changeId: String,
            accountId: String,
            kind: String,
            messageIds: List<String>,
            folder: String,
            createdAtEpochMs: Long,
        ): MailAccountChange {
            require(MailAccount.isValidAccountId(changeId)) { "malformed change id" }
            require(MailAccount.isValidAccountId(accountId)) { "malformed account id" }
            require(messageIds.isNotEmpty() && messageIds.size <= MAX_MESSAGES) { "one to $MAX_MESSAGES messages" }
            require(messageIds.none { id -> id.isEmpty() || id.any { it.isWhitespace() } }) { "a message id with a space" }
            return context.create(
                type = ID,
                fields = listOf(changeId, accountId, kind, messageIds.joinToString(" "), folder, createdAtEpochMs),
            )
        }

        /** The message ids [messageIds] holds. */
        fun messageIdsOf(messageIds: String): List<String> = messageIds.split(' ').filter { it.isNotEmpty() }
    }

    object Field {
        const val CHANGE_ID = "$ID/changeId"
        const val ACCOUNT_ID = "$ID/accountId"
        const val KIND = "$ID/kind"
        const val MESSAGE_IDS = "$ID/messageIds"
        const val FOLDER = "$ID/folder"
        const val CREATED_AT_EPOCH_MS = "$ID/createdAtEpochMs"
    }
}

interface MailAccountChangeDataIdProvider : CompositeDataIdProvider<MailAccountChange> {

    override val schema: StringDataIdProviderSchema
        get() = Schema

    companion object {
        const val ID = "tenshu/mail/accountChange/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(
            id = ID,
            fieldRef = MailAccountChange.Field.CHANGE_ID,
        )
    }
}
