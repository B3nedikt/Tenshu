import ImageIO
import SwiftUI
import TenshuSdk

// The folder's Share screen (full-parity UI, step B — sharing cluster), bound to the real
// `ManageAccessViewModel`. Presented for a folder: the access list (you + cross-user members) + invites,
// with revoke / remove / grant actions, plus *Invite someone* (link/QR). Both adds go through the view
// model, which shares the folder first when it isn't yet (drive-manage-access-ux.md §11). The
// SAS-confirm + completion-prompt sub-flows are a deferred follow-up.
struct ManageAccessView: View {
    let folderPath: String
    let folderName: String

    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    /// Read once: whether Control is installed decides the storage alert's words and button.
    private let controlInstalled = RealmStorageSurface.shared.canOpenControl()
    private var storageGateIsFull: Bool { model.state.storageGateBlock is StorageGateDecisionFull }
    @StateObject private var model: ManageAccessModel

    init(folderPath: String, folderName: String) {
        self.folderPath = folderPath
        self.folderName = folderName
        _model = StateObject(wrappedValue: ManageAccessModel(folderPath: folderPath))
    }

    var body: some View {
        NavigationStack {
            List {
                if model.state.sharing {
                    Section {
                        HStack(spacing: 12) {
                            ProgressView()
                            Text("Sharing this folder…").foregroundStyle(.secondary)
                        }
                    }
                }

                if let stop = model.state.stopped {
                    Section {
                        let until = DriveShareSurface.shared.stoppedUntilLabel(stop: stop)
                        if until.isEmpty {
                            Text("Sharing stopped. You can undo this for a few days.")
                        } else {
                            Text("Sharing stopped. You can undo until \(until).")
                        }
                        if stop.undoPending {
                            Text("Undo is waiting for a connection.").font(.caption).foregroundStyle(.secondary)
                        } else {
                            Text("After an undo, the folder is shared with nobody. Invite people again to give them access.")
                                .font(.caption).foregroundStyle(.secondary)
                            Button("Undo") { model.undoStop() }
                                .disabled(!stop.canUndo || model.state.stopInProgress)
                                .accessibilityIdentifier("manage-undo-stop")
                        }
                    }
                }

                // T-SR-05 (shared-realm-lifecycle.md §3.5): the folder stays live, so consent covers what it shares later.
                Section {
                    Text("Files you add to this folder later are shared too. Changes and deletes reach everyone with access.")
                        .font(.caption).foregroundStyle(.secondary)
                    if model.state.holdsBackups {
                        Text("This folder holds your camera backup. Photos backed up later are shared too.")
                            .font(.caption).foregroundStyle(.red)
                    }
                }

                Section("People with access") {
                    // The one person with no card of their own: the symbol, at the avatars' size so the names line up.
                    HStack(spacing: 12) {
                        Image(systemName: "person.crop.circle.fill")
                            .resizable()
                            .foregroundStyle(.tint)
                            .frame(width: PersonAvatarView.rowSize, height: PersonAvatarView.rowSize)
                        Text("You")
                    }
                    .badge("Owner")
                    ForEach(model.state.members, id: \.memberId) { member in
                        memberLabel(member)
                            .swipeActions {
                                // Not `role: .destructive`: that animates the row away before the
                                // confirmation has been answered.
                                Button("Remove") { model.requestRemoval(member.memberId) }
                                    .tint(.red)
                            }
                    }
                }

                if !model.state.invites.isEmpty {
                    Section("Invites") {
                        ForEach(model.state.invites, id: \.inviteId) { invite in
                            VStack(alignment: .leading, spacing: 2) {
                                Text(invite.claimedName.isEmpty ? "Pending invite" : "\u{201C}\(invite.claimedName)\u{201D}")
                                Text(statusLabel(invite.status)).font(.caption).foregroundStyle(.secondary)
                            }
                            .swipeActions {
                                if invite.status == "PENDING" {
                                    Button("Revoke", role: .destructive) { model.revoke(invite.inviteId) }
                                }
                            }
                        }
                    }
                }

                if model.state.stopped == nil {
                Section {
                    Button {
                        model.showGrantPicker()
                    } label: {
                        Label("Grant access to a contact", systemImage: "person.badge.plus")
                    }
                    Button {
                        model.inviteSomeone()
                    } label: {
                        Label("Invite someone new", systemImage: "qrcode")
                    }
                    .accessibilityIdentifier("manage-invite-someone")
                } footer: {
                    Text("Grant access to someone you've already connected with, or invite someone new with a link or QR code.")
                }
                }

                // §6.2: one action ends the share for everyone.
                if model.state.backsSharedRealm && model.state.stopped == nil {
                    Section {
                        Button("Stop sharing", role: .destructive) { model.requestStop() }
                            .disabled(model.state.stopInProgress)
                            .accessibilityIdentifier("manage-stop-sharing")
                    }
                }

                if let error = DriveShareSurface.shared.stopErrorLabel(state: model.state) {
                    Section { Text("Couldn't stop sharing: \(error)").font(.caption).foregroundStyle(.red) }
                }
                // SL-8's D1: a failed share in the catalogue's words (an upload still running says so).
                if let error = DriveShareSurface.shared.shareErrorLabel(state: model.state) {
                    Section { Text(error).font(.caption).foregroundStyle(.red) }
                }
            }
            .disabled(model.state.sharing)
            .navigationTitle(folderName.isEmpty ? "Share" : "Share \(folderName)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } }
            }
            .task { await model.observe() }
            .task { await model.watchWhileShown() }
            .sheet(isPresented: Binding(
                get: { model.state.showGrantPicker },
                set: { if !$0 { model.dismissGrantPicker() } }
            )) {
                GrantPickerSheet(
                    contacts: model.state.grantableContacts,
                    avatar: { model.avatars[$0] }
                ) { personId in
                    model.grant(personId)
                }
            }
            .sheet(isPresented: Binding(
                get: { model.state.showInviteSheet },
                set: { if !$0 { model.dismissInviteSheet() } }
            )) {
                InviteSomeoneSheet(folderName: folderName)
            }
            // Sharing creates synced content, so the first add is storage-gated
            // (storage-capacity-gating.md §2) — the view model raises it, this renders it.
            .alert(
                removalTitle,
                // The buttons below clear the state; a setter here could clear it before the
                // Remove button's action reads it.
                isPresented: Binding(get: { model.state.pendingRemoval != nil }, set: { _ in })
            ) {
                Button("Remove", role: .destructive) { model.confirmRemoval() }
                Button("Cancel", role: .cancel) { model.dismissRemoval() }
            } message: {
                if model.state.pendingRemoval?.hasAccepted == false {
                    Text("As far as this device knows, they haven't joined yet. Their invitation stops working. If they already joined, Tenshu removes its copy when their app next connects, but they may have kept files they saved.")
                } else {
                    Text("They won't be able to get anything more from this folder. Tenshu removes its copy when their app next connects, but they may have kept files they saved.")
                }
            }
            .alert(
                folderName.isEmpty ? Text("Stop sharing this folder?") : Text("Stop sharing \(folderName)?"),
                isPresented: Binding(get: { model.state.confirmStopSharing }, set: { _ in })
            ) {
                Button("Stop sharing", role: .destructive) { model.confirmStop() }
                Button("Cancel", role: .cancel) { model.dismissStop() }
            } message: {
                if model.state.peopleWithAccess == 1 {
                    Text("One person loses access now. Tenshu removes its copy from their devices when their apps next connect, but they may have kept files they saved. Your own files stay as they are. You can undo this for 7 days.")
                } else if model.state.peopleWithAccess > 1 {
                    Text("\(model.state.peopleWithAccess) people lose access now. Tenshu removes its copy from their devices when their apps next connect, but they may have kept files they saved. Your own files stay as they are. You can undo this for 7 days.")
                } else {
                    Text("Nobody has access yet. Your own files stay as they are. You can undo this for 7 days.")
                }
            }
            // ⚠ Worded by whether Control is on this phone, as the Share Link sheet is: on a phone set up
            // without Tenshu Control there is no plan, and "set up storage in Control" names an app the
            // user does not have (`ios-standalone-first-launch.md`, guideline 4.2.3(i)).
            .alert(
                storageGateIsFull ? "Storage full" : "Sharing needs sync",
                isPresented: Binding(
                    get: { model.state.storageGateBlock != nil },
                    set: { if !$0 { model.dismissStorageGate() } }
                )
            ) {
                if controlInstalled {
                    Button("Open Tenshu Control") {
                        model.dismissStorageGate()
                        RealmStorageSurface.shared.openControlServices()
                    }
                    Button("Not Now", role: .cancel) { model.dismissStorageGate() }
                } else if let store = ControlAppStore.url {
                    Button("Get Tenshu Control") {
                        model.dismissStorageGate()
                        openURL(store)
                    }
                    Button("Not Now", role: .cancel) { model.dismissStorageGate() }
                } else {
                    Button("OK", role: .cancel) { model.dismissStorageGate() }
                }
            } message: {
                if storageGateIsFull {
                    Text("Your Tenshu storage is full, so this folder can't be shared. Free up space or get more storage in Tenshu Control.")
                } else if controlInstalled {
                    Text("Sharing a folder needs sync, because the people you share with get its files from an encrypted copy kept on Tenshu's server. Open Tenshu Control and set up storage, then share from here.")
                } else {
                    Text("Sharing a folder needs sync, because the people you share with get its files from an encrypted copy kept on Tenshu's server. Sync comes with Tenshu Control, a free app. Everything else in Drive works without it.")
                }
            }
        }
    }

