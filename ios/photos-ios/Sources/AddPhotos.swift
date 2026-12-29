import CoreTransferable
import ImageIO
import PhotosUI
import SwiftUI
import TenshuSdk
import UniformTypeIdentifiers

/// Whether Tenshu Drive is on this device (`photos-ios-standalone-library.md` PSL-D5).
///
/// While it is not, Photos adds photos itself. Once it is, adding and backup are Drive's, and Photos
/// says so in the same places. ⚠ Needs `tenshu-drive` in this app's `LSApplicationQueriesSchemes`
/// (`project.yml`), or iOS answers "absent" for an installed Drive.
@MainActor
final class DriveOnThisDevice: ObservableObject {
    static let shared = DriveOnThisDevice()

    private static let url = URL(string: "tenshu-drive://")!

    @Published private(set) var installed = UIApplication.shared.canOpenURL(DriveOnThisDevice.url)

    /// Asked again whenever the app comes to the front: the user may have installed or removed Drive.
    func refresh() {
        let now = UIApplication.shared.canOpenURL(Self.url)
        if now != installed { installed = now }
    }

    func open() {
        UIApplication.shared.open(Self.url)
    }
}

/// A picked photo as a **file** with its original name, staged where the upload can read it.
///
/// ⚠ A `FileRepresentation`, never `Data`: bytes alone carry no name, and the received file is
/// deleted the moment the importing closure returns, so it is copied here first.
private struct StagedPhoto: Transferable {
    let url: URL
    let capturedAt: Date?

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .image) { received in
            let dir = FileManager.default.temporaryDirectory
                .appendingPathComponent("added-photos", isDirectory: true)
                .appendingPathComponent(UUID().uuidString, isDirectory: true)
            let copy = dir.appendingPathComponent(received.file.lastPathComponent)
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            try FileManager.default.copyItem(at: received.file, to: copy)
            return StagedPhoto(url: copy, capturedAt: CaptureDate.of(copy))
        }
    }
}

/// When a photo was taken, as the file itself says.
///
/// ⚠⚠ Never the staged copy's own date for a photo that carries one: that is the moment of the pick,
/// and the photo would sort to today in the Library.
enum CaptureDate {
    static func of(_ url: URL) -> Date? {
        exifDate(url) ?? fileDate(url)
    }

    private static func exifDate(_ url: URL) -> Date? {
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let exif = properties[kCGImagePropertyExifDictionary] as? [CFString: Any],
              let taken = exif[kCGImagePropertyExifDateTimeOriginal] as? String
        else { return nil }
        return parse(taken, offset: exif[kCGImagePropertyExifOffsetTimeOriginal] as? String)
    }

    /// `2024:07:03 18:22:05`, with `+02:00` when the camera recorded its zone. ⚠ Without one the
    /// time is read in this device's zone: EXIF says no more, and that is where it was most likely taken.
    static func parse(_ taken: String, offset: String?) -> Date? {
        if let offset, let zoned = parseZoned(taken + offset.trimmingCharacters(in: .whitespaces)) { return zoned }
        let format = DateFormatter()
        format.locale = Locale(identifier: "en_US_POSIX")
        format.calendar = Calendar(identifier: .gregorian)
        format.dateFormat = "yyyy:MM:dd HH:mm:ss"
        format.timeZone = .current
        return format.date(from: taken)
    }

    private static func parseZoned(_ text: String) -> Date? {
        let format = DateFormatter()
        format.locale = Locale(identifier: "en_US_POSIX")
        format.calendar = Calendar(identifier: .gregorian)
        format.dateFormat = "yyyy:MM:dd HH:mm:ssxxx"
        return format.date(from: text)
    }

    /// A screenshot or a saved image has no EXIF date; the handed-over file's creation date is the best left.
    /// ⚠ It may be the moment of the pick. That is no worse than no date, which is dated now as well.
    private static func fileDate(_ url: URL) -> Date? {
        (try? url.resourceValues(forKeys: [.creationDateKey]))?.creationDate
    }
}

/// Whether an add is running, from whichever screen started it: both screens' *Add Photos* wait for it.
@MainActor
final class AddPhotosActivity: ObservableObject {
    static let shared = AddPhotosActivity()
    @Published fileprivate(set) var running = false
}

/// One run of *Add Photos*: stage what was picked, hand it to the library, say what happened.
@MainActor
final class AddPhotosModel: ObservableObject {
    /// A pick is bounded: each photo is read whole into memory once, and staged on disk until it is added.
    static let maxPerPick = 50

    struct Progress: Equatable {
        let done: Int
        let total: Int
    }

    /// What is said after a run in which not every photo was added.
    struct Report: Identifiable {
        let id = UUID()
        let title: String
        let lines: [String]
    }

    @Published var picked: [PhotosPickerItem] = []
    @Published private(set) var progress: Progress?
    @Published var report: Report?
    /// Which run the progress on screen belongs to: a count that arrives after its run is over is dropped.
    private var run = 0

