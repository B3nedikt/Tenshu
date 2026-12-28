package org.tenshu.mail

import org.tenshu.core.Service
import org.tenshu.core.collection.list.TList
import org.tenshu.core.schema.ServiceSchema
import org.tenshu.core.schema.service
import org.tenshu.core.schema.serviceDataRelation
import org.tenshu.core.schema.typeOf

/**
 * The mail service (`docs/proposals/mail-private-email-service.md` §3.6).
 *
 * Its relations are read with the standard chain DSL:
 *
 * ```
 * service.messages.search<MailMessage> { folder equalTo MailFolder.INBOX }
 * service.messages.search<MailMessage> { threadId equalTo id }
 * service.outbox.search<MailOutboxEntry> { messageId equalTo id }   // still being delivered?
 * service.labelEntries.search<MailLabelEntry> { labelId equalTo MailLabel.STARRED }
 * ```
 *
 * Mail between two Tenshu contacts only. A message is sent with [sendMailMessage], which is a
 * local write, and moved over the network by [syncMail], which both delivers what is owed and
 * collects what has arrived.
 */
interface MailService : Service {

    override val schema: ServiceSchema get() = Schema

    val messages: TList<MailMessage>

    /** Deliveries still owed, or given up. Empty when everything sent has reached its mailbox. */
    val outbox: TList<MailOutboxEntry>

    /**
     * Every attachment row this device knows. ⚠ A message's attachments are only the rows of its
     * current `contentId` ([MailAttachment]): filter on both `messageId` and `contentId`.
     */
    val attachments: TList<MailAttachment>

    /** The user's labels and user folders ([MailLabel]). System labels have no row. */
    val labels: TList<MailLabel>

    /**
     * Which messages carry which label ([MailLabelEntry]). ⚠ A message carries a label only while
     * its row is `applied`: a row with `applied = false` is a removal the user made.
     */
    val labelEntries: TList<MailLabelEntry>

    /**
     * The user's inbox keys ([MailInboxKey]), the newest current. ⚠⚠ Private halves: read by the
     * mail proxy to open internet mail, never shown.
     */
    val inboxKeys: TList<MailInboxKey>

    /**
     * The user's accounts at other providers ([MailAccount], §3.11). ⚠ No passwords: those stay in
     * the secret store of the device each row names.
     */
    val accounts: TList<MailAccount>

    /**
     * Changes the user made in Mail to an account's mail, waiting for the device holding its login
     * to make them on the server ([MailAccountChange], §3.11 *Mail's changes on the server*).
     */
    val accountChanges: TList<MailAccountChange>

    /**
     * The thread index's views (`docs/proposals/mail-mailbox-thread-index.md` §11): one per folder
     * or label, each holding its own listings, one per conversation, each carrying everything its
     * row draws. ⚠ Local and derived in Control, never synced; a folder is read as
     * `views.search { key equalTo MailViewTotals.keyOf(FOLDER, F) }.ifEmptyError()`, then its `listings`.
     */
    val views: TList<MailView>

    /** The thread index's per-view numbers (§5.1): one row per folder or label that lists anything. */
    val viewTotals: TList<MailViewTotals>

    /**
     * The thread index's one state row ([MailThreadIndexState]), or none before Control has first
     * claimed a build (`mail-mailbox-thread-index.md` §10.3). What the mailbox reads to tell "the
     * index is still being built" from "this folder is empty": until a generation is stamped,
     * [views] and [viewTotals] hold only what the build has reached. ⚠ Local, never synced.
     */
    val threadIndexState: TList<MailThreadIndexState>

