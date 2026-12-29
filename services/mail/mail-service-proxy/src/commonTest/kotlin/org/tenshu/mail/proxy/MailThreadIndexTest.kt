package org.tenshu.mail.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.entity.DataId
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailIndexCodec
import org.tenshu.mail.MailIndexMessage
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelEntry
import org.tenshu.mail.MailLabelEntryValues
import org.tenshu.mail.MailLabelValues
import org.tenshu.mail.MailListing
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailService
import org.tenshu.mail.MailThreadDigest
import org.tenshu.mail.MailThreadIndex
import org.tenshu.mail.MailThreadIndexState
import org.tenshu.mail.MailThreadRules
import org.tenshu.mail.MailView
import org.tenshu.mail.MailViewTotals
import org.tenshu.mail.isOwn
import org.tenshu.mail.proxy.impl.MailThreadIndexMaintainer
import org.tenshu.mail.proxy.impl.installMailThreadIndex
import org.tenshu.mail.proxy.impl.rebuildMailThreadIndex
import org.tenshu.mail.test.createMailProxy
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The mailbox's thread index (`docs/proposals/mail-mailbox-thread-index.md` §5, MR-1).
 *
 * ⚠⚠ The test §7 requires of MR-1: after every step of a randomised script of writes, the index the
 * maintainer kept up **incrementally** equals one **rebuilt from scratch** from the same rows, and
 * both equal what [MailThreadRules] list when read over every message (the app's reading before
 * the index). An index that drifts from the mail lists a message in no folder: a message the user
 * cannot find, silently.
 *
 * Two proxies take the same script. Proxy A keeps its index incrementally and gets each step's
 * writes **shuffled** (sync delivers in any order: an entry before its message, a label after its
 * mail); proxy B gets them in order and rebuilds from scratch after every step.
 */
class MailThreadIndexTest {

    // ── the script ───────────────────────────────────────────────────────────

    private sealed interface Write {
        /** The row it writes: no two writes of one step share it, so any order ends the same. */
        val target: String

        data class SaveMessage(val values: MailMessageValues) : Write {
            override val target get() = "m:${values.messageId}"
        }

        data class DeleteMessage(val messageId: String) : Write {
            override val target get() = "m:$messageId"
        }

        data class SaveEntry(val values: MailLabelEntryValues) : Write {
            override val target get() = "e:${MailLabelEntry.keyOf(values.messageId, values.labelId)}"
        }

        data class DeleteEntry(val messageId: String, val labelId: String) : Write {
            override val target get() = "e:${MailLabelEntry.keyOf(messageId, labelId)}"
        }

        data class SaveLabel(val values: MailLabelValues) : Write {
            override val target get() = "l:${values.labelId}"
        }

        data class DeleteLabel(val labelId: String) : Write {
            override val target get() = "l:$labelId"
        }
    }

    /** What the script believes is stored, so it can move, re-read, delete and re-deliver it. */
    private class World {
        val messages = LinkedHashMap<String, MailMessageValues>()
        val entries = LinkedHashMap<String, MailLabelEntryValues>()
        val labels = LinkedHashMap<String, MailLabelValues>()

        fun apply(write: Write) {
            when (write) {
                is Write.SaveMessage -> messages[write.values.messageId] = write.values
                is Write.DeleteMessage -> messages.remove(write.messageId)
                is Write.SaveEntry -> entries[MailLabelEntry.keyOf(write.values.messageId, write.values.labelId)] = write.values
                is Write.DeleteEntry -> entries.remove(MailLabelEntry.keyOf(write.messageId, write.labelId))
                is Write.SaveLabel -> labels[write.values.labelId] = write.values
                is Write.DeleteLabel -> labels.remove(write.labelId)
            }
        }
    }

    private class Script(private val random: Random) {
        val world = World()
        private var clock = 1_000L

        private val messageIds = (0 until 16).map { "m$it" }
        private val threadIds = (0 until 5).map { "t$it" }

        /** Two labels, two user folders, and one id two devices minted with different kinds. */
        private val labelKinds = mapOf(
            "l-a" to MailLabel.Kind.LABEL, "l-b" to MailLabel.Kind.LABEL,
            "l-f1" to MailLabel.Kind.FOLDER, "l-f2" to MailLabel.Kind.FOLDER,
        )
        private val labelIds = labelKinds.keys + "l-x"

        /** What an entry may name: a label, a folder (ignored: a folder is moved into), the flip-flop id, Starred. */
        private val entryLabelIds = labelIds + MailLabel.STARRED

        /** Every folder a message may be stored in: a deleted user folder's id, a newer version's folder. */
        private val folders = MailFolder.ALL + labelIds + "NEWER_FOLDER"

        private val people = listOf(
            MailParty(MailParty.Role.FROM, fingerprint = "fp-alice"),
            MailParty(MailParty.Role.FROM, fingerprint = "fp-bob", displayName = "Bob"),
            MailParty(MailParty.Role.FROM, address = "carol@example.com", displayName = "Carol C."),
            MailParty(MailParty.Role.FROM, address = "me@example.com"),
        )

