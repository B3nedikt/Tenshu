import SwiftUI
import TenshuSdk

/// A conversation, as the view it was opened from shows it.
struct MailRoute: Hashable {
    let threadId: String
    let folder: String
    let label: String?
}

/// Where Mail's one navigation stack can go.
enum MailPlace: Hashable {
    /// One folder's or label's conversations. The values name the screen; the mailbox view model
    /// holds the view itself.
    case mailbox(folder: String, label: String?)
    case conversation(MailRoute)
    case settings
}

/// Mail's navigation, as Apple Mail's: **Mailboxes** at the root, a mailbox pushed over it, a
/// conversation over that. Mail opens on the Inbox with Mailboxes one step back, so the screen a
/// user returns to most is the first one. Search is the mailbox's own field, not a tab.
///
/// ⚠ Value-based navigation over an explicit path, **not** `navigationDestination(item:)`: that
/// overload is iOS 17 and this app deploys to 16.
struct MailHome: View {
    @ObservedObject var mailbox: MailboxModel

    @StateObject private var search = SearchModel()
    /// ⚠ Starts on the Inbox, which is the mailbox view model's first view: part of the first
    /// layout, not pushed after it, which iOS 16.0–16.3 could drop.
    @State private var path: [MailPlace] = [.mailbox(folder: MailSurface.shared.inbox, label: nil)]
    @State private var composer: ComposerRequest?

    var body: some View {
        NavigationStack(path: $path) {
            MailboxesScreen(
                mailbox: mailbox,
                open: open,
                onSettings: { path.append(.settings) },
                onCompose: { composer = .new() }
            )
            .navigationDestination(for: MailPlace.self) { place in
                switch place {
                case .mailbox:
                    MailboxScreen(mailbox: mailbox, search: search, path: $path, onCompose: { composer = $0 })
                case .conversation(let route):
                    ConversationScreen(route: route, mailbox: mailbox, onCompose: { composer = $0 })
                case .settings:
                    MailMoreScreen(mailbox: mailbox)
                }
            }
        }
        .sheet(item: $composer) { request in
            ComposeScreen(request: request) { done, messageId in
                mailbox.viewModel.composerClosed(done: done, messageId: messageId)
                if done == .sent { mailbox.viewModel.refresh() }
            }
        }
        .task { await search.observe() }
    }

    /// Shows [folder], or the label [label] when not `nil`, over Mailboxes.
    private func open(_ folder: String, _ label: String?) {
        // ⚠ The search view model is shared by every mailbox screen: a search left standing in
        // the last one would show under the next one's empty field, and keep reading every body.
        search.viewModel.clear()
        if let label {
            mailbox.viewModel.selectLabel(labelId: label)
        } else {
            mailbox.viewModel.selectFolder(folder: folder)
        }
        path = [.mailbox(folder: folder, label: label)]
    }
}

/// Every folder and label with its unread count (Apple Mail's Mailboxes): the system folders with
/// Starred second, as Gmail and Proton order them; the user's folders, then labels, each section
/// ending in a row that makes a new one. Settings is the toolbar's.
struct MailboxesScreen: View {
    @ObservedObject var mailbox: MailboxModel
    let open: (_ folder: String, _ label: String?) -> Void
    let onSettings: () -> Void
    let onCompose: () -> Void

    @State private var creating: NewLabelRequest?

