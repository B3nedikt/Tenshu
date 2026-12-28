@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package org.tenshu.sdk.ios

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import app.tenshu.error.ErrorCopyKey
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.data.MailSyncSummary
import app.tenshu.mail.data.NotConnectedMailRepository
import app.tenshu.mail.model.MailMessageDetail
import app.tenshu.mail.model.MailReading
import app.tenshu.mail.model.MailReadingBlock
import app.tenshu.mail.model.senderCheckLine
import app.tenshu.mail.ui.ComposeViewModel
import app.tenshu.mail.ui.ConversationViewModel
import app.tenshu.mail.ui.MailProblem
import app.tenshu.mail.ui.MailReply
import app.tenshu.mail.model.MailSearchFilter
import app.tenshu.mail.ui.MailRecentSearches
import app.tenshu.mail.ui.MailSearchUiState
import app.tenshu.mail.ui.MailSearchViewModel
import app.tenshu.mail.ui.StoredMailRecentSearches
import app.tenshu.mail.ui.MailboxListBinding
import app.tenshu.mail.ui.MailboxViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.map
import app.tenshu.mail.ui.because
import app.tenshu.mail.ui.saysHeld
import app.tenshu.mail.ui.sentence
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArrayOf
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import platform.Foundation.NSData
import platform.Foundation.NSFileHandle
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import platform.Foundation.NSUserDefaults
import platform.Foundation.create
import platform.Foundation.closeFile
import platform.Foundation.fileHandleForReadingAtPath
import platform.Foundation.readDataOfLength
import platform.Foundation.writeToFile
import platform.posix.memcpy

/**
 * Wires the **real** Mail view-model layer (`:mail-shared-logic`) to iOS so the SwiftUI `mail-ios`
 * app can build each screen's view model and observe its `StateFlow` through SKIE
 * (`ios-proxy-architecture.md` §9.3 — "share view models + repos, native UI";
 * `mail-private-email-service.md` §3.9 *The iOS app*). The Mail twin of [CalendarSurface].
 *
 * Mail's Koin DI lives in `:mail-shared-ui` (Compose, not on iOS), so this object is the hand-wiring
 * the SwiftUI client needs instead of `mailModules()`.
 *
 * The default is the honest **not-connected** repository ([NotConnectedMailRepository]): an
 * unprovisioned app is empty and says why, never a mock with mail in it.
 *
 * ⚠ Swift names no `:mail-service` type: folder and label ids, a body's blocks and which sentence a
 * problem earns all come through here as plain values. That keeps the export list to
 * `:mail-shared-logic`, and keeps Swift off K/N's spelling of Kotlin enums and sealed types, which
 * nothing in the Linux gate can check.
 */
object MailSurface {

    private var repository: MailRepository = NotConnectedMailRepository()

    /** `null` means not yet known; see [controlReachable]. */
    private var reachable: Flow<Boolean?> = flowOf(false)

    /** Install the repository later view models bind, and the runtime's one reachability signal. */
    fun installRepository(mailRepository: MailRepository, reachability: Flow<Boolean?>) {
        repository = mailRepository
        reachable = reachability
    }

    /** Restore the not-connected surface: empty reads, refused writes, `controlReachable = false`. */
    fun installNotConnected() {
        repository = NotConnectedMailRepository()
        reachable = flowOf(false)
    }

    /**
     * Whether the installed repository can reach Control. ⚠ `null` is *not yet known*: the shell
     * shows no banner while it waits, because "still asking" is not "not connected".
     */
    fun controlReachable(): Flow<Boolean?> = reachable

    // ── view models: built fresh per call, owned by a SwiftUI `@StateObject` ───────────────────

    /**
     * The folder list and the rows of the folder being viewed. ⚠ Asks for one sync on creation (D15).
     * ⚠ Its pages are read off the main thread: over route 1 a page is a store query, and Paging
     * would otherwise run it where the list is collected, on the main thread (Photos' `readContext`).
     */
    fun mailboxViewModel(): MailboxViewModel = MailboxViewModel(repository, pagingReadContext = Dispatchers.Default)

    /**
     * The rows of [mailbox]'s view, a page at a time (`mail-mailbox-thread-index.md` MR-2), drawn
     * through `TenshuPagingPresenter` in the view model's own scope, which [close] ends.
     * ⚠⚠ The shell calls `touch(index)` from every row's `onAppear`, or the list never grows past
     * its first page.
     */
    fun mailboxList(mailbox: MailboxViewModel): MailboxListBinding = MailboxListBinding(mailbox, mailbox.viewModelScope)