        /** One step: up to four writes to distinct rows. */
        fun step(): List<Write> {
            val writes = LinkedHashMap<String, Write>()
            repeat(1 + random.nextInt(4)) {
                val write = nextWrite() ?: return@repeat
                if (write.target !in writes) writes[write.target] = write
            }
            return writes.values.toList()
        }

        private fun nextWrite(): Write? {
            clock += random.nextLong(0, 3) // small steps: equal times, so ties are exercised (rule 9)
            return when (random.nextInt(100)) {
                in 0..29 -> Write.SaveMessage(newMessage())
                in 30..39 -> existingMessage()?.let { Write.SaveMessage(moved(it)) }
                in 40..47 -> existingMessage()?.let { Write.SaveMessage(it.copy(read = !it.read, readChangedAtEpochMs = clock)) }
                in 48..54 -> (existingMessage()?.messageId ?: messageIds.random(random)).let { Write.DeleteMessage(it) }
                // Entries name any message id, so many arrive before their message.
                in 55..69 -> Write.SaveEntry(
                    MailLabelEntryValues(
                        messageId = messageIds.random(random), labelId = entryLabelIds.random(random),
                        applied = random.nextInt(4) != 0, byUser = true, changedAtEpochMs = clock,
                    )
                )
                in 70..76 -> world.entries.values.randomOrNull(random)?.let { Write.DeleteEntry(it.messageId, it.labelId) }
                in 77..86 -> {
                    val labelId = labelIds.random(random)
                    val kind = labelKinds[labelId] ?: listOf(MailLabel.Kind.LABEL, MailLabel.Kind.FOLDER).random(random)
                    val existing = world.labels[labelId]
                    // Created, revived, or (when it exists) renamed or reordered: a save that changes nothing it lists.
                    Write.SaveLabel(
                        (existing ?: MailLabelValues(labelId = labelId, kind = kind, name = labelId)).copy(
                            name = "name-${random.nextInt(3)}", order = random.nextLong(0, 5_000), orderChangedAtEpochMs = clock,
                        )
                    )
                }
                in 87..94 -> Write.DeleteLabel(labelIds.random(random))
                else -> null
            }
        }

        private fun existingMessage(): MailMessageValues? = world.messages.values.randomOrNull(random)

        private fun newMessage(): MailMessageValues {
            val own = random.nextBoolean()
            val sent = if (own && random.nextInt(3) == 0) 0L else clock - random.nextLong(0, 4)
            val sender = people.random(random)
            val recipients = people.shuffled(random).take(1 + random.nextInt(2)).map {
                it.copy(role = if (random.nextBoolean()) MailParty.Role.TO else MailParty.Role.CC)
            }
            val values = MailMessageValues(
                messageId = messageIds.random(random),
                threadId = threadIds.random(random),
                origin = if (own) MailOrigin.OWN else MailOrigin.RECEIVED,
                parties = (listOf(sender) + recipients).distinctBy { MailThreadRules.partyKey(it) to it.role },
                subject = "subject ${random.nextInt(5)}",
                preview = "preview ${random.nextInt(5)}",
                attachmentCount = random.nextLong(0, 2),
                editedAtEpochMs = clock,
                sentAtEpochMs = sent,
                receivedAtEpochMs = if (own) 0L else clock,
                folder = MailFolder.INBOX,
                read = random.nextBoolean(),
            )
            // Keeps the id's thread: an id names one message, and a message one thread.
            val threadId = world.messages[values.messageId]?.threadId ?: values.threadId
            return moved(values.copy(threadId = threadId))
        }

        /** Somewhere the message may be ([MailFolder.isAllowed]), or a folder the index must list it in anyway. */
        private fun moved(values: MailMessageValues): MailMessageValues {
            val allowed = folders.filter { MailFolder.isAllowed(values.origin, values.sentAtEpochMs, it) }
            return values.copy(folder = allowed.random(random), folderChangedAtEpochMs = clock)
        }

        /** One stored row written again exactly as it is: what sync re-delivery does. */
        fun redelivery(): Write? = when (random.nextInt(3)) {
            0 -> world.messages.values.randomOrNull(random)?.let { Write.SaveMessage(it) }
            1 -> world.entries.values.randomOrNull(random)?.let { Write.SaveEntry(it) }
            else -> world.labels.values.randomOrNull(random)?.let { Write.SaveLabel(it) }
        }
    }

    private fun TestProxy.write(write: Write, origin: WriteOrigin) {
        val ctx = sessionContext
        when (write) {
            is Write.SaveMessage -> ctx.saveData(MailMessage.create(ctx.context, write.values), origin)
            is Write.DeleteMessage -> ctx.deleteData(id(MailMessage.ID, write.messageId), origin)
            is Write.SaveEntry -> ctx.saveData(MailLabelEntry.create(ctx.context, write.values), origin)
            is Write.DeleteEntry -> ctx.deleteData(id(MailLabelEntry.ID, MailLabelEntry.keyOf(write.messageId, write.labelId)), origin)
            is Write.SaveLabel -> ctx.saveData(MailLabel.create(ctx.context, write.values), origin)
            is Write.DeleteLabel -> ctx.deleteData(id(MailLabel.ID, write.labelId), origin)
        }
    }

