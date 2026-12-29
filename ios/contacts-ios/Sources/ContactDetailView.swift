import SwiftUI
import TenshuSdk

/// One contact (`contacts-app.md` D3/D4), over the shared `ContactDetailViewModel`.
///
/// The header carries the petname and the derived trust state; underneath it the **keyring**, one
/// row per key. Showing the keyring rather than a single "verified" flag is the point: trust lives
/// on the key, and a person can hold several. It is what makes the Q2b demotion legible — the user
/// sees the old verified key sitting beside the new unverified one, instead of being told without
/// explanation that a checkmark disappeared.
struct ContactDetailView: View {
    let personId: String

    @StateObject private var model: ContactDetailModel
    @Environment(\.dismiss) private var dismiss
    @State private var renaming = false
    @State private var draftName = ""
    /// The field editor's working copy while its sheet is open.
    @State private var editing: ContactDetailsDraft?

    init(personId: String) {
        self.personId = personId
        _model = StateObject(wrappedValue: ContactDetailModel(personId: personId))
    }

    var body: some View {
        let state = model.state
        List {
            if let contact = state?.contact {
                Section {
                    VStack(spacing: 12) {
                        ContactAvatarView(contact: contact, size: 96)
                        Text(contact.displayName.isEmpty ? "Unnamed" : contact.displayName)
                            .font(.title2)
                        TrustSummaryView(trust: contact.trust)
                        if contact.avatar != nil {
                            // Only when there is one to remove. No confirmation: an imported card
                            // keeps its PHOTO, so re-importing brings it back.
                            Button("Remove photo") { model.viewModel.onRemovePhotoClicked() }
                                .font(.footnote)
                        }
                    }
                    .frame(maxWidth: .infinity)
                    .listRowSeparator(.hidden)
                }

                if contact.details.isEmpty {
                    Section("Contact info") {
                        Button("Add contact info") { editing = ContactDetailsDraft(contact.details) }
                    }
                } else {
                    Section("Contact info") {
                        ForEach(Array(contact.details.phones.enumerated()), id: \.offset) { _, field in
                            LabeledRow(label: field.label, value: field.value)
                        }
                        ForEach(Array(contact.details.emails.enumerated()), id: \.offset) { _, field in
                            LabeledRow(label: field.label, value: field.value)
                        }
                        // ⚠ Addresses are part of `details` (and of its `isEmpty`), so leaving them
                        // out showed an address-only contact an empty "Contact info" section.
                        ForEach(Array(contact.details.addresses.enumerated()), id: \.offset) { _, field in
                            LabeledRow(label: field.label, value: field.value)
                        }
                        if !contact.details.organisation.isEmpty {
                            LabeledRow(label: "Organisation", value: contact.details.organisation)
                        }
                        if !contact.details.note.isEmpty {
                            LabeledRow(label: "Note", value: contact.details.note)
                        }
                    }
                }

                Section("Keys") {
                    if contact.identities.isEmpty {
                        Text("This contact has no Tenshu key. You can connect with them from Tenshu Contacts on another device.")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                    ForEach(contact.identities, id: \.fingerprint) { identity in
                        KeyRow(identity: identity, model: model)
                    }
                }
            } else if state?.isMissing == true {
                ContentUnavailableCompat(
                    title: "Contact not found",
                    body: "They may have been deleted on another device."
                )
            }
        }
        .navigationTitle("Contact")
        .navigationBarTitleDisplayMode(.inline)
        .task { await model.observe() }
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Menu {
                    Button {
                        draftName = state?.contact?.displayName ?? ""
                        renaming = true
                    } label: { Label("Rename", systemImage: "pencil") }
                    Button {
                        editing = ContactDetailsDraft(state?.contact?.details)
                    } label: { Label("Edit contact info", systemImage: "square.and.pencil") }
                    Divider()
                    Button(role: .destructive) {
                        model.viewModel.onDeleteClicked()
                    } label: { Label("Delete contact", systemImage: "trash") }
                } label: {
                    Image(systemName: "ellipsis.circle")
                }
                .accessibilityLabel("More")
                .disabled(state?.contact == nil)
            }
        }
        .alert("Rename", isPresented: $renaming) {
            TextField("Name", text: $draftName)
            Button("Cancel", role: .cancel) {}
            Button("Save") { model.rename(to: draftName) }
        } message: {
            Text("This name is yours. It is not shared with them.")
        }
        .sheet(item: $editing, onDismiss: { model.viewModel.onEditDetailsDismissed() }) { draft in
            ContactDetailsEditorView(draft: draft) { await model.save($0) }
        }
        // ⚠⚠ The Q7b warning rides this confirmation: deleting a contact revokes nothing, so a
        // user deleting someone to cut them off must read that here, before it happens.
        .confirmationDialog("Delete contact", isPresented: deletingBinding, titleVisibility: .visible) {
            Button("Delete", role: .destructive) { model.viewModel.onDeleteConfirmed() }
            Button("Cancel", role: .cancel) { model.viewModel.onDeleteDismissed() }
        } message: {
            Text("This removes them and their keys from all your devices. It does not take away anything you have already shared with them. To stop their access to shared folders, remove them in Drive first.")
        }
        .confirmationDialog("Remove key", isPresented: unlinkingBinding, titleVisibility: .visible) {
            Button("Remove key", role: .destructive) { model.viewModel.onUnlinkConfirmed() }
            Button("Cancel", role: .cancel) { model.viewModel.onUnlinkDismissed() }
        } message: {
            Text("They stay in your contacts, and you can connect again later.")
        }
        .alert("That did not work", isPresented: errorBinding) {
            Button("OK") { model.dismissError() }
        } message: {
            Text("The change could not be saved. Try again.")
        }
        // Deleted here: back to the list, which no longer has the row.
        .onChange(of: state?.deleted == true) { if $0 { dismiss() } }
        // ⚠ The compare-and-confirm gesture (Q2a). The copy has to make clear that confirming is
        // an assertion the user is making about a comparison they performed — nothing here is a
        // cryptographic check, so any other trigger would fabricate trust (threat-model A24).
        .alert("Compare your codes", isPresented: verifyingBinding) {
            Button("Cancel", role: .cancel) { model.viewModel.onVerifyDismissed() }
            Button("They match") { model.viewModel.onVerifyConfirmed() }
                .disabled(state?.verifying?.hasSas != true)
        } message: {
            if let prompt = state?.verifying, prompt.hasSas {
                Text("Read these six digits to them over a call or in person. They see the same six on their side. Only confirm if they match.\n\n\(prompt.sas)")
            } else {
                // No digits: still loading, or the realm is locked. Either way there is nothing to
                // compare, and confirm stays disabled above.
                Text("The code is not available right now. Unlock this device and try again.")
            }
        }
    }

    private var deletingBinding: Binding<Bool> {
        Binding(
            get: { model.state?.confirmingDelete == true },
            set: { if !$0 { model.viewModel.onDeleteDismissed() } }
        )
    }

    private var unlinkingBinding: Binding<Bool> {
        Binding(
            get: { model.state?.confirmingUnlink != nil },
            set: { if !$0 { model.viewModel.onUnlinkDismissed() } }
        )
    }

    private var errorBinding: Binding<Bool> {
        Binding(
            // A failed save of the editor is reported inside its sheet, which stays open.
            get: { model.state?.errorCopyKey != nil && editing == nil },
            set: { if !$0 { model.dismissError() } }
        )
    }

    private var verifyingBinding: Binding<Bool> {
        Binding(
            get: { model.state?.verifying != nil },
            set: { if !$0 { model.viewModel.onVerifyDismissed() } }
        )
    }
}

