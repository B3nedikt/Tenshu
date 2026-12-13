import SwiftUI
import TenshuSdk

// *Search inside documents* (`drive-content-search.md` §22): the iPhone's switch for
// `TEXT_IN_DOCUMENTS`, this device's own answer, what the index holds and *Index now*.
//
// ⚠⚠ In Drive, not Control: on iOS the index is in Drive's container and the pass runs in Drive's
// process (§21), so Control's *Index now* would start nothing. The switches are Control's own
// `ModelsViewModel` (`DriveDocumentSearchBinding`), so they write in the Models screen's order.
// ⚠ What the description says is what Android's Models screen says of the same switch.
// *Read text in scans and images* (§23) is `TEXT_IN_IMAGES`, offered wherever there is an index and
// drawn only under the document switch: it reads into the document index. A phone that cannot read
// scans itself gets the same switches with other words: it finds the text other devices read (CS5-D22).

/// Bridges one `DriveDocumentSearchBinding` to SwiftUI.
@MainActor
final class DocumentSearchModel: ObservableObject {
    private var binding: DriveDocumentSearchBinding?
    @Published private(set) var state: DocumentSearchSettings?
    private var observation: Task<Void, Never>?
    private var installs: Task<Void, Never>?

    init() {
        let binding = DriveSettingsSurface.shared.documentSearch()
        let built = binding?.install ?? -1
        self.binding = binding
        state = binding?.current()
        observe(binding)
        // ⚠⚠ A binding built before the shared store's host rebuilt Drive's graph holds the stopped
        // graph's client, and every switch and *Index now* would go to it
        // (`DriveSettingsSurface.documentSearchInstalls`): built again over what replaced it.
        installs = Task { [weak self] in
            var current = built
            for await install in DriveSettingsSurface.shared.documentSearchInstalls {
                guard let self else { return }
                if install.int32Value != current {
                    self.rebuild()
                    current = self.binding?.install ?? install.int32Value
                }
            }
        }
    }

    deinit {
        observation?.cancel()
        installs?.cancel()
        // ⚠⚠ Nothing on iOS clears a Kotlin view model: without this its collectors run on.
        binding?.close()
    }

    private func observe(_ binding: DriveDocumentSearchBinding?) {
        guard let binding else { return }
        observation = Task { [weak self] in
            for await value in binding.state {
                // ⚠ Of the binding this model holds now: a replaced one says nothing more here.
                guard let self, self.binding === binding else { return }
                // ⚠ A pass that started is said by the status row, so its note is let go here:
                // left standing it would hide nothing, but outlive the press it answered.
                if value.note == .started { binding.noteShown() }
                self.state = value
            }
        }
    }

    private func rebuild() {
        observation?.cancel()
        binding?.close()
        // `nil` after a teardown: the screen then says it isn't available, as it would if opened now.
        let binding = DriveSettingsSurface.shared.documentSearch()
        self.binding = binding
        state = binding?.current()
        observe(binding)
    }

    /// Forwards a press, then reads what Kotlin holds NOW (`current`): the stream delivers it a
    /// turn later, and a switch must not flick back for that turn.
    func send(_ call: (DriveDocumentSearchBinding) -> Void) {
        guard let binding else { return }
        call(binding)
        state = binding.current()
    }
}

struct DocumentSearchSettingsView: View {
    @StateObject private var model = DocumentSearchModel()
    @State private var confirmingOff = false
    @State private var confirmingImagesOff = false
    @State private var confirmingImagesOn = false

    var body: some View {
        List {
            if let state = model.state {
                content(state)
            } else {
                Text("Searching inside documents isn't available on this device right now.")
                    .foregroundStyle(.secondary)
            }
        }
        .navigationTitle("Search inside documents")
        .navigationBarTitleDisplayMode(.inline)
        .confirmationDialog(
            "Turn off searching inside documents?",
            isPresented: $confirmingOff,
            titleVisibility: .visible
        ) {
            Button("Turn off", role: .destructive) { model.send { $0.setOn(on: false) } }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Every device deletes its document index. Your documents stay in Drive.")
        }
        .confirmationDialog(
            "Turn off reading scans and images?",
            isPresented: $confirmingImagesOff,
            titleVisibility: .visible
        ) {
            Button("Turn off", role: .destructive) { model.send { $0.setImagesOn(on: false) } }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Every device stops reading scans and images and deletes the text it read from them, and the amounts found in them.")
        }
        // ⚠⚠ Scans are read into the document index: with it off here, an on alone reads nothing, so the
        // yes turns it on too and the question says so first (`drive-content-search.md` §26.6).
        .confirmationDialog(
            "Turn on reading scans and images?",
            isPresented: $confirmingImagesOn,
            titleVisibility: .visible
        ) {
            Button("Turn on") { model.send { $0.setImagesOn(on: true) } }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("This also turns on “Search inside documents” on this device, which uses its battery and storage to index documents here.")
        }
        .alert(
            noteTitle,
            isPresented: Binding(get: { shownNote != nil }, set: { if !$0 { model.send { $0.noteShown() } } })
        ) {
            Button("OK", role: .cancel) {}
        }
    }

