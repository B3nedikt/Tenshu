package org.tenshu.mail

import org.tenshu.core.Composite
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.CompositeDataIdProvider
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.number.TInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.boolean
import org.tenshu.core.schema.composite
import org.tenshu.core.collection.list.TList
import org.tenshu.core.schema.int
import org.tenshu.core.schema.list
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId

/*
 * The mailbox's thread index (`docs/proposals/mail-mailbox-thread-index.md` §5): rows Control
 * derives from the mail it holds, so a folder can be paged instead of read whole.
 *
 * ⚠⚠ **Local, never synced.** None of these types is `Syncable`: every device derives its own
 * index from the rows it holds, through `MailThreadIndexMaintainer`, which writes them straight to
 * the database with no observer dispatch and no sync emission (the `WorkoutActivityRollup`
 * precedent). Nothing here reaches the relay.
 */

/** Which views the index keeps, and the repair lever ([MailThreadIndexState]). */
object MailThreadIndex {

    /**
     * Which generation of the derivation the maintainer produces. **Bump it whenever the way the
     * index is derived changes**: every device then rebuilds once, on its next proxy start
     * (`deriveIfStale`), instead of keeping what its past code wrote.
     *
     * - `1`: the first index (MR-1).
     * - `2`: one listings array per view, under its [MailView] (MR-5, §11).
     */
    const val GENERATION = 2L

    /** A view's kind ([MailListing.viewKind], [MailViewTotals.viewKind]). */
    object ViewKind {
        /** A folder, as [MailFolder.listedAs] gives it: a system folder, a user folder, or one a newer version knows. */
        const val FOLDER = "FOLDER"

        /** A label of kind `LABEL`, or a system label ([MailLabel.STARRED]). */
        const val LABEL = "LABEL"
    }
}

/**
 * One thread's messages, as much of each as a listing row can show (§5.1). It exists so a change
 * to one message recomputes its thread **from one row**, never from a scan.
 *
 * ⚠ [messages] keeps each message's **stored** folder, not the one it is listed in: whether a user
 * folder still exists is decided when the listings are built ([MailThreadIndexState]).
 */
interface MailThreadDigest : Composite {

    override val schema: CompositeSchema get() = Schema

    val threadId: TString get() = getField(Field.THREAD_ID)

    /** [MailIndexMessage.encode] of each message, oldest first. */
    val messages: TString get() = getField(Field.MESSAGES)

    /**
     * The listings this thread wrote, and what each adds to its view's unread number
     * ([MailListingRef.encode]): what the next recompute removes or replaces, and what it takes
     * back from the totals.
     */
    val listings: TString get() = getField(Field.LISTINGS)

    companion object {
        const val ID = "tenshu/mail/threadDigest"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            // No Syncable trait: locally derived.
            traits = listOf(MailThreadDigestDataIdProvider.Schema),
            fields = {
                string(Field.THREAD_ID)
                string(Field.MESSAGES)
                string(Field.LISTINGS)
            }
        )

        fun create(context: TContext, threadId: String, messages: List<MailIndexMessage>, listings: List<MailListingRef>): MailThreadDigest =
            context.create(
                type = ID,
                fields = listOf(
                    threadId,
                    MailIndexCodec.encode(messages.map { it.encode() }),
                    MailIndexCodec.encode(listings.map { it.encode() }),
                ),
            )
    }

    object Field {
        const val THREAD_ID = "$ID/threadId"
        const val MESSAGES = "$ID/messages"
        const val LISTINGS = "$ID/listings"
    }
}

interface MailThreadDigestDataIdProvider : CompositeDataIdProvider<MailThreadDigest> {

    override val schema: StringDataIdProviderSchema get() = Schema

    companion object {
        const val ID = "tenshu/mail/threadDigest/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(id = ID, fieldRef = MailThreadDigest.Field.THREAD_ID)
    }
}

