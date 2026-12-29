package app.tenshu.control.bridge

import org.tenshu.core.common.util.WholeFileHashingWriter
import org.tenshu.core.common.proxy.FileDatabase
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import org.koin.core.Koin
import org.tenshu.core.NotFoundError
import org.tenshu.core.TError
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.Selector
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.fields
import org.tenshu.core.collection.list.flow
import org.tenshu.core.collection.list.relations
import org.tenshu.core.collection.list.search
import org.tenshu.core.collection.list.select
import org.tenshu.core.collection.list.toList
import org.tenshu.core.collection.list.traverse
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.core.ListBuilder
import org.tenshu.core.common.proxy.BridgeException
import org.tenshu.core.common.proxy.BridgeHandler
import org.tenshu.core.common.proxy.NativeBridgeServer
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.get
import org.tenshu.core.equalTo
import org.tenshu.core.file.Category
import org.tenshu.core.common.util.wholeFileHashOf
import org.tenshu.core.file.ContentHash
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.ContentModifiedAt
import org.tenshu.core.file.CreatedAt
import org.tenshu.core.file.Data
import org.tenshu.core.file.File
import org.tenshu.core.file.FileCategory
import org.tenshu.core.file.Folder
import org.tenshu.core.file.GetStoredThumbnail
import org.tenshu.core.file.LastModifiedAt
import org.tenshu.core.file.contentModifiedAtOrCreated
import org.tenshu.core.file.Size
import org.tenshu.core.file.Thumbnail
import org.tenshu.core.file.ThumbnailLarge
import org.tenshu.core.file.fileCategoryForName
import org.tenshu.core.file.files
import org.tenshu.core.file.isPdf
import org.tenshu.core.file.path
import org.tenshu.core.file.system.AlreadyExistsError
import org.tenshu.core.file.system.FileSystem
import org.tenshu.core.file.system.MoveNeedsLocalBytesError
import org.tenshu.core.file.system.StillSyncingError
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.deleteFile
import org.tenshu.core.file.system.moveFile
import org.tenshu.core.file.system.replaceFile
import org.tenshu.core.file.system.uploadFile
import org.tenshu.core.file.system.uploadSourceFile
import org.tenshu.core.file.system.replaceSourceFile
import org.tenshu.core.common.util.wholeFileHashOfStream
import org.tenshu.file.proxy.OfferedSourceFiles
import org.tenshu.core.fold
import org.tenshu.core.get
import org.tenshu.core.relation.eager
import org.tenshu.core.resolve
import org.tenshu.core.ifEmptyError
import org.tenshu.file.client.fileService
import org.tenshu.storage.InsufficientStorageError
import org.tenshu.sync.client.syncService
import org.tenshu.sync.closeContentStream
import org.tenshu.sync.openContentStream
import org.tenshu.sync.readContentRange
import java.io.File as JavaFile
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration.Companion.seconds

/**
 * What the File Provider methods share across requests: the identifier map and the change
 * feed (docs/proposals/desktop-macos-integration.md §5a). One per daemon.
 *
 * [journal] persists the identifiers; `null` keeps them in memory (tests).
 */
class FileProviderBridgeState internal constructor(
    journal: JavaFile?,
    stagingDir: JavaFile?,
    sharedAccess: SharedRealmAccess?,
    keptFile: JavaFile? = null,
    clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * [koin] reaches the member's placements (`drive-shared-placements.md` PL3); without it only the personal realm is
     * served, as before. [kept] persists what *Keep Downloaded* was chosen for; `null` keeps it in memory (tests).
     */
    constructor(
        journal: JavaFile? = null,
        stagingDir: JavaFile? = null,
        koin: Koin? = null,
        kept: JavaFile? = null,
        clock: () -> Long = System::currentTimeMillis,
    ) : this(journal, stagingDir, koin?.let { ClientSharedRealmAccess(it) }, kept, clock)

    internal val ids = FileProviderIds(journal)
    internal val feed = FileProviderChangeFeed()

    /** Holds back a listing that would remove most of what Finder was shown (§6e). */
    internal val listings = ListingGuard(clock)

    /** What Finder's *Keep Downloaded* was chosen for (§5c). */
    internal val kept = FileProviderKept(keptFile)

    /** What the extension has been handed, for telling a stale delete from a current one (§6b). */
    internal val reported = FileProviderReported()

    /** A member's placements, beside the personal realm in the same path space (PL3). */
    internal val shared = FileProviderShared(sharedAccess)

    /** Where file contents are handed over by name instead of inside a reply (§5b). */
    internal val staging = FileProviderStaging(stagingDir)

    /** Caps concurrent `thumbnail` requests; see [THUMBNAIL_CONCURRENCY]. */
    internal val thumbnailGate = Semaphore(THUMBNAIL_CONCURRENCY)

    private val lock = ReentrantLock()

    /**
     * Runs [block] with no other identifier-touching request in flight.
     *
     * ⚠⚠ Bridge requests run concurrently, and a feed refresh is "list the realm, prune ids
     * whose path is gone, mint the rest". Interleaved with a rename, a refresh that listed the
     * realm *before* the rename prunes the id the rename just re-pointed (its new path is not
     * in the stale listing) and mints a fresh one for the old path — the rename then returns
     * an identifier that is already dead. The same holds for anything that mints (a listing, a
     * create) or drops (a delete) an id, so all of them share this one lock. `readContents`
     * only *resolves* an id and stays outside it, so a large download does not stall listings.
     */
    internal fun <T> exclusive(block: () -> T): T = lock.withLock(block)
}

/**
 * The File Provider methods' names on the wire: `fileProvider.v2.<name>`.
 *
 * ⚠⚠ The version is in the NAME because Control and Drive are separate installs. v1 addressed
 * items by path under these same bare names; had v2 kept them, a new extension against an old
 * daemon would have had `listFolder {id: "root"}` answered as a path listing and then failed
 * on the next call — half-working, with path-shaped ids leaking into Finder's database. With
 * distinct names a mismatched pair fails every call the same clean way (`unknown_method`,
 * which the extension treats as "daemon unavailable, retry"), in either direction. Bump the
 * number, do not reuse a name, when a parameter changes meaning.
 */
internal const val FILE_PROVIDER_METHOD_PREFIX = "fileProvider.v2."

/** The refusals of a folder shared with this account (PL3): only an extension that sends `refusals` maps them. */
private val REFUSAL_CODES = setOf("read_only", "not_permitted")

/** [e] as the extension that sent [params] understands it: a refusal is `too_large` to one from before PL3. */
internal fun refusalFor(params: Map<String, String>, e: BridgeException): BridgeException =
    if (params["refusals"] == "1" || e.code !in REFUSAL_CODES) e else BridgeException("too_large", e.message.orEmpty())

/** How often a content read follows an identifier that moved under it before giving up. */
private const val READ_REMAP_RETRIES = 3

/**
 * How many `thumbnail` requests may be working at once. Finder asks for a whole folder's worth
 * in one burst, and each can fall through to a relay pull; uncapped, that burst is what filled
 * the bridge (see `NativeBridgeServer`'s *Threading* note).
 */
private const val THUMBNAIL_CONCURRENCY = 8

/**
 * ⚠⚠ The most a `thumbnail` request may take once its handler runs, queueing for
 * [THUMBNAIL_CONCURRENCY] included (not time queued for a bridge thread before that, and only as
 * far as the read is cancellable). Every handler holds a thread while it waits, so an unbounded
 * relay pull pins one for as long as the relay stays silent. Past this the answer is
 * `unavailable` — an error, which the system asks about again — never "no thumbnail", which it
 * would cache (see [storedThumbnail]). Owed work: `docs/tech-debt.md`, the desktop bridge entry.
 */
private val THUMBNAIL_TIMEOUT = 20.seconds