    // The shared UI's order: the member's own name, then your name for that contact, then the fallback. The picture is
    // the photo on your own card for them, else their initials (drive-manage-access-ux.md §10.4).
    private func memberLabel(_ member: MemberModel) -> some View {
        let name = member.displayName.isEmpty
            ? (model.state.contactNames[member.contactFingerprint] ?? "")
            : member.displayName
        let personId = DriveShareSurface.shared.personIdForKey(state: model.state, fingerprint: member.contactFingerprint)
        return HStack(spacing: 12) {
            PersonAvatarView(name: name, image: personId.flatMap { model.avatars[$0] })
            Text(name.isEmpty ? "New contact" : name)
        }
    }

    private var removalTitle: Text {
        let name = model.state.pendingRemoval?.name ?? ""
        return name.isEmpty ? Text("Remove this person?") : Text("Remove \(name)?")
    }

    private func statusLabel(_ status: String) -> String {
        switch status {
        case "PENDING": return "Invited, link not yet redeemed"
        case "REDEEMED": return "Awaiting your confirmation"
        case "COMPLETED": return "Connected"
        case "COMPROMISED": return "Needs attention"
        default: return status.capitalized
        }
    }
}

// The grant-to-contact picker (GR-4): pick a connected, grantable contact to add to the realm.
struct GrantPickerSheet: View {
    let contacts: [ContactModel]
    /// The decoded photo on the user's own card for a `personId`, when it has one.
    var avatar: (String) -> UIImage? = { _ in nil }
    var onGrant: (String) -> Void

    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                if contacts.isEmpty {
                    Text("No connected contacts to grant yet.").foregroundStyle(.secondary)
                } else {
                    ForEach(contacts, id: \.personId) { contact in
                        Button {
                            onGrant(contact.personId)
                            dismiss()
                        } label: {
                            HStack(spacing: 12) {
                                PersonAvatarView(name: contact.displayName, image: avatar(contact.personId))
                                Text(contact.displayName)
                            }
                        }
                    }
                }
            }
            .navigationTitle("Grant Access")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
            }
        }
    }
}