    var body: some View {
        List {
            if let state = mailbox.state {
                // ⚠ The counts are withheld, not zero, while the index is being built (§10.3).
                if !state.mailShown {
                    Text("Counting your mail…").font(.footnote).foregroundStyle(.secondary)
                }
                Section {
                    ForEach(systemFolders(state), id: \.id) { folder in
                        let starred = folder.id == MailSurface.shared.starred
                        MailboxRow(
                            name: MailWords.folder(folder.id),
                            symbol: MailboxRow.symbol(folder.id),
                            unread: Int(folder.unread)
                        ) {
                            starred ? open(state.folder, folder.id) : open(folder.id, nil)
                        }
                    }
                }
                Section("Folders") {
                    ForEach(state.folders.filter { !$0.name.isEmpty }, id: \.id) { folder in
                        MailboxRow(name: folder.name, symbol: "folder", unread: Int(folder.unread), depth: Int(folder.depth)) {
                            open(folder.id, nil)
                        }
                    }
                    Button { creating = NewLabelRequest(kind: MailSurface.shared.kindFolder) } label: {
                        Label("New Folder", systemImage: "folder.badge.plus")
                    }
                }
                Section("Labels") {
                    ForEach(state.labels, id: \.labelId) { label in
                        MailboxRow(name: label.name, symbol: "tag", unread: 0, depth: Int(label.depth), tint: MailboxRow.color(label.color)) {
                            open(state.folder, label.labelId)
                        }
                    }
                    Button { creating = NewLabelRequest(kind: MailSurface.shared.kindLabel) } label: {
                        Label("New Label", systemImage: "tag")
                    }
                }
            } else {
                ProgressView()
            }
        }
        .listStyle(.insetGrouped)
        .navigationTitle("Mailboxes")
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button(action: onSettings) { Image(systemName: "gearshape") }
                    .accessibilityLabel("Settings")
            }
            ToolbarItemGroup(placement: .bottomBar) {
                Spacer()
                Button(action: onCompose) { Image(systemName: "square.and.pencil") }
                    .accessibilityLabel("New message")
            }
        }
        .sheet(item: $creating) { request in
            NewLabelSheet(kind: request.kind) { name in
                mailbox.viewModel.createLabel(kind: request.kind, name: name, color: "", parentId: nil)
            }
        }
    }

    /// The system folders, Inbox first and Starred (a label, shown as one) second.
    private func systemFolders(_ state: MailboxUiState) -> [MailboxFolder] {
        let system = state.folders.filter { $0.name.isEmpty }
        let inbox = system.filter { $0.id == MailSurface.shared.inbox }
        let starred = MailboxFolder(id: MailSurface.shared.starred, unread: 0, name: "", depth: 0)
        return inbox + [starred] + system.filter { $0.id != MailSurface.shared.inbox }
    }
}

/// One row of Mailboxes: its symbol, name and unread count, opening it.
struct MailboxRow: View {
    let name: String
    let symbol: String
    let unread: Int
    var depth: Int = 0
    var tint: Color = .accentColor
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack {
                Label {
                    Text(name).foregroundStyle(.primary)
                } icon: {
                    Image(systemName: symbol).foregroundStyle(tint)
                }
                Spacer()
                if unread > 0 {
                    Text("\(unread)").foregroundStyle(.secondary)
                }
                Image(systemName: "chevron.right")
                    .font(.footnote.weight(.semibold))
                    .foregroundStyle(Color(uiColor: .tertiaryLabel))
            }
            .padding(.leading, CGFloat(max(0, depth)) * 16)
            .contentShape(Rectangle())
        }
        // The name in the label colour and only the symbol tinted, as Apple Mail draws a mailbox.
        .foregroundStyle(.primary)
        .accessibilityLabel(unread > 0 ? "\(name), \(unread) unread" : name)
    }

    /// A system folder's (or Starred's) symbol.
    static func symbol(_ id: String) -> String {
        let surface = MailSurface.shared
        switch id {
        case surface.inbox: return "tray"
        case surface.starred: return "star"
        case surface.drafts: return "doc"
        case surface.sent: return "paperplane"
        case surface.archive: return "archivebox"
        case surface.spam: return "xmark.bin"
        case surface.trash: return "trash"
        default: return "folder"
        }
    }

    /// A label's `#RRGGBB` colour; the accent where it has none.
    static func color(_ hex: String) -> Color {
        guard hex.count == 7, hex.hasPrefix("#"), let value = Int(hex.dropFirst(), radix: 16) else { return .accentColor }
        return Color(red: Double((value >> 16) & 0xFF) / 255, green: Double((value >> 8) & 0xFF) / 255, blue: Double(value & 0xFF) / 255)
    }
}

/// What the new-folder or new-label sheet makes. Identifiable so each opening is its own sheet.
struct NewLabelRequest: Identifiable {
    let kind: String
    var id: String { kind }
}

/// Names a new folder or label of [kind]; colour and place are the editor's on the other platforms.
struct NewLabelSheet: View {
    let kind: String
    let create: (String) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @FocusState private var focused: Bool

    private var isFolder: Bool { kind == MailSurface.shared.kindFolder }
    private var trimmed: String { name.trimmingCharacters(in: .whitespaces) }