/**
 * Shorter than the tray agent's own bridge timeout (15 s, `BridgeClient.TimeoutMs`): past that the agent has given up,
 * and a request still working holds a thumbnail slot and a bridge thread for nothing.
 */
private val EXPLORER_THUMBNAIL_TIMEOUT = 12.seconds

/** The largest upload the bridge takes. */
private const val MAX_UPLOAD_BYTES = org.tenshu.core.common.content.LargestSegmentedContentBytes

internal fun fileProviderMethod(name: String): String = FILE_PROVIDER_METHOD_PREFIX + name

/**
 * Registers the native-bridge **file-read** methods that back the macOS Drive
 * File Provider (docs/proposals/desktop-macos-integration.md §5 / §5a).
 *
 * Every item is addressed by an **identifier**, never a path — see [FileProviderIds] for why
 * and for what the identifier does and does not survive. `"root"` is the realm root.
 *
 *  - `listFolder(id)` — children of that folder, each shaped as a [BridgeFileItem].
 *  - `itemMetadata(id)` — one item's metadata.
 *  - `readContents(id)` — the file's raw bytes, base64-encoded for the JSON envelope.
 *  - `thumbnail(id, width, height)` — a stored thumbnail class for a file whose bytes need not
 *    be here; `{ available: false }` when the realm has none. See [storedThumbnail].
 *  - `listAll()` — every item in the realm plus the current anchor; the working set.
 *  - `currentAnchor()` — the change feed's anchor for the realm as it is now.
 *  - `changesSince(anchor)` — `{ anchor, expired, updated: [item], deleted: [id] }`. An anchor
 *    the feed cannot answer comes back `expired: true` and the caller must re-list.
 *
 * These run **in the Control daemon**, reading through the in-process [TenshuClient]
 * file-service. Deps are resolved lazily per request from [koin]; suspend reads run under
 * `runBlocking` on the bridge's own handler dispatcher — ⚠⚠ never on `Dispatchers.IO`, which the
 * reads themselves need (`NativeBridgeServer`'s *Threading* note).
 *
 * ⚠ `listAll`, `currentAnchor` and `changesSince` each **walk the whole realm**. There is no
 * files-scoped change signal to ask instead, so the cost of noticing a change is a full
 * listing; the caller polls, and must not poll fast.
 *
 * ⚠ `readContents` base64-encodes the whole file into the JSON reply; large-file streaming is
 * still owed (proposal §6a). Errors surface as [BridgeException] codes (`not_found` /
 * `unavailable` / `invalid_request`) the extension maps to `NSFileProviderError`.
 */
fun NativeBridgeServer.registerFileMethods(koin: Koin, state: FileProviderBridgeState) {
    register(fileProviderMethod("listFolder")) { params ->
        state.exclusive {
            val path = state.pathOf(params.require("id"))
            val items = runBlocking {
                val fileSystem = koin.fileSystem()
                state.sharedReady(koin)
                // Inside a placement: the realm's rows. Elsewhere the personal folder, with any placement filed in it.
                val personal = if (state.shared.at(path) != null) emptyList() else fileSystem.root.files
                    .childrenOf(path)
                    .select { itemProjection() }
                    .flow()
                    .first()
                    .fold(
                        onSuccess = { list -> list.toList().map { state.personalItem(ProjectedFile(it)) } },
                        // ⚠⚠ Never a blanket `not_found`: Finder acts on that by removing the folder, and
                        // every downloaded copy under it, from disk.
                        onFailure = { throw it.asBridgeException("listFolder", path) },
                    )
                personal + state.shared.childrenOf(path).map { state.shared.item(it, state.ids) }
            }
            // Finder removes from disk whatever a folder's listing no longer names (§6e).
            val listed = items.mapTo(HashSet()) { FileProviderIds.normalise(it.path) }
            if (state.listings.distrusts("folder:$path", state.ids.childrenOf(path), listed)) throw state.heldBack(path)
            folderResult(state.told(items))
        }
    }

    register(fileProviderMethod("itemMetadata")) { params ->
        state.exclusive {
            val path = state.pathOf(params.require("id"))
            metadataResult(state.told(runBlocking { state.sharedReady(koin); state.metadataOf(koin.fileSystem(), path) }))
        }
    }

    register(fileProviderMethod("readContents")) { params ->
        val id = params.require("id")
        // Outside the lock, so a download does not stall listings — which means a rename can
        // land between resolving the id and reading the row, in either of two ways:
        //  - the old path is now empty, and the read fails (as `not_found`, or as `internal`
        //    when it was the PARENT that moved and the chain broke a level up);
        //  - the old path already holds a DIFFERENT file, and the read succeeds with bytes
        //    that are not this item's — which Finder would cache under this identifier.
        // So the mapping is checked again after every attempt, success or failure, and the
        // result stands only if the id still named the path that was read.
        state.exclusive { runBlocking { state.sharedReady(koin) } }
        val bytes = runBlocking {
            state.readFollowing(id) { path ->
                val sharedRow = state.shared.at(path)
                if (sharedRow == null) koin.fileSystem().readBytes(path)
                else java.io.ByteArrayOutputStream().also { state.shared.copy(sharedRow, it) { false } }.toByteArray()
            }
        }
        contentsResult(bytes)
    }

    register(fileProviderMethod("thumbnail")) { params ->
        val id = params.require("id")
        val maxEdge = maxOf(params.requireEdge("width"), params.requireEdge("height"))
        // Resolves only, like `readContents`, and for the same reason outside the lock: the
        // cold path is a content-plane fetch. The same re-check keeps a thumbnail of whatever
        // now sits at the old path from being cached under this identifier.
        state.exclusive { runBlocking { state.sharedReady(koin) } }
        val bytes = runBlocking {
            try {
                withTimeout(THUMBNAIL_TIMEOUT) {
                    state.thumbnailGate.withPermit {
                        state.readFollowing(id) { path ->
                            val sharedRow = state.shared.at(path)
                            if (sharedRow == null) koin.fileSystem().storedThumbnail(path, maxEdge)
                            else state.shared.thumbnail(sharedRow, maxEdge)
                        }
                    }
                }
            } catch (e: TimeoutCancellationException) {
                throw BridgeException("unavailable", "thumbnail for '$id' timed out")
            }
        }
        thumbnailResult(bytes)
    }

    // Contents by hand-off (§5b): the daemon writes the file into the staging directory under
    // the name the caller chose and answers with its size; no byte crosses the bridge. Like
    // `readContents` it only resolves the id, runs outside the lock, and stands only if the id
    // still named the path that was read.
    register(fileProviderMethod("fetchContents")) { params ->
        val id = params.require("id")
        val staged = params.require("staged")
        state.staging.validate(staged)
        try {
            state.exclusive { runBlocking { state.sharedReady(koin) } }
            val size = runBlocking {
                state.readFollowing(id) { path ->
                    val sharedRow = state.shared.at(path)
                    if (sharedRow == null) {
                        koin.get<TenshuClient>().stageContents(path, state.staging, staged, koin.getOrNull<FileDatabase>())
                    }
                    else state.staging.createDownload(staged).use { sink ->
                        state.shared.copy(sharedRow, sink) { state.staging.isCancelled(staged) }
                    }
                }
            }
            state.staging.settled(staged)
            mapOf("staged" to staged, "size" to size)
        } catch (e: Throwable) {
            // A half-written plaintext file must not outlive the request that failed.
            state.staging.discard(staged)
            throw e
        }
    }

    // Stops the `fetchContents` writing to `staged` at its next chunk. A separate request on a
    // separate connection, because the one being cancelled is blocked in its handler.
    register(fileProviderMethod("cancelTransfer")) { params ->
        state.staging.cancel(params.require("staged"))
        mapOf("ok" to true)
    }

    register(fileProviderMethod("listAll")) { _ ->
        state.exclusive {
            val (items, anchor) = runBlocking { koin.fileSystem().refreshFeed(state) }
            folderResult(items) + ("anchor" to anchor)
        }
    }

    register(fileProviderMethod("currentAnchor")) { _ ->
        state.exclusive {
            mapOf("anchor" to runBlocking { koin.fileSystem().refreshFeed(state) }.second)
        }
    }

    register(fileProviderMethod("changesSince")) { params ->
        state.exclusive {
            val since = params.require("anchor")
            val (items, _) = runBlocking { koin.fileSystem().refreshFeed(state) }
            changesResult(state.feed.changesSince(since), items)
        }
    }
}

