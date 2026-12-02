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

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                Text(PhotosDates.capturedAt(capturedAtMs)).font(.headline)
                Text(content.fileName).font(.footnote).foregroundStyle(.secondary)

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
