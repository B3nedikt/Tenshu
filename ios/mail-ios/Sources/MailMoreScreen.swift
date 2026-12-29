import SwiftUI
import TenshuSdk
import UniformTypeIdentifiers

/// Settings, pushed from Mailboxes: import, the user's own addresses, the addresses that receive internet mail, and the notices.
/// Each is the mailbox view model's, so the mailbox sees what this screen did.
struct MailMoreScreen: View {
    @ObservedObject var mailbox: MailboxModel

    @State private var importing = false
    @State private var importUnreadable = false
    @State private var newOwnAddress = ""
    @State private var newReceivingAddress = ""
    @State private var releasing: String?

    var body: some View {
        Form {
            importSection
            ownAddressesSection
            receivingSection
            Section {
                PrivacyPolicyLink()
                OpenSourceLicencesLink()
            }
        }
        .navigationTitle("Settings")
        // ⚠ Any file: an mbox has no type of its own, and a `.eml` from Files often arrives as
        // plain data. The importer reads the content to decide (`MailImporter`), not the name.
        .fileImporter(isPresented: $importing, allowedContentTypes: [.item], allowsMultipleSelection: false) { result in
            switch result {
            case .success(let urls):
                guard let url = urls.first else { return }
                importUnreadable = !mailbox.importFile(url)
            case .failure(let error):
                importUnreadable = !error.isUserCancelled
            }
        }
        .alert("Is this your address?", isPresented: questionShown) {
            Button("Yes, it's mine") { mailbox.viewModel.answerImportQuestion(mine: true) }
            Button("No") { mailbox.viewModel.answerImportQuestion(mine: false) }
            Button("Cancel", role: .cancel) { mailbox.viewModel.cancelImport() }
        } message: {
            Text("Most mail in this file was delivered to \(mailbox.state?.importQuestion ?? ""). If it is yours, mail you sent from it is filed as yours, in Sent.")
        }
        .confirmationDialog("Stop receiving mail?", isPresented: Binding(get: { releasing != nil }, set: { if !$0 { releasing = nil } }), titleVisibility: .visible) {
            Button("Remove", role: .destructive) {
                if let address = releasing { mailbox.viewModel.releaseAddress(address: address) }
                releasing = nil
            }
        } message: {
            Text("Give up \(releasing ?? "")? New mail to it will be refused from then on. You can take it back for 30 days. After that nobody can register it again, not even you.")
        }
    }

    private var questionShown: Binding<Bool> {
        Binding(get: { mailbox.state?.importQuestion != nil }, set: { _ in })
    }

    // MARK: import

    @ViewBuilder private var importSection: some View {
        let state = mailbox.state
        Section {
            Button("Import mail…") {
                importUnreadable = false
                mailbox.viewModel.dismissImport()
                importing = true
            }
            .disabled(state?.importing != nil || state?.importQuestion != nil)
            if let progress = state?.importing {
                Label(String(localized: "Importing… \(Int(progress.imported))"), systemImage: "tray.and.arrow.down")
            }
            if let done = state?.lastImport {
                Text(MailWords.imported(done)).font(.footnote)
            }
            if let note = state?.importNote {
                Text(MailWords.importNote(note)).font(.footnote).foregroundStyle(.orange)
            }
            if importUnreadable {
                Text("Could not read that file.").font(.footnote).foregroundStyle(.red)
            }
        } footer: {
            Text("An mbox file or one .eml message. The file is read on this device.")
        }
    }

    // MARK: own addresses

    @ViewBuilder private var ownAddressesSection: some View {
        let state = mailbox.state
        Section {
            ForEach(Array(state?.ownAddresses ?? []).sorted(), id: \.self) { address in
                HStack {
                    Text(address)
                    Spacer()
                    Button { mailbox.viewModel.setOwnAddress(address: address, own: false) } label: {
                        Image(systemName: "minus.circle")
                    }
                    .buttonStyle(.borderless)
                    .accessibilityLabel("Remove \(address)")
                }
            }
            HStack {
                TextField("name@example.com", text: $newOwnAddress)
                    .textInputAutocapitalization(.never)
                    .keyboardType(.emailAddress)
                    .autocorrectionDisabled()
                Button("Add") {
                    let address = newOwnAddress.trimmingCharacters(in: .whitespaces)
                    guard !address.isEmpty else { return }
                    mailbox.viewModel.setOwnAddress(address: address, own: true)
                    newOwnAddress = ""
                }
                .disabled(newOwnAddress.trimmingCharacters(in: .whitespaces).isEmpty)
            }
            if state?.ownAddressRefused == true {
                Text("The address could not be saved.").font(.footnote).foregroundStyle(.red)
            }
        } header: {
            Text("Your addresses")
        } footer: {
            Text("Mail you import from these addresses is filed as yours, in Sent. Anyone can write an address as the sender, so this never makes a message more trusted.")
        }
    }

    // MARK: receiving

    @ViewBuilder private var receivingSection: some View {
        let state = mailbox.state
        Section {
            let addresses = Array(state?.receivingAddresses ?? []).sorted()
            if addresses.isEmpty {
                Text("No address yet.").foregroundStyle(.secondary)
            }
            ForEach(addresses, id: \.self) { address in
                HStack {
                    Text(address)
                    Spacer()
                    Button("Remove") { releasing = address }
                        .buttonStyle(.borderless)
                        .disabled(state?.registering == true)
                }
            }
            HStack {
                TextField("name@example.com", text: $newReceivingAddress)
                    .textInputAutocapitalization(.never)
                    .keyboardType(.emailAddress)
                    .autocorrectionDisabled()
                if state?.registering == true {
                    ProgressView()
                } else {
                    Button("Register") {
                        let address = newReceivingAddress.trimmingCharacters(in: .whitespaces)
                        guard !address.isEmpty else { return }
                        mailbox.viewModel.registerAddress(address: address)
                    }
                    .disabled(newReceivingAddress.trimmingCharacters(in: .whitespaces).isEmpty)
                }
            }
            if let outcome = state?.registration {
                Text(MailWords.registration(outcome, heldAddress: state?.heldAddress)).font(.footnote)
            }
        } header: {
            Text("Receive internet mail")
        } footer: {
            Text("Mail sent to these addresses from anywhere on the internet arrives in your Inbox, or in Spam when it looks like spam. It is encrypted for you before it is stored, and only your devices can open it.")
        }
        .onChange(of: state?.registration) { outcome in
            if outcome == .registered { newReceivingAddress = "" }
        }
    }
}