    private fun TestProxy.id(type: String, key: String) = DataId.StringDataId.create(sessionContext.context, type, key)

    // ── what the index holds ─────────────────────────────────────────────────

    /** A listing as comparable values; labels as sets, as the app's `MailConversation` holds them. */
    private data class ListingView(
        val viewKind: String, val viewId: String, val rowKey: String, val threadId: String,
        val latestAt: Long, val unread: Boolean, val unreadHere: Long, val count: Long, val hasAttachments: Boolean,
        val labels: Set<String>, val folders: List<String>, val participants: String,
        val messageId: String, val own: Boolean, val parties: String, val subject: String, val preview: String,
        val folder: String, val read: Boolean, val draft: Boolean, val attachmentCount: Long, val messageLabels: Set<String>,
    )

    private fun MailListing.view() = ListingView(
        viewKind.get(), viewId.get(), rowKey.get(), threadId.get(), latestAt.get(), unread.get(), unreadHere.get(),
        count.get(), hasAttachments.get(), MailIndexCodec.decode(labels.get()).toSet(), MailIndexCodec.decode(folders.get()),
        participants.get(), messageId.get(), own.get(), parties.get(), subject.get(), preview.get(), folder.get(),
        read.get(), draft.get(), attachmentCount.get(), MailIndexCodec.decode(messageLabels.get()).toSet(),
    )

    private data class Index(
        val listings: Map<String, ListingView>,
        /** View key to (unread, rows). */
        val totals: Map<String, Pair<Long, Long>>,
        /** Thread to its messages (labels as sets) and its listing refs (as a set). */
        val digests: Map<String, Pair<List<MailIndexMessage>, Set<String>>>,
    )

    private fun TestProxy.derived(relationId: String, type: String) = ArrayDatabaseReference(
        arrayId = DataId.RelationDataId.create(context = sessionContext.context, type = TList.ID, relationId = relationId),
        isEntity = false,
        elementSchemaId = type,
    )

    /** One view's own listings array (`mail-mailbox-thread-index.md` §11). */
    private fun TestProxy.viewListings(viewKey: String) = ArrayDatabaseReference(
        arrayId = DataId.EntityFieldDataId.create(
            context = sessionContext.context,
            type = TList.ID,
            parentEntity = id(MailView.ID, viewKey),
            fieldRef = MailView.Field.LISTINGS,
        ),
        isEntity = false,
        elementSchemaId = MailListing.ID,
    )

    /** The index as stored, after checking each array lists every row once. */
    private fun TestProxy.index(): Index {
        val db = sessionContext.database
        fun rows(ref: ArrayDatabaseReference, what: String): List<Any> {
            val hashes = db.getArrayMemberHashes(ref).orEmpty()
            assertEquals(hashes.size, hashes.toSet().size, "$what lists a row twice")
            val rows = db.getArrayData(ref)?.toList().orEmpty()
            assertEquals(hashes.size, rows.size, "$what lists a row that is gone")
            return rows
        }
        fun rows(relationId: String, type: String): List<Any> = rows(derived(relationId, type), relationId)
        val listings = rows(MailService.Relations.VIEWS, MailView.ID).map { it as MailView }.flatMap { view ->
            val key = view.key.get()
            rows(viewListings(key), "view $key").map { it as MailListing }.onEach { listing ->
                assertEquals(key, MailViewTotals.keyOf(listing.viewKind.get(), listing.viewId.get()), "a listing filed under another view")
            }
        }.associate { it.key.get() to it.view() }
        val totals = rows(MailService.Relations.VIEW_TOTALS, MailViewTotals.ID).map { it as MailViewTotals }
            .associate { it.key.get() to (it.unread.get() to it.rows.get()) }
        val digests = rows(MailService.Relations.THREAD_DIGESTS, MailThreadDigest.ID).map { it as MailThreadDigest }
            .associate { digest ->
                val threadId = digest.threadId.get()
                threadId to (
                    MailIndexCodec.decode(digest.messages.get()).map { assertNotNull(MailIndexMessage.decode(threadId, it)) } to
                        MailIndexCodec.decode(digest.listings.get()).toSet()
                    )
            }
        return Index(listings, totals, digests)
    }