/**
 * Registers the bridge method behind Explorer's thumbnails for the Tenshu Drive folder (desktop-windows-port.md §7.9,
 * X2), called by the tray agent's `ThumbnailProvider`:
 *
 *  - `explorer.v1.thumbnail(path, size)` — [path] is the Windows path Explorer asked about; the answer is
 *    [thumbnailResult] of the file's stored thumbnail class, by the same rule as Finder's ([storedThumbnail]).
 *
 * ⚠⚠ The realm path comes from the placeholder's own identity ([ExplorerSyncRoot.realmPathOf]), never from the Windows
 * path's text, and nothing reads the file: a thumbnail must not download what it shows.
 */
fun NativeBridgeServer.registerExplorerMethods(koin: Koin) {
    val gate = Semaphore(THUMBNAIL_CONCURRENCY)
    register("explorer.v1.thumbnail") { params ->
        val windowsPath = try {
            java.nio.file.Path.of(params.require("path"))
        } catch (e: java.nio.file.InvalidPathException) {
            throw BridgeException("invalid_request", "'path' is not a path")
        }
        val maxEdge = params.requireEdge("size")
        val identity = ExplorerSyncRoot.identityOf(windowsPath)
            ?: throw BridgeException("not_found", "not a Tenshu Drive file")
        val realmPath = identity.path
        val bytes = runBlocking {
            try {
                withTimeout(EXPLORER_THUMBNAIL_TIMEOUT) {
                    gate.withPermit {
                        // A member's shared file (PL4): the shared realm's stored classes, by the file id it names.
                        val shared = identity.shared
                        if (shared == null) koin.fileSystem().storedThumbnail(realmPath, maxEdge)
                        else ClientSharedRealmAccess(koin, label = "explorer").thumbnailListed(shared.realmId, shared.fileId, shared.parentFileId, maxEdge)
                    }
                }
            } catch (e: TimeoutCancellationException) {
                throw BridgeException("unavailable", "thumbnail for '$realmPath' timed out")
            }
        }
        thumbnailResult(bytes)
    }
}

/**
 * Registers the native-bridge **file-write** methods that back the macOS Drive
 * File Provider's write path (docs/proposals/desktop-macos-integration.md §6):
 *
 *  - `createFolder(parentId, name)` / `createFile(parentId, name, data, modified?)` — `createItem`.
 *    `modified` is the new file's own modification time in epoch millis, when Finder's template
 *    carried one: a file dragged in keeps its date instead of taking the moment of the copy.
 *  - `modifyContents(id, data)` — overwrite an existing file's bytes.
 *  - `moveItem(id, parentId, name)` — rename and/or move; the item **keeps its identifier**.
 *  - `deleteItem(id)`.
 *  - `setKept(id, kept)` — records or withdraws Finder's *Keep Downloaded* for an item ([FileProviderKept]).
 *
 * Create / modify / move return the resulting `{ item }` so the extension gets the post-write
 * `NSFileProviderItem` in one round-trip; `deleteItem` returns `{ ok: true }`. A name collision
 * surfaces as the `already_exists` code so the extension can map it to a File Provider conflict.
 *
 * ⚠ Writes go **straight to the file-service** — proxy-side permission enforcement
 * (`tenshu-rei.md` §2.2) is deferred, like the reads. `createFile` / `modifyContents` carry the
 * whole payload as base64.
 */
fun NativeBridgeServer.registerFileWriteMethods(koin: Koin, state: FileProviderBridgeState) {
    // ⚠ Drive and Control update apart. An extension from before PL3 maps `read_only` / `not_permitted` to "server
    // unreachable", which backs the whole domain off and retries the write for good. One that knows them says so
    // (`refusals`); to the others a refusal is `too_large`, the code they already take as "this item cannot sync".
    fun write(name: String, handler: BridgeHandler) = register(fileProviderMethod(name)) { params ->
        try {
            handler.handle(params)
        } catch (e: BridgeException) {
            throw refusalFor(params, e)
        }
    }

    write("createFolder") { params ->
        state.exclusive {
            val parent = state.pathOf(params.require("parentId"))
            val path = childPath(parent, params.requireName())
            // Before the refusal, as in every write: a restart forgets the placements, and until
            // they are read again nothing below would know `parent` is shared.
            runBlocking { state.sharedReady(koin) }
            state.shared.refuseWriteAt(parent, "createFolder")
            state.shared.refuseTaken(path)
            runBlocking {
                val fileSystem = koin.fileSystem()
                fileSystem.createFolder(path).orThrowWrite("createFolder", path)
                metadataResult(state.told(state.metadataOf(fileSystem, path)))
            }
        }
    }

    write("createFile") { params ->
        state.createFile(
            koin, params.require("parentId"), params.requireName(), BytesContent(params.requireData()), params.modifiedAt(),
        )
    }

    write("modifyContents") { params ->
        state.modifyContents(koin, params.require("id"), BytesContent(params.requireData()), params["base"])
    }

    // The by-hand-off twins (§5b): the extension has put the new contents in the staging
    // directory and names the file. It is consumed here — removed whether the write succeeds
    // or not, since a retry stages a fresh copy.
    // ⚠ The staged file is handed to the proxy by name and read by range (`file-streaming-upload.md`
    // D5), inside the write's lock: one upload at a time.
    write("createFileFrom") { params ->
        val parentId = params.require("parentId")
        val name = params.requireName()
        val staged = params.require("staged")
        val modifiedAt = params.modifiedAt()
        try {
            state.exclusive { state.createFile(koin, parentId, name, state.staging.contentOf(koin, staged), modifiedAt) }
        } finally {
            state.staging.discard(staged)
        }
    }

    write("modifyContentsFrom") { params ->
        val id = params.require("id")
        val staged = params.require("staged")
        try {
            state.exclusive { state.modifyContents(koin, id, state.staging.contentOf(koin, staged), params["base"]) }
        } finally {
            state.staging.discard(staged)
        }
    }

    write("moveItem") { params ->
        state.exclusive {
            val id = params.require("id")
            val name = params.requireName()
            runBlocking {
                val fileSystem = koin.fileSystem()
                state.sharedReady(koin)
                // A move this bridge deferred earlier may have been replayed since; the retry
                // of that same request must find the identifier already at its destination.
                state.ids.settleDeferredMoves(fileSystem.presentAmong(state.ids.deferredMovePaths()))
                val from = state.pathOf(id)
                val to = childPath(state.pathOf(params.require("parentId")), name)
                if (from == to) return@runBlocking metadataResult(state.told(state.metadataOf(fileSystem, from)))
                // A member's placement moves as the placement, never through `moveFile` (§4.5); anything inside one
                // does not move at all.
                if (state.shared.at(from) != null) {
                    val taken = to in fileSystem.presentAmong(setOf(to))
                    return@runBlocking metadataResult(state.shared.item(state.shared.move(from, to, taken, state.ids), state.ids))
                }
                state.shared.refuseWriteAt(parentOf(to), "moveItem")
                state.shared.refuseTaken(to)
                // The intent is journalled BEFORE the move: if Control dies between the move
                // committing and the re-point below, the next start still knows this id was
                // on its way to `to`. Files only — a folder has nothing to recognise it by.
                val fingerprint = fileSystem.presentAmong(setOf(from))[from]
                if (fingerprint != null) state.ids.deferMove(from, to, fingerprint)
                try {
                    fileSystem.moveFile(from, to).orThrowWrite("moveItem", "$from -> $to")
                } catch (e: BridgeException) {
                    state.ids.cancelMove(from)
                    throw e
                }
                // ⚠ `moveFile` can report success for a move it only *deferred*: nothing is at `to`
                // yet and the item is still at `from`. So "the destination cannot be read" has
                // two meanings, and the SOURCE tells them apart:
                //  - source still there → deferred. The id stays put and the deferral is
                //    remembered, so the replay re-points it instead of retiring it.
                //  - source gone → the move was applied and only the read-back failed. The id
                //    follows the item now; the retry then finds it already at `to`.
                val moved = try {
                    fileSystem.readEntityItem(to)
                } catch (e: BridgeException) {
                    // A read that FAILED says nothing either way; the journalled intent settles
                    // it on a later refresh, whichever happened.
                    if (e.code != "not_found") throw e
                    if (from in fileSystem.presentAmong(setOf(from))) {
                        // The intent recorded above stays open and is settled by the replay.
                        throw BridgeException("unavailable", "moveItem '$from' -> '$to' has not been applied yet")
                    }
                    state.ids.moved(from, to)
                    throw BridgeException("unavailable", "moveItem '$from' -> '$to' applied; '$to' is not readable yet")
                }
                state.ids.moved(from, to)
                metadataResult(state.told(state.personalItem(moved)))
            }
        }
    }

    // Finder's *Keep Downloaded* and its undo (§5c): records the choice and answers the item as it now is. The
    // items it covers change with it, and reach Finder through the change feed.
    // ⚠ Personal items only: there is no per-device pin for a folder shared with this account
    // (drive-shared-placements.md §8 Q8).
    write("setKept") { params ->
        state.exclusive {
            val id = params.require("id")
            val keep = params.require("kept") == "1"
            val path = state.pathOf(id)
            if (path == FileProviderIds.ROOT_PATH) throw BridgeException("invalid_request", "the root cannot be kept")
            runBlocking {
                state.sharedReady(koin)
                if (state.shared.at(path) != null) {
                    throw BridgeException("not_permitted", "'$path' is shared with this account and cannot be kept")
                }
                // Read first: an identifier whose item is gone must not be recorded.
                val row = koin.fileSystem().readEntityItem(path)
                if (keep) state.kept.keep(id, state.ids) else state.kept.release(id, state.ids)
                metadataResult(state.told(state.personalItem(row)))
            }
        }
    }

    write("deleteItem") { params ->
        state.exclusive {
            val path = state.pathOf(params.require("id"))
            if (path == FileProviderIds.ROOT_PATH) throw BridgeException("invalid_request", "the root cannot be deleted")
            runBlocking { state.sharedReady(koin) }
            // Deleting a member's placement un-files it (P-D5); nothing inside one is deleted.
            if (state.shared.at(path) != null) {
                runBlocking { state.shared.unplace(path, state.ids) }
                return@exclusive mapOf("ok" to true)
            }
            runBlocking {
                val fileSystem = koin.fileSystem()
                state.refuseStaleDelete(fileSystem, path, params["base"], params["recursive"]?.let { it == "1" })
                fileSystem.deleteFile(path).orThrowWrite("deleteItem", path)
            }
            state.ids.removed(path)
            mapOf("ok" to true)
        }
    }
}

