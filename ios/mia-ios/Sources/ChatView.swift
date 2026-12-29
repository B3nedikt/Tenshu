import SwiftUI
import TenshuSdk

// The chat surface (home-and-mia-apps.md §4): greeting empty state, bubbles, the citations
// cell (mia-query-layer.md MQ-D1), text-first input with an on-device mic (AV-1). Bound to `ChatViewModel` via `MiaSurface`.
//
// ⚠⚠ There is no confirmation cell, and that is not an omission to fill in from Swift. On this
// platform the proxy never offers an action (`MiaActionOffer.WITHHELD`), so no
// `MessageBodyConfirmation` arrives; adding a button here would be a button over nothing.
struct ChatView: View {
    @StateObject private var model = ChatModel()
    @Environment(\.scenePhase) private var scenePhase
    @State private var explainingMic = false

    var body: some View {
        VStack(spacing: 0) {
            if (model.state?.messages ?? []).isEmpty {
                greeting
            } else {
                thread
            }
            inputBar
        }
        .navigationTitle("Mia")
        .navigationBarTitleDisplayMode(.inline)
        .task { await model.observe() }
        // ⚠⚠ iOS never clears this screen's view model, so nothing else would stop a dictation
        // when the user switches tab or leaves the app: the mic would stay open behind them.
        .onDisappear { model.stopListening() }
        .onChange(of: scenePhase) { phase in
            if phase != .active { model.stopListening() }
        }
    }

    private var greeting: some View {
        VStack(spacing: 8) {
            Spacer()
            Text("Hi, I'm Mia").font(.title2.weight(.semibold))
            // ⚠ Names no source Mia cannot be sure of: which ones answer depends on the Tenshu
            // apps installed, and this screen is in the store listing.
            Text("Ask me about what your other Tenshu apps keep on this device, such as Tenshu Calendar, and I'll show you what I found.")
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 32)
            // ⚠⚠ Mia creates nothing, so alone every answer is "Nothing matched." The empty chat
            // says where answers come from, rather than leaving that to be found out.
            Text("I keep no data of my own. With no other Tenshu app installed, there is nothing for me to find yet.")
                .font(.footnote)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 32)
            Spacer()
        }
        .frame(maxWidth: .infinity)
    }

    private var thread: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 8) {
                    ForEach(model.state?.messages ?? [], id: \.id) { message in
                        MessageCell(message: message)
                    }
                    if model.state?.replying == true {
                        Text("Mia is thinking…").font(.footnote).foregroundStyle(.secondary)
                    }
                }
                .padding(16)
            }
            .onChange(of: model.state?.messages.count ?? 0) { _ in
                if let last = model.state?.messages.last {
                    withAnimation { proxy.scrollTo(last.id, anchor: .bottom) }
                }
            }
        }
    }

    private var inputBar: some View {
        HStack(spacing: 8) {
            TextField("Ask Mia…", text: $model.input)
                .textFieldStyle(.roundedBorder)
                .onSubmit { model.send() }
                // AV-1: read-only while listening, so the recogniser and the keyboard never write
                // the field at once.
                .disabled(model.state?.listening == true)
            // ⚠⚠ Recognition stays on the device or does not run (`MiaSurface.installSpeech`,
            // IN-D11). Where it cannot, the mic is still drawn, switched off, and a tap says why:
            // a control left out reads to App Review as a hidden feature (guideline 5.6).
            if model.canListen {
                Button(action: model.toggleListening) {
                    Image(systemName: model.state?.listening == true ? "mic.fill" : "mic")
                        .foregroundStyle(model.state?.listening == true ? Color.red : Color.accentColor)
                }
                .accessibilityLabel(model.state?.listening == true ? "Stop listening" : "Speak")
                .disabled(model.state?.replying == true)
            } else {
                Button { explainingMic = true } label: {
                    Image(systemName: "mic.slash").foregroundStyle(.secondary)
                }
                .accessibilityLabel("Speaking isn't available on this device")
                .alert("Speaking isn't available on this device", isPresented: $explainingMic) {
                    Button("OK", role: .cancel) {}
                } message: {
                    Text(MiaCopy.speechUnavailable)
                }
            }
            Button(action: model.send) {
                Image(systemName: "paperplane.fill")
            }
            .disabled(!(model.state?.canSend ?? false))
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
    }
}