/// A person the way the system share sheets draw people: the photo on the user's own Contacts card when it has one
/// that decodes, else a monogram of their initials (drive-manage-access-ux.md §10.4). Contacts' `ContactAvatarView` is
/// the same picture; the initials come from the shared Kotlin rule, so a person reads the same in both apps.
///
/// ⚠ The photo is only ever read from this device's own Contacts cards; nobody's picture comes from the person.
struct PersonAvatarView: View {
    /// The avatar size in a Share screen row.
    static let rowSize: CGFloat = 32

    let name: String
    /// Already decoded and downsampled ([ManageAccessModel.avatars]): a `body` never decodes.
    let image: UIImage?
    var size: CGFloat = PersonAvatarView.rowSize

    var body: some View {
        if let image {
            Image(uiImage: image)
                .resizable()
                .scaledToFill()
                .frame(width: size, height: size)
                .clipShape(Circle())
                .accessibilityHidden(true)
        } else {
            ZStack {
                Circle().fill(Color.secondary.opacity(0.18))
                Text(DriveShareSurface.shared.initials(name: name))
                    .font(.system(size: size * 0.38, weight: .medium))
            }
            .frame(width: size, height: size)
            // The row already reads the name; the initials would only stutter it.
            .accessibilityHidden(true)
        }
    }
}

