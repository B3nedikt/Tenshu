// Tenshu Drive File Provider — replicated extension
// (docs/proposals/desktop-macos-integration.md §5, §5a, §6).
//
// A headless NSFileProviderReplicatedExtension that puts Tenshu Drive in Finder. It is a thin
// client of the Control daemon: every item/list/fetch/write is a JSON call over the
// group-container Unix socket (BridgeClient), which the daemon maps to file-service ops. No
// sync engine of its own; the relay still sees ciphertext only (plaintext exists transiently
// in this process, inside the local trust boundary — threat model A20 / T-C-16).

import FileProvider
import Foundation
import ImageIO
import UniformTypeIdentifiers

final class TenshuFileProviderExtension: NSObject, NSFileProviderReplicatedExtension, NSFileProviderThumbnailing,
    NSFileProviderCustomAction {

    private let domain: NSFileProviderDomain
    private let bridge: BridgeClient
    private let manager: NSFileProviderManager?

    /// How often the working set is asked to look for changes while this process is alive.
    ///
    /// ⚠ A poll, because the bridge has no push channel, and a slow one, because each look
    /// makes the daemon walk the whole realm.
    ///
    /// ⚠⚠ The system starts this process when something uses the domain and kills it within a
    /// minute of the last use (measured 2026-10-04), so the timer alone would rarely fire.
    /// The FIRST signal is what carries the weight: it goes out as soon as the process starts —
    /// i.e. when the user opens the folder — and catches up on everything that changed while
    /// nothing was running. The repeat only matters while a Finder window keeps us alive.
    ///
    /// Only `.workingSet` is signalled, deliberately: for a replicated extension
    /// NSFileProviderManager.h states that other container identifiers are ignored and that
    /// the system propagates working-set changes to whatever the UI is showing.
    private static let changePollInterval: TimeInterval = 30
    private static let firstSignalDelay: TimeInterval = 1

    private var changePoll: DispatchSourceTimer?

    required init(domain: NSFileProviderDomain) {
        self.domain = domain
        self.bridge = BridgeClient()
        self.manager = NSFileProviderManager(for: domain)
        super.init()
        startChangePoll()
    }

    func invalidate() {
        changePoll?.cancel()
        changePoll = nil
    }

    private func startChangePoll() {
        guard let manager = manager else { return }
        let timer = DispatchSource.makeTimerSource(queue: DispatchQueue.global(qos: .utility))
        timer.schedule(deadline: .now() + Self.firstSignalDelay, repeating: Self.changePollInterval)
        timer.setEventHandler { [bridge] in
            // ⚠⚠ Un-stick first. After a "server unreachable" answer the system stops asking —
            // for half an hour and more once failures pile up (measured: `next:` 38 minutes
            // out) — and nothing it does on its own notices that Control has since come up. So
            // while that answer is outstanding, look for Control here, and tell the system the
            // moment it is back; it then retries everything it had parked.
            //
            // ⚠ Only while THIS process lives. The system kills an idle extension within a
            // minute and, while backing off, does not start a new one — so an outage longer
            // than that is not recovered from here. Drive covers it at launch (`tenshu-domain
            // add` sends the same signal); with Drive closed, Finder waits out its backoff.
            if let reported = Unreachable.outstanding, bridge.isDaemonReachable(retrying: false) {
                // Cleared only once the system has accepted it: a failed signal leaves Finder
                // parked, so the next poll must try again. And only the report this ping
                // answered: Control can drop again before the completion runs, and clearing
                // that newer report would end the polling with Finder parked.
                manager.signalErrorResolved(NSFileProviderError(.serverUnreachable)) { error in
                    if error == nil { Unreachable.clear(reported) }
                }
            }
            manager.signalEnumerator(for: .workingSet) { _ in }
        }
        timer.resume()
        changePoll = timer
    }

    // MARK: - Metadata

    func item(
        for identifier: NSFileProviderItemIdentifier,
        request: NSFileProviderRequest,
        completionHandler: @escaping (NSFileProviderItem?, Error?) -> Void
    ) -> Progress {
        let progress = Progress(totalUnitCount: 1)
        if identifier == .rootContainer {
            completionHandler(TenshuFileProviderItem.root, nil)
            progress.completedUnitCount = 1
            return progress
        }
        let id = TenshuId.bridgeId(for: identifier)
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                let item = TenshuFileProviderItem(try self.bridge.itemMetadata(id))
                completionHandler(item, nil)
            } catch {
                completionHandler(nil, FileProviderError.from(error))
            }
            progress.completedUnitCount = 1
        }
        return progress
    }

    // MARK: - Content fetch

    func fetchContents(
        for itemIdentifier: NSFileProviderItemIdentifier,
        version requestedVersion: NSFileProviderItemVersion?,
        request: NSFileProviderRequest,
        completionHandler: @escaping (URL?, NSFileProviderItem?, Error?) -> Void
    ) -> Progress {
        // Indeterminate until the size is known; then it counts bytes, read off the staging
        // file as the daemon writes it.
        let progress = Progress(totalUnitCount: -1)
        let id = TenshuId.bridgeId(for: itemIdentifier)
        let staged = TenshuStaging.newName()
        let stagedURL = TenshuStaging.url(for: staged)
        // Finder's cancel reaches the daemon on a connection of its own; the fetch below is
        // blocked on its reply and returns `cancelled` when the daemon notices.
        progress.cancellationHandler = { BridgeClient().cancelTransfer(staged: staged) }

        let poll = DispatchSource.makeTimerSource(queue: DispatchQueue.global(qos: .utility))
        poll.schedule(deadline: .now() + 0.5, repeating: 0.5)
        poll.setEventHandler {
            let written = (try? stagedURL.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
            if progress.totalUnitCount > 0 {
                progress.completedUnitCount = min(Int64(written), progress.totalUnitCount)
            }
        }
        poll.resume()

        DispatchQueue.global(qos: .userInitiated).async {
            defer { poll.cancel() }
            do {
                let file = try self.bridge.itemMetadata(id)
                let item = TenshuFileProviderItem(file)
                progress.totalUnitCount = max(file.size, 1)
                try FileManager.default.createDirectory(
                    at: TenshuStaging.directory, withIntermediateDirectories: true)
                _ = try self.bridge.fetchContents(id, staged: staged)
                // Out of the shared directory at once, into a location only this extension
                // owns; the system takes the file from there.
                let base = (try? self.manager?.temporaryDirectoryURL()) ?? FileManager.default.temporaryDirectory
                let url = base.appendingPathComponent(UUID().uuidString).appendingPathComponent(item.filename)
                try FileManager.default.createDirectory(
                    at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
                try FileManager.default.moveItem(at: stagedURL, to: url)
                progress.completedUnitCount = progress.totalUnitCount
                completionHandler(url, item, nil)
            } catch {
                TenshuStaging.discard(staged)
                completionHandler(nil, nil, FileProviderError.from(error))
            }
        }
        return progress
    }

    // MARK: - Thumbnails
    //
    // From the realm's stored thumbnail classes, so a file that is not downloaded still has a
    // picture and asking for one downloads nothing. The system caches what this returns until
    // the item's content version moves.

    func fetchThumbnails(
        for itemIdentifiers: [NSFileProviderItemIdentifier],
        requestedSize size: CGSize,
        perThumbnailCompletionHandler: @escaping (NSFileProviderItemIdentifier, Data?, Error?) -> Void,
        completionHandler: @escaping (Error?) -> Void
    ) -> Progress {
        let progress = Progress(totalUnitCount: Int64(itemIdentifiers.count))
        DispatchQueue.global(qos: .userInitiated).async {
            // One at a time: each is a daemon round-trip that may itself wait on the relay.
            for identifier in itemIdentifiers {
                // The items not reached are covered by the one error below.
                if progress.isCancelled {
                    completionHandler(NSError(domain: NSCocoaErrorDomain, code: NSUserCancelledError))
                    return
                }
                do {
                    let stored = try self.bridge.thumbnail(TenshuId.bridgeId(for: identifier), size: size)
                    // No thumbnail is (nil, nil), and so is one this Mac cannot decode.
                    perThumbnailCompletionHandler(identifier, stored.flatMap(Thumbnail.systemReadable), nil)
                } catch {
                    // This item only — the rest of the batch still gets its pictures.
                    perThumbnailCompletionHandler(identifier, nil, FileProviderError.from(error))
                }
                progress.completedUnitCount += 1
            }
            completionHandler(nil)
        }
        return progress
    }

    // MARK: - Keep Downloaded (§5c)
    //
    // Finder's own "Keep Downloaded" entry is iCloud Drive's alone, so these are two actions of
    // ours, declared in Info.plist. The daemon records the choice; what it changes — the item,
    // and for a folder everything under it — comes back through the working set, where each
    // item's `contentPolicy` tells the system to download it and keep it.

    func performAction(
        identifier actionIdentifier: NSFileProviderExtensionActionIdentifier,
        onItemsWithIdentifiers itemIdentifiers: [NSFileProviderItemIdentifier],
        completionHandler: @escaping (Error?) -> Void
    ) -> Progress {
        let progress = Progress(totalUnitCount: Int64(itemIdentifiers.count))
        guard let keep = KeepDownloaded.keeps(actionIdentifier) else {
            completionHandler(NSError(domain: NSCocoaErrorDomain, code: NSFeatureUnsupportedError))
            return progress
        }
        DispatchQueue.global(qos: .userInitiated).async {
            var failure: Error? = nil
            for identifier in itemIdentifiers {
                do {
                    _ = try self.bridge.setKept(TenshuId.bridgeId(for: identifier), kept: keep)
                } catch let error as BridgeError where error.code == "not_permitted" || error.code == "not_found" {
                    // Part of a mixed selection the action does not apply to; the rest still counts.
                } catch {
                    failure = failure ?? error
                }
                progress.completedUnitCount += 1
            }
            // Also after a failure: the items before it did change.
            self.manager?.signalEnumerator(for: .workingSet) { _ in }
            completionHandler(failure.map(KeepDownloaded.error))
        }
        return progress
    }

    // MARK: - Enumeration

    func enumerator(
        for containerItemIdentifier: NSFileProviderItemIdentifier,
        request: NSFileProviderRequest
    ) throws -> NSFileProviderEnumerator {
        TenshuFileProviderEnumerator(containerIdentifier: containerItemIdentifier, bridge: bridge)
    }

    // MARK: - Write surface (§6)
    //
    // Each Finder edit maps to a write bridge method. Permission enforcement is proxy-side
    // and currently ungated (the rei/AppGrant track, §6 task 2).

    func createItem(
        basedOn itemTemplate: NSFileProviderItem,
        fields: NSFileProviderItemFields,
        contents url: URL?,
        options: NSFileProviderCreateItemOptions = [],
        request: NSFileProviderRequest,
        completionHandler: @escaping (NSFileProviderItem?, NSFileProviderItemFields, Bool, Error?) -> Void
    ) -> Progress {
        let progress = Progress(totalUnitCount: 1)
        let parentId = TenshuId.bridgeId(for: itemTemplate.parentItemIdentifier)
        let name = itemTemplate.filename
        let type = itemTemplate.contentType ?? nil
        // The realm has no links. Uploaded as a file a link would arrive on every device as an
        // empty one; left alone it stays on this disk, marked as not synced.
        if type == .symbolicLink {
            completionHandler(nil, [], false, NSError(
                domain: NSFileProviderErrorDomain, code: NSFileProviderError.excludedFromSync.rawValue,
                userInfo: [NSLocalizedDescriptionKey: "Tenshu Drive does not sync symbolic links."]))
            progress.completedUnitCount = 1
            return progress
        }
        // ⚠⚠ Not `== .folder`: a package (`.rtfd`, `.app`, an Xcode project) is a directory with
        // no contents URL of its own, and read as a file it uploaded as zero bytes — after
        // which everything inside it failed for want of a folder to go into.
        let isFolder = TenshuFileProviderItem.isDirectoryLike(type)
        let mayExist = options.contains(.mayAlreadyExist)
        // `contentModificationDate` is `Date??` on the protocol: optional requirement, optional
        // value. Only when the system says the template carries one.
        let modified: Date? = fields.contains(.contentModificationDate)
            ? (itemTemplate.contentModificationDate ?? nil)
            : nil
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                // A re-import (the system lost its state and found the item on disk): what is
                // already in the realm under this name is the same item, not a collision —
                // answered as one, the system would rename the local copy and upload it again.
                // ⚠⚠ Only a folder or a file with no contents here is matched by name. A file with
                // contents goes to the create below, where Control matches it on its bytes: by
                // name and size, a different file of the same length was recorded as synced.
                if mayExist {
                    let existing = try self.bridge.listFolder(parentId)
                        .first { $0.name == name && $0.isFolder == isFolder }
                    if let existing = existing, isFolder || url == nil {
                        completionHandler(TenshuFileProviderItem(existing), [], false, nil)
                        progress.completedUnitCount = 1
                        return
                    }
                    // Found on disk with no contents and nothing to match it to: nothing to create.
                    if !isFolder && url == nil {
                        completionHandler(nil, [], false, nil)
                        progress.completedUnitCount = 1
                        return
                    }
                }
                let created: BridgeFile
                if isFolder {
                    created = try self.bridge.createFolder(parentId: parentId, name: name)
                } else {
                    // Staged, not read: the daemon consumes the file, so nothing here ever
                    // holds the contents in memory. It also removes the file; the discard
                    // covers a call that never reached it.
                    let staged = try TenshuStaging.stage(url)
                    defer { TenshuStaging.discard(staged) }
                    created = try self.bridge.createFile(
                        parentId: parentId, name: name, staged: staged, modified: modified
                    )
                }
                completionHandler(TenshuFileProviderItem(created), [], false, nil)
            } catch {
                completionHandler(nil, [], false, self.collision(error, in: parentId, name: name))
            }
            progress.completedUnitCount = 1
        }
        return progress
    }

    /// A refused create, rename or move, as the system needs it. A name collision has to carry
    /// the item already holding the name: the system renames the local one out of its way and
    /// asks again. Without it the system has nothing to resolve against and repeats the same
    /// request, with the same name, for as long as the item exists.
    private func collision(_ error: Error, in parentId: String, name: String) -> NSError {
        guard (error as? BridgeError)?.code == "already_exists",
              let siblings = try? bridge.listFolder(parentId),
              let holder = siblings.first(where: { $0.name == name })
                ?? siblings.first(where: { $0.name.caseInsensitiveCompare(name) == .orderedSame })
        else { return FileProviderError.from(error) }
        return NSError.fileProviderErrorForCollision(with: TenshuFileProviderItem(holder)) as NSError
    }

    func modifyItem(
        _ item: NSFileProviderItem,
        baseVersion version: NSFileProviderItemVersion,
        changedFields: NSFileProviderItemFields,
        contents newContents: URL?,
        options: NSFileProviderModifyItemOptions = [],
        request: NSFileProviderRequest,
        completionHandler: @escaping (NSFileProviderItem?, NSFileProviderItemFields, Bool, Error?) -> Void
    ) -> Progress {
        let progress = Progress(totalUnitCount: 1)
        let id = TenshuId.bridgeId(for: item.itemIdentifier)
        let parentId = TenshuId.bridgeId(for: item.parentItemIdentifier)
        let name = item.filename
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                var result: BridgeFile? = nil
                // ⚠⚠ Set after a conflict: the answer is then the other device's version, which is
                // not what is on this disk. Unsaid, the system records the local bytes under that
                // version, never downloads it, and the next save goes over the other device's edit.
                var fetchContent = false
                if changedFields.contains(.contents), let url = newContents {
                    let staged = try TenshuStaging.stage(url)
                    defer { TenshuStaging.discard(staged) }
                    let saved = try self.bridge.modifyContents(
                        id, staged: staged, base: TenshuFileProviderItem.baseContent(of: version)
                    )
                    result = saved.file
                    fetchContent = saved.conflict
                    // After a conflict the edit is a new file beside this one; the feed is how it shows up.
                    self.manager?.signalEnumerator(for: .workingSet) { _ in }
                }
                // A rename and a move are one call, and the item keeps its identifier through
                // both — which is why this no longer needs to know where the item used to be.
                if changedFields.contains(.filename) || changedFields.contains(.parentItemIdentifier) {
                    result = try self.bridge.moveItem(id, parentId: parentId, name: name)
                }
                let final = try result ?? self.bridge.itemMetadata(id)
                completionHandler(TenshuFileProviderItem(final), [], fetchContent, nil)
            } catch {
                completionHandler(nil, [], false, self.collision(error, in: parentId, name: name))
            }
            progress.completedUnitCount = 1
        }
        return progress
    }

    func deleteItem(
        identifier: NSFileProviderItemIdentifier,
        baseVersion version: NSFileProviderItemVersion,
        options: NSFileProviderDeleteItemOptions = [],
        request: NSFileProviderRequest,
        completionHandler: @escaping (Error?) -> Void
    ) -> Progress {
        let progress = Progress(totalUnitCount: 1)
        let id = TenshuId.bridgeId(for: identifier)
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                try self.bridge.deleteItem(
                    id,
                    base: TenshuFileProviderItem.baseContent(of: version),
                    recursive: options.contains(.recursive)
                )
                completionHandler(nil)
                OverQuota.roomMayHaveAppeared(self.manager)
            } catch {
                // Refused because the realm holds something Finder had not been shown: the
                // system puts the item back from the current state, which the feed delivers.
                if let refusal = (error as? BridgeError)?.code, refusal == "stale" || refusal == "not_empty" {
                    let current = try? self.bridge.itemMetadata(id)
                    completionHandler(FileProviderError.rejectedDeletion(
                        of: current.map(TenshuFileProviderItem.init), notEmpty: refusal == "not_empty"
                    ))
                    self.manager?.signalEnumerator(for: .workingSet) { _ in }
                    progress.completedUnitCount = 1
                    return
                }
                // Already gone is what was asked for.
                let mapped = FileProviderError.from(error)
                completionHandler(mapped.code == NSFileProviderError.noSuchItem.rawValue ? nil : mapped)
            }
            progress.completedUnitCount = 1
        }
        return progress
    }
}

