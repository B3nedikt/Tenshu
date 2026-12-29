import Foundation
import TenshuSdk

// How the SwiftUI shell says what shared Kotlin worded in English, through `Localizable.xcstrings`.
//
// ⚠⚠ `Text(someString)` never localises a runtime string, and `:photos-shared-logic` stays Compose-free,
// so its layouts carry English sentences. `PhotosWords.say` is the one place they become the device's
// language. On an English device it returns its input untouched, so no English sentence can move.
//
// ⚠⚠ Only ever pass it words the APP wrote. An album, person, device, place, model tag or filter look
// is the user's or a product's name: a person called "Done" must not become "Fertig". The call sites
// that hold such a name beside app copy use `collectionCount` or `albumLine`, which touch the count.
//
// ⚠ A Kotlin sentence with no entry here stays English rather than failing. When you change one, change
// its key in the catalog too.

/// Dates in the device's locale. ⚠ Gregorian whatever the device's calendar: the feed's sections and
/// the scrubber's year pills are cut on Gregorian years (`PhotoDates`), and a header must name the
/// section it heads.
enum PhotosDates {
    private static func formatter(_ template: String) -> DateFormatter {
        let formatter = DateFormatter()
        formatter.calendar = Calendar(identifier: .gregorian)
        // ⚠ In the LOCALE too: a Gregorian calendar under a Buddhist locale prints an era ("n. Chr.").
        var locale = Locale.Components(locale: .current)
        locale.calendar = .gregorian
        formatter.locale = Locale(components: locale)
        formatter.timeZone = .autoupdatingCurrent
        formatter.setLocalizedDateFormatFromTemplate(template)
        return formatter
    }

    private static let dayFormatter = formatter("dMMMMy")
    private static let monthFormatter = formatter("MMMMy")
    private static let yearFormatter = formatter("y")
    private static let shortFormatter = formatter("dMMM")
    private static let capturedFormatter = formatter("EdMMMy")

    private static func date(_ epochMs: Int64) -> Date { Date(timeIntervalSince1970: TimeInterval(epochMs) / 1000) }

    /// A section header and the scrubber's bubble: the same words, by calling the same function.
    static func section(_ density: FeedDensity, _ epochMs: Int64) -> String {
        switch density {
        case .year: return yearFormatter.string(from: date(epochMs))
        case .month: return monthFormatter.string(from: date(epochMs))
        default: return dayFormatter.string(from: date(epochMs))
        }
    }

    /// A day, as a feed day header names it: the places map's day headers and its sheet's day.
    static func day(_ epochMs: Int64) -> String { dayFormatter.string(from: date(epochMs)) }

    /// The viewer bar's title: short and year-less (`PhotoDates.shortDate`).
    static func short(_ epochMs: Int64) -> String { shortFormatter.string(from: date(epochMs)) }

    /// The About sheet's header, with the weekday (`PhotoDates.capturedAt`).
    static func capturedAt(_ epochMs: Int64) -> String {
        "\(capturedFormatter.string(from: date(epochMs)))  ·  \(PhotoDates.shared.timeOfDay(epochMs: epochMs))"
    }
}

extension PhotosFeedBinding {
    /// `labelAt` of the layout the shell DREW, in the device's locale.
    func localizedLabel(line: Int, layout: FeedLayout) -> String? {
        layout.labelAt(line: Int32(line), density: layout.density) { density, epochMs in
            PhotosDates.section(density, epochMs.int64Value)
        }
    }
}

enum PhotosWords {
    private static let translates = !(Bundle.main.preferredLocalizations.first ?? "en").hasPrefix("en")
    private static let cache = NSCache<NSString, NSString>()
    private static let absent = "\u{1}"

    /// [english], a sentence the app wrote, in the device's language.
    static func say(_ english: String) -> String {
        guard translates, !english.isEmpty else { return english }
        if let known = cache.object(forKey: english as NSString) { return known as String }
        let said = resolve(english) ?? english
        cache.setObject(said as NSString, forKey: english as NSString)
        return said
    }

