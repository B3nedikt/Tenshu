import SwiftUI
import TenshuSdk
import UIKit

/// One conversation, pushed over the mailbox: its messages oldest first, each body drawn from
/// `MailSurface.reading` blocks, and the actions its view allows (the desktop pane's set:
/// `ConversationPane.kt`).
///
/// ⚠⚠ Nothing on this screen loads anything from the network. An HTML body arrives as text and
/// structure; an image is a placeholder with its alt text, and the iOS app has no way to load one
/// (no `imagesAlwaysFrom` either): a remote image is the sender's read receipt. A link opens only
/// after the user has seen where it goes, and only an `http`/`https` one (`MailSurface.isWebLink`).
struct ConversationScreen: View {
    let route: MailRoute
    @ObservedObject var mailbox: MailboxModel
    /// Open the composer, which the mailbox owns (a reply or a draft closes back to it).
    let onCompose: (ComposerRequest) -> Void

    @StateObject private var model: ConversationModel
    @Environment(\.dismiss) private var dismiss
    @State private var pendingLink: URL?
    @State private var confirmDelete = false
    @State private var moving = false
    @State private var labelling = false
    @State private var saving: SavedAttachment?

    init(route: MailRoute, mailbox: MailboxModel, onCompose: @escaping (ComposerRequest) -> Void) {
        self.route = route
        self.mailbox = mailbox
        self.onCompose = onCompose
        _model = StateObject(wrappedValue: ConversationModel(threadId: route.threadId, folder: route.folder, label: route.label))
    }

    var body: some View {
        Group {
            if let state = model.state, !state.loading {
                messages(state)
            } else {
                ProgressView()
            }
        }
        .navigationTitle(MailWords.subject(model.state?.subject ?? ""))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar { toolbar }
        .task { await model.observe() }
        // A conversation moved or deleted from here (or on another device) has nothing left to show.
        .onChange(of: model.state?.gone ?? false) { gone in if gone { dismiss() } }
        .environment(\.openURL, OpenURLAction { url in
            pendingLink = url
            return .handled
        })
        .alert("Open this link?", isPresented: Binding(get: { pendingLink != nil }, set: { if !$0 { pendingLink = nil } })) {
            Button("Open") {
                if let url = pendingLink { UIApplication.shared.open(url) }
                pendingLink = nil
            }
            Button("Cancel", role: .cancel) { pendingLink = nil }
        } message: {
            Text("This opens in your browser:\n\(pendingLink?.absoluteString ?? "")")
        }
        .confirmationDialog("Delete for good?", isPresented: $confirmDelete, titleVisibility: .visible) {
            Button("Delete for good", role: .destructive) { model.viewModel.deleteForever() }
        } message: {
            Text("This removes it from all your devices and cannot be undone.")
        }
        .sheet(isPresented: $moving) {
            if let state = model.state {
                MoveToSheet(
                    targets: model.viewModel.moveTargets(),
                    userFolders: state.labels.filter { $0.kind == MailSurface.shared.kindFolder },
                    onMove: { target in
                        moving = false
                        model.viewModel.moveTo(target: target)
                    }
                )
            }
        }
        .sheet(isPresented: $labelling) {
            if let state = model.state {
                LabelAsSheet(
                    labels: state.labels.filter { $0.kind == MailSurface.shared.kindLabel },
                    initial: model.viewModel.labelsOnAll(),
                    offerArchive: offersArchiveWithLabels(state),
                    onApply: { add, remove, alsoArchive in
                        labelling = false
                        model.viewModel.labelAs(add: add, remove: remove, alsoArchive: alsoArchive)
                    }
                )
            }
        }
        .fileMover(isPresented: Binding(get: { saving != nil }, set: { if !$0 { saving = nil } }),
                   file: saving?.url) { result in
            if case .failure(let error) = result, !error.isUserCancelled {
                model.viewModel.onAttachmentSaveFailed()
            }
            saving = nil
        }
    }

    // MARK: messages

    private func messages(_ state: ConversationUiState) -> some View {
        List {
            if let problem = state.problem {
                HStack(alignment: .top) {
                    Image(systemName: "exclamationmark.triangle").foregroundStyle(.red)
                    Text(MailWords.problem(problem)).font(.footnote)
                    Spacer()
                    Button { model.viewModel.dismissProblem() } label: { Image(systemName: "xmark") }
                        .buttonStyle(.borderless)
                        .accessibilityLabel("Dismiss")
                }
            }
            ForEach(state.messages, id: \.summary.messageId) { message in
                MailMessageView(
                    message: message,
                    onEditDraft: { onCompose(.draft(message.summary.messageId)) },
                    onSave: { attachment in Task { await save(attachment) } }
                )
            }
        }
        .listStyle(.plain)
    }

    private func save(_ attachment: MailAttachmentInfo) async {
        guard let url = await model.temporaryFile(attachmentId: attachment.attachmentId, fileName: attachment.fileName) else { return }
        saving = SavedAttachment(url: url)
    }