/**
 * One row of one view (§5.1): a conversation as the folder or label [viewId] lists it, carrying
 * **everything the row draws**, so a page is these rows alone.
 *
 * ⚠⚠ [viewKind] and [viewId] are two fields, never one `label:` prefix: `label:x` is a valid user
 * folder id ([MailLabel.isValidId]).
 *
 * ⚠ Names are **not** stored: [participants] and [parties] carry each party's fingerprint or
 * address, and the display name the **message** gave it, never a contact's name. The app resolves
 * contacts as it does for a message, so renaming a contact rewrites no listing.
 */
interface MailListing : Composite {

    override val schema: CompositeSchema get() = Schema

    /** [keyOf] `(`[viewKind]`, `[viewId]`, `[rowKey]`)`. */
    val key: TString get() = getField(Field.KEY)

    /** One of [MailThreadIndex.ViewKind]. */
    val viewKind: TString get() = getField(Field.VIEW_KIND)

    /** The folder as [MailFolder.listedAs] gives it, or the label id. */
    val viewId: TString get() = getField(Field.VIEW_ID)

    /** The thread id, or in Drafts the draft's message id. */
    val rowKey: TString get() = getField(Field.ROW_KEY)

    val threadId: TString get() = getField(Field.THREAD_ID)

    /** The newest time of the messages the row stands for, borrowed ones included (rule 3). What a page sorts by. */
    val latestAt: TInteger get() = getField(Field.LATEST_AT)

    /** Whether the row shows as unread (rule 4). */
    val unread: TBoolean get() = getField(Field.UNREAD)

    /** What the row adds to its view's unread number (rule 8). */
    val unreadHere: TInteger get() = getField(Field.UNREAD_HERE)

    /** How many messages the row stands for. */
    val count: TInteger get() = getField(Field.COUNT)

    val hasAttachments: TBoolean get() = getField(Field.HAS_ATTACHMENTS)

    /** [MailIndexCodec.encode] of every label on the messages the row stands for. */
    val labels: TString get() = getField(Field.LABELS)

    /** [MailIndexCodec.encode] of the folders those messages are listed in. */
    val folders: TString get() = getField(Field.FOLDERS)

    /** [MailParty.encode] of the row's people, newest first. The user is among them: the app leaves them out (rule 11). */
    val participants: TString get() = getField(Field.PARTICIPANTS)

    /** The newest message the row stands for: opening the row opens its thread. */
    val messageId: TString get() = getField(Field.MESSAGE_ID)

    /** Whether that message is the user's own. */
    val own: TBoolean get() = getField(Field.OWN)

    /** [MailParty.encode] of that message's sender and its To and Cc recipients. */
    val parties: TString get() = getField(Field.PARTIES)

    val subject: TString get() = getField(Field.SUBJECT)

    val preview: TString get() = getField(Field.PREVIEW)

    /** The folder that message is listed in. */
    val folder: TString get() = getField(Field.FOLDER)

    val read: TBoolean get() = getField(Field.READ)

    /** Whether that message is an unsent draft. */
    val draft: TBoolean get() = getField(Field.DRAFT)

    val attachmentCount: TInteger get() = getField(Field.ATTACHMENT_COUNT)

    /** [MailIndexCodec.encode] of that message's labels. */
    val messageLabels: TString get() = getField(Field.MESSAGE_LABELS)

    companion object {
        const val ID = "tenshu/mail/listing"

        /** ⚠ Neither a view kind nor a view id holds `|` ([MailLabel.isValidId], [MailFolder.listedAs]); the row key goes last. */
        fun keyOf(viewKind: String, viewId: String, rowKey: String): String = "$viewKind|$viewId|$rowKey"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            // No Syncable trait: locally derived.
            traits = listOf(MailListingDataIdProvider.Schema),
            fields = {
                string(Field.KEY)
                string(Field.VIEW_KIND)
                string(Field.VIEW_ID)
                string(Field.ROW_KEY)
                string(Field.THREAD_ID)
                int(Field.LATEST_AT)
                boolean(Field.UNREAD)
                int(Field.UNREAD_HERE)
                int(Field.COUNT)
                boolean(Field.HAS_ATTACHMENTS)
                string(Field.LABELS)
                string(Field.FOLDERS)
                string(Field.PARTICIPANTS)
                string(Field.MESSAGE_ID)
                boolean(Field.OWN)
                string(Field.PARTIES)
                string(Field.SUBJECT)
                string(Field.PREVIEW)
                string(Field.FOLDER)
                boolean(Field.READ)
                boolean(Field.DRAFT)
                int(Field.ATTACHMENT_COUNT)
                string(Field.MESSAGE_LABELS)
            }
        )