    @ViewBuilder
    private func content(_ state: DocumentSearchSettings) -> some View {
        Section {
            Toggle(isOn: Binding(
                get: { state.on },
                set: { on in
                    if on { model.send { $0.setOn(on: true) } } else { confirmingOff = true }
                }
            )) {
                Text("Search inside documents")
            }
            // ⚠ Not before the stored answers are read: a press would write over a guess.
            .disabled(!state.read)
        } footer: {
            Text("Find files in Drive by the words in them: text files and PDFs. Each device you allow reads the documents stored on it and keeps the index there; the index never leaves that device. Amounts found in documents sync to your devices, so Mia can add them up. Nothing is downloaded. Turning this off deletes the index.")
        }

        if state.on || state.onHere {
            Section {
                Toggle(isOn: Binding(
                    get: { state.onHere },
                    set: { on in model.send { $0.setOnHere(on: on) } }
                )) {
                    Text("Index on this device")
                }
                .disabled(!state.read || !state.deviceKnown)
            } footer: {
                Text(deviceFooter(state))
            }
        }

        // ⚠⚠ Or any scans yes: a stored one must stay reachable after the document switch goes off.
        if state.imagesOffered && (state.on || state.imagesOn || state.imagesOnHere) {
            Section {
                Toggle(isOn: Binding(
                    get: { state.imagesOn },
                    set: { on in
                        if !on { confirmingImagesOff = true } else if state.imagesNeedDocumentsHere { confirmingImagesOn = true } else { model.send { $0.setImagesOn(on: true) } }
                    }
                )) {
                    Text("Read text in scans and images")
                }
                .disabled(!state.read)
                if state.imagesOn || state.imagesOnHere {
                    Toggle(isOn: Binding(
                        get: { state.imagesOnHere },
                        set: { on in
                            if on && state.imagesNeedDocumentsHere { confirmingImagesOn = true } else { model.send { $0.setImagesOnHere(on: on) } }
                        }
                    )) {
                        // ⚠ Two `Text`s, not one over a ternary: a `String` is not looked up in the catalog.
                        state.imagesReadHere ? Text("Read on this device") : Text("Use on this device")
                    }
                    .disabled(!state.read || !state.deviceKnown)
                }
            } footer: {
                VStack(alignment: .leading, spacing: 8) {
                    Text(imagesDescription(state))
                    if state.imagesOn || state.imagesOnHere {
                        Text(imagesDeviceFooter(state))
                    }
                }
            }
        }

        if let line = state.line {
            Section("Index") {
                statusRow(state, line: line)
                if state.paused {
                    Button("Resume indexing") { model.send { $0.resume() } }
                } else {
                    Button("Index now") { model.send { $0.indexNow() } }
                        .disabled(state.indexing || state.starting)
                }
            }
        }
    }

