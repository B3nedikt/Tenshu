import Foundation
import TenshuSdk

// The editor's and Duplicates' sentences for the SwiftUI shell, worded from the shared facts through
// `Localizable.xcstrings`. The Compose twins are `EditorStrings.kt` and `DuplicatesStrings.kt`.
//
// ⚠⚠ `Text(someString)` never localises a runtime string, so a Kotlin `label` or `DuplicatesCopy`
// sentence drawn directly stays English on a German phone. Word it here instead.
//
// ⚠ `FilterLook.label` is deliberately absent: the looks are product names, the same in every language.
// ⚠ The `photos.*` keys exist because the catalog's plain "Save", "More" and "Move to Trash" carry a
// different German wording elsewhere in the app.

enum EditorStrings {
    static var save: String { String(localized: "photos.editor.save", defaultValue: "Save") }
    static var more: String { String(localized: "photos.editor.more", defaultValue: "More") }
    static var addText: String { String(localized: "Add Text") }
    static var editText: String { String(localized: "Edit Text") }
    static var crop: String { String(localized: "Crop") }
    static var straighten: String { String(localized: "Straighten") }
    static var perspective: String { String(localized: "Perspective") }
    static var vertical: String { String(localized: "Vertical") }
    static var horizontal: String { String(localized: "Horizontal") }
    static var intensity: String { String(localized: "Intensity") }
    static var original: String { String(localized: "Original") }
    static var hintDraw: String { String(localized: "Draw on the photo.") }
    static var hintRedact: String { String(localized: "Drag a box over what to hide. It’s blacked out in the saved copy.") }
    static var hintText: String { String(localized: "Choose a spot to add text. Choose a label to edit it, or drag it to move it.") }
}

extension EditorTab {
    var localizedTitle: String {
        switch self {
        case .transform: return EditorStrings.crop
        case .adjust: return String(localized: "Adjust")
        case .markup: return String(localized: "Markup")
        case .filter: return String(localized: "Filters")
        }
    }
}

extension AdjustTool {
    var localizedTitle: String {
        switch self {
        case .brightness: return String(localized: "Brightness")
        case .contrast: return String(localized: "Contrast")
        case .tone: return String(localized: "Tone")
        case .whitePoint: return String(localized: "White point")
        case .highlights: return String(localized: "Highlights")
        case .shadows: return String(localized: "Shadows")
        case .blackPoint: return String(localized: "Black point")
        case .saturation: return String(localized: "Saturation")
        case .warmth: return String(localized: "Warmth")
        case .tint: return String(localized: "Tint")
        case .vignette: return String(localized: "Vignette")
        }
    }
}

extension MarkupTool {
    var localizedTitle: String {
        switch self {
        case .pen: return String(localized: "Pen")
        case .highlighter: return String(localized: "Highlighter")
        case .redact: return String(localized: "Redact")
        case .text: return String(localized: "Text")
        }
    }
}

extension InkColor {
    var localizedTitle: String {
        switch self {
        case .red: return String(localized: "Red")
        case .yellow: return String(localized: "Yellow")
        case .green: return String(localized: "Green")
        case .blue: return String(localized: "Blue")
        case .white: return String(localized: "White")
        case .black: return String(localized: "Black")
        }
    }
}

extension InkWidth {
    var localizedTitle: String {
        switch self {
        case .thin: return String(localized: "Thin")
        case .medium: return String(localized: "Medium")
        case .thick: return String(localized: "Thick")
        }
    }
}

extension AspectPreset {
    /// ⚠ Ratios are figures and stay as they are.
    var localizedTitle: String {
        switch self {
        case .freeform: return String(localized: "Freeform")
        case .original: return EditorStrings.original
        case .square: return String(localized: "Square")
        default: return label
        }
    }
}

/// ⚠⚠ The two modes never share a word that matters, in any language: moved to the trash and
/// restorable against deleted for good.
enum DuplicatesStrings {
    static var title: String { String(localized: "Duplicates") }
    static var retry: String { String(localized: "Try Again") }
    static var cancel: String { String(localized: "Cancel") }
    static var exactOnly: String {
        String(localized: "Only exact copies are listed. An edited or re-encoded photo is a different file and won't show up here.")
    }
    static var permanentSwitch: String { String(localized: "Delete permanently") }
    static var keepHint: String { String(localized: "Keep this copy") }

    private static func files(_ count: Int) -> String { String(localized: "\(count) files") }

    static func summary(sets: Int, filesScanned: Int) -> String {
        String(localized: "\(sets) sets of identical photos, out of \(files(filesScanned)).")
    }