enum KeepDownloaded {
    /// The key of `NSFileProviderItem.userInfo` the actions' activation rules read (Info.plist).
    static let userInfoKey = "tenshuKept"

    /// `true` for the action that keeps, `false` for its undo, `nil` for one this build does not know.
    static func keeps(_ action: NSFileProviderExtensionActionIdentifier) -> Bool? {
        switch action.rawValue {
        case "app.tenshu.drive.keep-downloaded": return true
        case "app.tenshu.drive.stop-keeping-downloaded": return false
        default: return nil
        }
    }

    /// A failed action as an alert, never as `FileProviderError.from`'s "server unreachable":
    /// that answer parks the whole domain, and a menu item that did not work is not an outage.
    static func error(_ error: Error) -> NSError {
        let code = (error as? BridgeError)?.code
        // Control and Drive install apart; a Control from before this method answers `unknown_method`.
        let message: String
        switch code {
        case "unknown_method": message = "Update Tenshu Control to keep files downloaded."
        // No code: the call never got an answer. With one, Control answered and refused.
        case nil: message = "Tenshu Control could not be reached. Try again in a moment."
        default: message = "Tenshu Control could not change this. Try again in a moment."
        }
        return NSError(domain: NSCocoaErrorDomain, code: NSFileWriteUnknownError,
                       userInfo: [NSLocalizedDescriptionKey: message])
    }
}