    /**
     * [list]'s status as the `MailListStatus` name: `LOADING`, `EMPTY`, `LOADED`, `FAILED`,
     * `PREPARING` (the index is being built) or `NOT_READY` (its build stopped; offer
     * `MailboxViewModel.showMailSoFar`).
     */
    fun listStatus(list: MailboxListBinding): Flow<String> = list.status.map { it.name }

    /**
     * This device's recent searches, in Mail's own `NSUserDefaults` (its private container, never
     * the App Group): not in the realm, so not synced, and no other app reads them.
     */
    private val recentSearches: MailRecentSearches by lazy {
        val defaults = NSUserDefaults.standardUserDefaults
        StoredMailRecentSearches(
            load = { MailRecentSearches.decode(defaults.stringForKey(RECENT_SEARCHES_KEY)) },
            save = { defaults.setObject(MailRecentSearches.encode(it), forKey = RECENT_SEARCHES_KEY) },
        )
    }

    /** The search field's view model; every one shares this device's [recentSearches]. */
    fun searchViewModel(): MailSearchViewModel = MailSearchViewModel(repository, recent = recentSearches)

    /** The search filters by name, in the order the chips show them: `UNREAD`, `STARRED`, `ATTACHMENT`. */
    val searchFilters: List<String> get() = MailSearchFilter.entries.map { it.name }

    /** Turns the filter named [name] on, or off if it is on. An unknown name does nothing. */
    fun toggleSearchFilter(search: MailSearchViewModel, name: String) {
        MailSearchFilter.entries.firstOrNull { it.name == name }?.let(search::toggleFilter)
    }

    /** Whether the filter named [name] is on in [state]. */
    fun isSearchFilterOn(state: MailSearchUiState, name: String): Boolean = state.filters.any { it.name == name }

    /** One conversation as [folder] shows it, or as the label [label] shows it when not `null`. */
    fun conversationViewModel(threadId: String, folder: String, label: String?): ConversationViewModel =
        ConversationViewModel(repository, threadId = threadId, folder = folder, label = label)

    /** A new message. ⚠ Not `new…`: Kotlin/Native renames a method starting with `new` for Objective-C. */
    fun blankMessageViewModel(): ComposeViewModel = ComposeViewModel(repository)

    /** A reply, from `ConversationViewModel.reply()`. */
    fun replyViewModel(reply: MailReply): ComposeViewModel = ComposeViewModel(repository, reply = reply)

    /** An existing draft, continued. */
    fun draftViewModel(draftId: String): ComposeViewModel = ComposeViewModel(repository, draftId = draftId)

    /**
     * Clears a view model as a `ViewModelStore` would: `onCleared` runs, then its scope ends.
     * ⚠⚠ Owed by every Swift model that holds one, in its `deinit`: nothing on iOS clears a Kotlin
     * view model, and an open conversation's whole-body retries (`ConversationViewModel.readFullBody`)
     * would otherwise run on for the process. ⚠ Never just cancel the scope: the composer saves
     * what autosave has not written yet in `onCleared`, so a cancel drops the last words typed.
     */
    fun close(viewModel: ViewModel) = ViewModelStore().run {
        put(CLOSING_KEY, viewModel)
        clear()
    }

    // ── folders and labels, as the service names them ──────────────────────────────────────────

    val inbox: String get() = MailFolder.INBOX
    val drafts: String get() = MailFolder.DRAFTS
    val sent: String get() = MailFolder.SENT
    val archive: String get() = MailFolder.ARCHIVE
    val spam: String get() = MailFolder.SPAM
    val trash: String get() = MailFolder.TRASH

    /** The label every starred message carries; its view is "Starred". */
    val starred: String get() = MailLabel.STARRED

    /** `MailLabel.Kind` of a user folder and of a label. */
    val kindFolder: String get() = MailLabel.Kind.FOLDER
    val kindLabel: String get() = MailLabel.Kind.LABEL

    /** Whether [id] is a system folder the shell names itself; else it is listed by its own name. */
    fun isSystemFolder(id: String): Boolean = id in MailFolder.ALL

    // ── what a screen shows ─────────────────────────────────────────────────────────────────────

    /** [message]'s body as blocks to draw (`MailReading`): nothing in them loads anything. */
    fun reading(message: MailMessageDetail): List<MailReadingBlock> = MailReading.blocks(message)

    /** [block]'s kind as its name: `PARAGRAPH`, `HEADING`, `PREFORMATTED` or `RULE`. */
    fun blockKind(block: MailReadingBlock): String = block.kind.name

    /**
     * What the mail edge found about [message]'s sender, as the `SenderCheck` name: `NONE`,
     * `VERIFIED`, `NOT_VERIFIED` or `FAILED`. ⚠ A name rather than the enum: its `NONE` would meet
     * Swift's `Optional.none` in every `switch`.
     */
    fun senderCheck(message: MailMessageDetail): String = message.senderCheckLine().check.name