    static func status(_ status: DuplicatesStatus, filesScanned: Int) -> String {
        switch status.kind {
        case .unreachable:
            return String(localized: "Can't reach Tenshu Control.\nYour photos are safe. Control just isn't running.")
        case .couldNotLook:
            return String(localized: "Couldn't look for duplicates.\nNothing was compared, so there may still be some.")
        case .empty:
            return String(localized: "No duplicates.\nWe compared \(files(filesScanned)). Edited or re-encoded copies aren't counted because they're different files.")
        }
    }

    static func heading(copies: Int, locked: Bool) -> String {
        locked
            ? String(localized: "\(copies) identical copies. One couldn't be removed cleanly. Open Duplicates again later.")
            : String(localized: "\(copies) identical copies. Choose the one to keep.")
    }

    static func mode(permanently: Bool) -> String {
        permanently
            ? String(localized: "Extra copies are removed from all your devices right away.")
            : String(localized: "Extra copies go to the trash, where you can still get them back.")
    }

    static func confirmTitle(permanently: Bool) -> String {
        permanently
            ? String(localized: "Delete the other copies for good?")
            : String(localized: "Move the other copies to the trash?")
    }

    static func confirmAction(permanently: Bool) -> String {
        permanently
            ? String(localized: "Delete for Good")
            : String(localized: "photos.duplicates.moveToTrash", defaultValue: "Move to Trash")
    }

    static func keeping(_ name: String) -> String { String(localized: "Keeping \(name).") }

    static func consequence(others: Int, permanently: Bool) -> String {
        permanently
            ? String(localized: "\(others) other copies will be removed from all your devices. This can't be undone.")
            : String(localized: "\(others) other copies will move to the trash. You can restore them from there.")
    }

    private static var waitingTitle: String { String(localized: "Still Waiting for Tenshu Control") }

    static func reportTitle(_ reason: DuplicatesReportReason) -> String {
        switch onEnum(of: reason) {
        case .stillWaiting: return waitingTitle
        case .survivorUnconfirmed: return String(localized: "Couldn't Check the Copy to Keep")
        case .changed: return String(localized: "These Copies Changed")
        case .keepFellShort(let r):
            if r.refused + r.unfileable == 0 { return waitingTitle }
            return r.permanently
                ? String(localized: "Couldn't Delete Every Copy")
                : String(localized: "Couldn't Move Every Copy to the Trash")
        }
    }

    static func reportMessage(_ reason: DuplicatesReportReason) -> String {
        switch onEnum(of: reason) {
        case .stillWaiting:
            return String(localized: "Tenshu Control hasn't answered yet. The change may still be made. Open Duplicates again later to check.")
        case .survivorUnconfirmed(let r):
            return String(localized: "Tenshu couldn't confirm that \(r.name) is still in your library, so nothing was removed. Make sure Tenshu Control is running, then look again.")
        case .changed:
            return String(localized: "The set isn't what it was when you chose. Nothing was removed. Look again, then pick the copy to keep.")
        case .keepFellShort(let r):
            return keepFellShort(
                total: Int(r.total), refused: Int(r.refused), unconfirmed: Int(r.unconfirmed),
                notTried: Int(r.notTried), unfileable: Int(r.unfileable), permanently: r.permanently
            )
        }
    }

    /// ⚠ Outcomes, never where a copy is: a refused write may have half-happened (`photos-ios.md` §8.17).
    private static func keepFellShort(
        total: Int, refused: Int, unconfirmed: Int, notTried: Int, unfileable: Int, permanently: Bool
    ) -> String {
        var parts: [String] = []
        if refused > 0 {
            parts.append(permanently
                ? String(localized: "\(refused) copies of \(total) couldn't be deleted.")
                : String(localized: "\(refused) copies of \(total) couldn't be moved to the trash."))
        }
        if unfileable > 0 {
            parts.append(String(localized: "\(unfileable) copies can't go to the trash. Tenshu has no content record for them, so only \"\(permanentSwitch)\" can remove them."))
        }
        if unconfirmed > 0 {
            parts.append(String(localized: "Tenshu Control didn't answer for \(unconfirmed) copies. They may still go. Open Duplicates again later to check."))
        }
        if notTried > 0 {
            parts.append(String(localized: "\(notTried) copies weren't tried, so as not to wait on them."))
        }
        // ⚠ "Open Duplicates again", not "try again": these copies stay locked on this screen.
        if refused + unconfirmed > 0 {
            parts.append(String(localized: "Make sure Tenshu Control is running, then open Duplicates again."))
        }
        return parts.joined(separator: " ")
    }
}