@MainActor
final class ManageAccessModel: ObservableObject {
    @Published var state: ManageAccessUiState
    /// The people's photos by `personId`, decoded and downsampled off the main thread, rebuilt only when the view
    /// model's `contactPhotosVersion` moves: a `state` republish (every recheck) never decodes anything.
    @Published private(set) var avatars: [String: UIImage] = [:]
    private var avatarsVersion: Int32 = -1

    private let vm: ManageAccessViewModel

    init(folderPath: String) {
        let vm = DriveShareSurface.shared.manageAccess(folderPath: folderPath)
        self.vm = vm
        self.state = vm.uiState.value
    }

    // SwiftUI has no `ViewModelStore`, so nothing else ends this screen's relay polling.
    deinit {
        vm.stopWatchingForAcceptance()
    }

    func observe() async {
        for await s in vm.uiState {
            state = s
            if s.contactPhotosVersion != avatarsVersion { rebuildAvatars(from: s) }
        }
    }

    private func rebuildAvatars(from s: ManageAccessUiState) {
        let version = s.contactPhotosVersion
        avatarsVersion = version
        let photos = DriveShareSurface.shared.photoData(state: s)
        // The circle is 32 pt; three times that covers every iPhone screen scale.
        let maxPixel = Int(PersonAvatarView.rowSize * 3)
        DispatchQueue.global(qos: .userInitiated).async {
            var images: [String: UIImage] = [:]
            for (personId, data) in photos {
                if let image = Self.thumbnail(data as CFData, maxPixel: maxPixel) { images[personId] = image }
            }
            DispatchQueue.main.async { [weak self] in
                // A newer change may have started its own rebuild meanwhile; only the latest one lands.
                guard let self, self.avatarsVersion == version else { return }
                self.avatars = images
            }
        }
    }

    /// A downsampled, orientation-applied image, or `nil` for bytes ImageIO cannot read (the row shows the monogram).
    /// Never the full-resolution decode `UIImage(data:)` would do for a 32 pt circle.
    nonisolated private static func thumbnail(_ data: CFData, maxPixel: Int) -> UIImage? {
        guard let source = CGImageSourceCreateWithData(data, nil) else { return nil }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: maxPixel,
        ]
        guard let cgImage = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else { return nil }
        return UIImage(cgImage: cgImage)
    }

    // SL-8's D5: re-reads the roster, the stop and the contacts while the screen is shown.
    func watchWhileShown() async {
        try? await vm.watchWhileShown()
    }

    func revoke(_ inviteId: String) { vm.onRevokeInviteClicked(inviteId: inviteId) }
    func requestRemoval(_ memberId: String) { vm.onRemoveMemberRequested(memberId: memberId) }
    func confirmRemoval() { vm.onRemoveMemberConfirmed() }
    func dismissRemoval() { vm.onRemoveMemberDismissed() }
    func showGrantPicker() { vm.onGrantAccessClicked() }
    func dismissGrantPicker() { vm.onGrantPickerDismissed() }
    func grant(_ personId: String) { vm.onGrantToContact(personId: personId) }
    func inviteSomeone() { vm.onInviteSomeoneClicked() }
    func dismissInviteSheet() { vm.onInviteSheetDismissed() }
    func dismissStorageGate() { vm.onStorageGateDismissed() }
    func requestStop() { vm.onStopSharingRequested() }
    func confirmStop() { vm.onStopSharingConfirmed() }
    func dismissStop() { vm.onStopSharingDismissed() }
    func undoStop() { vm.onUndoStopSharingClicked() }
}
