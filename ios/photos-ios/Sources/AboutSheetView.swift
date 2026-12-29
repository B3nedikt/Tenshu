import SwiftUI
import TenshuSdk

// The viewer's About sheet (photos-ios.md §8.14, PIO-3 slice 3) — Compose's `AboutSheet` on iOS.
//
// ⚠⚠ Swift decides nothing (PIO-D2): which rows exist, what they are called, how an album line reads
// and what the settings section says are the shared `AboutSheetContent` (`PhotosSurface.aboutSheet`).
// This file lays them out.
//
// ⚠ Opened through the view model (`setInfoOpen`), never around it: that is what reads the details,
// the albums and — only for an open sheet — the file's own EXIF, and what keeps the sheet describing
// the photograph on screen.

struct AboutSheetView: View {
    let content: AboutSheetContent
    /// ⚠ The header is worded here: `content.title` is the shared English date.
    let capturedAtMs: Int64
    /// Saves the caption the user wrote (CAP-5a); blank removes it. ⚠ `nil` where nothing can write it.
    var onSaveCaption: ((String, @escaping (Bool) -> Void) -> Void)? = nil

    /// The editor's text while it is open. ⚠ Here, not on the viewer: an alert presented by the viewer
    /// does not show over this sheet.
    @State private var draft = ""
    @State private var editingCaption = false
    @State private var saveFailed = false
    /// What a failed save was asked to write, so the editor reopens with it rather than retyped.
    @State private var unsaved: String?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                Text(PhotosDates.capturedAt(capturedAtMs)).font(.headline)
                Text(content.fileName).font(.footnote).foregroundStyle(.secondary)

                // The file's own caption (photos-embedded-captions.md CAP-D3), selectable as Compose's is.
                if let caption = content.caption {
                    Text(caption).font(.body).textSelection(.enabled).padding(.top, 12)
                        .accessibilityIdentifier("aboutCaption")
                }
                // CAP-D6: the file's own, under the user's, where the two differ. Neither hides the other.
                if let fileCaption = content.fileCaption {
                    Text("In the file: \(fileCaption)").font(.footnote).foregroundStyle(.secondary)
                        .textSelection(.enabled).padding(.top, 4)
                }
                // CAP-5a: only where the user's caption was read, so a save never replaces one unseen.
                if onSaveCaption != nil, let initial = content.captionDraft {
                    Button {
                        draft = unsaved ?? initial
                        editingCaption = true
                    } label: {
                        if initial.isEmpty { Text("Add a Caption") } else { Text("Edit Caption") }
                    }
                    .font(.subheadline)
                    .padding(.top, 8)
                    .accessibilityIdentifier("aboutEditCaption")
                }

                // ⚠ Omitted when empty — a heading that says nothing is not a section.
                if !content.albums.isEmpty {
                    heading("Albums")
                    // ⚠ Keyed by the album's id, not its words: two albums can share a name and count.
                    ForEach(content.albums, id: \.albumId) { album in
                        Text(PhotosWords.albumLine(album.line)).font(.subheadline).padding(.vertical, 3)
                    }
                }

                // ⚠⚠ Only a NAMED place (D2) — absent for most photographs, with no fallback.
                if let place = content.place {
                    heading("Place")
                    Text(place).font(.subheadline)
                }

                heading("Details")
                ForEach(content.details, id: \.label) { row($0) }

                settings
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(20)
        }
        .accessibilityIdentifier("aboutSheet")
        .alert("Caption", isPresented: $editingCaption) {
            TextField("Caption", text: $draft, axis: .vertical)
                .accessibilityIdentifier("aboutCaptionField")
            // ⚠ Nothing to save when unchanged, or blank where there is no caption to remove.
            Button("Save") { save(draft) }
                .disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines)
                    == (content.captionDraft ?? "").trimmingCharacters(in: .whitespacesAndNewlines))
            if !(content.captionDraft ?? "").isEmpty {
                Button("Remove", role: .destructive) { save("") }
            }
            Button("Cancel", role: .cancel) {}
        }
        // ⚠ Said, never swallowed: a closed editor would otherwise read as saved.
        .alert("The caption couldn’t be saved.", isPresented: $saveFailed) {
            Button("OK") {}
        }
    }

    /// ⚠ Not capped here: the service caps in UTF-16 units without splitting a pair, and a cap in
    /// characters here would disagree with it.
    private func save(_ text: String) {
        onSaveCaption?(text) { ok in
            if ok { unsaved = nil } else { unsaved = text; saveFailed = true }
        }
    }

    @ViewBuilder
    private var settings: some View {
        switch onEnum(of: content.settings) {
        case .reading, .silent:
            EmptyView()
        case .notOnDevice(let fact):
            // A fact about this device, said in one line — not a failure, and not hidden.
            Text(PhotosWords.say(fact.message))
                .font(.footnote)
                .foregroundStyle(.secondary)
                .padding(.top, 12)
        case .rows(let settings):
            if !settings.rows.isEmpty {
                VStack(alignment: .leading, spacing: 0) {
                    ForEach(settings.rows, id: \.label) { row($0) }
                }
                .padding(.top, 12)
            }
        }
    }

    private func heading(_ text: String) -> some View {
        Text(PhotosWords.say(text))
            .font(.footnote.weight(.semibold))
            .foregroundStyle(.secondary)
            .padding(.top, 16)
            .padding(.bottom, 4)
    }

    /// ⚠ Only the focal length holds app words. A lens or software value is a product's name.
    private func value(of row: AboutRow) -> String {
        let value = row.label == "Focal length" ? PhotosWords.say(row.value) : row.value
        return row.suffix.map { "\(value)  (\($0))" } ?? value
    }

    private func row(_ row: AboutRow) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 12) {
            Text(PhotosWords.say(row.label))
                .font(.footnote)
                .foregroundStyle(.secondary)
                .frame(width: 104, alignment: .leading)
            Text(value(of: row))
                .font(.footnote)
                .textSelection(.enabled)
        }
        .padding(.vertical, 3)
    }
}