private fun FileProviderBridgeState.createFile(
    koin: Koin,
    parentId: String,
    name: String,
    data: WriteContent,
    modifiedAtMillis: Long?,
): Map<String, Any?> = exclusive {
    val parent = pathOf(parentId)
    val path = childPath(parent, name)
    runBlocking { sharedReady(koin) }
    shared.refuseWriteAt(parent, "createFile")
    shared.refuseTaken(path)
    runBlocking {
        val fileSystem = koin.fileSystem()
        // ⚠⚠ The same bytes already there under this name are this create, made before: one whose reply was lost
        // and is asked again, or a re-import of what the system forgot it had (§6f). Refused as a collision, the
        // system renames the local file and uploads a duplicate; matched on name and size alone, a different file
        // of the same length would be recorded as synced and never uploaded.
        if (fileSystem.readEntityItemOrNull(path).holds(data)) return@runBlocking metadataResult(told(metadataOf(fileSystem, path)))
        data.upload(fileSystem, parent, name, modifiedAtMillis).orThrowWrite("createFile", path)
        metadataResult(told(metadataOf(fileSystem, path)))
    }
}

/** Whether this row is a file whose bytes are exactly [data], by the realm's whole-file hash. */
private fun ProjectedFile?.holds(data: WriteContent): Boolean =
    this != null && !isFolder && size == data.size && contentHash != null && contentHash == data.hash()

/**
 * The new contents of a file the system is writing: bytes that came inside the request, or a
 * file it staged ([StagedContent]), which the bridge never reads into memory.
 */
internal interface WriteContent {
    val size: Long

    /** The realm's whole-file hash of these contents. ⚠ Reads all of them; asked only when the size already matches. */
    fun hash(): String

    suspend fun upload(fileSystem: FileSystem, parent: String, name: String, modifiedAtMillis: Long? = null): TResult<org.tenshu.core.Data?>

    suspend fun replace(fileSystem: FileSystem, parent: String, name: String): TResult<org.tenshu.core.Data?>
}

private class BytesContent(private val data: ByteArray) : WriteContent {
    override val size: Long get() = data.size.toLong()
    override fun hash(): String = wholeFileHashOf(data)
    override suspend fun upload(fileSystem: FileSystem, parent: String, name: String, modifiedAtMillis: Long?) =
        fileSystem.uploadFile(parent, name, data, sourceModifiedAt = modifiedAtMillis)
    override suspend fun replace(fileSystem: FileSystem, parent: String, name: String) =
        fileSystem.replaceFile(parent, name, data)
}

/**
 * A staged upload handed to the proxy **by name**: offered for the length of the one upload,
 * opened by the op, read by range.
 *
 * ⚠⚠ Offered only here and only while the upload runs. The op is reachable by every app
 * connected to Control, and a staging name that resolved at any time would let one of them
 * upload a file the system staged for another purpose (a download is staged here too).
 */
private class StagedContent(
    private val staging: FileProviderStaging,
    private val offered: OfferedSourceFiles,
    private val staged: String,
) : WriteContent {
    override val size: Long = staging.uploadSize(staged)

    override fun hash(): String = staging.openUpload(staged).use { stream ->
        wholeFileHashOfStream { into -> stream.readNBytes(into, 0, into.size).let { if (it == 0) -1 else it } }
    }

    override suspend fun upload(fileSystem: FileSystem, parent: String, name: String, modifiedAtMillis: Long?) =
        offered.offering(staged, { staging.openUploadChannel(staged) }) {
            fileSystem.uploadSourceFile(parent, name, uri = staged, sourceModifiedAt = modifiedAtMillis)
        }

    override suspend fun replace(fileSystem: FileSystem, parent: String, name: String) =
        offered.offering(staged, { staging.openUploadChannel(staged) }) {
            fileSystem.replaceSourceFile(parent, name, uri = staged)
        }
}

/**
 * Writes [data] as the contents of [id] — over the file when [base] is still its content version, beside
 * it as a conflict copy when the realm has moved on since the edit began (§6b).
 *
 * [base] is the digest the extension was given ([contentVersionDigest]); `null` from an extension that
 * does not send one, and then the write goes over the file as it always did.
 *
 * ⚠⚠ The answer after a conflict is the file as it is NOW, not the copy, and says `conflict`: the extension
 * then asks the system to fetch that version, which is what puts the other device's edit on this disk. Without
 * the word the system cannot tell this answer from "your upload became this version", keeps the local bytes
 * under the other device's version, and the next save goes over it. The copy arrives through the change feed.
 *
 * A realm that has moved on to exactly [data] has not moved on: it is this save, made before and asked again
 * because its reply was lost (§6f). No copy then.
 */
