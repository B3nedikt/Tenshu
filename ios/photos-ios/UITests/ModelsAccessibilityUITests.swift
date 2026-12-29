import XCTest

/// Settings → Models under Apple's accessibility audit (`ios-on-device-inference.md` §14.18.7 items 19
/// and 24; `pio7-phone-session.md` item 9): every fixture state, at the default text size and at the
/// largest accessibility size, and the feature question. ⚠ Run by hand, as the rest of this target is.
///
/// ⚠⚠ Every issue of every state is collected before the case fails, so one run names all of them.
/// The audit checks what VoiceOver and Dynamic Type users meet: elements with no label, text clipped
/// or not scaling, too-small hit regions, contrast, elements a VoiceOver user cannot reach.
///
/// ⚠⚠ Two kinds of finding are Apple's audit being wrong about where a row is, not about the row. Neither
/// is waved through: each is accepted only once this file has measured the opposite.
/// The feature question has a third, said at its case.
/// - *Contrast* on a row the tab bar covers is judged on the bar's pixels (black text on white "fails").
///   Accepted at the largest size only, for a row that passed in full view at the default size of the same
///   state: the colours are the same, and smaller text is held to the stricter ratio. A finding that names
///   no row is accepted only if a bar does cover a row, and if nothing in the state failed at the default size.
/// - *Dynamic Type partially unsupported* at the default size is said of every row that larger text pushes
///   off the screen, because the audit cannot find it there. The same row must be at least `grows` times
///   as tall at the largest size. ⚠ A row is one element, so a single fixed-size line in a row whose other
///   lines grow would pass here.
///
/// ⚠ Only the unscrolled screen is audited. The audit changes the text size as it runs, which moves a
/// scrolled list under it, and it then fails rows in plain view at 6:1.
///
/// The whole walk takes about 26 minutes. `TEST_RUNNER_MODELS_AUDIT_PART=1/2` (and `2/2`) in
/// `xcodebuild`'s environment walks every second state, to share it between two simulators.
@available(iOS 17.0, *)
final class ModelsAccessibilityUITests: XCTestCase {

    private var app: XCUIApplication!

    /// Every state `ModelsUITests` walks, in its order, then two of a running index.
    private let states: [String] = ["loading", "notConnected", "installedUnreadable", "catalogUnavailable", "nothingPublished", "notOfferedOs", "notOfferedMemory", "absent", "needsSpace", "downloadFailed", "integrityFailed", "fetching", "fetchingNoWifi", "pausedForSpace", "journalUnreadable", "preparing", "prepareFailed", "incomplete", "checking", "checkPaused", "installFailed", "ready", "readyOn", "updateAvailable", "updating", "unsuitable", "freeSpaceUnknown", "pausedFreeSpaceUnknown", "pausedNoTransport", "pausedTransfersUnknown", "pausedStoreRefused", "fetchFailed", "preparingUnreadable", "checkRetried", "noProbe", "checkUnreadable", "catalogFailedReady", "stoppedLoading", "absentUnsuitable", "absentStoppedLoading", "stillStarting", "refusedLate", "indexRunning", "indexWarm"]

    private let largest = "UICTContentSizeCategoryAccessibilityXXXL"

    override func setUpWithError() throws {
        continueAfterFailure = true
    }

    private func launch(_ state: String, size: String?, _ more: [String] = []) {
        app = XCUIApplication()
        app.launchArguments = ["-photosFixture", "-photosModels", state]
            + (size.map { ["-UIPreferredContentSizeCategoryName", $0] } ?? []) + more
        app.launch()
    }