    /**
     * The oracle: every view [MailThreadRules] lists over **every** stored message, read as the app
     * reads them (labels that exist, folders as [MailFolder.listedAs] gives them), and each view's
     * numbers counted the way the sidebar and "Mark all as read" count them.
     */
    private fun TestProxy.expected(): Pair<Map<String, ListingView>, Map<String, Pair<Long, Long>>> {
        val ctx = sessionContext
        val labelRows = ctx.database.getArrayData(ctx.relationReference(MailService.Relations.LABELS))?.toList().orEmpty().map { it as MailLabel }
        val userFolders = labelRows.filter { it.kind.get() == MailLabel.Kind.FOLDER }.map { it.labelId.get() }.toSet()
        val known = labelRows.filter { it.kind.get() == MailLabel.Kind.LABEL }.map { it.labelId.get() }.toSet() + MailLabel.SYSTEM
        val labelsOf = ctx.database.getArrayData(ctx.relationReference(MailService.Relations.LABEL_ENTRIES))?.toList().orEmpty()
            .map { it as MailLabelEntry }
            .filter { it.applied.get() && it.labelId.get() in known }
            .groupBy({ it.messageId.get() }, { it.labelId.get() })
        val all = ctx.database.getArrayData(ctx.relationReference(MailService.Relations.MESSAGES))?.toList().orEmpty().map { it as MailMessage }
            .map { m ->
                MailIndexMessage(
                    messageId = m.messageId.get(), threadId = m.threadId.get(), own = m.isOwn,
                    draft = m.isOwn && m.sentAtEpochMs.get() <= 0L, parties = MailParty.decode(m.partiesEncoded.get()),
                    subject = m.subject.get(), preview = m.preview.get(), atEpochMs = MailLabelEntry.listingDateOf(m),
                    folder = MailFolder.listedAs(m.folder.get(), userFolders), read = m.read.get(),
                    attachmentCount = m.attachmentCount.get().toInt(), labels = labelsOf[m.messageId.get()].orEmpty().toSet(),
                )
            }
        val listings = LinkedHashMap<String, ListingView>()
        val totals = LinkedHashMap<String, Pair<Long, Long>>()
        all.map { it.folder }.distinct().forEach { folder ->
            val rows = MailThreadRules.folderRows<MailParty, MailIndexMessage>(all, folder)
            rows.forEach { row ->
                val listing = MailListing.create(ctx.context, MailThreadIndex.ViewKind.FOLDER, folder, row)
                listings[listing.key.get()] = listing.view()
            }
            totals[MailViewTotals.keyOf(MailThreadIndex.ViewKind.FOLDER, folder)] =
                all.count { it.folder == folder && !it.read }.toLong() to rows.size.toLong()
        }
        all.filter { it.folder !in MailThreadRules.OUTSIDE_LABEL_VIEWS }.flatMap { it.labels }.distinct().forEach { label ->
            val rows = MailThreadRules.labelRows<MailParty, MailIndexMessage>(all, label)
            rows.forEach { row ->
                val listing = MailListing.create(ctx.context, MailThreadIndex.ViewKind.LABEL, label, row)
                listings[listing.key.get()] = listing.view()
            }
            totals[MailViewTotals.keyOf(MailThreadIndex.ViewKind.LABEL, label)] =
                all.count { !it.read && label in it.labels && it.folder !in MailThreadRules.OUTSIDE_LABEL_VIEWS }.toLong() to rows.size.toLong()
        }
        return listings to totals
    }

    private fun TestProxy.generation(): Long? =
        (sessionContext.database.getData(id(MailThreadIndexState.ID, MailThreadIndexState.SINGLETON_KEY)) as? MailThreadIndexState)
            ?.generation?.get()

    // ── the randomised script ────────────────────────────────────────────────

    @Test
    fun anIncrementallyKeptIndexEqualsOneRebuiltFromScratch_afterEveryWriteOfARandomScript() = runTest {
        for (seed in SEEDS) {
            val random = Random(seed)
            val script = Script(random)
            val incremental = createMailProxy(backgroundScope)
            val rebuilt = createMailProxy(backgroundScope)
            var listed = 0
            repeat(STEPS) { step ->
                val where = "seed $seed, step $step"
                if (step % 7 == 6) {
                    // Sync re-delivers a row exactly as stored: the index must not move.
                    val again = script.redelivery()
                    if (again != null) {
                        val before = incremental.index()
                        incremental.write(again, WriteOrigin.SYNC_INGEST)
                        assertEquals(before, incremental.index(), "$where: re-delivering $again changed the index")
                    }
                    return@repeat
                }
                val writes = script.step()
                writes.forEach(script.world::apply)
                writes.shuffled(random).forEach { incremental.write(it, if (random.nextBoolean()) WriteOrigin.USER else WriteOrigin.SYNC_INGEST) }
                writes.forEach { rebuilt.write(it, WriteOrigin.USER) }
                rebuilt.sessionContext.rebuildMailThreadIndex()

                val kept = incremental.index()
                val fromScratch = rebuilt.index()
                val (listings, totals) = incremental.expected()
                assertEquals(listings, kept.listings, "$where: listings after $writes")
                assertEquals(totals, kept.totals, "$where: totals after $writes")
                assertEquals(fromScratch, kept, "$where: the kept index is not the rebuilt one after $writes")
                listed += kept.listings.size
            }
            assertEquals(MailThreadIndex.GENERATION, incremental.generation())
            assertTrue(listed > STEPS, "seed $seed: the script must list something to test anything (listed $listed)")
        }
    }