private fun FileProviderBridgeState.modifyContents(koin: Koin, id: String, data: WriteContent, base: String?): Map<String, Any?> =
    exclusive {
        val path = pathOf(id)
        runBlocking { sharedReady(koin) }
        shared.refuseWriteAt(path, "modifyContents")
        runBlocking {
            val fileSystem = koin.fileSystem()
            val current = if (base == null) null else fileSystem.readEntityItemOrNull(path)
            if (current != null && !current.isFolder && contentVersionDigest(current.contentVersion) != base) {
                if (current.holds(data)) return@runBlocking metadataResult(told(metadataOf(fileSystem, path)))
                val parent = parentOf(path)
                val taken = fileSystem.namesIn(parent) + shared.childrenOf(parent).map { nameOf(it.path) }
                val copy = ExplorerWrites.conflictName(nameOf(path), conflictComputerName(), taken)
                data.upload(fileSystem, parent, copy).orThrowWrite("conflict copy", childPath(parent, copy))
                return@runBlocking metadataResult(told(metadataOf(fileSystem, path))) + ("conflict" to true)
            }
            data.replace(fileSystem, parentOf(path), nameOf(path)).orThrowWrite("modifyContents", path)
            metadataResult(told(metadataOf(fileSystem, path)))
        }
    }

/**
 * Refuses a delete Finder decided on without seeing what it would remove (§6b).
 *
 *  - a file whose contents have changed since [base] → `stale`;
 *  - a folder that is not empty, asked for without `recursive` → `not_empty`;
 *  - a folder holding something the extension has not been handed as it is now → `stale`.
 *
 * Either answer makes the system put the item back from the realm's current state, so the user sees
 * what they were about to delete. An extension that sends neither parameter is not checked.
 */
private suspend fun FileProviderBridgeState.refuseStaleDelete(
    fileSystem: FileSystem,
    path: String,
    base: String?,
    recursive: Boolean?,
) {
    val row = fileSystem.readEntityItemOrNull(path) ?: return
    if (!row.isFolder) {
        if (base != null && contentVersionDigest(row.contentVersion) != base) {
            throw BridgeException("stale", "'$path' has changed since it was last seen here")
        }
        return
    }
    if (recursive == null) return
    val under = fileSystem.listRealm().filter { it.path.startsWith("$path/") }
    if (under.isEmpty()) return
    if (!recursive) throw BridgeException("not_empty", "'$path' is not empty")
    val unseen = reported.unreportedAmong(under.map { personalItem(it) }) ?: return
    if (unseen.isNotEmpty()) {
        throw BridgeException("stale", "'$path' holds ${unseen.size} item(s) that are new or changed since it was last seen here")
    }
}

/** The row at [path], or `null` when nothing is there. */
private suspend fun FileSystem.readEntityItemOrNull(path: String): ProjectedFile? = try {
    readEntityItem(path)
} catch (e: BridgeException) {
    if (e.code == "not_found") null else throw e
}

/** The names directly inside the folder at [parent]. */
private suspend fun FileSystem.namesIn(parent: String): Set<String> =
    root.files.childrenOf(parent)
        .select { itemProjection() }
        .flow()
        .first()
        .fold(
            onSuccess = { list -> list.toList().mapTo(HashSet()) { nameOf(ProjectedFile(it).path) } },
            onFailure = { throw it.asBridgeException("listFolder", parent) },
        )

/**
 * A content version as the extension holds it. Finder is handed a digest — the system caps a version at
 * 128 bytes — so a digest is what comes back as the base of an edit or a delete.
 */
internal fun contentVersionDigest(contentVersion: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(contentVersion.encodeToByteArray()))

/** What a conflict copy made on this Mac is named after. */
private fun conflictComputerName(): String =
    runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull()
        ?.removeSuffix(".local")?.takeIf { it.isNotBlank() } ?: "this Mac"

/**
 * The contents of the staged upload [name], for a write, handed over by name.
 *
 * ⚠ The refusal is the relay's limit on what it can be told about, not the upload's.
 * ⚠ A process whose proxy offers no files ([OfferedSourceFiles] unbound) fails here, loudly:
 * reading the file whole instead would put a file of any size back in memory unnoticed.
 */
private fun FileProviderStaging.contentOf(koin: Koin, name: String): WriteContent {
    validate(name)
    val size = uploadSize(name)
    if (size > MAX_UPLOAD_BYTES) {
        throw BridgeException("too_large", "'$name' is $size bytes; uploads are limited to $MAX_UPLOAD_BYTES")
    }
    return StagedContent(this, koin.get<OfferedSourceFiles>(), name)
}

/**
 * Writes the contents of the file at [path] into the staged download [name], returning the
 * byte count.
 *
 * Through the sync service's content stream when the file has one — a seekable, chunk-at-a-time
 * read (`drive-streaming-preview.md` §3.5), so a large video never exists whole in this process.
 * A file with no stream yet (not synced; its bytes are only local) is copied out of [localFiles]
 * by range: a file just uploaded here is in exactly that state, and it can be larger than an array.
 * ⚠ Only a file whose row says what its bytes hash to: the copy is many reads, and that hash is
 * what tells a file replaced under it from the file that was asked for. Every other case (no
 * [localFiles], no row, a folder, a row from before content hashes) is one whole read.
 */
internal suspend fun TenshuClient.stageContents(
    path: String,
    staging: FileProviderStaging,
    name: String,
    localFiles: FileDatabase? = null,
): Long {
    fun checkCancelled() {
        if (staging.isCancelled(name)) throw BridgeException("cancelled", "the transfer was cancelled")
    }
    val opening = syncService.openContentStream(File.ID, path, File.Data.id)
        .fold(onSuccess = { it }, onFailure = { null })
    if (opening == null) {
        val contentHash = fileService.defaultFileSystem.readEntityItemOrNull(path)?.takeIf { !it.isFolder }?.contentHash
        if (localFiles != null && contentHash != null) {
            staging.stageLocal(localFiles, path, name, contentHash)?.let { return it }
        }
        // One read, so cancel can only be honoured around it — but it must be, or a cancelled
        // fetch would be reported to Finder as a completed one.
        checkCancelled()
        val bytes = fileService.defaultFileSystem.readBytes(path)
        checkCancelled()
        staging.createDownload(name).use { it.write(bytes) }
        checkCancelled()
        return bytes.size.toLong()
    }
    val handle = opening.handle.get()
    try {
        return staging.createDownload(name).use { sink ->
            copyRanges(opening.totalSize.get(), sink, isCancelled = { staging.isCancelled(name) }) { offset, length ->
                syncService.readContentRange(handle, offset, length)
                    .fold(onSuccess = { it.getOrNull() }, onFailure = { null })
            }
        }
    } finally {
        syncService.closeContentStream(handle)
    }
}

/**
 * Copies the file this device holds at [path] into the staged download [name] by range, so a file
 * larger than an array is never one. `null` when [files] holds none.
 *
 * ⚠⚠ The copy is many reads of a path, not one of a file: an overwrite landing between two of
 * them would hand Finder one file's head and another's tail. So what was copied is hashed on the
 * way and must be [contentHash], the row's; anything else is `unavailable`, and Finder asks again.
 */
