import XCTest
@testable import ActionHalo

@MainActor
func makeTestMenuController() throws -> StatusBarController {
    let suite = UUID().uuidString
    let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    let controller = StatusBarController()
    let driver = UpdateCheckerTests.FakeUpdateDriver(automaticallyChecksForUpdates: false)
    controller.updateChecker = UpdateChecker(driver: driver, defaults: defaults)
    controller.setup()
    return controller
}

@MainActor
final class StatusBarControllerTests: GlobalStateTestCase {
    func testExcludeCommandAppliesToTheApplicationNamedInTheMenu() throws {
        isolateStandardUserDefaults(keys: [AppExclusionStore.defaultsKey])
        let controller = try makeTestMenuController()
        let bundleID = "com.test.menu-target.\(UUID().uuidString)"
        controller.updateCurrentAppItems(name: "Fixture Reader", bundleID: bundleID)
        let menu = try XCTUnwrap(controller.mainMenu)
        let item = try XCTUnwrap(menu.item(withTitle: String(format: "Disable in %@".localized, "Fixture Reader")))
        _ = try XCTUnwrap(item.representedObject)
        menu.performActionForItem(at: menu.index(of: item))
        XCTAssertTrue(AppExclusionStore.isExcluded(bundleID))
        menu.performActionForItem(at: menu.index(of: item))
        XCTAssertTrue(AppExclusionStore.isExcluded(bundleID))
        controller.updateCurrentAppItems(name: nil, bundleID: nil)
        XCTAssertTrue(item.isHidden)
        XCTAssertNil(item.representedObject)
    }

    func testHotkeyRegistrationFailureIsPresentedAndSuccessfulRegistrationStaysQuiet() {
        let controller = StatusBarController()
        var alerts: [NSAlert] = []
        controller.presentHotkeyRegistrationIssues([]) { alerts.append($0) }
        XCTAssertTrue(alerts.isEmpty)

        let issue = HotkeyManager.RegistrationIssue(
            kind: .registerFailed(-9878),
            message: "The menu shortcut is already in use."
        )
        controller.presentHotkeyRegistrationIssues([issue]) { alerts.append($0) }

        XCTAssertEqual(alerts.count, 1)
        XCTAssertEqual(alerts.first?.messageText, "Hotkey Registration Failed".localized)
        XCTAssertEqual(alerts.first?.informativeText, issue.message)
        XCTAssertEqual(alerts.first?.alertStyle, .warning)
        XCTAssertEqual(alerts.first?.buttons.first?.title, "OK".localized)
    }

    func testLaunchAgentPlistUsesBundleIdentifierInsteadOfBundlePath() {
        let plist = StatusBarController.launchAgentPlist(bundleIdentifier: "com.actionhalo.app")

        XCTAssertTrue(plist.contains("<string>/usr/bin/open</string>"))
        XCTAssertTrue(plist.contains("<string>-b</string>"))
        XCTAssertTrue(plist.contains("<string>com.actionhalo.app</string>"))
        XCTAssertFalse(plist.contains(Bundle.main.bundlePath))
    }

    func testClosedAttachedMenuIsDetachedEvenAfterMainMenuWasRebuilt() {
        let attachedMenu = NSMenu()
        let rebuiltMenu = NSMenu()

        XCTAssertTrue(
            StatusBarController.shouldDetachStatusMenu(
                attachedMenu: attachedMenu,
                closedMenu: attachedMenu
            )
        )
        XCTAssertFalse(
            StatusBarController.shouldDetachStatusMenu(
                attachedMenu: rebuiltMenu,
                closedMenu: attachedMenu
            )
        )
    }

    func testBaseStatusIconTracksEnabledState() throws {
        let enabledImage = StatusBarController.baseStatusIconImage(isEnabled: true)
        let disabledImage = StatusBarController.baseStatusIconImage(isEnabled: false)

        XCTAssertEqual(enabledImage.size, NSSize(width: 18, height: 18))
        XCTAssertEqual(disabledImage.size, NSSize(width: 18, height: 18))
        XCTAssertTrue(enabledImage.isTemplate)
        XCTAssertTrue(disabledImage.isTemplate)
        XCTAssertEqual(enabledImage.accessibilityDescription, "ActionHalo")
        XCTAssertNotEqual(
            try XCTUnwrap(enabledImage.tiffRepresentation),
            try XCTUnwrap(disabledImage.tiffRepresentation)
        )
    }

    func testEnabledStateDefaultsToTrue() throws {
        let suiteName = "StatusBarControllerTests.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }

        XCTAssertTrue(StatusBarController.enabledState(userDefaults: defaults))
    }

    func testEnabledStateReadsActionHaloPreference() throws {
        let suiteName = "StatusBarControllerTests.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }
        defaults.set(false, forKey: "ActionHaloEnabled")

        XCTAssertFalse(StatusBarController.enabledState(userDefaults: defaults))
    }

    func testEnabledStateWritesActionHaloPreference() throws {
        let suiteName = "StatusBarControllerTests.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }

        StatusBarController.persistEnabledState(false, userDefaults: defaults)

        XCTAssertEqual(defaults.object(forKey: "ActionHaloEnabled") as? Bool, false)
    }
}
