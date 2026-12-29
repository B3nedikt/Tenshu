import Foundation
import TenshuSdk

/// Every sentence Mail shows that depends on a value: the Swift twin of `:mail-shared-ui`'s
/// `MailText.kt`, with the same English as its `strings.xml`.
///
/// ⚠ Which sentence a problem or a check for mail earns is decided once, in Kotlin
/// (`MailCopy.kt`, through `MailSurface`), and arrives here as the entry's name: this file only
/// holds the words. A name it does not know falls back to the generic sentence rather than to
/// nothing, so a new entry is never silent.
enum MailWords {

    /// A folder's or view's name: a system folder's own, else the name the user gave it.
    static func folder(_ id: String, userFolders: [MailLabelInfo] = [], labels: [MailLabelInfo] = []) -> String {
        let surface = MailSurface.shared
        switch id {
        case surface.inbox: return String(localized: "Inbox")
        case surface.drafts: return String(localized: "Drafts")
        case surface.sent: return String(localized: "Sent")
        case surface.archive: return String(localized: "Archive")
        case surface.spam: return String(localized: "Spam")
        case surface.trash: return String(localized: "Trash")
        case surface.starred: return String(localized: "Starred")
        default:
            return (userFolders + labels).first { $0.labelId == id }?.name ?? id
        }
    }

    /// The name to show for a party: the contact's, else what the message said, else a short key.
    static func person(_ person: MailPerson) -> String {
        if !person.name.trimmingCharacters(in: .whitespaces).isEmpty { return person.name }
        if !person.fingerprint.isEmpty { return String(localized: "Contact \(String(person.fingerprint.prefix(8)))") }
        return person.address
    }

    /// [people]'s names, joined, without repeats.
    static func people(_ people: [MailPerson]) -> String {
        var seen = Set<String>()
        return people.map(person).filter { seen.insert($0).inserted }.joined(separator: ", ")
    }

    static func subject(_ subject: String) -> String {
        subject.trimmingCharacters(in: .whitespaces).isEmpty ? String(localized: "(No subject)") : subject
    }

    /// The time for a message from today, the date for an older one.
    static func time(_ epochMs: Int64) -> String {
        guard epochMs > 0 else { return "" }
        let date = Date(timeIntervalSince1970: TimeInterval(epochMs) / 1000)
        if Calendar.current.isDateInToday(date) {
            return date.formatted(date: .omitted, time: .shortened)
        }
        return date.formatted(date: .numeric, time: .omitted)
    }