enum Thumbnail {
    /// `stored` as JPEG or PNG image data, or `nil` when it is not a picture ImageIO can read.
    ///
    /// The classes uploads mint today are JPEG and pass through untouched. Older list-size
    /// ones are PNG (desktop, iOS) or **WebP** (Android), and nothing establishes that the
    /// system takes WebP here — `NSFileProviderThumbnailing` says only "image data" — so
    /// anything that is not already JPEG or PNG is re-encoded as PNG.
    static func systemReadable(_ stored: Data) -> Data? {
        guard let source = CGImageSourceCreateWithData(stored as CFData, nil),
              let type = CGImageSourceGetType(source) as String? else { return nil }
        if type == UTType.jpeg.identifier || type == UTType.png.identifier { return stored }
        guard let image = CGImageSourceCreateImageAtIndex(source, 0, nil) else { return nil }
        let png = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(
            png, UTType.png.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(destination, image, nil)
        return CGImageDestinationFinalize(destination) ? png as Data : nil
    }
}

/// Maps bridge failures to `NSFileProviderError`s the system understands.
enum FileProviderError {
    /// A delete Control refused. Either code makes the system re-create the item on disk from
    /// the provider's current metadata.
    static func rejectedDeletion(of item: NSFileProviderItem?, notEmpty: Bool) -> NSError {
        if notEmpty {
            return NSError(domain: NSFileProviderErrorDomain, code: NSFileProviderError.directoryNotEmpty.rawValue)
        }
        if let item = item { return NSError.fileProviderErrorForRejectedDeletion(of: item) as NSError }
        return NSError(domain: NSFileProviderErrorDomain, code: NSFileProviderError.deletionRejected.rawValue)
    }