/// The badge, with the sentence that earns it. `NeedsReverification` is the one that has to say
/// what happened: "not verified" alone would read as though the user had never got round to it.
private struct TrustSummaryView: View {
    let trust: TrustState

    var body: some View {
        HStack(spacing: 6) {
            TrustBadgeView(trust: trust)
            Text(label)
                .font(.subheadline)
                .foregroundStyle(.secondary)
        }
    }

    // ⚠ `onEnum(of:)` — `TrustState` is a Kotlin sealed interface, which SKIE bridges as a protocol
    // whose members are types rather than cases. See `TrustBadgeView` for the full note.
    private var label: String {
        switch onEnum(of: trust) {
        case .verified: return String(localized: "Verified")
        case .needsReverification: return String(localized: "Key changed")
        case .unverified: return String(localized: "Not verified")
        case .notConnected: return String(localized: "Not connected")
        }
    }
}

private struct KeyRow: View {
    let identity: ContactIdentity
    let model: ContactDetailModel

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            // ⚠ The claimed name is quoted because that is what it is — a claim by whoever holds
            // the key, never promoted to the contact's name.
            if !identity.selfAssertedName.isEmpty {
                Text("Introduced themselves as \"\(identity.selfAssertedName)\"")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
            Text(identity.fingerprint)
                .font(.system(.caption, design: .monospaced))
                .lineLimit(1)
                .truncationMode(.middle)
            HStack {
                if identity.verification == Verification.verified {
                    Button("Un-verify") {
                        model.viewModel.onUnverifyClicked(fingerprint: identity.fingerprint)
                    }
                } else {
                    Button("Verify") {
                        model.viewModel.onVerifyClicked(fingerprint: identity.fingerprint)
                    }
                }
                Spacer()
                Button("Remove key", role: .destructive) {
                    model.viewModel.onUnlinkClicked(fingerprint: identity.fingerprint)
                }
            }
            .font(.footnote)
        }
        .padding(.vertical, 2)
    }
}