    var body: some View {
        NavigationStack {
            Form {
                TextField(isFolder ? "Folder name" : "Label name", text: $name)
                    .focused($focused)
                    .submitLabel(.done)
                    .onSubmit(save)
            }
            .navigationTitle(isFolder ? "New Folder" : "New Label")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Create", action: save).disabled(trimmed.isEmpty)
                }
            }
            .onAppear { focused = true }
        }
        .presentationDetents([.medium])
    }

    private func save() {
        guard !trimmed.isEmpty else { return }
        create(trimmed)
        dismiss()
    }
}

/// One mailbox's conversations, pushed over Mailboxes. Its search field is the system's
/// (`.searchable`): on iOS 26 it sits in the bottom toolbar beside the compose button, as in Apple
/// Mail. While it is in use, the list gives way to the recent searches, then to the results.
struct MailboxScreen: View {
    @ObservedObject var mailbox: MailboxModel
    @ObservedObject var search: SearchModel
    @Binding var path: [MailPlace]
    let onCompose: (ComposerRequest) -> Void

    @State private var query = ""
    @State private var confirmMarkAll = false

    var body: some View {
        MailboxBody(mailbox: mailbox, search: search, query: $query, open: open, onCompose: onCompose)
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.large)
            .modifier(MailboxSubtitle(text: subtitle))
            .searchable(text: $query, prompt: "Search")
            .autocorrectionDisabled()
            .onSubmit(of: .search) { search.viewModel.onSearch() }
            .onChange(of: query) { value in search.viewModel.onQueryChanged(query: value) }
            .toolbar { toolbar }
            .modifier(MailboxBottomBar(compose: { onCompose(.new()) }))
            .refreshable { mailbox.viewModel.refresh() }
            .confirmationDialog(markAllTitle, isPresented: $confirmMarkAll, titleVisibility: .visible) {
                Button("Mark as read") { mailbox.viewModel.markAllRead() }
            } message: {
                Text(markAllMessage)
            }
    }

    @ToolbarContentBuilder private var toolbar: some ToolbarContent {
        ToolbarItemGroup(placement: .navigationBarTrailing) {
            if mailbox.state?.syncing == true {
                ProgressView()
            }
            Menu {
                Button { confirmMarkAll = true } label: {
                    Label("Mark All as Read", systemImage: "envelope.open")
                }
                .disabled((mailbox.state?.unreadInView ?? 0) == 0)
                Button { mailbox.viewModel.refresh() } label: {
                    Label("Check for Mail", systemImage: "arrow.clockwise")
                }
            } label: {
                Image(systemName: "ellipsis.circle")
            }
            .accessibilityLabel("More")
        }
    }

    private var title: String {
        guard let state = mailbox.state else { return "Mail" }
        return MailWords.folder(state.label ?? state.folder, userFolders: state.userFolders, labels: state.labels)
    }

    /// Apple Mail's line under the title: how many are unread here, when any are.
    private var subtitle: String? {
        guard let unread = mailbox.state?.unreadInView, unread > 0 else { return nil }
        return String(localized: "\(Int(unread)) Unread")
    }

    private var markAllTitle: String { "Mark all as read?" }

    private var markAllMessage: String {
        let count = Int(mailbox.state?.unreadInView ?? 0)
        return count == 1
            ? String(localized: "The one unread message here will be marked read. That it was unread cannot be brought back.")
            : String(localized: "All \(count) unread messages here will be marked read. Which of them were unread cannot be brought back.")
    }

    private func open(_ place: MailPlace) { path.append(place) }
}

/// The mailbox's bottom toolbar. On iOS 26 it is Apple Mail's: the search field, then compose.
/// Earlier systems keep the field under the title and compose alone at the bottom.
private struct MailboxBottomBar: ViewModifier {
    let compose: () -> Void

    func body(content: Content) -> some View {
        if #available(iOS 26.0, *) {
            content.toolbar {
                DefaultToolbarItem(kind: .search, placement: .bottomBar)
                ToolbarSpacer(.fixed, placement: .bottomBar)
                ToolbarItem(placement: .bottomBar) { composeButton }
            }
        } else {
            content.toolbar {
                ToolbarItemGroup(placement: .bottomBar) {
                    Spacer()
                    composeButton
                }
            }
        }
    }

    private var composeButton: some View {
        Button(action: compose) { Image(systemName: "square.and.pencil") }
            .accessibilityLabel("New message")
    }
}

/// The line under a mailbox's title. ⚠ `navigationSubtitle` is iOS 26; earlier systems show none.
private struct MailboxSubtitle: ViewModifier {
    let text: String?