    static func from(_ error: Error) -> NSError {
        if let already = error as NSError?, already.domain == NSFileProviderErrorDomain { return already }
        let bridgeError = error as? BridgeError
        let message = bridgeError?.message ?? error.localizedDescription
        // Everything not named here — daemon unreachable, a move not applied yet, bytes not
        // local — is retryable, so the system tries again instead of giving up on the item.
        let code: NSFileProviderError.Code
        switch bridgeError?.code {
        case "not_found": code = .noSuchItem
        case "already_exists": code = .filenameCollision
        // The realm is full. The system holds the item until told there is room again
        // (`OverQuota`); as "unreachable" it would be re-staged and refused on every poll.
        case "over_quota":
            code = .insufficientQuota
            OverQuota.mark()
        // ⚠⚠ Control answered, so it is not unreachable — and saying so parks the WHOLE
        // domain over one item, then un-parks it on the next poll to fail the same way.
        // This is the shape the system asks for when no code fits: transient, per item.
        // `timeout`: Control is there (the connection was made) and this one call got no answer.
        case "internal", "timeout":
            return NSError(domain: NSCocoaErrorDomain, code: NSXPCConnectionReplyInvalid,
                           userInfo: [NSLocalizedDescriptionKey: message])
        // Retrying cannot help a file the engine cannot hold; say so instead of looping.
        case "too_large": code = .cannotSynchronize
        // A folder shared with this account is read-only, and some places refuse it (PL3): a refusal, never a retry.
        case "read_only", "not_permitted":
            return NSError(domain: NSCocoaErrorDomain, code: NSFileWriteNoPermissionError,
                           userInfo: [NSLocalizedDescriptionKey: message])
        case "cancelled":
            return NSError(domain: NSCocoaErrorDomain, code: NSUserCancelledError,
                           userInfo: [NSLocalizedDescriptionKey: message])
        default:
            code = .serverUnreachable
            Unreachable.mark()
        }
        return NSError(domain: NSFileProviderErrorDomain, code: code.rawValue,
                       userInfo: [NSLocalizedDescriptionKey: message])
    }
}

/// Whether an item is being held back because the realm was full.
///
/// The system does not retry such an item on its own; it waits to be told. Room appears when
/// something is deleted, so a delete that went through sends the signal, and so does Drive
/// starting (`tenshu-domain add`). ⚠ Space freed on another device is noticed only by the
/// second.
enum OverQuota {
    private static let lock = NSLock()
    private static var outstanding = false