    @ViewBuilder
    private func statusRow(_ state: DocumentSearchSettings, line: DocumentIndexLine) -> some View {
        switch line {
        case .paused:
            Text("Paused on this device. The pause stops photos and documents alike.")
        case .looking:
            HStack {
                Text("Looking for documents…")
                Spacer()
                ProgressView()
            }
        case .progress:
            VStack(alignment: .leading, spacing: 6) {
                Text("\(Int(state.done)) of \(Int(state.total)) documents")
                ProgressView(value: Double(state.done), total: Double(max(state.total, 1)))
            }
        case .unreadable:
            Text("Can't read this device's document index right now.")
        case .notIndexed:
            Text("Not indexed yet. Drive indexes while it's open.")
        case .searchable:
            VStack(alignment: .leading, spacing: 4) {
                Text(searchableText(Int(state.searchable)))
                if state.notOnDevice > 0 {
                    Text(notOnDeviceText(Int(state.notOnDevice)))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
                if state.unreadable > 0 {
                    Text(unreadableText(Int(state.unreadable)))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
            }
        }
    }

    private func deviceFooter(_ state: DocumentSearchSettings) -> String {
        if !state.deviceKnown {
            return String(localized: "This device's own answer can be saved once it has finished joining your devices.")
        }
        if !state.on {
            return String(localized: "Still allowed here. If it's turned back on from another device, this one starts indexing again.")
        }
        if state.onHere {
            return String(localized: "On. Drive indexes while it's open, not in the background, and not in Low Power Mode, while the device is too warm or while its battery is low.")
        }
        return String(localized: "Uses this device's battery and storage to index documents here.")
    }

    private func imagesDescription(_ state: DocumentSearchSettings) -> String {
        if state.imagesReadHere {
            return String(localized: "Read the text of scanned PDFs and of images, such as photographed receipts and screenshots, so Drive and Mia can find them by their words. Each device you allow reads the ones stored on it with its own text recognition and keeps the text in its document index. Amounts found in scans, and in images that show a total, such as receipts, sync to your devices, as for other documents. Nothing is downloaded. Turning this off deletes the text read from scans and images.")
        }
        return String(localized: "Find scanned PDFs and images, such as photographed receipts and screenshots, by their words in Drive and Mia. This device can't read them itself: it finds the text your other devices read from them. Nothing is downloaded. Turning this off deletes that text from this device's index.")
    }

    private func imagesDeviceFooter(_ state: DocumentSearchSettings) -> String {
        if !state.deviceKnown {
            return String(localized: "This device's own answer can be saved once it has finished joining your devices.")
        }
        // CS5-D22: the same switches on a phone that reads no pixels, said as what it finds.
        if !state.imagesReadHere {
            if !state.imagesOn {
                return String(localized: "Still allowed here. If it's turned back on from another device, this one finds them again.")
            }
            if state.imagesOnHere && !state.onHere {
                return String(localized: "Allowed here, but this device uses that text only while Index on this device is on.")
            }
            if state.imagesOnHere {
                return String(localized: "On. Finds scans and images by the text other devices read.")
            }
            return String(localized: "Can't read scans and images itself. Lets it find them by the text other devices read.")
        }
        if !state.imagesOn {
            return String(localized: "Still allowed here. If it's turned back on from another device, this one starts reading them again.")
        }
        // ⚠ They are read by the document pass, which this device runs only with its own answer above.
        if state.imagesOnHere && !state.onHere {
            return String(localized: "Allowed here, but this device reads them only while Index on this device is on.")
        }
        if state.imagesOnHere {
            return String(localized: "On. Drive reads them while it's open, under the same conditions as it indexes documents.")
        }
        return String(localized: "Uses this device's battery to read scans and images here.")
    }

    private func searchableText(_ n: Int) -> String {
        switch n {
        case 0: return String(localized: "No documents can be searched: this device found none it can read.")
        case 1: return String(localized: "1 document can be searched.")
        default: return String(localized: "\(n) documents can be searched.")
        }
    }

    private func notOnDeviceText(_ n: Int) -> String {
        n == 1
            ? String(localized: "1 document isn't stored on this device, so its words can't be searched.")
            : String(localized: "\(n) documents aren't stored on this device, so their words can't be searched.")
    }

    private func unreadableText(_ n: Int) -> String {
        n == 1
            ? String(localized: "1 document can't be read on this device.")
            : String(localized: "\(n) documents can't be read on this device.")
    }

    /// The note to say, or `nil`. ⚠ A pass that started says nothing: the status row shows it.
    private var shownNote: DocumentSearchNote? {
        guard let note = model.state?.note, note != .started else { return nil }
        return note
    }

    private var noteTitle: String {
        switch shownNote {
        case .noConsent: return String(localized: "Searching inside documents is off for this device.")
        case .paused: return String(localized: "Indexing is paused on this device.")
        case .notReady: return String(localized: "This device isn't ready to index right now. It may be in Low Power Mode, too warm or low on battery.")
        case .failed: return String(localized: "Indexing documents didn't start. Try again.")
        case .notSaved: return String(localized: "The switch couldn't be saved. Try again.")
        case .started, .none: return ""
        }
    }
}