    static func size(_ bytes: Int64) -> String {
        ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file)
    }

    /// The sentence for a problem, and the catalogue's reason after it when there is one.
    static func problem(_ problem: MailProblem) -> String {
        let surface = MailSurface.shared
        let what: String
        switch surface.problemSentence(problem: problem) {
        case "NO_RECIPIENT": what = String(localized: "Add at least one recipient.")
        case "ATTACHMENT_NOT_HERE": what = String(localized: "This attachment has not reached this device yet. Check for mail and try again.")
        case "ATTACHMENT_UNAVAILABLE": what = String(localized: "This attachment is no longer available.")
        case "DRAFT_NOT_HERE": what = String(localized: "This draft has not fully reached this device yet. Close it on the device it was written on, or wait until that device checks for mail, then open it again.")
        case "DRAFT_FORMATTED": what = String(localized: "This draft is formatted (HTML), and this editor writes plain text only, so it was not opened.")
        case "DRAFT_MISSING": what = String(localized: "This draft is no longer here, or could not be read. It may have been sent or deleted on another device.")
        case "READ_FILE": what = String(localized: "Could not read that file.")
        case "WRITE_FILE": what = String(localized: "Could not save the file there.")
        case "NOT_READY": what = String(localized: "This message cannot be sent yet: a contact, or part of the message, has not reached this device.")
        case "ATTACH_TOO_LARGE": what = String(localized: "That is more than a message can carry. Attachments may total \(Int(surface.maxAttachmentMegabytes)) MB.")
        case "SAVE_DRAFT": what = String(localized: "Could not save the draft.")
        case "SEND": what = String(localized: "Could not send the message.")
        case "MOVE": what = String(localized: "Could not move it.")
        case "MARK": what = String(localized: "Could not change the read state.")
        case "DELETE": what = String(localized: "Could not delete it.")
        case "ATTACH": what = String(localized: "Could not attach the file.")
        case "REMOVE_ATTACHMENT": what = String(localized: "Could not remove the attachment.")
        case "OPEN_ATTACHMENT": what = String(localized: "Could not open the attachment.")
        case "SYNC": what = String(localized: "Could not check for mail.")
        case "LABEL": what = String(localized: "Could not change the labels.")
        case "EDIT_LABEL": what = String(localized: "Could not save the label.")
        default: what = String(localized: "Something went wrong. Please try again.")
        }
        guard let key = surface.problemBecause(problem: problem) else { return what }
        return what + " " + ErrorCopySurface.shared.labelForKey(key: key)
    }

    /// One line about a check for mail the user asked for.
    static func sync(_ summary: MailSyncSummary) -> String {
        let surface = MailSurface.shared
        let exchange: String
        switch surface.syncSentence(summary: summary) {
        case "LOCKED": return String(localized: "Unlock Tenshu Control to exchange mail.")
        case "NOT_CONFIGURED": return String(localized: "This build has no mail server set up.")
        case "OFFLINE": return String(localized: "Could not reach the mail server.")
        case "BUSY": return String(localized: "Already checking for mail.")
        case "NOT_ENTITLED": exchange = String(localized: "Your plan does not include sending mail.")
        case "SOME_FAILED": exchange = String(localized: "\(Int(summary.failed)) could not be delivered.")
        case "NOT_SIGNED_IN": exchange = String(localized: "This device cannot send mail right now: it is not signed in to your Tenshu account, or your account could not be reached. What is waiting goes out through another of your devices that is signed in, or from here once this one is.")
        case "WAITING": exchange = String(localized: "\(Int(summary.received)) received, \(Int(summary.delivered)) delivered, \(Int(summary.pending)) waiting to be sent")
        default: exchange = String(localized: "\(Int(summary.received)) received, \(Int(summary.delivered)) delivered")
        }
        // ⚠ Said whatever else the run did: held mail is the user's, and nothing else shows it.
        guard surface.syncSaysHeld(summary: summary) else { return exchange }
        let trimmed = exchange.trimmingCharacters(in: .whitespaces)
        let ended = trimmed.hasSuffix(".") ? trimmed : trimmed + "."
        return ended + " " + String(localized: "Messages that could not be opened on this device: \(Int(summary.held)). They stay on the mail server for up to 30 days, for a device that can open them.")
    }

    /// One line about an import the user asked for.
    static func imported(_ summary: MailImportSummary) -> String {
        var line = String(localized: "Imported: \(Int(summary.imported)).")
        let left = Int(summary.tooLarge) + Int(summary.failed)
        if left > 0 { line += " " + String(localized: "Not imported: \(left).") }
        if summary.deleted > 0 { line += " " + String(localized: "Left out, deleted before the export: \(Int(summary.deleted)).") }
        if summary.notOnServer > 0 { line += " " + String(localized: "Left out, no longer in the folder on the server: \(Int(summary.notOnServer)).") }
        return line
    }

    static func importNote(_ note: ImportNote) -> String {
        switch note {
        case .addressesUnreadable: return String(localized: "Your addresses could not be read, so nothing was imported. Try again.")
        case .addressNotSaved: return String(localized: "Your address was used for this import but could not be saved.")
        case .labelsNotImported: return String(localized: "Your Gmail labels were not imported: Mail can read them only from an export in English.")
        }
    }

    static func registration(_ outcome: AddressRegistration, heldAddress: String?) -> String {
        switch outcome {
        case .registered: return String(localized: "Registered. Mail to this address now reaches your Inbox.")
        case .released: return String(localized: "Removed. New mail to this address is refused; mail already on its way still arrives. The account that gave an address up can register it again for 30 days after that.")
        case .rotated: return String(localized: "Key rotated. New mail to your addresses is encrypted to the new key.")
        case .rotatedSomeTaken: return String(localized: "Key rotated. At least one of these addresses is not registered to you any more, so it was left out. You can remove it from the list.")
        case .taken: return String(localized: "This address is not available. Someone has it, or it was given up before, and a given-up address never goes to anyone else.")
        case .limit: return String(localized: "Your account already has \(heldAddress ?? ""), and each account has one address for now. If its mail does not arrive here, register that address on this device.")
        case .yearlyLimit: return String(localized: "You have registered as many new addresses as one account can in a year. You can still take back one you gave up in the last 30 days.")
        case .reserved: return String(localized: "That name is reserved. Choose another.")
        case .notAllowed: return String(localized: "The mail server does not hand out this address. Check the name and try again.")
        case .offline: return String(localized: "The mail server could not be reached. Try again later.")
        case .notEntitled: return String(localized: "The mail server did not accept this device. Check your plan in Control.")
        case .notSignedIn: return String(localized: "This device is not signed in to the mail server. Register from a device that is.")
        case .badAddress: return String(localized: "That is not one email address.")
        case .noMailServer: return String(localized: "No mail server is set up on this device.")
        case .failed: return String(localized: "The address could not be registered.")
        }
    }

    /// What the mail edge found about the sender, or `nil` for mail that did not come through it.
    static func sender(_ message: MailMessageDetail) -> String? {
        let from = MailSurface.shared.senderCheckNames(message: message)
        switch MailSurface.shared.senderCheck(message: message) {
        case "VERIFIED": return String(localized: "Verified: sent from \(from)")
        case "NOT_VERIFIED": return String(localized: "Not verified: the sender's address is what the message says.")
        case "FAILED": return String(localized: "The sender check failed: this message may not be from \(from).")
        default: return nil
        }
    }
}