    // ── the cases the design names ───────────────────────────────────────────

    private fun TestProxy.saveMessage(messageId: String, folder: String, threadId: String = "t1", at: Long = 100L, read: Boolean = false) {
        write(
            Write.SaveMessage(
                MailMessageValues(
                    messageId = messageId, threadId = threadId, origin = MailOrigin.RECEIVED,
                    parties = listOf(MailParty.from("fp-alice")), editedAtEpochMs = at, sentAtEpochMs = at,
                    receivedAtEpochMs = at, folder = folder, read = read,
                )
            ),
            WriteOrigin.USER,
        )
    }

    private fun TestProxy.listingKeys(): Set<String> = index().listings.keys

    @Test
    fun deletingAFolderListsItsMailUnderArchive_andRevivingItMovesItBack() = runTest {
        val proxy = createMailProxy(backgroundScope)
        val folder = MailLabelValues(labelId = "l-f1", kind = MailLabel.Kind.FOLDER, name = "Receipts")
        proxy.write(Write.SaveLabel(folder), WriteOrigin.USER)
        proxy.saveMessage("m1", folder = "l-f1")
        assertEquals(setOf("FOLDER|l-f1|t1"), proxy.listingKeys())
        assertEquals(mapOf("FOLDER|l-f1" to (1L to 1L)), proxy.index().totals)

        proxy.write(Write.DeleteLabel("l-f1"), WriteOrigin.SYNC_INGEST)
        assertEquals(setOf("FOLDER|ARCHIVE|t1"), proxy.listingKeys(), "nothing was written to the mail, and it is listed under Archive")
        assertEquals(mapOf("FOLDER|ARCHIVE" to (1L to 1L)), proxy.index().totals, "⚠ the gone folder's totals row is deleted")

        proxy.write(Write.SaveLabel(folder), WriteOrigin.SYNC_INGEST)
        assertEquals(setOf("FOLDER|l-f1|t1"), proxy.listingKeys(), "a revived folder lists its mail again")
    }

    @Test
    fun aLabelsViewComesAndGoesWithTheLabel_andAnEntryMayArriveBeforeItsMessage() = runTest {
        val proxy = createMailProxy(backgroundScope)
        val entry = MailLabelEntryValues(messageId = "m1", labelId = "l-a", applied = true, byUser = true, changedAtEpochMs = 5L)
        proxy.write(Write.SaveEntry(entry), WriteOrigin.SYNC_INGEST)
        assertEquals(emptySet(), proxy.listingKeys(), "an entry for a message not stored changes nothing")

        proxy.saveMessage("m1", folder = MailFolder.INBOX)
        assertEquals(setOf("FOLDER|INBOX|t1"), proxy.listingKeys(), "an entry whose label does not exist is ignored")

        proxy.write(Write.SaveLabel(MailLabelValues(labelId = "l-a", kind = MailLabel.Kind.LABEL, name = "Work")), WriteOrigin.SYNC_INGEST)
        assertEquals(setOf("FOLDER|INBOX|t1", "LABEL|l-a|t1"), proxy.listingKeys(), "the label's arrival finds the entry that came first")
        assertEquals(setOf("l-a"), proxy.index().listings.getValue("FOLDER|INBOX|t1").labels, "and puts its chip on the folder's row")

        val renamed = MailLabelValues(labelId = "l-a", kind = MailLabel.Kind.LABEL, name = "Work stuff", editedAtEpochMs = 9L)
        val before = proxy.index()
        proxy.write(Write.SaveLabel(renamed), WriteOrigin.USER)
        assertEquals(before, proxy.index(), "a rename changes nothing listed")

        proxy.write(Write.DeleteLabel("l-a"), WriteOrigin.USER)
        assertEquals(setOf("FOLDER|INBOX|t1"), proxy.listingKeys())
        assertEquals(emptySet(), proxy.index().listings.getValue("FOLDER|INBOX|t1").labels)
        assertNull(proxy.index().totals["LABEL|l-a"], "a view with no rows has no totals row")
    }

    @Test
    fun aReplyInSentMovesTheInboxConversationUp_andDeletingItMovesItBack() = runTest {
        val proxy = createMailProxy(backgroundScope)
        proxy.saveMessage("m1", folder = MailFolder.INBOX, threadId = "t1", at = 100L)
        proxy.saveMessage("m2", folder = MailFolder.INBOX, threadId = "t2", at = 200L)
        fun inbox(threadId: String) = proxy.index().listings.getValue("FOLDER|INBOX|$threadId")
        assertTrue(inbox("t2").latestAt > inbox("t1").latestAt)

        proxy.write(
            Write.SaveMessage(
                MailMessageValues(
                    messageId = "m3", threadId = "t1", origin = MailOrigin.OWN, parties = listOf(MailParty.to("fp-alice")),
                    editedAtEpochMs = 300L, sentAtEpochMs = 300L, folder = MailFolder.SENT, read = true,
                )
            ),
            WriteOrigin.USER,
        )
        assertEquals(300L, inbox("t1").latestAt, "rule 3: the borrowed reply orders the Inbox row")
        assertEquals(2L, inbox("t1").count)
        assertEquals(1L, inbox("t1").unreadHere, "rule 4: the read reply in Sent does not count here")

        proxy.write(Write.DeleteMessage("m3"), WriteOrigin.USER)
        assertEquals(100L, inbox("t1").latestAt, "a delete reads its thread before the row goes")
        assertFalse("FOLDER|SENT|t1" in proxy.listingKeys())
    }