private struct LabeledRow: View {
    let label: String
    let value: String

    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            if !label.isEmpty {
                Text(label).font(.caption).foregroundStyle(.secondary)
            }
            Text(value)
        }
    }
}

@MainActor
final class ContactDetailModel: ObservableObject {
    let viewModel: ContactDetailViewModel
    @Published var state: ContactDetailUiState?

    init(personId: String) {
        viewModel = ContactsSurface.shared.contactDetailViewModel(personId: personId)
    }

    func observe() async {
        do { for try await value in viewModel.uiState { state = value } } catch {}
    }

    /// The alert owns the text field, so the draft reaches the view model only on *Save*.
    func rename(to name: String) {
        viewModel.onRenameClicked()
        viewModel.onDraftNameChanged(name: name)
        viewModel.onRenameConfirmed()
        if name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { viewModel.onRenameDismissed() }
    }

    enum SaveOutcome { case saved, failed, changedElsewhere }

    /// Hands the sheet's working copy to the shared editor state, saves it and waits for the
    /// result. The view model prunes blank rows and merges into the stored card, so nothing the
    /// editor does not show is lost.
    ///
    /// ⚠ The view model addresses a field by its index in the contact as it is now, and ignores an
    /// index it does not have. A draft taken from an older state of the contact would land on the
    /// wrong rows or be dropped, so it is refused when the stored rows no longer match.
    func save(_ draft: ContactDetailsDraft) async -> SaveOutcome {
        viewModel.onEditDetailsClicked()
        let stored = viewModel.uiState.value.editingDetails
        guard let stored,
              matches(draft.phones, stored.phones),
              matches(draft.emails, stored.emails),
              matches(draft.addresses, stored.addresses)
        else {
            viewModel.onEditDetailsDismissed()
            return .changedElsewhere
        }
        push(draft.phones, kind: .phone)
        push(draft.emails, kind: .email)
        push(draft.addresses, kind: .address)
        viewModel.onOrganisationChanged(value: draft.organisation)
        viewModel.onNoteChanged(value: draft.note)
        viewModel.onEditDetailsSaved()
        do {
            for try await value in viewModel.uiState where !value.isSaving {
                return value.errorCopyKey == nil ? .saved : .failed
            }
        } catch {}
        return .failed
    }

    /// The rows the draft took from the contact are still the contact's rows, in order.
    private func matches(_ fields: [ContactDetailsDraft.Field], _ stored: [ContactField]) -> Bool {
        let taken = fields.filter { !$0.isNew }
        return taken.count == stored.count
            && zip(taken, stored).allSatisfy { $0.original == $1.value && $0.label == $1.label }
    }