    func body(content: Content) -> some View {
        if #available(iOS 26.0, *) {
            content.navigationSubtitle(text ?? "")
        } else {
            content
        }
    }
}

/// The mailbox's rows, or, while its search field is in use, the search. ⚠ A child of the
/// `.searchable` view: `isSearching` is read only below the modifier that sets it.
private struct MailboxBody: View {
    @ObservedObject var mailbox: MailboxModel
    @ObservedObject var search: SearchModel
    @Binding var query: String
    let open: (MailPlace) -> Void
    let onCompose: (ComposerRequest) -> Void

    @Environment(\.isSearching) private var isSearching

    var body: some View {
        Group {
            // ⚠ A typed search also shows while `isSearching` is false: reading a result may end
            // the field's editing, and the results must be there on the way back.
            if isSearching || !query.isEmpty {
                MailSearchContent(
                    search: search,
                    userFolders: mailbox.state?.userFolders ?? [],
                    runAgain: { recent in
                        search.viewModel.searchAgain(query: recent)
                        query = recent
                    },
                    open: openResult
                )
            } else {
                rows
            }
        }
        .onChange(of: isSearching) { searching in
            // Cancel ends the search: the field, the chips and the results go together.
            if !searching && query.isEmpty { search.viewModel.clear() }
        }
    }

    @ViewBuilder private var rows: some View {
        if let state = mailbox.state {
            List {
                MailStatusLines(mailbox: mailbox, state: state)
                // ⚠⚠ First: until the index is built, rows or no rows are only what the build has
                // reached, never the folder (`mail-mailbox-thread-index.md` §10.3).
                if mailbox.listStatus == "PREPARING" {
                    VStack(alignment: .leading, spacing: 6) {
                        HStack(spacing: 8) {
                            ProgressView()
                            Text("Getting your mail ready…").font(.headline)
                        }
                        Text("Your mail is being sorted into conversations. This happens once, and it will appear here when it is done.")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 8)
                } else if mailbox.listStatus == "NOT_READY" {
                    VStack(alignment: .leading, spacing: 6) {
                        Text("Your mail is not ready yet").font(.headline)
                        Text("Sorting your mail stopped before it finished. It tries again shortly.")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 8)
                    Button("Show mail so far") { mailbox.viewModel.showMailSoFar() }
                } else if mailbox.rows.isEmpty {
                    switch mailbox.listStatus {
                    case "FAILED":
                        Text("This folder could not be read.")
                            .foregroundStyle(.secondary)
                        Button("Try again") { mailbox.list.retry() }
                    case "EMPTY":
                        Text("Nothing here")
                            .foregroundStyle(.secondary)
                    default:
                        Text("Loading…")
                            .foregroundStyle(.secondary)
                    }
                } else {
                    if state.mailIncomplete {
                        Label("Some mail may be missing here until it has all been sorted.", systemImage: "hourglass")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                    // ⚠ `touch(index:)` as each row appears is what loads the next page.
                    ForEach(Array(mailbox.rows.enumerated()), id: \.element.key) { index, row in
                        Button { openRow(row, in: state) } label: {
                            MailConversationRow(row: row, showsFolders: state.label != nil)
                        }
                        .buttonStyle(.plain)
                        .onAppear { mailbox.list.touch(index: Int32(index)) }
                        .swipeActions(edge: .trailing, allowsFullSwipe: true) { trailingActions(row, in: state) }
                        .swipeActions(edge: .leading) {
                            Button { mailbox.viewModel.setRead(threadId: row.threadId, read: row.unread) } label: {
                                Label(row.unread ? "Read" : "Unread", systemImage: row.unread ? "envelope.open" : "envelope.badge")
                            }
                            .tint(.blue)
                            Button { mailbox.viewModel.toggleStar(key: row.key, threadId: row.threadId) } label: {
                                Label(row.starred ? "Unstar" : "Star", systemImage: row.starred ? "star.slash" : "star")
                            }
                            .tint(.yellow)
                        }
                    }
                }
            }
            .listStyle(.plain)
        } else {
            ProgressView()
        }
    }

    @ViewBuilder private func trailingActions(_ row: MailConversation, in state: MailboxUiState) -> some View {
        let surface = MailSurface.shared
        if state.label == nil && state.folder == surface.trash {
            // ⚠ No full-swipe here: deleting for good asks first, on the conversation's screen.
            EmptyView()
        } else {
            Button(role: .destructive) { mailbox.viewModel.trash(threadId: row.threadId) } label: {
                Label("Trash", systemImage: "trash")
            }
            if state.label != nil || state.folder != surface.archive {
                Button { mailbox.viewModel.archive(threadId: row.threadId) } label: {
                    Label("Archive", systemImage: "archivebox")
                }
                .tint(.indigo)
            }
        }
    }

    /// A row in Drafts is one draft, and opens it in the composer; any other row opens its thread.
    private func openRow(_ row: MailConversation, in state: MailboxUiState) {
        if state.label == nil && state.folder == MailSurface.shared.drafts {
            onCompose(.draft(row.latest.messageId))
        } else {
            open(.conversation(MailRoute(threadId: row.threadId, folder: state.folder, label: state.label)))
        }
    }

    /// A draft opens in the composer, as it does from Drafts; anything else opens its thread. The
    /// search that found it is remembered either way.
    private func openResult(_ result: MailSearchResult) {
        search.viewModel.onResultOpened()
        if result.folder == MailSurface.shared.drafts && result.conversation.latest.draft {
            onCompose(.draft(result.conversation.latest.messageId))
        } else {
            open(.conversation(MailRoute(threadId: result.conversation.threadId, folder: result.folder, label: nil)))
        }
    }
}

/// The problem, sync and import lines above the rows: each says what happened and can be put away.
struct MailStatusLines: View {
    @ObservedObject var mailbox: MailboxModel
    let state: MailboxUiState

