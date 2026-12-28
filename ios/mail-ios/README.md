# mail-ios

The SwiftUI shell for Tenshu **Mail** on iOS (`docs/proposals/mail-private-email-service.md`
§3.9, *The iOS app*).

Native SwiftUI over the shared, Compose-free `:mail-shared-logic` view models, reached through the
`MailSurface` seam on Mail's own `TenshuSdk` framework, `:tenshu-sdk-ios-mail`
(`docs/proposals/ios-per-app-frameworks.md` P4,
`docs/proposals/ios-proxy-architecture.md` §9.3 — *share view models + repos, native UI*). The
twin of `calendar-ios` / `contacts-ios`; no iOS app hosts Compose.

⚠⚠ **A development build only.** No released client may write mail rows until every released
client carries the mail schema, so Mail is not in `scripts/ios-archive.sh` and has no store
listing. Build it with `scripts/ios-smoke.sh --build mail` (or `--build-only mail`).

## Route 1

Mail is **born on route 1**: `MailLocalRuntime` runs the production proxy graph in this process
over the shared App-Group replica Control writes, adopting Control's device identity and realm
keys from the shared Keychain. Without provisioning it shows the shared *Set Up Tenshu Control*
screen; a provisioned app that loses Control shows the shared banner.

## What is here

- `MailIosApp.swift` — `@main`, the route-1 gate, the banner, and the one navigation stack. No tab
  bar, as in Apple Mail. The mailbox's view model is owned above the stack: import and addresses
  (Settings) are its too.
- `MailboxScreen.swift` — Apple Mail's navigation: *Mailboxes* at the root (the system folders
  with Starred second, then folders and labels, each ending in a *New* row; Settings in its
  toolbar), the Inbox pushed over it at launch, a conversation over that. A mailbox has a large
  title with its unread count beneath (iOS 26), swipe actions, *Mark All as Read* in its `…`
  menu, pull to check for mail, compose in the bottom toolbar, and the system search field
  (`.searchable`, in the bottom toolbar on iOS 26).
- `ConversationScreen.swift` — a pushed conversation: bodies drawn from `MailSurface.reading`
  blocks, the actions the view allows, *Save* for an attachment (the Files picker), and links
  that ask before they open. ⚠ Nothing on it loads anything from the network: images are
  placeholders.
- `ComposeScreen.swift` — the composer sheet: contacts as recipients, *Attach* (the document
  picker), *Send*, *Close* (saves), *Discard*.
- `MailSearchScreen.swift` — what a mailbox shows while its search field is in use: this
  device's recent searches (`NSUserDefaults`, never synced), then filter chips and the matches
  from all mail.
- `MailMoreScreen.swift` — Settings: import an mbox or `.eml` (the document picker), the user's own
  addresses, the addresses that receive internet mail, the notices.
- `MailBackgroundCheck.swift` — D15: a BGAppRefreshTask (`app.tenshu.mail.refresh`) that asks for
  one mail exchange when the system allows. Nothing keeps Mail awake.
- `MailWords.swift` — every sentence that depends on a value; the English of `:mail-shared-ui`'s
  `strings.xml`.
- `MailModels.swift` — the `ObservableObject` owners of the shared view models. ⚠⚠ Each ends its
  view model in `deinit` (`MailSurface.close`): nothing on iOS clears a Kotlin view model.

## Not here yet

- **An icon.** Mail has none on any platform; `scripts/check-icons.py` reports the three missing
  files, as it does for mail-desktop.
- **Translations** (`Localizable.xcstrings`): the copy is English, wrapped in `String(localized:)`.
- **Thunderbird's index.** The picker grants one file, so an IMAP offline store's deleted copies
  are imported (the desktop reads the `.msf` beside it).
- **Editing labels and folders**: made on the desktop, applied here.