        /** The listing [row] of the view ([viewKind], [viewId]). */
        fun create(context: TContext, viewKind: String, viewId: String, row: MailThreadRow<MailParty, MailIndexMessage>): MailListing {
            val latest = row.latest
            return context.create(
                type = ID,
                fields = listOf(
                    keyOf(viewKind, viewId, row.key),
                    viewKind,
                    viewId,
                    row.key,
                    row.threadId,
                    latest.atEpochMs,
                    row.unread,
                    row.unreadHere.toLong(),
                    row.count.toLong(),
                    row.hasAttachments,
                    MailIndexCodec.encode(row.labels.toList()),
                    MailIndexCodec.encode(row.folders),
                    MailParty.encode(row.participants),
                    latest.messageId,
                    latest.own,
                    MailParty.encode(listOfNotNull(latest.sender) + latest.recipients),
                    latest.subject,
                    latest.preview,
                    latest.folder,
                    latest.read,
                    latest.draft,
                    latest.attachmentCount.toLong(),
                    MailIndexCodec.encode(latest.labels.toList()),
                ),
            )
        }
    }

    object Field {
        const val KEY = "$ID/key"
        const val VIEW_KIND = "$ID/viewKind"
        const val VIEW_ID = "$ID/viewId"
        const val ROW_KEY = "$ID/rowKey"
        const val THREAD_ID = "$ID/threadId"
        const val LATEST_AT = "$ID/latestAt"
        const val UNREAD = "$ID/unread"
        const val UNREAD_HERE = "$ID/unreadHere"
        const val COUNT = "$ID/count"
        const val HAS_ATTACHMENTS = "$ID/hasAttachments"
        const val LABELS = "$ID/labels"
        const val FOLDERS = "$ID/folders"
        const val PARTICIPANTS = "$ID/participants"
        const val MESSAGE_ID = "$ID/messageId"
        const val OWN = "$ID/own"
        const val PARTIES = "$ID/parties"
        const val SUBJECT = "$ID/subject"
        const val PREVIEW = "$ID/preview"
        const val FOLDER = "$ID/folder"
        const val READ = "$ID/read"
        const val DRAFT = "$ID/draft"
        const val ATTACHMENT_COUNT = "$ID/attachmentCount"
        const val MESSAGE_LABELS = "$ID/messageLabels"
    }
}

interface MailListingDataIdProvider : CompositeDataIdProvider<MailListing> {

    override val schema: StringDataIdProviderSchema get() = Schema

    companion object {
        const val ID = "tenshu/mail/listing/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(id = ID, fieldRef = MailListing.Field.KEY)
    }
}

/**
 * One view: a folder or a label, and **its own** listings array (`mail-mailbox-thread-index.md`
 * §11). A page walks [listings] alone, and its change stream watches that array alone, so a write
 * in another view neither costs it nor reloads it.
 *
 * ⚠⚠ **Never rewritten and never deleted** once made, even when its view lists nothing: a page
 * reaches [listings] through a key lookup in `MailService.views`, and a write to that relation
 * would reload every open page. Its counts are on [MailViewTotals], which only the sidebar reads.
 */
interface MailView : Composite {

    override val schema: CompositeSchema get() = Schema

    /** [MailViewTotals.keyOf] `(`[viewKind]`, `[viewId]`)`. */
    val key: TString get() = getField(Field.KEY)

    val viewKind: TString get() = getField(Field.VIEW_KIND)

    val viewId: TString get() = getField(Field.VIEW_ID)