    private func push(_ fields: [ContactDetailsDraft.Field], kind: DetailFieldKind) {
        for (index, field) in fields.enumerated() {
            if field.isNew { viewModel.onDetailFieldAdded(kind: kind) }
            viewModel.onDetailFieldChanged(kind: kind, index: Int32(index), value: field.value)
        }
    }

    func dismissError() {
        viewModel.onErrorDismissed()
        viewModel.onRenameDismissed()
        viewModel.onEditDetailsDismissed()
    }
}

/// The field editor's working copy (Q6): the values the contact has, in order, plus the rows added
/// in the sheet. ⚠ Rows are never removed or reordered here, because the shared view model
/// addresses a field by its index; clearing a row is how it is removed.
struct ContactDetailsDraft: Identifiable {
    struct Field: Identifiable {
        let id = UUID()
        let label: String
        var value: String
        let isNew: Bool
        /// The value the row had when the sheet opened; empty for a row added in the sheet.
        let original: String

        init(label: String, value: String, isNew: Bool) {
            self.label = label
            self.value = value
            self.isNew = isNew
            original = isNew ? "" : value
        }
    }

    let id = UUID()
    var phones: [Field]
    var emails: [Field]
    var addresses: [Field]
    var organisation: String
    var note: String

    init(_ details: ContactDetails?) {
        func fields(_ list: [ContactField]?) -> [Field] {
            (list ?? []).map { Field(label: $0.label, value: $0.value, isNew: false) }
        }
        phones = fields(details?.phones)
        emails = fields(details?.emails)
        addresses = fields(details?.addresses)
        organisation = details?.organisation ?? ""
        note = details?.note ?? ""
    }
}

/// The Q6 field editor: phone numbers, email addresses, addresses, organisation and note, the
/// Compose `ContactDetailsEditor`'s set.
private struct ContactDetailsEditorView: View {
    @State var draft: ContactDetailsDraft
    let onSave: (ContactDetailsDraft) async -> ContactDetailModel.SaveOutcome
    @Environment(\.dismiss) private var dismiss
    @State private var saving = false
    @State private var failure: ContactDetailModel.SaveOutcome?

    var body: some View {
        NavigationStack {
            Form {
                Section("Phone numbers") {
                    ForEach($draft.phones) { $field in
                        TextField(field.label.isEmpty ? String(localized: "Phone number") : field.label, text: $field.value)
                            .keyboardType(.phonePad)
                    }
                    Button("Add a phone number") {
                        draft.phones.append(.init(label: "", value: "", isNew: true))
                    }
                }
                Section("Email addresses") {
                    ForEach($draft.emails) { $field in
                        TextField(field.label.isEmpty ? String(localized: "Email address") : field.label, text: $field.value)
                            .keyboardType(.emailAddress)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                    }
                    Button("Add an email address") {
                        draft.emails.append(.init(label: "", value: "", isNew: true))
                    }
                }
                Section("Addresses") {
                    ForEach($draft.addresses) { $field in
                        TextField(field.label.isEmpty ? String(localized: "Address") : field.label, text: $field.value, axis: .vertical)
                    }
                    Button("Add an address") {
                        draft.addresses.append(.init(label: "", value: "", isNew: true))
                    }
                }
                Section {
                    TextField("Organisation", text: $draft.organisation)
                    TextField("Note", text: $draft.note, axis: .vertical)
                } footer: {
                    Text("Clear a field to remove it. Anything else an imported card holds is kept, even though it is not shown here.")
                }
            }
            .navigationTitle("Edit contact info")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") {
                        saving = true
                        Task {
                            let outcome = await onSave(draft)
                            saving = false
                            if outcome == .saved { dismiss() } else { failure = outcome }
                        }
                    }
                    .disabled(saving)
                }
            }
            // The sheet stays open on a failure, so what was typed is still here to save again.
            .alert("That did not work", isPresented: Binding(get: { failure != nil }, set: { if !$0 { failure = nil } })) {
                Button("OK") { failure = nil }
            } message: {
                Text(failure == .changedElsewhere
                    ? "This contact was changed while you were editing. Close this and edit it again."
                    : "The change could not be saved. Try again.")
            }
        }
    }
}