// One message: user bubbles trail, Mia's lead; rich bodies get their own cells.
struct MessageCell: View {
    let message: MiaMessage

    var body: some View {
        HStack {
            if message.fromUser { Spacer(minLength: 48) }
            content
            if !message.fromUser { Spacer(minLength: 48) }
        }
    }

    @ViewBuilder
    private var content: some View {
        if let text = message.body as? MessageBodyText {
            Text(text.text)
                .padding(.horizontal, 14).padding(.vertical, 9)
                .background(
                    message.fromUser ? Color.accentColor.opacity(0.18) : Color(.secondarySystemBackground),
                    in: RoundedRectangle(cornerRadius: 16),
                )
        } else if let citations = message.body as? MessageBodyCitations {
            CitationsCell(citations: citations)
        } else if let grid = message.body as? MessageBodyPhotoGrid {
            VStack(alignment: .leading, spacing: 8) {
                Text(grid.caption).font(.subheadline)
                FlowGrid(labels: grid.photoLabels)
            }
            .padding(12)
            .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 16))
        } else if let place = message.body as? MessageBodyPlaceCard {
            HStack(spacing: 10) {
                Image(systemName: "mappin.circle.fill").foregroundStyle(.tint).font(.title3)
                VStack(alignment: .leading, spacing: 2) {
                    Text(place.name).font(.body.weight(.medium))
                    Text(place.detail).font(.caption).foregroundStyle(.secondary)
                }
            }
            .padding(12)
            .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 16))
        } else if let ack = message.body as? MessageBodyDeviceAck {
            HStack(spacing: 8) {
                Image(systemName: "checkmark.circle.fill").foregroundStyle(.green)
                Text(ack.text)
            }
            .padding(.horizontal, 14).padding(.vertical, 9)
            .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 16))
        }
    }
}

/// Mia's citations (mia-query-layer.md MQ-D1): real rows, not prose — the cell every answer from
/// the real repository arrives in. The SwiftUI twin of the Compose `CitationsCell`.
///
/// ⚠ The caption is the planner's *explanation* — what was actually searched — so the user can
/// check the question Mia answered against the one they asked. Dropping it would leave an answer
/// with no way to tell a right result from a right-looking one.
///
/// ⚠ Rows are **not tappable** in this slice: `MiaSurface` passes no opener, so there is nothing a
/// tap could do, and a row that looks tappable and is not is worse than one that does not.
private struct CitationsCell: View {
    let citations: MessageBodyCitations

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(citations.caption)
                .font(.caption)
                .foregroundStyle(.secondary)
            ForEach(Array(citations.hits.enumerated()), id: \.offset) { _, hit in
                HStack(spacing: 10) {
                    CitationLeading(hit: hit, symbol: Self.symbol(for: hit.typeId))
                    VStack(alignment: .leading, spacing: 2) {
                        Text(hit.title).font(.body)
                        if !hit.subtitle.isEmpty {
                            Text(hit.subtitle).font(.caption).foregroundStyle(.secondary)
                        }
                    }
                }
            }
        }
        .padding(12)
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 16))
    }

    /// The glyph for a cited row, by the owning schema's type id — the same six outcomes as the
    /// Compose `glyphFor`. ⚠ Literals for the reason recorded there: presentation lives in each
    /// consumer, and a stale spelling costs a document icon on an otherwise correct row.
    private static func symbol(for typeId: String) -> String {
        switch typeId {
        case "tenshu/place/place": return "mappin.circle.fill"
        case "tenshu/timeline/moment": return "clock"
        case "tenshu/health/workout": return "figure.run"
        case "tenshu/home/device/homeDevice": return "lightbulb"
        case "tenshu/calendar/eventOccurrence": return "calendar"
        default: return "doc"
        }
    }
}