    @Test
    fun aStoreThatHeldMailBeforeTheIndexIsBuiltOnStart_andAStaleGenerationIsRebuilt() = runTest {
        val proxy = createMailProxy(backgroundScope)
        proxy.saveMessage("m1", folder = MailFolder.INBOX)
        val kept = proxy.index()

        // A store from before the index: no state, no rows.
        val db = proxy.sessionContext.database
        db.transaction {
            listOf(
                proxy.viewListings("FOLDER|INBOX") to proxy.id(MailListing.ID, "FOLDER|INBOX|t1"),
                proxy.derived(MailService.Relations.VIEW_TOTALS, MailViewTotals.ID) to proxy.id(MailViewTotals.ID, "FOLDER|INBOX"),
                proxy.derived(MailService.Relations.THREAD_DIGESTS, MailThreadDigest.ID) to proxy.id(MailThreadDigest.ID, "t1"),
            ).forEach { (ref, id) ->
                db.removeFromArray(ref, id)
                db.deleteData(id)
            }
            db.deleteData(proxy.id(MailThreadIndexState.ID, MailThreadIndexState.SINGLETON_KEY))
        }
        assertEquals(emptyMap(), proxy.index().listings)

        // The same store, started again.
        proxy.restart()
        assertEquals(kept, proxy.index(), "the start builds what the maintainer had kept")
        assertEquals(MailThreadIndex.GENERATION, proxy.generation())

        // ⚠ An index an older generation built, with a row it got wrong: the start rebuilds it.
        val wrong = proxy.id(MailViewTotals.ID, "FOLDER|INBOX")
        db.transaction {
            db.saveData(MailViewTotals.create(proxy.sessionContext.context, MailThreadIndex.ViewKind.FOLDER, MailFolder.INBOX, 7L, 9L))
            proxy.saveState(generation = MailThreadIndex.GENERATION - 1)
        }
        assertEquals(7L to 9L, proxy.index().totals.getValue("FOLDER|INBOX"))
        proxy.restart()
        assertEquals(kept, proxy.index(), "a stale generation is rebuilt, not trusted")
        assertNotNull(db.getData(wrong))
    }

    /**
     * ⚠⚠ A store an older Control (v4 to v6) indexed keeps every view's listings in one flat relation, no longer in
     * the schema (`mail-mailbox-thread-index.md` §11). Its generation is behind, so the start clears
     * that relation and rebuilds into per-view arrays: nothing is listed twice, and nothing is left
     * where no read will ever look again.
     */
    @Test
    fun aStoreWithTheFlatListingsOfGenerationOneIsClearedAndRebuiltPerView() = runTest {
        val proxy = createMailProxy(backgroundScope)
        proxy.saveMessage("m1", folder = MailFolder.INBOX)
        val kept = proxy.index()
        val db = proxy.sessionContext.database
        val flat = proxy.derived("${MailService.ID}/listings", MailListing.ID)
        // As an older Control left it: the listing in the flat relation, the view's own array empty.
        db.transaction {
            val inbox = proxy.viewListings("FOLDER|INBOX")
            val row = db.getArrayData(inbox)!!.first()
            db.removeFromArray(inbox, proxy.id(MailListing.ID, "FOLDER|INBOX|t1"))
            db.addToArray(flat, row)
            proxy.saveState(generation = 1L)
        }
        assertEquals(1, db.getArrayMemberHashes(flat)?.size, "the old flat relation holds a row")

        proxy.restart()

        assertEquals(kept, proxy.index(), "rebuilt per view")
        assertEquals(0, db.getArrayMemberHashes(flat)?.size ?: 0, "and the flat relation is empty")
    }

    @Test
    fun aCurrentIndexIsNotRebuiltOnStart() = runTest {
        val proxy = createMailProxy(backgroundScope)
        proxy.saveMessage("m1", folder = MailFolder.INBOX)
        val db = proxy.sessionContext.database
        // A deliberately wrong total under the current generation: a start that rebuilt would fix it.
        db.saveData(MailViewTotals.create(proxy.sessionContext.context, MailThreadIndex.ViewKind.FOLDER, MailFolder.INBOX, 7L, 9L))
        proxy.restart()
        assertEquals(7L to 9L, proxy.index().totals.getValue("FOLDER|INBOX"))
    }