    var body: some View {
        if let problem = state.problem {
            line(MailWords.problem(problem), symbol: "exclamationmark.triangle", tint: .red) {
                mailbox.viewModel.dismissProblem()
            }
        }
        if let summary = state.lastSync {
            line(MailWords.sync(summary), symbol: "arrow.triangle.2.circlepath", tint: .secondary) {
                mailbox.viewModel.dismissSync()
            }
        }
        if let importing = state.importing {
            Label(String(localized: "Importing… \(Int(importing.imported))"), systemImage: "tray.and.arrow.down")
                .font(.footnote)
        }
    }

    private func line(_ text: String, symbol: String, tint: Color, dismiss: @escaping () -> Void) -> some View {
        HStack(alignment: .top) {
            Image(systemName: symbol).foregroundStyle(tint)
            Text(text).font(.footnote)
            Spacer()
            Button(action: dismiss) { Image(systemName: "xmark") }
                .buttonStyle(.borderless)
                .accessibilityLabel("Dismiss")
        }
    }
}

/// One conversation in a list: who, subject, the start of the newest message, when.
struct MailConversationRow: View {
    let row: MailConversation
    /// A label view shows where the row's messages live.
    var showsFolders: Bool = false

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            // The sender's initial: the list layout Gmail and Proton share (§9, *The phone apps' layout*).
            Text(String(names.prefix(1)).uppercased())
                .font(.headline)
                .frame(width: 36, height: 36)
                .background(Circle().fill(Color.accentColor.opacity(0.2)))
                .accessibilityHidden(true)
            text
        }
        .padding(.vertical, 2)
        .contentShape(Rectangle())
    }

    private var text: some View {
        VStack(alignment: .leading, spacing: 2) {
            HStack(alignment: .firstTextBaseline) {
                Text(names)
                    .fontWeight(row.unread ? .semibold : .regular)
                    .lineLimit(1)
                if row.count > 1 {
                    Text("\(Int(row.count))").font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                if row.starred { Image(systemName: "star.fill").foregroundStyle(.yellow).font(.caption) }
                if row.hasAttachments { Image(systemName: "paperclip").font(.caption).foregroundStyle(.secondary) }
                Text(MailWords.time(row.latest.atEpochMs)).font(.caption).foregroundStyle(.secondary)
            }
            Text(MailWords.subject(row.latest.subject))
                .fontWeight(row.unread ? .semibold : .regular)
                .lineLimit(1)
            Text(row.latest.preview)
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .lineLimit(2)
            if showsFolders && !row.folders.isEmpty {
                Text(row.folders.map { MailWords.folder($0) }.joined(separator: ", "))
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
        }
    }

    private var names: String {
        if row.latest.draft { return String(localized: "Draft") }
        let shown = MailWords.people(row.participants)
        return shown.isEmpty ? (row.latest.sender.map(MailWords.person) ?? "") : shown
    }
}