    /** What the sentence for [senderCheck] names. ⚠⚠ Never the sender's display name, which nothing vouches for. */
    fun senderCheckNames(message: MailMessageDetail): String = message.senderCheckLine().names

    /** Whether [link] may be handed to the system browser: `http`/`https` only. */
    fun isWebLink(link: String): Boolean = MailReading.isWebLink(link)

    /** Which sentence [problem] earns, as the `MailProblemCopy` entry's name (`NO_RECIPIENT`, …). */
    fun problemSentence(problem: MailProblem): String = problem.sentence.name

    /** The catalogue entry the sentence goes on with (`ErrorCopySurface.labelForKey`), or `null`. */
    fun problemBecause(problem: MailProblem): ErrorCopyKey? = problem.because

    /** Which sentence [summary] earns, as the `MailSyncCopy` entry's name (`DONE`, `OFFLINE`, …). */
    fun syncSentence(summary: MailSyncSummary): String = summary.sentence.name

    /** The per-message attachment limit in whole megabytes, for the sentence that names it. */
    val maxAttachmentMegabytes: Int get() = (MailAttachment.MAX_BYTES_PER_MESSAGE / (1024 * 1024)).toInt()

    /** Whether the held-mail sentence follows [syncSentence]'s. */
    fun syncSaysHeld(summary: MailSyncSummary): Boolean = summary.saysHeld

    // ── files: the shell drives the pickers, this side reads and writes the bytes ─────────────

    /**
     * Import the file at [path] (an mbox or one `.eml`), which the shell copied out of the document
     * picker into its own container, through [mailbox] (`MailboxViewModel.importMail`).
     * ⚠ The copy must stay until the import ends: it is read twice, once to ask about it.
     */
    fun importFile(mailbox: MailboxViewModel, path: String) = mailbox.importMail(FileMailImportSource(path))

    /**
     * Attach the file at [path] to [composer]. ⚠ Read up to one byte past the per-message limit,
     * never more: the service refuses what is past it with a sentence of its own, and a file of
     * gigabytes is not read into memory first to be refused.
     */
    suspend fun attachFile(composer: ComposeViewModel, path: String, fileName: String, mimeType: String) {
        val bytes = withContext(Dispatchers.IO) { readUpToLimit(path) }
        if (bytes == null) composer.onAttachFileFailed() else composer.attach(fileName, mimeType, bytes)
    }

    /**
     * The attachment's bytes written to a fresh temporary file named [fileName], for the shell's
     * "Save to Files" picker to move where the user chooses; its path, or `null` after the view
     * model has set the problem (not here, never fetched, unreadable) or the write failed.
     */
    suspend fun attachmentToTemporaryFile(conversation: ConversationViewModel, attachmentId: String, fileName: String): String? {
        val bytes = conversation.attachmentData(attachmentId) ?: return null
        val written = withContext(Dispatchers.IO) {
            val directory = NSTemporaryDirectory() + "mail-attachments/" + NSUUID().UUIDString()
            val created = NSFileManager.defaultManager.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null)
            val path = "$directory/${safeFileName(fileName)}"
            if (created && bytes.toNSData().writeToFile(path, atomically = true)) path else null
        }
        if (written == null) conversation.onAttachmentSaveFailed()
        return written
    }

    /** A name a file can have: no path separators, no leading dot, never empty. */
    internal fun safeFileName(name: String): String {
        val cleaned = name.map { if (it == '/' || it == '\\' || it == ':' || it.code < 0x20) '_' else it }
            .joinToString("").trim().trimStart('.')
        return cleaned.ifEmpty { "attachment" }.take(200)
    }

    private fun readUpToLimit(path: String): ByteArray? = autoreleasepool {
        val handle = NSFileHandle.fileHandleForReadingAtPath(path) ?: return@autoreleasepool null
        try {
            val data = handle.readDataOfLength((MailAttachment.MAX_BYTES_PER_MESSAGE + 1).convert())
            val size = data.length.toInt()
            ByteArray(size).also { result ->
                if (size > 0) result.usePinned { pinned -> memcpy(pinned.addressOf(0), data.bytes, size.convert()) }
            }
        } finally {
            handle.closeFile()
        }
    }

    private fun ByteArray.toNSData(): NSData = memScoped {
        NSData.create(bytes = allocArrayOf(this@toNSData), length = size.toULong())
    }
}

/** The one key a view model is put under in [MailSurface.close]'s throwaway store. */
private const val CLOSING_KEY = "closing"

/** Where [MailSurface]'s recent searches are kept in `NSUserDefaults`. */
private const val RECENT_SEARCHES_KEY = "app.tenshu.mail.recentSearches"