    private func element(_ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    private func openModels() -> Bool {
        let settings = app.buttons["library-settings"]
        guard settings.waitForExistence(timeout: 20) else { return false }
        settings.tap()
        guard app.navigationBars["Settings"].waitForExistence(timeout: 10) else { return false }
        // ⚠ At the largest text size the row starts below the screen, and a tap on it there does nothing.
        let models = element("settings-models")
        for _ in 0..<12 where !(models.exists && models.isHittable) { app.swipeUp(velocity: .slow) }
        guard models.exists, models.isHittable else { return false }
        models.tap()
        return app.navigationBars["Models"].waitForExistence(timeout: 10) && isFixture
    }

    /// ⚠ A state name the fixture does not know installs nothing, and the screen behind it would be audited.
    private var isFixture: Bool { element("models-probe-calls").waitForExistence(timeout: 5) }

    /// The screen of one feature, which `-photosModelsOpen feature` opens at launch.
    private func openFeature() -> Bool { element("feature-description").waitForExistence(timeout: 30) && isFixture }

    /// How much taller a row must be at the largest size to count as scaling. Body text grows 3.1 times,
    /// and a row adds padding that does not grow.
    private let grows: CGFloat = 1.5

    /// Every labelled element on screen, with its frame.
    private func labelled() throws -> [(label: String, frame: CGRect)] {
        var elements: [(String, CGRect)] = []
        func walk(_ node: XCUIElementSnapshot) {
            if !node.label.isEmpty { elements.append((node.label, node.frame)) }
            node.children.forEach(walk)
        }
        walk(try app.snapshot())
        return elements
    }

    private func line(_ name: String, _ issue: XCUIAccessibilityAuditIssue) -> String {
        "\(name): \(issue.compactDescription) on " + (issue.element.map { "\"\($0.label)\" (\($0.identifier))" } ?? "<no element>: \(issue.detailedDescription)")
    }

    private func attach(_ name: String) {
        let shot = XCTAttachment(screenshot: app.screenshot())
        shot.name = name
        shot.lifetime = .keepAlways
        add(shot)
    }

    /// What one size of one state came to.
    private struct Audited {
        /// Findings that stand.
        var issues: [String] = []
        /// Contrast on a row that a bar covers.
        var covered: [(line: String, label: String)] = []
        /// Rows the audit says do not scale, with their height at this size.
        var unscaled: [(line: String, label: String, height: CGFloat)] = []
        /// Contrast on something the audit does not name.
        var unnamed: [String] = []
        /// Whether any contrast finding was made at all.
        var contrastFailed = false
        /// Whether a bar covers a labelled row, in whole or in part.
        var isCut = false
        /// Rows in full view with nothing said of their contrast.
        var readable: Set<String> = []
    }

    private func audited(_ name: String) throws -> Audited {
        var result = Audited()
        var contrast: Set<String> = []
        let clear = app.navigationBars.firstMatch.frame.maxY...app.tabBars.firstMatch.frame.minY
        func isClear(_ frame: CGRect) -> Bool { clear.contains(frame.minY) && clear.contains(frame.maxY) }
        let elements = try labelled()
        try app.performAccessibilityAudit { issue in
            // ⚠ The fixture's own controls (`models-probe-*`) are not in a shipped build.
            if issue.element?.identifier.hasPrefix("models-probe-") == true { return true }
            let line = self.line(name, issue)
            if issue.auditType == .contrast { result.contrastFailed = true }
            if issue.auditType == .contrast, let label = issue.element?.label { contrast.insert(label) }
            if let element = issue.element, issue.auditType == .contrast, !isClear(element.frame) {
                result.covered.append((line, element.label))
            } else if let element = issue.element, issue.auditType == .dynamicType {
                result.unscaled.append((line, element.label, element.frame.height))
            } else if issue.element == nil, issue.auditType == .contrast {
                result.unnamed.append(line)
            } else {
                result.issues.append(line)
            }
            return true
        }
        let bar = app.tabBars.firstMatch
        let own = Set(bar.descendants(matching: .any).allElementsBoundByIndex.map(\.label))
        result.isCut = elements.contains { !own.contains($0.label) && $0.frame.minY > clear.lowerBound && $0.frame.minY < bar.frame.maxY && $0.frame.maxY > clear.upperBound }
        result.readable = Set(elements.filter { isClear($0.frame) }.map(\.label)).subtracting(contrast)
        return result
    }

    /// The least height at which each of `labels` is seen, from the top of the list to its end.
    private func heights(of labels: Set<String>) throws -> [String: CGFloat] {
        var heights: [String: CGFloat] = [:]
        var before: [CGRect] = []
        for _ in 0..<12 {
            let elements = try labelled()
            for (label, frame) in elements where labels.contains(label) { heights[label] = min(heights[label] ?? .infinity, frame.height) }
            if labels.isSubset(of: heights.keys) || elements.map(\.frame) == before { break }
            before = elements.map(\.frame)
            app.swipeUp(velocity: .slow)
        }
        return heights
    }

    /// Both sizes of each state; every issue that stands, one line each.
    private func audit(_ states: [String], _ more: [String] = [], open: (() -> Bool)? = nil) -> [String] {
        let open = open ?? openModels
        var issues: [String] = []
        for state in states {
            do {
                launch(state, size: nil, ["-photosModelsBare"] + more)
                defer { app.terminate() }
                guard open() else {
                    issues.append("\(state)@default: the screen did not open")
                    continue
                }
                let normal = try audited("\(state)@default")
                // Nothing to compare a covered row with here: at this size it stands.
                var found = normal.issues + normal.unnamed + normal.covered.map(\.line)
                if !found.isEmpty { attach("\(state)@default") }
                app.terminate()

                launch(state, size: largest, ["-photosModelsBare"] + more)
                guard open() else {
                    issues += found + ["\(state)@AX5: the screen did not open"]
                    continue
                }
                let large = try audited("\(state)@AX5")
                let standing = large.issues + large.unscaled.map(\.line) +
                    (large.isCut && !normal.contrastFailed ? [] : large.unnamed) +
                    large.covered.filter { !normal.readable.contains($0.label) }.map(\.line)
                if !standing.isEmpty { attach("\(state)@AX5") }
                found += standing
                let tall = try heights(of: Set(normal.unscaled.map(\.label)))
                for row in normal.unscaled {
                    if let height = tall[row.label], height >= grows * row.height { continue }
                    found.append("\(row.line): \(row.height) pt tall, and \(tall[row.label].map { "\($0)" } ?? "not found") at the largest size")
                }
                issues += found
            } catch {
                issues.append("\(state): the audit did not run: \(error)")
            }
        }
        return issues
    }

    /// Measures that the page behind the rows is drawn [dark] or light. ⚠ The iOS 27 simulator ignores
    /// `XCUIDevice.appearance`: dark comes from the fixture's `-photosDark`, and a dark case over a light
    /// screen would pass having shown nothing.
    private func assertPage(dark: Bool) throws {
        let grey = try pageGrey(dark ? ["-photosDark"] : [])
        XCTAssertEqual(grey < 64, dark, "the page is drawn at grey \(grey), asked for \(dark ? "dark" : "light")")
    }

    private func pageGrey(_ more: [String]) throws -> UInt8 {
        launch("ready", size: nil, ["-photosModelsBare"] + more)
        defer { app.terminate() }
        XCTAssertTrue(openModels())
        let image = try XCTUnwrap(app.screenshot().image.cgImage)
        let dot = try XCTUnwrap(image.cropping(to: CGRect(x: 6, y: image.height / 2, width: 1, height: 1)))
        let context = try XCTUnwrap(CGContext(data: nil, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 1,
                                              space: CGColorSpaceCreateDeviceGray(), bitmapInfo: CGImageAlphaInfo.none.rawValue))
        context.draw(dot, in: CGRect(x: 0, y: 0, width: 1, height: 1))
        return try XCTUnwrap(context.data).load(as: UInt8.self)
    }

    private func assertNone(_ issues: [String]) {
        XCTAssertTrue(issues.isEmpty, "\(issues.count) accessibility issue(s):\n" + issues.joined(separator: "\n"))
    }

    func testEveryModelsStatePassesTheAuditAtDefaultAndLargestText() throws {
        let part = (ProcessInfo.processInfo.environment["MODELS_AUDIT_PART"] ?? "1/1").split(separator: "/").compactMap { Int($0) }
        guard part.count == 2, part[1] > 0, (1...part[1]).contains(part[0]) else { return XCTFail("MODELS_AUDIT_PART is not n/m") }
        try assertPage(dark: false)
        assertNone(audit(states.enumerated().filter { $0.offset % part[1] == part[0] - 1 }.map(\.element)))
    }

    /// The screen of one feature: its description, this device and the others, and *Turn off everywhere*.
    func testTheFeatureScreenPassesTheAuditAtDefaultAndLargestText() throws {
        try assertPage(dark: false)
        assertNone(audit(["readyOn", "rosterUnreadable"], ["-photosModelsOpen", "feature"], open: openFeature))
    }

    /// Dark appearance has its own colours: states that between them draw every kind of text and button.
    func testTheModelsColoursPassTheAuditInDarkAppearance() throws {
        try assertPage(dark: true)
        assertNone(audit(["notConnected", "checkPaused", "updating", "readyOn"], ["-photosDark"]))
    }

    /// Raises the feature question as `ModelsUITests` raises it, by a download that became usable, and
    /// returns the height of each of its texts and buttons.
    private func raiseQuestion(size: String?) throws -> [String: CGFloat] {
        launch("absent", size: size)
        XCTAssertTrue(openModels())
        let download = app.buttons["models-action-DOWNLOAD-siglip-base-patch16-256-multilingual"]
        XCTAssertTrue(download.waitForExistence(timeout: 10))
        download.tap()
        for _ in 0..<4 { app.buttons["models-probe-advance"].tap() }
        let alert = app.alerts.firstMatch
        XCTAssertTrue(alert.waitForExistence(timeout: 10), "the feature question")
        var heights: [String: CGFloat] = [:]
        for part in alert.staticTexts.allElementsBoundByIndex + alert.buttons.allElementsBoundByIndex { heights[part.label] = part.frame.height }
        return heights
    }

    /// ⚠ The question is the system's alert, whose labels the audit calls partially unsupported at the
    /// largest size. Accepted for a `UILabel` alone (the app's own text is never one), and only after
    /// every text and button of the alert has been measured to grow.
    func testTheFeatureQuestionPassesTheAuditAtLargestText() throws {
        XCUIDevice.shared.appearance = .light
        let normal = try raiseQuestion(size: nil)
        app.terminate()
        let large = try raiseQuestion(size: largest)
        XCTAssertGreaterThanOrEqual(normal.count, 4, "the title, the sentence and two buttons")
        for (label, height) in normal {
            XCTAssertGreaterThanOrEqual(large[label] ?? 0, grows * height, "\"\(label)\" does not grow")
        }
        var issues: [String] = []
        try app.performAccessibilityAudit { issue in
            if issue.element?.identifier.hasPrefix("models-probe-") == true { return true }
            if issue.auditType == .dynamicType, issue.detailedDescription.contains("UILabel") { return true }
            issues.append(self.line("featureQuestion@AX5", issue))
            return true
        }
        if !issues.isEmpty { attach("featureQuestion@AX5") }
        assertNone(issues)
    }
}