    // MARK: actions

    /// ⚠ A label view is not a folder: there, only the actions that do not depend on one.
    private var folder: String? {
        guard let state = model.state else { return nil }
        return state.label == nil ? state.folder : nil
    }

    @ToolbarContentBuilder private var toolbar: some ToolbarContent {
        ToolbarItemGroup(placement: .navigationBarTrailing) {
            let surface = MailSurface.shared
            if folder != surface.drafts, let reply = model.viewModel.reply() {
                Button { onCompose(.reply(reply)) } label: { Image(systemName: "arrowshape.turn.up.left") }
                    .accessibilityLabel("Reply")
            }
            Button { model.viewModel.toggleStar() } label: {
                Image(systemName: model.state?.starred == true ? "star.fill" : "star")
            }
            .accessibilityLabel(model.state?.starred == true ? "Unstar" : "Star")
            Menu { menuActions } label: { Image(systemName: "ellipsis.circle") }
                .accessibilityLabel("More actions")
        }
    }

    @ViewBuilder private var menuActions: some View {
        let surface = MailSurface.shared
        let inTrash = folder == surface.trash
        if folder == surface.inbox || folder == surface.sent {
            Button { model.viewModel.archive() } label: { Label("Archive", systemImage: "archivebox") }
        }
        if folder != surface.drafts {
            Button { moving = true } label: { Label("Move to…", systemImage: "folder") }
        }
        Button { labelling = true } label: { Label("Label as…", systemImage: "tag") }
        if folder == surface.inbox {
            Button { model.viewModel.markUnread() } label: { Label("Mark as unread", systemImage: "envelope.badge") }
        }
        if folder == surface.inbox, receivedInInbox {
            Button { model.viewModel.reportSpam() } label: { Label("Report spam", systemImage: "xmark.octagon") }
        }
        // Out of Spam, "Not spam" is the user saying the edge was wrong.
        if folder == surface.spam {
            Button { model.viewModel.restore() } label: { Label("Not spam", systemImage: "tray.and.arrow.up") }
        }
        if inTrash || folder == surface.archive {
            Button { model.viewModel.restore() } label: { Label("Move back", systemImage: "tray.and.arrow.up") }
        }
        if inTrash {
            Button(role: .destructive) { confirmDelete = true } label: { Label("Delete for good", systemImage: "trash.slash") }
        } else {
            Button(role: .destructive) { model.viewModel.trash() } label: { Label("Trash", systemImage: "trash") }
        }
    }

    private var receivedInInbox: Bool {
        model.state?.messages.contains { !$0.summary.own && $0.summary.folder == MailSurface.shared.inbox } ?? false
    }

    /// Archiving from Archive, Trash or Drafts is no step at all.
    private func offersArchiveWithLabels(_ state: ConversationUiState) -> Bool {
        let surface = MailSurface.shared
        return state.label != nil || state.folder == surface.inbox || state.folder == surface.sent
            || !surface.isSystemFolder(id: state.folder)
    }
}

/// An attachment written to a temporary file, waiting for the "Save to Files" picker.
private struct SavedAttachment {
    let url: URL
}

/// One message: who, when, what the edge found about the sender, the body, the attachments.
struct MailMessageView: View {
    let message: MailMessageDetail
    let onEditDraft: () -> Void
    let onSave: (MailAttachmentInfo) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .firstTextBaseline) {
                Text(message.summary.sender.map(MailWords.person) ?? "").font(.headline)
                Spacer()
                Text(MailWords.time(message.summary.atEpochMs)).font(.caption).foregroundStyle(.secondary)
            }
            if !message.summary.recipients.isEmpty {
                Text(String(localized: "To: \(MailWords.people(message.summary.recipients))"))
                    .font(.caption).foregroundStyle(.secondary)
            }
            if let sender = MailWords.sender(message) {
                Text(sender).font(.caption).foregroundStyle(.secondary)
            }
            if message.summary.draft {
                Button("Continue this draft", action: onEditDraft).buttonStyle(.bordered)
            }
            MailBodyView(blocks: MailSurface.shared.reading(message: message))
            if !message.wholeBody {
                Text("This is the start of the message. The rest has not reached this device yet.")
                    .font(.footnote).foregroundStyle(.secondary)
            }
            ForEach(message.attachments.filter { $0.inlineCid.isEmpty }, id: \.attachmentId) { attachment in
                HStack {
                    Image(systemName: "paperclip")
                    VStack(alignment: .leading) {
                        Text(attachment.fileName).lineLimit(1)
                        Text(attachment.unavailable
                             ? String(localized: "No longer available")
                             : MailWords.size(attachment.sizeBytes))
                            .font(.caption).foregroundStyle(.secondary)
                    }
                    Spacer()
                    if !attachment.unavailable {
                        Button("Save") { onSave(attachment) }.buttonStyle(.borderless)
                    }
                }
            }
        }
        .padding(.vertical, 6)
    }
}