internal suspend fun FileProviderStaging.stageLocal(
    files: FileDatabase,
    path: String,
    name: String,
    contentHash: String,
): Long? {
    val size = files.fileSize(path) ?: return null
    return createDownload(name).use { sink ->
        val hashed = WholeFileHashingWriter { _, bytes -> sink.write(bytes) }
        val copied = copyRanges(size, NoSink, isCancelled = { isCancelled(name) }) { offset, length ->
            files.readBytesRange(path, offset, length)?.also(hashed::append)
        }
        if (hashed.finish() != contentHash) {
            throw BridgeException("unavailable", "'$path' changed while it was read")
        }
        copied
    }
}

/** [copyRanges] counts and checks; the bytes go through the hash to the staged file. */
private object NoSink : java.io.OutputStream() {
    override fun write(b: Int) = Unit
    override fun write(b: ByteArray, off: Int, len: Int) = Unit
}

/** The realm path an identifier names; an unknown identifier is `not_found`. */
private fun FileProviderBridgeState.pathOf(id: String): String =
    ids.pathFor(id) ?: throw BridgeException("not_found", "no item with id '$id'")

/**
 * Walks the realm, folds what it found into the change feed and prunes identifiers whose
 * path is gone. Returns every item and the feed's anchor for exactly that state.
 */
private suspend fun FileSystem.refreshFeed(state: FileProviderBridgeState): Pair<List<BridgeFileItem>, String> {
    val rows = listRealm()
    // The member's placements, read again against this listing (PL3): a read that fails keeps the last one.
    state.shared.refresh(rows.associate { FileProviderIds.normalise(it.path) to it.isFolder })
    // ⚠⚠ Not before the placements have been read: the prune below would retire every journalled shared identifier,
    // and Finder would drop each share's downloaded copies and list it again under new ones.
    if (!state.shared.settled()) throw BridgeException("unavailable", "the folders shared with you are still being read")
    val shared = state.shared.rows
    // Deferred moves that have been replayed are re-pointed first, or the prune below would
    // retire their identifiers and the mint would hand the destinations new ones.
    val fingerprints = rows.associate { FileProviderIds.normalise(it.path) to it.moveFingerprint() }
    val livePaths = fingerprints.keys + shared.map { FileProviderIds.normalise(it.path) }
    // ⚠⚠ Before anything below changes an identifier: what the prune retires is not put back by a later listing (§6e).
    if (state.listings.distrusts(WHOLE_REALM, state.ids.paths(), livePaths)) throw state.heldBack("/")
    state.ids.settleDeferredMoves(fingerprints)
    // Prune BEFORE minting: an identifier whose path vanished is reported as deleted by the
    // feed (it drops out of the snapshot), and must not be handed to a new file at that path.
    state.ids.retainOnly(livePaths)
    state.kept.prune(state.ids)
    val items = rows.map { state.personalItem(it) } + shared.map { state.shared.item(it, state.ids) }
    val anchor = state.feed.refresh(items.associate { it.id to it.version() })
    state.reported.all(items)
    return items to anchor
}

private const val WHOLE_REALM = "realm"

/** The answer while a listing is held back by [ListingGuard]: asked again, never acted on. */
private fun FileProviderBridgeState.heldBack(path: String) =
    BridgeException("unavailable", "the listing of '$path' would remove most of it; waiting for it to say so again")

/** Every row of the personal realm, at every depth. */
private suspend fun FileSystem.listRealm(): List<ProjectedFile> =
    root.files.traverse()
        .select { itemProjection() }
        .flow()
        .first()
        .fold(
            onSuccess = { list -> list.toList().map { ProjectedFile(it) } },
            onFailure = { throw BridgeException("unavailable", "could not list the realm: $it") },
        )

/** Reads the placements once, before the first request that resolves a path (a restart forgets them). */
private suspend fun FileProviderBridgeState.sharedReady(koin: Koin) =
    shared.refreshIfNeverRead { koin.fileSystem().listRealm().associate { FileProviderIds.normalise(it.path) to it.isFolder } }

/** A personal row as a bridge item, marked when it is a folder this account shares (§4.8). */
private fun FileProviderBridgeState.personalItem(file: ProjectedFile): BridgeFileItem =
    file.toBridgeItem(ids).copy(access = shared.accessOfPersonal(file.path), kept = kept.stateOf(file.path, ids))

/** [item], recorded as handed to the extension. */
private fun FileProviderBridgeState.told(item: BridgeFileItem): BridgeFileItem = item.also(reported::one)

private fun FileProviderBridgeState.told(items: List<BridgeFileItem>): List<BridgeFileItem> = items.onEach(reported::one)

/** The item at [path]: a member's shared item from the placements, else the personal row. */
private suspend fun FileProviderBridgeState.metadataOf(fileSystem: FileSystem, path: String): BridgeFileItem =
    shared.at(path)?.let { shared.item(it, ids) } ?: personalItem(fileSystem.readEntityItem(path))

internal fun Koin.fileSystem(): FileSystem =
    get<TenshuClient>().fileService.defaultFileSystem

private fun Map<String, String>.require(key: String): String =
    this[key] ?: throw BridgeException("invalid_request", "missing '$key'")

/** A single path component: no separators, and not one of the directory aliases. */
private fun Map<String, String>.requireName(): String =
    require("name").also {
        if (it.isEmpty() || '/' in it || it == "." || it == "..") {
            throw BridgeException("invalid_request", "'$it' is not a valid file name")
        }
    }

/**
 * The optional `modified` of a create, in epoch millis. Absent and unreadable are the same
 * answer — the upload then stamps the moment of the write — because a date is never worth
 * refusing a file over.
 */
private fun Map<String, String>.modifiedAt(): Long? = this["modified"]?.toLongOrNull()?.takeIf { it > 0 }

private fun Map<String, String>.requireData(): ByteArray =
    try {
        Base64.getDecoder().decode(require("data"))
    } catch (e: IllegalArgumentException) {
        throw BridgeException("invalid_request", "malformed base64 'data'")
    }

/** Parent folder of an absolute path; the realm root maps to `"/"` for the ops. */
private fun parentOf(path: String): String = path.substringBeforeLast('/').ifEmpty { "/" }

/** Final path component (the file/folder name). */
private fun nameOf(path: String): String = path.substringAfterLast('/')

/** Path of [name] directly under the folder at [parent] (no double slash at the root). */
private fun childPath(parent: String, name: String): String =
    if (parent == FileProviderIds.ROOT_PATH) "/$name" else "$parent/$name"

/** What every item-shaped read projects; shared so listings and metadata cannot drift. */
internal fun <T : org.tenshu.core.Data> ListBuilder<Selector<T>>.itemProjection() {
    fields(File.Field.PATH)
    relations(
        File.Category, File.Size, File.CreatedAt, File.LastModifiedAt, File.ContentModifiedAt,
        File.ContentHash, File.ContentId,
    )
}

/**
 * Unwraps a write op's [TResult], translating a failure to a [BridgeException] whose code is
 * [writeFailureCode].
 */
internal fun TResult<org.tenshu.core.Data?>.orThrowWrite(op: String, path: String) {
    fold(
        onSuccess = {},
        onFailure = { error -> throw BridgeException(writeFailureCode(error), "$op failed for '$path': $error") },
    )
}

/**
 * The bridge code for a write the engine refused.
 *
 * ⚠⚠ The code decides what the caller does next, so a failure the engine has *typed* keeps its
 * meaning. `internal` is what is left, and the File Provider extension retries it: an answer that
 * can never change (the realm is full, the folder to write into is gone) must not arrive as one,
 * or the same write is staged, refused and retried without end.
 *
 *  - `already_exists` — the name is taken.
 *  - `over_quota` — the realm has no room for it; nothing changes until space is freed.
 *  - `not_found` — the folder to write into is not there, or is a file.
 *  - `unavailable` — refused for now (the row or its bytes have not caught up); asked again later.
 */
internal fun writeFailureCode(error: TError): String = when (error) {
    is AlreadyExistsError -> "already_exists"
    is InsufficientStorageError -> "over_quota"
    is NotFoundError -> "not_found"
    is StillSyncingError, is MoveNeedsLocalBytesError -> "unavailable"
    else -> "internal"
}

