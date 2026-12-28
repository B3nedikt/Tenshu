import SwiftUI
import TenshuSdk

/// Writing a message: a new one, a reply or a draft, in a sheet over the mailbox.
///
/// ⚠ The sheet cannot be swiped away: closing goes through *Close*, which saves (the view model
/// writes nothing for an untouched composer), so a swipe can never lose what was typed. The view
/// model says when it is done (`ComposeUiState.done`); only then does the sheet go, and the mailbox
/// hears how it ended (`MailboxViewModel.composerClosed`).
struct ComposeScreen: View {
    @StateObject var model: ComposeModel
    let onClosed: (ComposeDone, String) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var picking = false
    @State private var confirmDiscard = false
    @State private var subject = ""
    @State private var bodyText = ""
    @State private var seeded = false
    @State private var sentSubjects = EchoFilter()
    @State private var sentBodies = EchoFilter()

    /// ⚠ Takes the request, never a built model: `StateObject`'s autoclosure runs once per screen,
    /// while a sheet's content closure runs on every update of the view that presents it, and each
    /// built model starts a draft and its collectors.
    init(request: ComposerRequest, onClosed: @escaping (ComposeDone, String) -> Void) {
        _model = StateObject(wrappedValue: ComposeModel(request.make()))
        self.onClosed = onClosed
    }

    var body: some View {
        NavigationStack {
            Group {
                if let state = model.state, !state.loading {
                    form(state)
                } else {
                    ProgressView()
                }
            }
            .navigationTitle("New message")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { model.viewModel.close() }
                        .disabled(model.state?.busy == true)
                }
                ToolbarItemGroup(placement: .primaryAction) {
                    Button { picking = true } label: { Image(systemName: "paperclip") }
                        .accessibilityLabel("Attach a file")
                        .disabled(model.state?.busy == true)
                    Button("Send") { model.viewModel.send() }
                        .disabled(model.state?.busy == true)
                }
            }
        }
        .interactiveDismissDisabled()
        .task { await model.observe() }
        // ⚠ Follow the view model's text only when it is not an echo of this field's own typing:
        // a late echo of "a" arriving after "ab" was typed would otherwise take the "b" back.
        .onChange(of: model.state?.subject ?? "") { value in
            if value != subject && !sentSubjects.isEcho(value) { subject = value }
        }
        .onChange(of: model.state?.body ?? "") { value in
            if value != bodyText && !sentBodies.isEcho(value) { bodyText = value }
        }
        .onChange(of: model.state?.done) { done in
            guard let done else { return }
            onClosed(done, model.viewModel.messageId)
            dismiss()
        }
        .fileImporter(isPresented: $picking, allowedContentTypes: [.item], allowsMultipleSelection: false) { result in
            switch result {
            case .success(let urls):
                guard let url = urls.first else { return }
                Task { await model.attach(url) }
            case .failure(let error):
                if !error.isUserCancelled { model.viewModel.onAttachFileFailed() }
            }
        }
        .confirmationDialog("Discard this draft?", isPresented: $confirmDiscard, titleVisibility: .visible) {
            Button("Discard", role: .destructive) { model.viewModel.discard() }
        }
    }

    private func form(_ state: ComposeUiState) -> some View {
        Form {
            if let problem = state.problem {
                Section {
                    HStack(alignment: .top) {
                        Text(MailWords.problem(problem)).font(.footnote).foregroundStyle(.red)
                        Spacer()
                        Button { model.viewModel.dismissProblem() } label: { Image(systemName: "xmark") }
                            .buttonStyle(.borderless)
                            .accessibilityLabel("Dismiss")
                    }
                }
            }
            Section("To") {
                ForEach(state.recipients, id: \.self) { fingerprint in
                    HStack {
                        Text(name(of: fingerprint, in: state))
                        Spacer()
                        Button { model.viewModel.removeRecipient(fingerprint: fingerprint) } label: {
                            Image(systemName: "minus.circle")
                        }
                        .buttonStyle(.borderless)
                        .accessibilityLabel("Remove \(name(of: fingerprint, in: state))")
                    }
                }
                let more = state.contacts.filter { !state.recipients.contains($0.fingerprint) }
                if state.contacts.isEmpty {
                    Text("You have no contacts yet. Add one in Tenshu Contacts to send mail.")
                        .font(.footnote).foregroundStyle(.secondary)
                } else if !more.isEmpty {
                    Menu {
                        ForEach(more, id: \.fingerprint) { contact in
                            Button(contact.name) { model.viewModel.addRecipient(fingerprint: contact.fingerprint) }
                        }
                    } label: {
                        Label("Add a recipient", systemImage: "person.badge.plus")
                    }
                }
            }
            Section {
                TextField("Subject", text: $subject)
                    .onChange(of: subject) { value in
                        guard value != model.state?.subject else { return }
                        sentSubjects.sent(value)
                        model.viewModel.setSubject(subject: value)
                    }
                TextEditor(text: $bodyText)
                    .frame(minHeight: 220)
                    .onChange(of: bodyText) { value in
                        guard value != model.state?.body else { return }
                        sentBodies.sent(value)
                        model.viewModel.setBody(body: value)
                    }
                    .onAppear(perform: seed)
            }
            if !state.attachments.isEmpty {
                Section("Attachments") {
                    ForEach(state.attachments, id: \.attachmentId) { attachment in
                        HStack {
                            Image(systemName: "paperclip")
                            Text(attachment.fileName).lineLimit(1)
                            Spacer()
                            Text(MailWords.size(attachment.sizeBytes)).font(.caption).foregroundStyle(.secondary)
                            Button { model.viewModel.removeAttachment(attachmentId: attachment.attachmentId) } label: {
                                Image(systemName: "xmark.circle")
                            }
                            .buttonStyle(.borderless)
                            .accessibilityLabel("Remove \(attachment.fileName)")
                        }
                    }
                }
            }
            Section {
                Button("Discard", role: .destructive) { confirmDiscard = true }
                    .disabled(state.busy)
            }
        }
    }

    /// The fields start from the view model's text once (a reply's subject, a draft's body).
    private func seed() {
        guard !seeded, let state = model.state else { return }
        seeded = true
        subject = state.subject
        bodyText = state.body
    }

    private func name(of fingerprint: String, in state: ComposeUiState) -> String {
        let contact = state.contacts.first(where: { $0.fingerprint == fingerprint })
        if let name = contact?.name, !name.isEmpty { return name }
        return String(localized: "Contact \(String(fingerprint.prefix(8)))")
    }
}

/// The last values a field handed the view model, so their echoes can be told from a change made
/// elsewhere (the draft followed from another device, `ComposeViewModel` *follow*).
struct EchoFilter {
    private var recent: [String] = []

    mutating func sent(_ value: String) {
        recent.append(value)
        if recent.count > 64 { recent.removeFirst(recent.count - 64) }
    }

    func isEcho(_ value: String) -> Bool { recent.contains(value) }
}