    /** The view's rows, an array of its own (`EntityFieldDataId(view, LISTINGS)`), as a folder's `files`. */
    val listings: TList<MailListing> get() = getField(Field.LISTINGS)

    companion object {
        const val ID = "tenshu/mail/view"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            // No Syncable trait: locally derived.
            traits = listOf(MailViewDataIdProvider.Schema),
            fields = {
                string(Field.KEY)
                string(Field.VIEW_KIND)
                string(Field.VIEW_ID)
                list(id = Field.LISTINGS, of = MailListing.Schema)
            }
        )

        fun create(context: TContext, viewKind: String, viewId: String): MailView =
            context.create(type = ID, fields = listOf(MailViewTotals.keyOf(viewKind, viewId), viewKind, viewId, emptyList<MailListing>()))
    }

    object Field {
        const val KEY = "$ID/key"
        const val VIEW_KIND = "$ID/viewKind"
        const val VIEW_ID = "$ID/viewId"
        const val LISTINGS = "$ID/listings"
    }
}

interface MailViewDataIdProvider : CompositeDataIdProvider<MailView> {

    override val schema: StringDataIdProviderSchema get() = Schema

    companion object {
        const val ID = "tenshu/mail/view/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(id = ID, fieldRef = MailView.Field.KEY)
    }
}

/**
 * One view's numbers (§5.1): the sidebar reads all of them in one subscription. A folder a newer
 * client made appears as a totals row of its own (rule 7).
 *
 * ⚠⚠ **Deleted when its view has no rows left**, or the sidebar would list an empty unknown folder
 * forever.
 */
interface MailViewTotals : Composite {

    override val schema: CompositeSchema get() = Schema

    /** [keyOf] `(`[viewKind]`, `[viewId]`)`. */
    val key: TString get() = getField(Field.KEY)

    val viewKind: TString get() = getField(Field.VIEW_KIND)

    val viewId: TString get() = getField(Field.VIEW_ID)

    /** Unread **messages** the view counts (rule 8), not rows. */
    val unread: TInteger get() = getField(Field.UNREAD)

    /** How many rows the view lists. Never `0`: such a row is deleted. */
    val rows: TInteger get() = getField(Field.ROWS)

    companion object {
        const val ID = "tenshu/mail/viewTotals"

        fun keyOf(viewKind: String, viewId: String): String = "$viewKind|$viewId"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            // No Syncable trait: locally derived.
            traits = listOf(MailViewTotalsDataIdProvider.Schema),
            fields = {
                string(Field.KEY)
                string(Field.VIEW_KIND)
                string(Field.VIEW_ID)
                int(Field.UNREAD)
                int(Field.ROWS)
            }
        )

        fun create(context: TContext, viewKind: String, viewId: String, unread: Long, rows: Long): MailViewTotals =
            context.create(type = ID, fields = listOf(keyOf(viewKind, viewId), viewKind, viewId, unread, rows))
    }

    object Field {
        const val KEY = "$ID/key"
        const val VIEW_KIND = "$ID/viewKind"
        const val VIEW_ID = "$ID/viewId"
        const val UNREAD = "$ID/unread"
        const val ROWS = "$ID/rows"
    }
}

interface MailViewTotalsDataIdProvider : CompositeDataIdProvider<MailViewTotals> {

    override val schema: StringDataIdProviderSchema get() = Schema

    companion object {
        const val ID = "tenshu/mail/viewTotals/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(id = ID, fieldRef = MailViewTotals.Field.KEY)
    }
}

