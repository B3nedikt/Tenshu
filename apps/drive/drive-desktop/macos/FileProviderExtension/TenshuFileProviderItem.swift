// NSFileProviderItem mapping for a Tenshu file/folder
// (docs/proposals/desktop-macos-integration.md §5 task 4).

import CryptoKit
import FileProvider
import Foundation
import UniformTypeIdentifiers

final class TenshuFileProviderItem: NSObject, NSFileProviderItem {

    private let file: BridgeFile

    init(_ file: BridgeFile) {
        self.file = file
    }

    /// Synthetic root for the realm — `item(for: .rootContainer)` returns this.
    static var root: TenshuFileProviderItem {
        TenshuFileProviderItem(BridgeFile([
            "id": TenshuId.root, "parentId": TenshuId.root,
            "name": "Tenshu Drive", "isFolder": true, "size": 0,
        ])!)
    }

    var itemIdentifier: NSFileProviderItemIdentifier { TenshuId.identifier(for: file.id) }

    var parentItemIdentifier: NSFileProviderItemIdentifier { TenshuId.identifier(for: file.parentId) }

    var filename: String { file.name }

    /// The realm has files and folders and nothing else, and the type has to agree with which
    /// one this is: the system does not support an item changing between the two.
    ///
    /// - A folder whose name is a *declared* package type (`.rtfd`, `.app`) is that package, so
    ///   Finder shows the document it was dragged in as. Any other dotted folder name is a
    ///   plain folder; asking for a type "conforming to package" would invent one for it.
    /// - A file whose name is a package type is plain data, never a directory type.
    ///
    /// ⚠⚠ The package lookup has to ask for a package. `UTType(filenameExtension:)` alone looks
    /// among *data* types, finds none for `rtfd`, and answers with an invented one: every
    /// package then came back as a plain folder, the system refused the answer as a different
    /// kind of item from the one it had asked to create, and the retry split the package in two.
    var contentType: UTType {
        let ext = (file.name as NSString).pathExtension
        if file.isFolder {
            if !ext.isEmpty, let package = UTType(filenameExtension: ext, conformingTo: .package),
               package.isDeclared { return package }
            return .folder
        }
        if let named = UTType(filenameExtension: ext), !named.conforms(to: .directory) { return named }
        return .data
    }

    /// Whether a template of this type is created as a realm folder: a folder, or a package,
    /// which is a directory whose contents the system then creates inside it one by one.
    static func isDirectoryLike(_ type: UTType?) -> Bool {
        guard let type = type else { return false }
        return type.conforms(to: .directory) || type.conforms(to: .package)
    }

    var capabilities: NSFileProviderItemCapabilities {
        // Shared with this account (PL3): nothing inside is written, added, moved or deleted. The placement folder
        // itself moves, is renamed, and is deleted to remove it from Tenshu Drive; the files can still be evicted.
        switch file.access {
        case "read-only":
            return file.isFolder ? [.allowsReading, .allowsContentEnumerating] : [.allowsReading, .allowsEvicting]
        case "placement":
            return [.allowsReading, .allowsContentEnumerating, .allowsRenaming, .allowsReparenting, .allowsDeleting]
        default:
            break
        }
        let shared: NSFileProviderItemCapabilities =
            [.allowsReading, .allowsRenaming, .allowsReparenting, .allowsDeleting]
        if file.isFolder { return shared.union([.allowsContentEnumerating, .allowsAddingSubItems]) }
        // Kept (§5c): not evictable. Finder still lists "Remove Download" and answers it
        // "cannot be evicted" (seen on macOS 27.2).
        if file.kept != nil { return shared.union([.allowsWriting]) }
        // ⚠ `.allowsEvicting` is what lets "Remove Download" (and the system, under disk
        // pressure) turn a downloaded file back into an online-only one. Without it every
        // file opened once stays on disk for good — measured: eviction refused with -2008.
        // (Deprecated since macOS 13 in favour of `contentPolicy`, and still what the system
        // honoured on macOS 26 — eviction worked with this flag and not without it.)
        return shared.union([.allowsWriting, .allowsEvicting])
    }

