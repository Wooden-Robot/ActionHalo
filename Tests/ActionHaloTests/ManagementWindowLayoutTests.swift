import AppKit
import XCTest
@testable import ActionHalo

@MainActor
final class ManagementWindowLayoutTests: GlobalStateTestCase {
    func testRestoreTargetsOnlyTheDisplayedAppOverrideAfterFiltering() throws {
        isolateStandardUserDefaults(keys: [PluginManager.perAppDisabledPluginsKey])
        let manager = PluginManager.shared
        let app = "com.actionhalo.tests.filter-app"
        let first = "com.actionhalo.tests.alpha"
        let second = "com.actionhalo.tests.beta"
        manager.setPluginEnabled(first, enabled: false, forAppBundleID: app)
        manager.setPluginEnabled(second, enabled: false, forAppBundleID: app)
        let controller = PerAppOverridesWindow()
        defer { controller.close() }
        let window = try XCTUnwrap(controller.window)
        window.orderBack(nil)
        let content = try XCTUnwrap(window.contentView)
        let search = try XCTUnwrap(content.subviews.compactMap { $0 as? NSSearchField }.first)
        let scroll = try XCTUnwrap(content.subviews.compactMap { $0 as? NSScrollView }.first)
        let table = try XCTUnwrap(scroll.documentView as? NSTableView)
        func firstButton() throws -> NSButton {
            let cell = try XCTUnwrap(table.view(atColumn: 0, row: 0, makeIfNecessary: true))
            return try XCTUnwrap(cell.subviews.compactMap { $0 as? NSButton }.first)
        }

        let stale = try firstButton()
        search.stringValue = second
        controller.controlTextDidChange(Notification(name: NSControl.textDidChangeNotification, object: search))
        let current = try firstButton()
        XCTAssertFalse(current === stale)
        stale.performClick(nil)
        XCTAssertEqual(manager.disabledPluginIDs(forAppBundleID: app), [first, second])
        XCTAssertTrue(current.accessibilityLabel()?.contains(second) == true)
        XCTAssertTrue(current.accessibilityLabel()?.contains(app) == true)

        XCTAssertTrue(window.makeFirstResponder(current))
        current.performClick(nil)
        XCTAssertEqual(manager.disabledPluginIDs(forAppBundleID: app), [first])
        XCTAssertTrue(window.firstResponder === search || window.firstResponder === search.currentEditor())
    }

    func testRemovingADisabledAppPreservesChangesMadeSinceTheListOpened() throws {
        isolateStandardUserDefaults(keys: [AppExclusionStore.defaultsKey])
        let first = "com.actionhalo.tests.first"
        let second = "com.actionhalo.tests.second"
        let added = "com.actionhalo.tests.added"
        AppExclusionStore.setExcludedApps([first, second])
        let controller = BlacklistWindow()
        defer { controller.close() }
        let window = try XCTUnwrap(controller.window)
        window.orderBack(nil)
        let content = try XCTUnwrap(window.contentView)
        let scroll = try XCTUnwrap(content.subviews.compactMap { $0 as? NSScrollView }.first)
        let table = try XCTUnwrap(scroll.documentView as? NSTableView)
        let cell = try XCTUnwrap(table.view(atColumn: 0, row: 0, makeIfNecessary: true))
        let remove = try XCTUnwrap(cell.subviews.compactMap { $0 as? NSButton }.first)

        AppExclusionStore.setExcludedApps([first.uppercased(), added])
        XCTAssertTrue(window.makeFirstResponder(remove))
        remove.performClick(nil)

        XCTAssertEqual(AppExclusionStore.excludedApps(), [added])
        XCTAssertEqual(table.numberOfRows, 1)
        let currentCell = try XCTUnwrap(table.view(atColumn: 0, row: 0, makeIfNecessary: true))
        let currentButton = try XCTUnwrap(currentCell.subviews.compactMap { $0 as? NSButton }.first)
        XCTAssertTrue(currentButton.accessibilityLabel()?.contains(added) == true)
        XCTAssertTrue(window.firstResponder === currentButton)
        currentButton.performClick(nil)
        XCTAssertTrue(AppExclusionStore.excludedApps().isEmpty)
        let addButton = try XCTUnwrap(content.subviews.compactMap { $0 as? NSButton }.first)
        XCTAssertTrue(window.firstResponder === addButton)
    }

    func testHeadersStayVisibleAndAnchoredWhenManagementWindowsResize() throws {
        let controllers: [NSWindowController] = [
            CurrentAppPluginsWindow(appName: "Test App", bundleID: "com.test.layout"),
            PerAppOverridesWindow(),
            BlacklistWindow(),
            DiagnosticsWindow()
        ]
        defer { controllers.forEach { $0.close() } }

        for controller in controllers {
            let window = try XCTUnwrap(controller.window)
            let contentView = try XCTUnwrap(window.contentView)
            let scrollView = try XCTUnwrap(contentView.subviews.compactMap { $0 as? NSScrollView }.first)
            let originalSize = contentView.bounds.size
            let headers = contentView.subviews.filter { $0 !== scrollView }.map {
                (view: $0, topInset: contentView.bounds.maxY - $0.frame.maxY,
                 rightInset: contentView.bounds.maxX - $0.frame.maxX)
            }
            XCTAssertFalse(headers.isEmpty)
            XCTAssertEqual(window.contentMinSize, originalSize)

            for size in [
                NSSize(width: originalSize.width + 120, height: originalSize.height + 100),
                originalSize
            ] {
                window.setContentSize(size)
                contentView.layoutSubtreeIfNeeded()

                for header in headers {
                    XCTAssertTrue(contentView.bounds.contains(header.view.frame), window.title)
                    XCTAssertFalse(scrollView.frame.intersects(header.view.frame), window.title)
                    XCTAssertEqual(
                        contentView.bounds.maxY - header.view.frame.maxY,
                        header.topInset, accuracy: 0.01, window.title
                    )
                    XCTAssertEqual(
                        contentView.bounds.maxX - header.view.frame.maxX,
                        header.rightInset, accuracy: 0.01, window.title
                    )
                }
            }
        }
    }
}