/**
 * The index's one bookkeeping row, a per-store singleton (the `WorkoutRollupState` precedent): which
 * [MailThreadIndex.GENERATION] built the rows, and which user folders and labels existed when they
 * were built.
 *
 * ⚠ The two sets are what lets the maintainer act only when a `MailLabel` **comes into or goes out
 * of existence** (§5.2), never on a rename or a reorder, which also save the row: a save of a label
 * already in its set changes nothing.
 *
 * ⚠⚠ The build and the label queue live here too, because on iOS every first-party app's process
 * keeps the index over one shared store (§9.6): [buildRun] and [leaseUntilEpochMs] let one process
 * build while the others wait, and [pendingLabels] is the work a label change still owes, so a
 * process killed half way leaves it for the next one rather than losing it.
 *
 * ⚠ The mailbox reads it too, through `MailService.threadIndexState` (§10.3): until a generation is
 * stamped the listings hold only what the build has reached, and "not built yet" must not read as
 * "empty". A [generation] above `0` is a finished build; at or below it, [leaseUntilEpochMs] says
 * until when the build is known to be alive.
 */
interface MailThreadIndexState : Composite {

    override val schema: CompositeSchema get() = Schema

    val stateKey: TString get() = getField(Field.STATE_KEY)

    /** The [MailThreadIndex.GENERATION] that built the rows; `0` while a rebuild is under way. */
    val generation: TInteger get() = getField(Field.GENERATION)

    /** [MailIndexCodec.encode] of the ids of the `MailLabel`s of kind `FOLDER`. */
    val userFolders: TString get() = getField(Field.USER_FOLDERS)

    /** [MailIndexCodec.encode] of the ids of the `MailLabel`s of kind `LABEL`. System labels are not in it. */
    val labels: TString get() = getField(Field.LABELS)

    /** The build under way, a random id per run; empty when none is. */
    val buildRun: TString get() = getField(Field.BUILD_RUN)

    /** Until when [buildRun] holds the build; another process may take it over after that. */
    val leaseUntilEpochMs: TInteger get() = getField(Field.LEASE_UNTIL_EPOCH_MS)

    /** [MailIndexCodec.encode] of the label ids whose threads still have to be rebuilt. */
    val pendingLabels: TString get() = getField(Field.PENDING_LABELS)

    companion object {
        const val ID = "tenshu/mail/threadIndexState"

        /** The single row's key. */
        const val SINGLETON_KEY = "mail-thread-index-state"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            // No Syncable trait: locally derived.
            traits = listOf(MailThreadIndexStateDataIdProvider.Schema),
            fields = {
                string(Field.STATE_KEY)
                int(Field.GENERATION)
                string(Field.USER_FOLDERS)
                string(Field.LABELS)
                string(Field.BUILD_RUN)
                int(Field.LEASE_UNTIL_EPOCH_MS)
                string(Field.PENDING_LABELS)
            }
        )

        fun create(
            context: TContext,
            generation: Long,
            userFolders: Set<String>,
            labels: Set<String>,
            buildRun: String = "",
            leaseUntilEpochMs: Long = 0L,
            pendingLabels: Set<String> = emptySet(),
        ): MailThreadIndexState =
            context.create(
                type = ID,
                fields = listOf(
                    SINGLETON_KEY,
                    generation,
                    MailIndexCodec.encode(userFolders.sorted()),
                    MailIndexCodec.encode(labels.sorted()),
                    buildRun,
                    leaseUntilEpochMs,
                    MailIndexCodec.encode(pendingLabels.sorted()),
                ),
            )
    }

    object Field {
        const val STATE_KEY = "$ID/stateKey"
        const val GENERATION = "$ID/generation"
        const val USER_FOLDERS = "$ID/userFolders"
        const val LABELS = "$ID/labels"
        const val BUILD_RUN = "$ID/buildRun"
        const val LEASE_UNTIL_EPOCH_MS = "$ID/leaseUntilEpochMs"
        const val PENDING_LABELS = "$ID/pendingLabels"
    }
}

interface MailThreadIndexStateDataIdProvider : CompositeDataIdProvider<MailThreadIndexState> {

    override val schema: StringDataIdProviderSchema get() = Schema

    companion object {
        const val ID = "tenshu/mail/threadIndexState/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(id = ID, fieldRef = MailThreadIndexState.Field.STATE_KEY)
    }
}

/**
 * One message as a [MailThreadDigest] keeps it: what a listing row can show of it.
 *
 * [folder] is whatever the digest holds: the **stored** folder there, the **listed** one in a
 * message handed to [MailThreadRules] ([listedIn]).
 */
