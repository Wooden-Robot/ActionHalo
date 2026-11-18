import Cocoa
import XCTest
@testable import ActionHalo

final class MenuCopyTests: GlobalStateTestCase {
    @MainActor
    func testExplicitCopyUsesCapturedTextAfterFocusChangesAndHonorsCurrentMenuSettings() throws {
        let config = try JSONDecoder().decode(PluginConfig.self, from: Data(
            #"{"name":"Copy","identifier":"com.actionhalo.copy","action":{"type":"copy"}}"#.utf8
        ))
        let plugin = Plugin(config: config, directoryURL: URL(fileURLWithPath: "/tmp/copy-test"))
        let sourceApp = "com.actionhalo.tests.copy-source"
        let manager = PluginManager.shared
        let originalPlugins = manager.plugins
        defer { manager.plugins = originalPlugins }
        isolateStandardUserDefaults(keys: [PluginManager.perAppDisabledPluginsKey, AppExclusionStore.defaultsKey])
        let pasteboard = NSPasteboard.general
        let snapshot = try XCTUnwrap(AccessibilityManager.capturePasteboardSnapshot(from: pasteboard))
        var ownedState: AccessibilityManager.PasteboardState?
        defer {
            if let ownedState {
                _ = AccessibilityManager.restorePasteboardSnapshot(snapshot, to: pasteboard, ifCurrentStateMatches: ownedState)
            }
            snapshot.discardTemporaryFiles()
        }

        let text = "  已选文字 👩🏽‍💻\ne\u{301}\t"
        func check(_ action: RadialMenuAction, copies: Bool, line: UInt = #line) {
            pasteboard.declareTypes([.string], owner: nil)
            XCTAssertTrue(pasteboard.setString("previous clipboard", forType: .string))
            let delegate = AppDelegate()
            // The ring can still be clicked while macOS restores the source app's focus.
            delegate.handleMenuAction(
                RadialMenuItem(title: "Copy", iconName: "doc.on.doc", action: action),
                text: text,
                sourceAppBundleID: sourceApp,
                targetProcessIdentifier: .max,
                targetFocusedElement: nil
            )
            let state = AccessibilityManager.stablePasteboardState(
                readChangeCount: { pasteboard.changeCount },
                readString: { pasteboard.string(forType: .string) }
            )
            if state?.string == text || state?.string == "previous clipboard" { ownedState = state }
            XCTAssertEqual(state?.string.map { Array($0.utf8) }, Array((copies ? text : "previous clipboard").utf8), line: line)
        }

        check(.builtIn(.copy), copies: true)
        let reloaded = Plugin(config: config, directoryURL: plugin.directoryURL)
        manager.plugins = [reloaded]
        check(.plugin(plugin), copies: true)
        manager.setPluginEnabled(plugin.id, enabled: false, forAppBundleID: sourceApp)
        check(.plugin(plugin), copies: false)
        manager.setPluginEnabled(plugin.id, enabled: true, forAppBundleID: sourceApp)
        AppExclusionStore.setExcludedApps([sourceApp])
        check(.plugin(plugin), copies: false)
        AppExclusionStore.setExcludedApps([])
        reloaded.isEnabled = false
        check(.plugin(plugin), copies: false)
        var edited = config
        edited.filter = PluginFilter(minLength: 100)
        manager.plugins = [Plugin(config: edited, directoryURL: plugin.directoryURL)]
        check(.plugin(plugin), copies: false)
        manager.plugins = []
        check(.plugin(plugin), copies: false)
    }
}