/// A body's blocks, drawn natively: paragraphs, headings, preformatted text, rules, quote bars and
/// list markers. A web link is a tappable link (through the screen's `openURL`, which asks first);
/// any other link is plain text.
struct MailBodyView: View {
    let blocks: [MailReadingBlock]

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            if blocks.contains(where: { $0.spans.contains { $0.image } }) {
                Text("Images in this message are not loaded, so the sender cannot tell that you opened it.")
                    .font(.caption).foregroundStyle(.secondary)
            }
            ForEach(Array(blocks.enumerated()), id: \.offset) { _, block in
                blockView(block)
                    .padding(.leading, CGFloat(Int(block.listDepth)) * 12)
                    .overlay(alignment: .leading) { quoteBars(Int(block.quoteDepth)) }
                    .padding(.leading, CGFloat(Int(block.quoteDepth)) * 10)
            }
        }
        .textSelection(.enabled)
    }

    @ViewBuilder private func blockView(_ block: MailReadingBlock) -> some View {
        switch MailSurface.shared.blockKind(block: block) {
        case "RULE":
            Divider()
        case "HEADING":
            Text(attributed(block))
                .font(Int(block.headingLevel) <= 2 ? .title3.bold() : .headline)
        case "PREFORMATTED":
            ScrollView(.horizontal) {
                Text(attributed(block)).font(.system(.footnote, design: .monospaced))
            }
        default:
            Text(attributed(block))
        }
    }

    private func quoteBars(_ depth: Int) -> some View {
        HStack(spacing: 6) {
            ForEach(0..<max(0, depth), id: \.self) { _ in
                Rectangle().fill(Color.secondary.opacity(0.4)).frame(width: 2)
            }
        }
        .offset(x: -CGFloat(depth) * 10)
    }

    private func attributed(_ block: MailReadingBlock) -> AttributedString {
        var out = AttributedString(block.marker.isEmpty ? "" : block.marker + " ")
        for span in block.spans {
            var piece = AttributedString(span.image ? imageText(span.text) : span.text)
            var intent: InlinePresentationIntent = []
            if span.bold { intent.insert(.stronglyEmphasized) }
            if span.italic { intent.insert(.emphasized) }
            if span.strike { intent.insert(.strikethrough) }
            if span.code { intent.insert(.code) }
            if !intent.isEmpty { piece.inlinePresentationIntent = intent }
            if span.underline { piece.swiftUI.underlineStyle = .single }
            if let link = span.link, MailSurface.shared.isWebLink(link: link), let url = URL(string: link) {
                piece.link = url
            }
            out += piece
        }
        return out
    }

    private func imageText(_ alt: String) -> String {
        let trimmed = alt.trimmingCharacters(in: .whitespaces)
        return trimmed.isEmpty ? String(localized: "[Image]") : String(localized: "[Image: \(trimmed)]")
    }
}

/// Where a conversation can go: the system folders it may move to, then the user's folders.
struct MoveToSheet: View {
    let targets: [String]
    let userFolders: [MailLabelInfo]
    let onMove: (String) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List(targets, id: \.self) { target in
                Button(MailWords.folder(target, userFolders: userFolders)) { onMove(target) }
            }
            .navigationTitle("Move to")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
            }
        }
        .presentationDetents([.medium, .large])
    }
}

/// The labels on a conversation, as toggles; applying adds and removes only what changed.
struct LabelAsSheet: View {
    let labels: [MailLabelInfo]
    let initial: Set<String>
    let offerArchive: Bool
    let onApply: (Set<String>, Set<String>, Bool) -> Void

    @State private var chosen: Set<String> = []
    @State private var alsoArchive = false
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                if labels.isEmpty {
                    Text("You have no labels yet. Make one in Mail on your computer.").foregroundStyle(.secondary)
                }
                ForEach(labels, id: \.labelId) { label in
                    Toggle(isOn: Binding(
                        get: { chosen.contains(label.labelId) },
                        set: { on in if on { chosen.insert(label.labelId) } else { chosen.remove(label.labelId) } }
                    )) {
                        Text(String(repeating: "  ", count: max(0, Int(label.depth))) + label.name)
                    }
                }
                if offerArchive && !labels.isEmpty {
                    Section { Toggle("Also archive", isOn: $alsoArchive) }
                }
            }
            .navigationTitle("Label as")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Apply") {
                        onApply(chosen.subtracting(initial), initial.subtracting(chosen).intersection(Set(labels.map(\.labelId))), alsoArchive)
                    }
                }
            }
        }
        .onAppear { chosen = initial }
    }
}

extension Error {
    /// ⚠ The user backing out arrives as an *error* from the pickers: never a problem to report.
    var isUserCancelled: Bool {
        (self as? CocoaError)?.code == .userCancelled || (self as NSError).code == NSUserCancelledError
    }
}