data class MailIndexMessage(
    override val messageId: String,
    override val threadId: String,
    override val own: Boolean,
    /** An unsent draft of the user's own. */
    val draft: Boolean,
    /** Every party of the message ([MailParty.decode]), display names included. */
    val parties: List<MailParty>,
    val subject: String,
    val preview: String,
    override val atEpochMs: Long,
    override val folder: String,
    override val read: Boolean,
    override val attachmentCount: Int,
    override val labels: Set<String>,
) : MailRowMessage<MailParty> {

    override val sender: MailParty? get() = parties.firstOrNull { it.role == MailParty.Role.FROM }

    override val recipients: List<MailParty>
        get() = parties.filter { it.role == MailParty.Role.TO || it.role == MailParty.Role.CC }

    /** This message as a view lists it: its folder as [MailFolder.listedAs] gives it, only [labels] that exist. */
    fun listedIn(userFolders: Set<String>, labels: Set<String>): MailIndexMessage =
        copy(folder = MailFolder.listedAs(folder, userFolders), labels = this.labels.filterTo(LinkedHashSet()) { it in labels })

    fun encode(): String = MailIndexCodec.encode(
        listOf(
            messageId, folder, atEpochMs.toString(), flag(read), flag(own), flag(draft), attachmentCount.toString(),
            MailIndexCodec.encode(labels.toList()), MailParty.encode(parties), subject, preview,
        )
    )

    companion object {
        /** A message's listing fields; `null` for a record this version cannot read. */
        fun decode(threadId: String, encoded: String): MailIndexMessage? {
            val f = MailIndexCodec.decode(encoded)
            if (f.size < 11) return null
            return MailIndexMessage(
                messageId = f[0],
                threadId = threadId,
                own = f[4] == "1",
                draft = f[5] == "1",
                parties = MailParty.decode(f[8]),
                subject = f[9],
                preview = f[10],
                atEpochMs = f[2].toLongOrNull() ?: return null,
                folder = f[1],
                read = f[3] == "1",
                attachmentCount = f[6].toIntOrNull() ?: return null,
                labels = MailIndexCodec.decode(f[7]).toCollection(LinkedHashSet()),
            )
        }

        private fun flag(value: Boolean) = if (value) "1" else "0"
    }
}

/** One listing a thread wrote: which view, which row, and what it adds to the view's unread number. */
data class MailListingRef(val viewKind: String, val viewId: String, val rowKey: String, val unreadHere: Long) {

    val key: String get() = MailListing.keyOf(viewKind, viewId, rowKey)

    fun encode(): String = MailIndexCodec.encode(listOf(viewKind, viewId, rowKey, unreadHere.toString()))

    companion object {
        fun decode(encoded: String): MailListingRef? {
            val f = MailIndexCodec.decode(encoded)
            if (f.size < 4) return null
            return MailListingRef(f[0], f[1], f[2], f[3].toLongOrNull() ?: return null)
        }
    }
}

/**
 * The index's list encoding: each value as its length, `:`, then the value. Any character may
 * appear in a value (a subject can hold anything), so nothing is escaped and nothing collides.
 *
 * ⚠ Local rows only: a change here is a [MailThreadIndex.GENERATION] bump, never a sync concern.
 */
object MailIndexCodec {

    fun encode(values: List<String>): String = buildString {
        values.forEach { value ->
            append(value.length)
            append(':')
            append(value)
        }
    }

    /** The values in [encoded]; ⚠ never throws: a malformed tail is dropped. */
    fun decode(encoded: String): List<String> {
        val out = ArrayList<String>()
        var at = 0
        while (at < encoded.length) {
            val colon = encoded.indexOf(':', at)
            if (colon < 0) break
            val length = encoded.substring(at, colon).toIntOrNull() ?: break
            val end = colon + 1 + length
            if (length < 0 || end > encoded.length) break
            out += encoded.substring(colon + 1, end)
            at = end
        }
        return out
    }
}