    func add(_ items: [PhotosPickerItem]) async {
        // ⚠ Cleared either way: the same selection picked again must be seen as a new pick.
        picked = []
        guard progress == nil, !items.isEmpty else { return }
        run += 1
        let thisRun = run
        progress = Progress(done: 0, total: items.count)
        AddPhotosActivity.shared.running = true
        defer {
            run += 1
            progress = nil
            AddPhotosActivity.shared.running = false
        }

        var staged: [StagedPhoto] = []
        var unreadable = 0
        for item in items {
            if let photo = try? await item.loadTransferable(type: StagedPhoto.self) {
                staged.append(photo)
            } else {
                unreadable += 1
            }
        }
        defer { for photo in staged { try? FileManager.default.removeItem(at: photo.url.deletingLastPathComponent()) } }

        let total = items.count
        let pickedPhotos = staged.map { photo in
            PhotosSurface.shared.pickedPhoto(
                path: photo.url.path,
                fileName: photo.url.lastPathComponent,
                capturedAtMs: photo.capturedAt.map { KotlinLong(value: Int64($0.timeIntervalSince1970 * 1000)) }
            )
        }
        let skipped = unreadable
        var added = 0, already = 0, noRoom = 0, failed = skipped
        if !pickedPhotos.isEmpty {
            // ⚠ Told from the library's own thread, so it hops to the main actor before it is drawn.
            let result = try? await PhotosSurface.shared.addPhotos(picked: pickedPhotos) { [weak self] done in
                let count = skipped + done.intValue
                Task { @MainActor in
                    guard let self, self.run == thisRun else { return }
                    self.progress = Progress(done: count, total: total)
                }
            }
            if let result {
                added = Int(result.added)
                already = Int(result.alreadyInLibrary)
                noRoom = Int(result.noRoom)
                failed += Int(result.failed)
            } else {
                failed += pickedPhotos.count
            }
        }
        report = Self.report(added: added, already: already, noRoom: noRoom, failed: failed)
    }

    /// Nothing is said when every photo was added: they are in the Library, which says it better.
    static func report(added: Int, already: Int, noRoom: Int, failed: Int) -> Report? {
        guard already + noRoom + failed > 0 else { return nil }
        var lines: [String] = []
        if added > 0 { lines.append(String(localized: "Added: \(added)")) }
        if already > 0 { lines.append(String(localized: "Already in your library: \(already)")) }
        if noRoom > 0 { lines.append(String(localized: "No room left: \(noRoom)")) }
        if failed > 0 { lines.append(String(localized: "Couldn’t be added: \(failed)")) }
        let title: String
        if added > 0 {
            title = String(localized: "Photos Added")
        } else if failed + noRoom == 0 {
            title = String(localized: "Already in Your Library")
        } else {
            title = String(localized: "Couldn’t Add Photos")
        }
        return Report(title: title, lines: lines)
    }
}

/// The picker, the progress and the report, mounted on the screen that offers *Add Photos*.
///
/// ⚠ The system picker (`PhotosPicker`) runs out of process and hands over only what is picked, so
/// adding photos asks for no access to the photo library. The app's one request for it, and its
/// purpose string, belong to the backup switch (`PhotoBackup.swift`).
struct AddPhotosFlow: ViewModifier {
    @Binding var picking: Bool
    @StateObject private var model = AddPhotosModel()

    func body(content: Content) -> some View {
        content
            .photosPicker(
                isPresented: $picking,
                selection: $model.picked,
                maxSelectionCount: AddPhotosModel.maxPerPick,
                matching: .images,
                preferredItemEncoding: .current
            )
            .onChange(of: model.picked) { items in
                guard !items.isEmpty else { return }
                Task { await model.add(items) }
            }
            .overlay(alignment: .bottom) {
                if let progress = model.progress {
                    HStack(spacing: 8) {
                        ProgressView()
                        Text("Adding \(progress.done) of \(progress.total)…")
                            .font(.subheadline)
                            .monospacedDigit()
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 10)
                    .background(.regularMaterial, in: Capsule())
                    .padding(.bottom, 24)
                    .accessibilityIdentifier("add-photos-progress")
                }
            }
            .alert(
                model.report?.title ?? "",
                isPresented: Binding(get: { model.report != nil }, set: { if !$0 { model.report = nil } }),
                presenting: model.report
            ) { _ in
                Button("OK", role: .cancel) {}
            } message: { report in
                Text(report.lines.joined(separator: "\n"))
            }
    }
}

extension View {
    /// Offers *Add Photos* from this screen; [picking] opens the system picker.
    func addPhotosFlow(picking: Binding<Bool>) -> some View {
        modifier(AddPhotosFlow(picking: picking))
    }
}

/// Settings: where photos come from. *Add Photos* while Drive is absent; Drive's name and a way to
/// it once it is installed. ⚠ One of the two is always there: a row that vanished when another app
/// was installed would leave nothing saying where the feature went.
struct AddPhotosSettingsSection: View {
    @ObservedObject private var drive = DriveOnThisDevice.shared
    @ObservedObject private var activity = AddPhotosActivity.shared
    @Binding var picking: Bool

    var body: some View {
        Section {
            if drive.installed {
                Button(PhotosWords.say("Open Tenshu Drive")) { drive.open() }
                    .accessibilityIdentifier("settings-open-drive")
            } else {
                Button(PhotosWords.say("Add Photos")) { picking = true }
                    .disabled(activity.running)
                    .accessibilityIdentifier("settings-add-photos")
            }
        } header: {
            Text(PhotosWords.say("Library"))
        } footer: {
            Text(PhotosWords.say(drive.installed
                ? "Photos are added and backed up in Tenshu Drive."
                : "Photos you add are kept in your library, in Backup under “Added in Photos”."))
        }
    }
}