    /// A card's subtitle: a count is the app's, anything else (a place's city) is a name and stays.
    static func collectionCount(_ subtitle: String) -> String {
        subtitle.range(of: #"^[\d,]+ (photo|video)s?$"#, options: .regularExpression) == nil ? subtitle : say(subtitle)
    }

    /// An About-sheet album line: the album's own name, then the count in the device's language.
    static func albumLine(_ line: String) -> String {
        guard let range = line.range(of: #"  ·  [\d,]+ items?$"#, options: .regularExpression) else { return line }
        let count = line[range].dropFirst(5)
        return line[..<range.lowerBound] + "  ·  " + say(String(count))
    }

    /// A sentence around a person's name. ⚠ Typed rather than matched: "Not {s}" would claim any
    /// unlisted sentence that starts with "Not".
    static func named(_ template: String, _ name: String) -> String {
        String(format: translates ? exact(template) ?? template : template, name)
    }

    /// A person's name, or the app's word for having none.
    static func personName(_ title: String) -> String {
        title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? say(PersonPageCopy.shared.UNNAMED) : title
    }

    private static func exact(_ english: String) -> String? {
        let found = Bundle.main.localizedString(forKey: english, value: absent, table: nil)
        return found == absent ? nil : found
    }

    private static func resolve(_ english: String) -> String? {
        exact(english) ?? patterned(english) ?? composed(english)
    }

    /// Lines Kotlin joined. Sentences must all be known, or the line stays English rather than mixed.
    private static func composed(_ english: String) -> String? {
        if english.contains("\n") {
            let parts = english.components(separatedBy: "\n").map { resolve($0) }
            return parts.contains { $0 == nil } ? nil : parts.compactMap { $0 }.joined(separator: "\n")
        }
        let sentences = english.replacingOccurrences(of: #"(?<=[.?!…]) "#, with: "\n", options: .regularExpression)
            .components(separatedBy: "\n")
        if sentences.count > 1 { return sentenceRuns(sentences) }
        // A progress line opens with a size and runs straight into its sentence.
        if let split = english.range(of: #"^(Update available · )?[\d.,]+ [MG]B( of [\d.,]+ [MG]B)? "#, options: .regularExpression),
           let tail = resolve(String(english[split.upperBound...])) {
            let head = String(english[..<split.upperBound].dropLast())
            return "\(resolve(head) ?? head) \(tail)"
        }
        // ⚠ A " · " line lists facts, and one may be a name (a model's licence, "Apache-2.0"): that one
        // stays as it is and must not hold the others in English.
        guard english.contains(" · ") else { return nil }
        let parts = english.components(separatedBy: " · ")
        let said = parts.map { resolve($0) }
        guard said.contains(where: { $0 != nil }) else { return nil }
        return zip(said, parts).map { $0 ?? $1 }.joined(separator: " · ")
    }

    /// ⚠ Longest run first: the catalog can hold two adjacent sentences as ONE key, and neither alone.
    private static func sentenceRuns(_ sentences: [String]) -> String? {
        var said: [String] = []
        var start = 0
        while start < sentences.count {
            var found: (String, Int)?
            for end in stride(from: sentences.count, to: start, by: -1) where end - start < sentences.count {
                let run = sentences[start..<end].joined(separator: " ")
                if let words = end - start == 1 ? resolve(run) : exact(run) ?? patterned(run) {
                    found = (words, end)
                    break
                }
            }
            guard let found else { return nil }
            said.append(found.0)
            start = found.1
        }
        return said.joined(separator: " ")
    }

    private static func patterned(_ english: String) -> String? {
        let whole = NSRange(english.startIndex..., in: english)
        for rule in rules {
            guard let match = rule.regex.firstMatch(in: english, range: whole),
                  let format = exact(rule.key) else { continue }
            var arguments: [CVarArg] = []
            for (index, kind) in rule.slots.enumerated() {
                guard let range = Range(match.range(at: index + 1), in: english) else { return nil }
                let value = String(english[range])
                switch kind {
                case .count: arguments.append(Int(value.replacingOccurrences(of: ",", with: "")) ?? 0)
                case .feature: arguments.append(say(value))
                case .verbatim: arguments.append(value)
                }
            }
            return String(format: format, locale: .current, arguments: arguments)
        }
        return nil
    }

    private enum Slot { case count, feature, verbatim }

    private struct Rule {
        let regex: NSRegularExpression
        let key: String
        let slots: [Slot]
    }

    /// `{n}` a count, `{d}` the device noun, `{b}` a size, `{f}` a feature's name (itself translated),
    /// `{s}` anything else, kept verbatim. ⚠ `{d}` is narrow on purpose: "This {s}" would swallow every
    /// unlisted sentence that starts with "This".
    private static func rule(_ pattern: String, key: String? = nil) -> Rule? {
        let tokens: [(String, String, Slot, String)] = [
            ("{n}", #"([\d,]+)"#, .count, "%lld"),
            ("{d}", "(iPhone|iPad)", .verbatim, "%@"),
            ("{b}", #"([\d.,]+ [MG]B)"#, .verbatim, "%@"),
            ("{f}", "(Search photos by description|Group photos by people|Recognise your pets)", .feature, "%@"),
            ("{s}", "(.+?)", .verbatim, "%@"),
        ]
        var regex = "", derived = "", slots: [Slot] = [], rest = Substring(pattern)
        while !rest.isEmpty {
            if let token = tokens.first(where: { rest.hasPrefix($0.0) }) {
                regex += token.1
                derived += token.3
                slots.append(token.2)
                rest = rest.dropFirst(token.0.count)
            } else {
                regex += NSRegularExpression.escapedPattern(for: String(rest.first!))
                derived.append(rest.first!)
                rest = rest.dropFirst()
            }
        }
        guard let compiled = try? NSRegularExpression(pattern: "^\(regex)$", options: .dotMatchesLineSeparators) else { return nil }
        return Rule(regex: compiled, key: key ?? derived, slots: slots)
    }

    /// ⚠ English singulars point at their plural's key, whose variations carry both German forms.
    private static let rules: [Rule] = ruleList.compactMap { $0 }

    private static let ruleList: [Rule?] = [
        rule("{n} photo", key: "%lld photos"), rule("{n} photos"),
        rule("Merge {s} into {s}?"),
        rule("{n} video", key: "%lld videos"), rule("{n} videos"),
        rule("{n} item", key: "%lld items"), rule("{n} items"),

        // Selection reports.
        rule("{n} photo moved to the trash.", key: "%lld photos moved to the trash."),
        rule("{n} photos moved to the trash."),
        rule("{n} photo added to the album.", key: "%lld photos added to the album."),
        rule("{n} photos added to the album."),
        rule("{n} photo saved to this device.", key: "%lld photos saved to this device."),
        rule("{n} photos saved to this device."),
        rule("None of the {n} photos could be saved to this device."),
        rule("{n} saved to this device. {n} could not be."),
        rule("{n} saved to this device. {n} could not be, and is still selected so you can try again."),
        rule("{n} saved to this device. {n} could not be, and are still selected so you can try again."),
        rule("None of the {n} photos could be moved to the trash."),
        rule("None of the {n} photos could be added to the album."),
        rule("{n} moved to the trash. {n} could not be."),
        rule("{n} added to the album. {n} could not be."),
        rule("{n} moved to the trash. {n} could not be, and is still selected so you can try again."),
        rule("{n} moved to the trash. {n} could not be, and are still selected so you can try again."),
        rule("{n} added to the album. {n} could not be, and is still selected so you can try again."),
        rule("{n} added to the album. {n} could not be, and are still selected so you can try again."),

        // Trash.
        rule("{n} photo will be deleted for good. This can't be undone — it's removed from all your devices.",
             key: "%lld photos will be deleted for good. This can't be undone — they're removed from all your devices."),
        rule("{n} photos will be deleted for good. This can't be undone — they're removed from all your devices."),
        rule("{n} photo of {n} couldn't be deleted.", key: "%lld photos of %lld couldn't be deleted."),
        rule("{n} photos of {n} couldn't be deleted."),
        rule("Tenshu Control didn't answer for {n} photo — it may still go; open the trash again later to check.",
             key: "Tenshu Control didn't answer for %lld photos — they may still go; open the trash again later to check."),
        rule("Tenshu Control didn't answer for {n} photos — they may still go; open the trash again later to check."),
        rule("{n} photo wasn't tried, so as not to wait on it.", key: "%lld photos weren't tried, so as not to wait on it."),
        rule("{n} photos weren't tried, so as not to wait on it."),

        // Search.
        rule("No photos match \"{s}\"."),
        rule("Showing the first {n} matches. Narrow the search to see fewer, better ones."),
        rule("Search by description isn't available on this {d} yet."),
        rule("Searching photos by what's in them is switched off for this device. Turn on \"{f}\" in Control, under Settings → Models."),
        rule("Searching photos by what's in them is switched off for this device. Turn on \"{f}\" in Photos, under Settings → Models."),
        rule("tagged \"{s}\""),

        // Person page.
        rule("1 photo matched by face on this device — not yet named {s}."),
        rule("{n} photos matched by face on this device — not yet named {s}."),

        // Models: the device, its space and the model's state.
        rule("Search by description isn't available on this {d}."),
        rule("This {d} doesn't have enough memory for the model."),
        rule("Couldn't read what's installed on this {d}."),
        rule("No model is available for this {d} yet."),
        rule("{b} download"),
        rule("about {b} on this {d}"),
        rule("Update available · {b}"),
        rule("{b} of {b}"),
        rule("Needs {b} free. This {d} has {b}."),
        rule("Paused. Needs {b} free; this {d} has {b}."),
        rule("Photos stopped trying after it closed twice while loading the model on this {d}."),
        rule("Checking this {d}…"),
        rule("{d} is warm."),
        rule("{d} is low on memory."),
        rule("The model didn't work on this {d} after it was installed. Remove it and download it again."),
        rule("This {d} couldn't run the model well enough, so search by description stays off."),
        rule("This {d} couldn't run the model well enough, so grouping photos by people stays off."),
        rule("This {d} couldn't run the pet models well enough, so recognising your pets stays off."),
        rule("On for this {d}"),
        rule("Off for this {d}"),
        rule("Remove {s}?"),
        rule("This frees about {b} on this {d}. Search by description stops working here until a model is downloaded again. The switch for it is not changed."),
        rule("This frees about {b} on this {d}. Grouping photos by people stops working here until a model is downloaded again. The switch for it is not changed, and face data already made stays until you turn it off."),
        rule("This frees about {b} on this {d}. Recognising your pets stops working here until the model is downloaded again. The switch for it is not changed, and pet data already made stays until you turn it off."),
        rule("Turn on \"{f}\" for this {d}?"),
        rule("This {d}"),
        rule("This {d} hasn't finished setting up, so the switch can't be saved yet."),
        rule("Turn off \"{f}\" everywhere?"),
        rule("Turn off \"{f}\" on this {d}?"),
        rule("Turn off \"{f}\" on {s}?"),
        rule("{s} ({s} mm equivalent)"),
        rule("Turning this off deletes this {d}'s face data; names stay."),
        rule("Turning this off deletes this {d}'s pet data; names stay."),
        rule("This {d}'s face data is deleted. The names you typed are kept, and other devices are not changed."),
        rule("This {d}'s pet data is deleted. The names you typed are kept, and other devices are not changed."),
        rule("The model is ready. Photos looks for faces in your library when you tap Index now. Face data is made on this {d} and never leaves it; only the names you type sync. Turning this off deletes the face data and keeps the names."),
        rule("The models are ready. Photos looks for your cats and dogs when you tap Index now. Pet data is made on this {d} and never leaves it; only the names you type sync. Turning this off deletes the pet data and keeps the names."),
        rule("There isn't enough free space on this {d}."),
        rule("\"{f}\" is off for this {d}."),

        // Models: indexing.
        rule("Turn on \"{f}\" above to index your photos."),
        rule("Turn on \"{f}\" or \"{f}\" above to index your photos."),
        rule("Turn on \"{f}\" or \"{f}\" or \"{f}\" above to index your photos."),
        rule("You can index your photos once the model for \"{f}\" is ready."),
        rule("This {d} can't run the model for \"{f}\", so it can't index for it."),
        rule("It is off for this {d}."),
        rule("Indexing is paused on this {d}."),
        rule("Indexing {n} of {n}"),
        rule("Waiting: this {d} is warm."),
        rule("Stopped: {d} ran low on memory."),
        rule("Index your photos for \"{f}\"."),
        rule("Index your photos for \"{f}\" and \"{f}\"."),
        rule("Index your photos for \"{f}\" and \"{f}\" and \"{f}\"."),
        rule("{n} aren't on this {d}."),
        rule("{n} of {n} photo on this {d} can be searched.", key: "%lld of %lld photos on this %@ can be searched."),
        rule("{n} of {n} photos on this {d} can be searched."),
        rule("{n} photo can be searched.", key: "%lld photos can be searched."),
        rule("{n} photos can be searched."),
        rule("The index was cleared after an iOS update. {n} photo can be searched again so far.",
             key: "The index was cleared after an iOS update. %lld photos can be searched again so far."),
        rule("The index was cleared after an iOS update. {n} photos can be searched again so far."),
        rule("{n} photo on this {d} can be indexed.", key: "%lld photos on this %@ can be indexed."),
        rule("{n} photos on this {d} can be indexed."),
    ]
}