/// A cited photo's thumbnail, or the row's glyph (mia-query-layer.md §27). The SwiftUI twin of
/// the Compose `CitationLeading`.
///
/// ⚠ The glyph shows until the bytes arrive and stays when none do: a refusal, a missing thumbnail
/// and a failed decode all look like the row did before thumbnails existed. `.task(id:)` keys the
/// load on the row's target, so a reused row never shows the previous row's photo.
private struct CitationLeading: View {
    let hit: Hit
    let symbol: String
    @State private var thumbnail: UIImage?

    var body: some View {
        Group {
            if let thumbnail {
                Image(uiImage: thumbnail)
                    .resizable()
                    .scaledToFill()
                    .frame(width: 40, height: 40)
                    .clipShape(RoundedRectangle(cornerRadius: 6))
            } else {
                Image(systemName: symbol)
                    .foregroundStyle(.tint)
                    .frame(width: 24)
            }
        }
        .task(id: hit.description) {
            thumbnail = nil
            if let data = try? await MiaSurface.shared.citationThumbnail(hit: hit) {
                thumbnail = UIImage(data: data)
            }
        }
    }
}

// Mock photo tiles until real Drive thumbnails ride the grid.
private struct FlowGrid: View {
    let labels: [String]
    private let columns = [GridItem(.adaptive(minimum: 84), spacing: 8)]

    var body: some View {
        LazyVGrid(columns: columns, alignment: .leading, spacing: 8) {
            ForEach(labels, id: \.self) { label in
                VStack(spacing: 4) {
                    Image(systemName: "photo").font(.title3)
                    Text(label).font(.caption2).lineLimit(1)
                }
                .frame(maxWidth: .infinity)
                .padding(10)
                .background(Color.accentColor.opacity(0.12), in: RoundedRectangle(cornerRadius: 10))
            }
        }
    }
}

@MainActor
final class ChatModel: ObservableObject {
    @Published var state: ChatUiState?
    @Published var input: String = "" {
        didSet {
            vm.setInput(text: input)
            // A keyboard edit takes the field back from the recogniser.
            if !applyingVoice { dictating = false }
        }
    }
    private let vm = MiaSurface.shared.chatViewModel()
    /// The text handed to the VM by the last `send()`, until its clear comes back.
    private var sending: String?
    /// AV-1: the recogniser owns the field from the mic tap until the user types or sends.
    private var dictating = false
    /// True while the field is being set from the recogniser rather than the keyboard.
    private var applyingVoice = false

    var canListen: Bool { vm.canListen }

    func toggleListening() {
        dictating = true
        vm.toggleListening()
    }

    /// Ends a dictation if one is running; what was heard still lands in the field.
    func stopListening() {
        if state?.listening == true { vm.toggleListening() }
    }

    func observe() async {
        for await v in vm.uiState {
            state = v
            // ⚠⚠ Only the VM's clear on send comes back into the field — never its echo of what was
            // typed. Copying every differing emission raced the keyboard: the echo of one keystroke
            // landed after the next and erased it, so fast typing dropped letters (the store walk
            // sent "Sho me my tax fles", 2026-10-30). The one other writer is the recogniser (AV-1),
            // and only while dictating: from the mic tap until the user types or sends.
            if v.input.isEmpty, let sent = sending, input == sent {
                input = ""
                sending = nil
            }
            if v.listening { dictating = true }
            if dictating, sending == nil, !v.input.isEmpty, v.input != input {
                applyingVoice = true
                input = v.input
                applyingVoice = false
            }
        }
    }

    func send() {
        dictating = false
        sending = input
        vm.send()
    }
}
