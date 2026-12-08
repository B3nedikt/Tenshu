import XCTest

/// Settings → Models under Apple's accessibility audit (`ios-on-device-inference.md` §14.18.7 items 19
/// and 24; `pio7-phone-session.md` item 9): every fixture state, at the default text size and at the
/// largest accessibility size, and the feature question. ⚠ Run by hand, as the rest of this target is.
///
/// ⚠⚠ Every issue of every state is collected before the case fails, so one run names all of them.
/// The audit checks what VoiceOver and Dynamic Type users meet: elements with no label, text clipped
/// or not scaling, too-small hit regions, contrast, elements a VoiceOver user cannot reach.
@available(iOS 17.0, *)
final class ModelsAccessibilityUITests: XCTestCase {

    private var app: XCUIApplication!

    /// Every state `ModelsUITests` walks, in its order.
    private let states: [String] = ["loading", "notConnected", "installedUnreadable", "catalogUnavailable", "nothingPublished", "notOfferedOs", "notOfferedMemory", "absent", "needsSpace", "downloadFailed", "integrityFailed", "fetching", "fetchingNoWifi", "pausedForSpace", "journalUnreadable", "preparing", "prepareFailed", "incomplete", "checking", "checkPaused", "installFailed", "ready", "readyOn", "updateAvailable", "updating", "unsuitable", "freeSpaceUnknown", "pausedFreeSpaceUnknown", "pausedNoTransport", "pausedTransfersUnknown", "pausedStoreRefused", "fetchFailed", "preparingUnreadable", "checkRetried", "noProbe", "checkUnreadable", "catalogFailedReady", "stoppedLoading", "absentUnsuitable", "absentStoppedLoading", "stillStarting", "refusedLate"]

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
        element("settings-models").tap()
        return app.navigationBars["Models"].waitForExistence(timeout: 10)
    }

    /// Audits what is on screen and returns each issue as one line, never failing on its own.
    private func audit(_ name: String) -> [String] {
        var found: [String] = []
        do {
            try app.performAccessibilityAudit { issue in
                // ⚠ The fixture's own controls (`models-probe-*`) are not in a shipped build.
                if issue.element?.identifier.hasPrefix("models-probe-") == true { return true }
                let what = issue.element.map { "\"\($0.label)\" (\($0.identifier))" } ?? "<no element>"
                found.append("\(name): \(issue.compactDescription) on \(what)")
                return true
            }
        } catch {
            found.append("\(name): the audit did not run: \(error)")
        }
        if !found.isEmpty {
            let shot = XCTAttachment(screenshot: app.screenshot())
            shot.name = name
            shot.lifetime = .keepAlways
            add(shot)
        }
        return found
    }

    func testEveryModelsStatePassesTheAuditAtDefaultAndLargestText() throws {
        guard #available(iOS 17, *) else { throw XCTSkip("performAccessibilityAudit needs iOS 17") }
        var issues: [String] = []
        for size in [nil, largest] {
            for state in states {
                let name = "\(state)@\(size == nil ? "default" : "AX5")"
                launch(state, size: size)
                if openModels() {
                    issues += audit(name)
                } else {
                    issues.append("\(name): Settings → Models did not open")
                }
                app.terminate()
            }
        }
        XCTAssertTrue(issues.isEmpty, "\(issues.count) accessibility issue(s):\n" + issues.joined(separator: "\n"))
    }

    /// The feature question, raised as `ModelsUITests` raises it: a download that became usable.
    func testTheFeatureQuestionPassesTheAuditAtLargestText() throws {
        guard #available(iOS 17, *) else { throw XCTSkip("performAccessibilityAudit needs iOS 17") }
        launch("absent", size: largest)
        XCTAssertTrue(openModels())
        let download = app.buttons["models-action-DOWNLOAD-siglip-base-patch16-256-multilingual"]
        XCTAssertTrue(download.waitForExistence(timeout: 10))
        download.tap()
        for _ in 0..<4 { app.buttons["models-probe-advance"].tap() }
        XCTAssertTrue(app.alerts.firstMatch.waitForExistence(timeout: 10), "the feature question")
        let issues = audit("featureQuestion@AX5")
        XCTAssertTrue(issues.isEmpty, "\(issues.count) accessibility issue(s):\n" + issues.joined(separator: "\n"))
    }
}