/**
 * A failed read as a bridge error, keeping "it is not there" apart from "the read failed".
 *
 * ⚠⚠ The difference decides things. `not_found` is acted on — Finder drops the item, a move is
 * taken as applied because its source is gone — so it must mean absence and nothing else. A
 * missing row *or a missing folder above it* arrives as the engine's typed [NotFoundError];
 * anything else (a store hiccup, a dead transport) is `unavailable`, which is only retried.
 */
private fun TError.asBridgeException(op: String, path: String): BridgeException =
    if (this is NotFoundError) {
        BridgeException("not_found", "no file at '$path'")
    } else {
        BridgeException("unavailable", "$op failed for '$path': $this")
    }

/**
 * Those of [paths] that exist, each mapped to its move-fingerprint (`null` when it has none).
 * A path is left out only when it is verifiably absent; a read that merely failed propagates.
 */
private suspend fun FileSystem.presentAmong(paths: Set<String>): Map<String, String?> {
    val present = HashMap<String, String?>()
    for (path in paths) {
        if (path == FileProviderIds.ROOT_PATH) continue
        try {
            present[path] = readEntityItem(path).moveFingerprint()
        } catch (e: BridgeException) {
            if (e.code != "not_found") throw e
        }
    }
    return present
}

/** A positive pixel edge; the bridge's params are strings whatever the caller sent. */
private fun Map<String, String>.requireEdge(key: String): Int =
    require(key).toDoubleOrNull()?.toInt()?.takeIf { it > 0 }
        ?: throw BridgeException("invalid_request", "'$key' must be a positive number")

/** What [read] finds at the path [id] names, re-read if the identifier moved while reading. */
private suspend fun <T> FileProviderBridgeState.readFollowing(id: String, read: suspend (path: String) -> T): T {
    var path = pathOf(id)
    repeat(READ_REMAP_RETRIES) {
        val outcome = runCatching { read(path) }
        val current = pathOf(id)
        if (current == path) return outcome.getOrThrow()
        path = current
    }
    throw BridgeException("unavailable", "'$id' kept moving while it was being read")
}

/**
 * The stored thumbnail class that best answers a [maxEdge]-pixel request for the file at
 * [path], or `null` when the realm has none (`drive-synced-thumbnails.md`).
 *
 * ⚠⚠ Reads the stored CLASSES, never `File.Preview`: on a device that holds the bytes
 * `GetPreview` renders from the original, and a Finder thumbnail must not read — let alone
 * fetch — a file's content. The classes are separate small blobs on the content plane.
 *
 * ⚠ Only `LIST` (100 px) and `LARGE` (256 px), the two every upload mints. The hero classes
 * are sharper but naming one *declares* it wanted for this device, which starts a realm-wide
 * backfill (`ThumbnailPreferences.WantedClasses`) — not a side effect for a Finder icon.
 *
 * A class that is not on this device yet is pulled once and re-read, as
 * `TenshuFilesRepository.getPreview` does: the classes are `Syncable(OnDemand)`, so projecting
 * them through a materialising terminal is what fetches them, and the first (`eager`) read is
 * what keeps a thumbnail that is already local from waiting on that.
 */
internal suspend fun FileSystem.storedThumbnail(path: String, maxEdge: Int): ByteArray? {
    if (path == FileProviderIds.ROOT_PATH) return null
    val file = root.files.fileAt(path)
    suspend fun read(): ByteArray? = file
        .select { relations(eager(File.Thumbnail), eager(File.ThumbnailLarge)) }
        .resolve()
        .fold(
            onSuccess = { entity ->
                if (entity == null) throw BridgeException("not_found", "no file at '$path'")
                val list = entity.get(File.Thumbnail)?.getOrNull()
                val large = entity.get(File.ThumbnailLarge)?.getOrNull()
                bestStoredClass(maxEdge, list, large)
            },
            onFailure = { throw it.asBridgeException("thumbnail", path) },
        )
    val local = read()
    // Nothing mints a still for any other kind of file, so there is nothing to ask the relay for.
    if (local != null || !carriesStills(path)) return local
    // ⚠⚠ A pull that FAILED must not come back as "no thumbnail". The system caches that
    // answer until the item's content version moves, so a relay that was briefly unreachable
    // would leave the generic icon on the file for good. It is an error instead, which the
    // system asks about again.
    file.select { relations(File.Thumbnail, File.ThumbnailLarge) }.resolve().fold(
        onSuccess = {},
        onFailure = { throw it.asBridgeException("thumbnail pull", path) },
    )
    return read()
}

/**
 * The smallest class that covers a [maxEdge]-pixel request, else whichever exists — the rule
 * the web's stored-class read applies (`readPreviewJs`).
 */
internal fun bestStoredClass(maxEdge: Int, list: ByteArray?, large: ByteArray?): ByteArray? =
    if (maxEdge > GetStoredThumbnail.LIST_PX) large ?: list else list ?: large

/**
 * What a still class is minted for: an image, a video's poster frame, a PDF's first page —
 * by name, as every platform's `GetPreview` decides it (`ThumbnailClass.canCarry` is the
 * proxy-internal statement of the same rule).
 */
internal fun carriesStills(path: String): Boolean = nameOf(path).let { name ->
    isPdf(name) || fileCategoryForName(name).let { it == FileCategory.Image || it == FileCategory.Video }
}

internal suspend fun FileSystem.readBytes(path: String): ByteArray =
    root.files
        .fileAt(path)
        .select { relations(File.Data) }
        .resolve()
        .fold(
            onSuccess = { entity ->
                // `TByteArray.getOrNull()` is graceful on a cache miss (see
                // TenshuFilesRepository.getRemoteFile for why not `get()`).
                entity?.get(File.Data)?.getOrNull()
                    ?: throw BridgeException(
                        if (entity == null) "not_found" else "unavailable",
                        if (entity == null) "no file at '$path'" else "no local bytes for '$path'",
                    )
            },
            onFailure = { throw it.asBridgeException("readContents", path) },
        )

internal suspend fun FileSystem.readEntityItem(path: String): ProjectedFile {
    if (path == FileProviderIds.ROOT_PATH) throw BridgeException("invalid_request", "the root has no metadata row")
    return root.files
        .fileAt(path)
        .select { itemProjection() }
        .resolve()
        .fold(
            onSuccess = { it?.let(::ProjectedFile) ?: throw BridgeException("not_found", "no file at '$path'") },
            onFailure = { throw it.asBridgeException("metadata", path) },
        )
}

/**
 * Children of the folder at [folderPath] (`""`/`"/"` = the realm root). Mirrors
 * `TenshuFilesRepository.navigateTo` but rooted *at* the target folder rather
 * than its parent: a missing folder fails fast via [ifEmptyError] (→ `not_found`),
 * while a genuinely empty folder yields an empty child list.
 *
 * Segment-wise like `navigateTo`: each hop is a direct-child key lookup so the
 * proxy's by-key search fast path point-reads every level (a single deep
 * search always misses the top-level membership probe and falls back to the
 * recursive scan).
 */
private fun TList<File>.childrenOf(folderPath: String): TList<File> {
    val folder = folderPath.ifEmpty { "/" }
    if (folder == "/") return this
    var list = this
    var prefix = ""
    for (segment in folder.trimStart('/').split('/')) {
        prefix = "$prefix/$segment"
        val level = prefix
        list = list.search<Folder> { path equalTo level }.ifEmptyError().files
    }
    return list
}

/** The single file/folder at the absolute [fullPath], searched under its parent. */
private fun TList<File>.fileAt(fullPath: String) =
    childrenOf(fullPath.substringBeforeLast('/'))
        .search<File> { path equalTo fullPath }