    @Test
    fun aBuildAnotherProcessHoldsIsLeftToIt_andAnExpiredOneIsTakenOver() = runTest {
        val proxy = createMailProxy(backgroundScope)
        proxy.saveMessage("m1", folder = MailFolder.INBOX)
        val kept = proxy.index()
        val db = proxy.sessionContext.database

        // Another process is part way through clearing, its lease live.
        db.transaction { proxy.saveState(generation = -1L, run = "other", leaseUntilMs = Long.MAX_VALUE) }
        proxy.restart()
        assertEquals("other", proxy.state()?.buildRun?.get(), "a live lease is left alone")
        assertEquals(-1L, proxy.generation())

        // Its process died: the lease ran out.
        db.transaction { proxy.saveState(generation = -1L, run = "other", leaseUntilMs = 1L) }
        proxy.restart()
        assertEquals(kept, proxy.index())
        assertEquals(MailThreadIndex.GENERATION, proxy.generation())
        assertEquals("", proxy.state()?.buildRun?.get())
    }

    @Test
    fun aBuildThatLostItsClaimWritesNothingMore() = runTest {
        val proxy = createMailProxy(backgroundScope)
        proxy.saveMessage("m1", folder = MailFolder.INBOX)
        val db = proxy.sessionContext.database
        // A build whose claim another process takes over right after it is made: every later step
        // re-checks the claim first, so it stops, and the final stamp is never written. The clock
        // is the seam: each check reads it before the state, so its second reading steals.
        var readings = 0
        val build = MailThreadIndexMaintainer(proxy.sessionContext, nowMs = {
            if (++readings > 1) db.saveData(stateRow(proxy, generation = -1L, run = "thief", lease = Long.MAX_VALUE))
            1_000L
        })
        build.deriveIfStale(force = true)
        assertEquals("thief", proxy.state()?.buildRun?.get())
        assertEquals(-1L, proxy.generation(), "the superseded build never stamps the generation")
    }

    @Test
    fun eventsWhileTheIndexIsClearedChangeNothing_andWhileItIsBuiltAreKept() = runTest {
        val proxy = createMailProxy(backgroundScope)
        proxy.saveMessage("m1", folder = MailFolder.INBOX)
        val db = proxy.sessionContext.database

        db.transaction { proxy.saveState(generation = -1L, run = "other", leaseUntilMs = Long.MAX_VALUE) }
        proxy.saveMessage("m2", folder = MailFolder.INBOX, threadId = "t2", at = 200L)
        assertFalse("FOLDER|INBOX|t2" in proxy.listingKeys(), "while clearing, an event writes nothing")

        db.transaction { proxy.saveState(generation = 0L, run = "other", leaseUntilMs = Long.MAX_VALUE) }
        proxy.saveMessage("m3", folder = MailFolder.INBOX, threadId = "t3", at = 300L)
        assertTrue("FOLDER|INBOX|t3" in proxy.listingKeys(), "while building, an event is kept")
    }

    /**
     * ⚠⚠ A start that finds another run's live lease leaves the build to it, and checks on it once
     * the lease has run out: a builder killed mid-build (and a start within its lease) must not
     * leave the mailbox "not ready" until the proxy's next start (`mail-mailbox-thread-index.md` §10.3).
     */
    @Test
    fun aBuildLeftToALeaseWhoseBuilderDiedIsTakenOverOnceTheLeaseRunsOut() = runTest {
        val proxy = createMailProxy(backgroundScope)
        proxy.saveMessage("m1", folder = MailFolder.INBOX)
        proxy.sessionContext.database.transaction { proxy.saveState(generation = -1L, run = "killed", leaseUntilMs = 61_000L) }
        var now = 1_000L
        val due = mutableListOf<Pair<Long, () -> Unit>>()
        MailThreadIndexMaintainer(proxy.sessionContext, nowMs = { now }, later = { delayMs, work -> due += delayMs to work }).startUp()
        assertEquals(-1L, proxy.generation(), "a live lease is left to its holder")
        assertEquals(1, due.size, "and checked on once it has run out")
        assertTrue(due.single().first >= 60_000L, "not before: ${due.single().first}")

        now = 62_000L
        due.removeAt(0).second()
        assertEquals(MailThreadIndex.GENERATION, proxy.generation(), "the expired lease is taken over and the build finished")
        assertTrue("FOLDER|INBOX|t1" in proxy.listingKeys())
        assertTrue(due.isEmpty(), "nothing more is due once the index is built")
    }