    companion object {
        const val ID = "tenshu/mail/service"

        val Schema: ServiceSchema = service(
            id = ID,
            // v2 (`mail-mailbox-thread-index.md` §5.5): the thread index's local types and relations.
            // Nothing stored was reshaped; the bump is for the announce gate, so an app that pages
            // listings is refused by name by a Control without the index, never answered emptily.
            // v3 (`mail-private-email-service.md` §3.11 *Accounts and the one-way mirror*): the
            // `MailAccount` type, its relation and its operations. No stored row moved.
            // v4 (`mail-mailbox-thread-index.md` §10.3): the `threadIndexState` relation, so the
            // mailbox can tell a build under way from an empty folder. Nothing stored was reshaped;
            // the bump is again for the announce gate: a Control without the relation refuses an
            // app that reads it by name, rather than answering "no state" for ever.
            // v5 (`mail-private-email-service.md` §3.11 *Mail's changes on the server*): the
            // `MailAccountChange` type and its relation. No stored row moved; the bump is for the
            // announce gate and for peers, which must know the new type before it syncs to them.
            // v6 (§3.11 *Sending from an account*): `MailAccount` gains its SMTP server, three
            // optional fields appended (a v5 row reads as an account that cannot send yet; the
            // step maps the frozen v5 shape onto it), `SetMailAccountSending`, and `SaveMailDraft`'s
            // optional `fromAccountId` and `replyToMessageId`.
            // v7 (`mail-mailbox-thread-index.md` §11): `MailView` and the `views` relation, one
            // listings array per view; the flat `listings` relation is gone. Only derived rows moved.
            version = 7,
            // API 8 (§3.11 *Adding the accounts people have, free first*): `DiscoverMailServers`, a new
            // operation. Nothing stored or synced changed, so `version` stays.
            apiVersion = 8,
            // API floor 7: operations and returned composites were reshaped in place at several versions
            // up to v6, some while the service was still at 1, so no earlier number names one shape
            // (`core-schema-fence-relaxation.md` §3.10).
            apiFloor = 7,
            relations = listOf(
                // `maintained`: the generic RelationMaintainer files every locally-known row,
                // whether an operation saved it or sync delivered it.
                serviceDataRelation(
                    id = Relations.MESSAGES,
                    type = TList.typeOf(MailMessage.Schema),
                    maintained = true,
                ),
                serviceDataRelation(
                    id = Relations.OUTBOX,
                    type = TList.typeOf(MailOutboxEntry.Schema),
                    maintained = true,
                ),
                serviceDataRelation(
                    id = Relations.ATTACHMENTS,
                    type = TList.typeOf(MailAttachment.Schema),
                    maintained = true,
                ),
                serviceDataRelation(
                    id = Relations.LABELS,
                    type = TList.typeOf(MailLabel.Schema),
                    maintained = true,
                ),
                serviceDataRelation(
                    id = Relations.LABEL_ENTRIES,
                    type = TList.typeOf(MailLabelEntry.Schema),
                    maintained = true,
                ),
                serviceDataRelation(
                    id = Relations.INBOX_KEYS,
                    type = TList.typeOf(MailInboxKey.Schema),
                    maintained = true,
                ),
                serviceDataRelation(
                    id = Relations.ACCOUNTS,
                    type = TList.typeOf(MailAccount.Schema),
                    maintained = true,
                ),
                // ⚠ The thread index (`mail-mailbox-thread-index.md` §5): deliberately **not
                // `maintained`**. These are derived rows, not membership: `MailThreadIndexMaintainer`
                // is their only writer, the `WorkoutActivityRollup` precedent.
                serviceDataRelation(
                    id = Relations.THREAD_DIGESTS,
                    type = TList.typeOf(MailThreadDigest.Schema),
                ),
                serviceDataRelation(
                    id = Relations.VIEWS,
                    type = TList.typeOf(MailView.Schema),
                ),
                serviceDataRelation(
                    id = Relations.VIEW_TOTALS,
                    type = TList.typeOf(MailViewTotals.Schema),
                ),
                serviceDataRelation(
                    id = Relations.THREAD_INDEX_STATE,
                    type = TList.typeOf(MailThreadIndexState.Schema),
                ),
                serviceDataRelation(
                    id = Relations.ACCOUNT_CHANGES,
                    type = TList.typeOf(MailAccountChange.Schema),
                    maintained = true,
                ),
            ),
        )
    }

    object Relations {
        const val MESSAGES = "$ID/messages"
        const val OUTBOX = "$ID/outbox"
        const val ATTACHMENTS = "$ID/attachments"
        const val LABELS = "$ID/labels"
        const val LABEL_ENTRIES = "$ID/labelEntries"
        const val INBOX_KEYS = "$ID/inboxKeys"
        const val ACCOUNTS = "$ID/accounts"
        const val THREAD_DIGESTS = "$ID/threadDigests"
        const val VIEWS = "$ID/views"
        const val VIEW_TOTALS = "$ID/viewTotals"
        const val THREAD_INDEX_STATE = "$ID/threadIndexState"
        const val ACCOUNT_CHANGES = "$ID/accountChanges"
    }
}