    /// Keep Downloaded (proposal §5c). A kept item is downloaded before it is read, follows remote
    /// changes, and is never evicted. Every kept item says so itself, whether it was chosen or a
    /// folder above it was, so nothing depends on a child inheriting.
    ///
    /// ⚠ Something shared with this account is explicitly lazy: it can sit in a kept personal
    /// folder, and inheriting from it would be a per-device pin for a share, which does not exist
    /// (drive-shared-placements.md §8 Q8).
    var contentPolicy: NSFileProviderContentPolicy {
        if file.kept != nil { return .downloadEagerlyAndKeepDownloaded }
        if file.access == "placement" || file.access == "read-only" { return .downloadLazily }
        return .inherited
    }

    /// What the two Finder actions' activation rules read (Info.plist, `NSExtensionFileProviderActions`):
    /// "no" offers Keep Downloaded, "self" offers its undo, and "folder" offers neither, since the
    /// folder above is what to change. Absent for the root and for anything shared with this account.
    var userInfo: [AnyHashable: Any]? {
        if file.id == TenshuId.root || file.access == "placement" || file.access == "read-only" { return nil }
        return [KeepDownloaded.userInfoKey: file.kept ?? "no"]
    }

    /// Finder's own marks for shared items: a folder shared with this account and everything in it, or a folder
    /// this account shares (drive-shared-placements.md §4.8, PL3).
    var isShared: Bool { file.access != nil }

    var isSharedByCurrentUser: Bool { file.access == "shared" }

    var documentSize: NSNumber? {
        file.isFolder ? nil : NSNumber(value: file.size)
    }

    var creationDate: Date? { file.createdAtMillis.map(Self.date) }

    var contentModificationDate: Date? { file.modifiedAtMillis.map(Self.date) }

    /// The system compares these to decide whether to re-download and whether an edit raced
    /// a remote change. Content tracks the daemon's content version (it moves exactly when
    /// the bytes do). Metadata covers everything else Finder shows — kind, where the item is,
    /// what it is called, its dates, its size — because the system refreshes a dataless item's
    /// attributes only when this value changes. NOT the identifier, which is stable.
    ///
    /// ⚠ Both are DIGESTS. The system caps each at 128 bytes, and a parent id plus a file name
    /// alone can exceed that; only equality is ever compared, so nothing is lost by hashing.
    var itemVersion: NSFileProviderItemVersion {
        let metadata = [
            Self.presentationRevision,
            file.isFolder ? "d" : "f", file.parentId, file.name, file.access ?? "-", file.kept ?? "-",
            // "-" for absent: nil and the Unix epoch are different dates to Finder.
            file.createdAtMillis.map(String.init) ?? "-",
            file.modifiedAtMillis.map(String.init) ?? "-",
            String(file.size),
        ].joined(separator: "\u{0}")
        return NSFileProviderItemVersion(
            contentVersion: Self.digest(file.contentVersion),
            metadataVersion: Self.digest(metadata)
        )
    }

    /// Bump when THIS FILE starts presenting an unchanged item differently — a new capability,
    /// a different content type. The system keeps what it was told until the metadata version
    /// moves, so without this a change here reaches only items that happen to change anyway
    /// (measured: files listed before `.allowsEvicting` was added stayed un-evictable).
    private static let presentationRevision = "6"

    /// The content half of `version` as Control compares it (hex of the digest it was built
    /// from), or `nil` when the system has never had this item in sync and has nothing to name.
    static func baseContent(of version: NSFileProviderItemVersion) -> String? {
        let content = version.contentVersion
        if content.isEmpty || content == NSFileProviderItemVersion.beforeFirstSyncComponent { return nil }
        return content.map { String(format: "%02x", $0) }.joined()
    }

    private static func digest(_ text: String) -> Data {
        Data(SHA256.hash(data: Data(text.utf8)))
    }

    private static func date(_ millis: Int64) -> Date {
        Date(timeIntervalSince1970: TimeInterval(millis) / 1000.0)
    }
}