    @Test
    fun aLabelChangeIsQueuedInItsTransaction_andAStartWorksOffWhatAKillLeft() = runTest {
        val proxy = createMailProxy(backgroundScope)
        proxy.saveMessage("m1", folder = MailFolder.INBOX)
        proxy.write(Write.SaveEntry(MailLabelEntryValues(messageId = "m1", labelId = "l-a", applied = true, byUser = true, changedAtEpochMs = 1L)), WriteOrigin.USER)
        val before = proxy.index()

        // A process whose queue never ran: the label's save is recorded, its threads not rebuilt.
        val parked = mutableListOf<() -> Unit>()
        proxy.restart(background = { parked += it })
        parked.clear()
        proxy.write(Write.SaveLabel(MailLabelValues(labelId = "l-a", name = "A", kind = MailLabel.Kind.LABEL)), WriteOrigin.USER)
        assertEquals(1, proxy.state()?.let { MailIndexCodec.decode(it.pendingLabels.get()).size })
        assertEquals(before, proxy.index(), "the event itself rebuilds nothing")

        // Killed before it ran. The next start works the queue off.
        parked.clear()
        proxy.restart()
        assertTrue("LABEL|l-a|t1" in proxy.listingKeys(), "the queued label's threads are rebuilt on the next start")
        assertEquals(0, proxy.state()?.let { MailIndexCodec.decode(it.pendingLabels.get()).size })
    }

    /**
     * ⚠⚠ The mailbox reads the state through `threadIndexState` to tell a build under way from an
     * empty folder (`mail-mailbox-thread-index.md` §10.3). So the state is that relation's one
     * member at every stage a reader can see (clearing, building, stamped), and a store whose
     * state was saved before the relation existed is listed on the next start: otherwise its
     * mailbox would wait for a build that finished long ago.
     */
    @Test
    fun theStateIsTheOneMemberOfItsRelationAtEveryStage_andAStoreBuiltBeforeIsListedOnStart() = runTest {
        val proxy = createMailProxy(backgroundScope)
        proxy.saveMessage("m1", folder = MailFolder.INBOX)
        assertEquals(listOf(MailThreadIndex.GENERATION), proxy.listedGenerations())

        // A build watched from inside: each clock reading is a step of it, and records what a
        // reader of the relation would see then.
        val seen = mutableListOf<List<Long>>()
        MailThreadIndexMaintainer(proxy.sessionContext, nowMs = { seen += proxy.listedGenerations(); 1_000L })
            .deriveIfStale(force = true)
        assertTrue(listOf(-1L) in seen, "a reader sees the clearing: $seen")
        assertTrue(listOf(0L) in seen, "a reader sees the build: $seen")
        assertTrue(seen.all { it.size == 1 }, "the state is listed once, at every step: $seen")
        assertEquals(listOf(MailThreadIndex.GENERATION), proxy.listedGenerations())

        // A store an earlier maintainer built: the state saved, in no relation.
        val ref = proxy.derived(MailService.Relations.THREAD_INDEX_STATE, MailThreadIndexState.ID)
        proxy.sessionContext.database.removeFromArray(ref, proxy.id(MailThreadIndexState.ID, MailThreadIndexState.SINGLETON_KEY))
        assertEquals(emptyList(), proxy.listedGenerations())
        proxy.restart()
        assertEquals(listOf(MailThreadIndex.GENERATION), proxy.listedGenerations(), "a current index is listed on start, not left unread")
    }

    /** The generations `threadIndexState` lists, after checking it lists no row twice and none that is gone. */
    private fun TestProxy.listedGenerations(): List<Long> {
        val db = sessionContext.database
        val ref = derived(MailService.Relations.THREAD_INDEX_STATE, MailThreadIndexState.ID)
        val hashes = db.getArrayMemberHashes(ref).orEmpty()
        assertEquals(hashes.size, hashes.toSet().size, "the state is listed twice")
        val rows = db.getArrayData(ref)?.toList().orEmpty()
        assertEquals(hashes.size, rows.size, "a listed state is gone")
        return rows.map { (it as MailThreadIndexState).generation.get() }
    }

    /** What a new process does: a fresh maintainer, then its start. */
    private fun TestProxy.restart(background: (() -> Unit) -> Unit = { it() }) {
        val registry = sessionContext.proxy.observerRegistry
        registry.ofType<MailThreadIndexMaintainer>().forEach(registry::remove)
        sessionContext.installMailThreadIndex(background)
    }

    private fun TestProxy.state(): MailThreadIndexState? =
        sessionContext.database.getData(id(MailThreadIndexState.ID, MailThreadIndexState.SINGLETON_KEY)) as? MailThreadIndexState

    private fun stateRow(proxy: TestProxy, generation: Long, run: String, lease: Long): MailThreadIndexState {
        val current = proxy.state()
        return MailThreadIndexState.create(
            proxy.sessionContext.context, generation,
            current?.let { MailIndexCodec.decode(it.userFolders.get()).toSet() }.orEmpty(),
            current?.let { MailIndexCodec.decode(it.labels.get()).toSet() }.orEmpty(),
            buildRun = run, leaseUntilEpochMs = lease,
        )
    }

    private fun TestProxy.saveState(generation: Long, run: String = "", leaseUntilMs: Long = 0L) {
        sessionContext.database.saveData(stateRow(this, generation, run, leaseUntilMs))
    }

    private companion object {
        val SEEDS = listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L)
        const val STEPS = 120
    }
}