/**
 * An `Entity<File>` read out into plain values, before any identifier is involved. Split from
 * [BridgeFileItem] because minting an identifier is a write to the map: a caller that may
 * still discard the row (a deferred move) must be able to look first.
 */
internal class ProjectedFile(entity: Entity<File>) {
    val path: String = entity.path.get()
    val isFolder: Boolean = entity.type.get() == Folder.ID
    val size: Long = entity.get(File.Size)?.get() ?: 0L
    val createdAtMillis: Long? = entity.get(File.CreatedAt)?.get()
    private val touchedAtMillis: Long? = entity.get(File.LastModifiedAt)?.get()

    /**
     * The date Finder shows as "Date Modified": the file's own, never the moment it was uploaded
     * or moved — a library backed up yesterday otherwise reads as modified yesterday.
     * ⚠ A folder has no content date; it keeps the realm's "last touched".
     */
    val modifiedAtMillis: Long? =
        if (isFolder) touchedAtMillis
        else contentModifiedAtOrCreated(entity.get(File.ContentModifiedAt)?.get(), createdAtMillis)
    val category: String? = categoryCode(entity.get(File.Category))
    val contentHash: String? = entity.get(File.ContentHash)?.get()
    val contentId: String? = entity.get(File.ContentId)?.get()

    /**
     * What identifies this item across a move, so "the item now at the destination is the one
     * that left the source" can be told from "something else is" — or `null` when nothing does.
     *
     * Only a file's non-blank content id qualifies (rows from before content addressing carry
     * an empty one, and "" would match every other such row): it is random, minted at upload and carried by a
     * move. Two rows share one only when one is a copy of the other, and adopting a copy
     * hands Finder the same bytes. ⚠ A **folder** has no such field — its creation time is a
     * millisecond, which two folders can share — so a folder's deferred move is not tracked
     * at all and degrades to delete + create. Vague would be worse than absent here: a wrong
     * match gives one tree's identifier, and everything Finder cached under it, to another.
     */
    fun moveFingerprint(): String? = if (isFolder) null else contentId?.takeIf { it.isNotBlank() }

    /**
     * Changes exactly when the bytes do. The content hash says "these bytes"; the content id is re-minted on
     * every overwrite that changes them. Size + the realm's touch time is the fallback for rows older than
     * both — ⚠ not [modifiedAtMillis], which an overwrite from an older source moves backwards or not at all.
     */
    val contentVersion: String =
        if (isFolder) "" else contentHash ?: contentId ?: "$size:${touchedAtMillis ?: 0}"

    fun toBridgeItem(ids: FileProviderIds) = BridgeFileItem(
        id = ids.idFor(path),
        parentId = ids.idFor(path.substringBeforeLast('/').ifEmpty { FileProviderIds.ROOT_PATH }),
        name = path.substringAfterLast('/'),
        isFolder = isFolder,
        size = if (isFolder) 0L else size,
        createdAtMillis = createdAtMillis,
        modifiedAtMillis = modifiedAtMillis,
        category = category,
        contentVersion = contentVersion,
        path = path,
    )
}

private fun Entity<File>.toBridgeItem(ids: FileProviderIds): BridgeFileItem = ProjectedFile(this).toBridgeItem(ids)

/**
 * Stable category code for the wire (ADR 0016: surfaces ship codes, the
 * extension owns the localised display string). `null` when uncategorised /
 * a folder.
 */
internal fun categoryCode(category: FileCategory?): String? = when (category) {
    FileCategory.Image -> "image"
    FileCategory.Audio -> "audio"
    FileCategory.Video -> "video"
    FileCategory.Document -> "document"
    FileCategory.Archive -> "archive"
    FileCategory.Other -> "other"
    null -> null
}

/**
 * The bridge projection of a file/folder for the File Provider. Plain Kotlin so
 * the JSON-shaping helpers below are unit-testable without an `Entity` or a proxy.
 *
 * [path] never crosses the bridge — the extension addresses everything by [id].
 */
internal data class BridgeFileItem(
    val id: String,
    val parentId: String,
    val name: String,
    val isFolder: Boolean,
    val size: Long,
    val createdAtMillis: Long?,
    val modifiedAtMillis: Long?,
    val category: String?,
    val contentVersion: String,
    val path: String,
    /**
     * What else the item is (`drive-shared-placements.md` PL3): [ACCESS_PLACEMENT], a folder shared with this account
     * and filed here; [ACCESS_READ_ONLY], something inside one; [ACCESS_SHARED], a folder this account shares; null for
     * the rest. The extension derives capabilities and Finder's shared marks from it.
     */
    val access: String? = null,
    /**
     * [FileProviderKept.KEPT_SELF] when *Keep Downloaded* was chosen for the item, [FileProviderKept.KEPT_BY_FOLDER]
     * when a folder above it covers it, null for the rest (§5c).
     */
    val kept: String? = null,
) {
    /** Everything Finder can observe about the item; a change in any of it is an update. */
    fun version(): String = "$parentId|$name|$isFolder|$contentVersion|$size|$createdAtMillis|$modifiedAtMillis|$access|$kept"

    companion object {
        const val ACCESS_PLACEMENT = "placement"
        const val ACCESS_READ_ONLY = "read-only"
        const val ACCESS_SHARED = "shared"
    }
}

/** `{ id, parentId, name, isFolder, size, created, modified, category, contentVersion, access?, kept? }`. */
internal fun fileItemMap(item: BridgeFileItem): Map<String, Any?> = mapOf(
    "id" to item.id,
    "parentId" to item.parentId,
    "name" to item.name,
    "isFolder" to item.isFolder,
    "size" to item.size,
    "created" to item.createdAtMillis,
    "modified" to item.modifiedAtMillis,
    "category" to item.category,
    "contentVersion" to item.contentVersion,
) + (if (item.access != null) mapOf("access" to item.access) else emptyMap()) +
    (if (item.kept != null) mapOf("kept" to item.kept) else emptyMap())

/**
 * `{ anchor, expired, updated: [item], deleted: [id] }`. [changes] is `null` when the feed
 * could not answer the caller's anchor — the reply then says only `expired: true`.
 */
internal fun changesResult(
    changes: FileProviderChangeFeed.Changes?,
    items: List<BridgeFileItem>,
): Map<String, Any?> =
    if (changes == null) {
        mapOf("expired" to true)
    } else {
        mapOf(
            "expired" to false,
            "anchor" to changes.anchor,
            "updated" to items.filter { it.id in changes.updated }.map { fileItemMap(it) },
            "deleted" to changes.deleted.toList(),
        )
    }

/** `{ items: [{ … }] }` — a folder's children for the enumerator. */
internal fun folderResult(items: List<BridgeFileItem>): Map<String, Any?> =
    mapOf("items" to items.map { fileItemMap(it) })

/** `{ item: { … } }` — a single item's metadata. */
internal fun metadataResult(item: BridgeFileItem): Map<String, Any?> =
    mapOf("item" to fileItemMap(item))

/**
 * `{ data: <base64>, encoding: "base64", size: <bytes> }`. The bridge envelope
 * is JSON, so bytes ride as base64; the extension decodes before writing the
 * materialised file.
 */
internal fun contentsResult(bytes: ByteArray): Map<String, Any?> = mapOf(
    "data" to Base64.getEncoder().encodeToString(bytes),
    "encoding" to "base64",
    "size" to bytes.size,
)

/**
 * `{ available: true, data, encoding, size }`, or `{ available: false }` when the realm stores
 * no thumbnail for the item — an answer, not an error: the extension reports "no thumbnail"
 * and Finder draws the type's icon.
 */
internal fun thumbnailResult(bytes: ByteArray?): Map<String, Any?> =
    if (bytes == null) mapOf("available" to false) else contentsResult(bytes) + ("available" to true)