    static func mark() {
        lock.lock(); defer { lock.unlock() }
        outstanding = true
    }

    /// Tells the system to try the held items again, if any are held.
    static func roomMayHaveAppeared(_ manager: NSFileProviderManager?) {
        guard let manager = manager else { return }
        // Taken before the signal, put back if the system did not accept it: an item refused
        // while the signal is in flight is then still on record.
        lock.lock()
        let held = outstanding
        outstanding = false
        lock.unlock()
        guard held else { return }
        manager.signalErrorResolved(NSFileProviderError(.insufficientQuota)) { error in
            if error != nil { mark() }
        }
    }
}

/// Whether this process has told the system "server unreachable" and not yet told it otherwise.
enum Unreachable {
    private static let lock = NSLock()
    // ⚠ Starts outstanding: the system's backoff outlives this process, and a fresh one has no
    // idea what its predecessor reported. Assuming the worst costs one harmless "resolved" signal.
    private static var isOutstanding = true
    /// Counts the reports, so a "resolved" can be matched to the report it answers.
    private static var reports = 0

    /// The latest report while one is outstanding; `nil` once it has been resolved.
    static var outstanding: Int? {
        lock.lock(); defer { lock.unlock() }
        return isOutstanding ? reports : nil
    }

    static func mark() {
        lock.lock(); reports += 1; isOutstanding = true; lock.unlock()
    }

    /// Clears `report`, unless a newer one has been made since it was read.
    static func clear(_ report: Int) {
        lock.lock(); defer { lock.unlock() }
        if reports == report { isOutstanding = false }
    }
}
