import Darwin
import XCTest
@testable import ActionHalo

private final class ThreadRecordingFileManager: FileManager, @unchecked Sendable {
    private let stateLock = NSLock()
    private var recordedMainThreadState: Bool?

    var discoveryRanOnMainThread: Bool? {
        stateLock.lock()
        defer { stateLock.unlock() }
        return recordedMainThreadState
    }

    override func contentsOfDirectory(
        at url: URL,
        includingPropertiesForKeys keys: [URLResourceKey]?,
        options mask: DirectoryEnumerationOptions = []
    ) throws -> [URL] {
        stateLock.lock()
        recordedMainThreadState = Thread.isMainThread
        stateLock.unlock()
        return []
    }
}

private final class BlockingPluginSaveFileManager: FileManager, @unchecked Sendable {
    let didStagePackage = DispatchSemaphore(value: 0)
    let resumeSave = DispatchSemaphore(value: 0)

    override func copyItem(at sourceURL: URL, to destinationURL: URL) throws {
        try super.copyItem(at: sourceURL, to: destinationURL)
        if destinationURL.lastPathComponent.hasPrefix(".save-") {
            didStagePackage.signal()
            guard resumeSave.wait(timeout: .now() + 10) == .success else {
                throw CocoaError(.fileWriteUnknown)
            }
        }
    }
}

@MainActor
private final class SuspendedClipboardSearchPort: TelegramSearchDesktopPort {
    let pasteboard = NSPasteboard(name: .init(UUID().uuidString))
    var resume: CheckedContinuation<Void, Never>?
    private(set) var openCallCount = 0
    private var query = ""

    func openGlobalSearch() async -> TelegramSearchOpenResult {
        openCallCount += 1
        return Task.isCancelled ? .failed(.targetChanged) : .ready
    }

    func replaceQuery(_ query: String, using method: TelegramSearchInputMethod) async -> TelegramSearchDeliveryResult {
        guard method == .clipboard else { return .unavailable }
        self.query = query
        let original = pasteboard.string(forType: .string) ?? ""
        pasteboard.clearContents()
        pasteboard.setString(query, forType: .string)
        defer {
            pasteboard.clearContents()
            pasteboard.setString(original, forType: .string)
        }
        await withCheckedContinuation { resume = $0 }
        return Task.isCancelled ? .failed(.targetChanged) : .delivered
    }

    func readQuery() async -> TelegramSearchReadback? {
        .init(text: query, verification: .clipboardReadback)
    }
}

final class PluginManagerTests: GlobalStateTestCase {
    private var temporaryDirectories: [URL] = []
    private let defaultsKeys = [
        "maxRadialMenuItems",
        "disabledPlugins",
        "userEnabledPlugins",
        "deletedBuiltInPlugins",
        "pluginOrder",
        PluginManager.perAppDisabledPluginsKey,
        PluginManager.trustedPluginFingerprintsKey,
        PluginManager.verbosePluginLoggingKey,
    ]
    
    override func setUp() {
        super.setUp()
        isolateStandardUserDefaults(keys: defaultsKeys)
        let userPluginsURL = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        PluginManager.shared.userPluginsDirectoryOverride = userPluginsURL
        temporaryDirectories.append(userPluginsURL)
    }
    
    override func tearDown() {
        for url in temporaryDirectories {
            try? FileManager.default.removeItem(at: url)
        }
        temporaryDirectories.removeAll()
        PluginManager.shared.userPluginsDirectoryOverride = nil
        super.tearDown()
    }
    
    func testMaxRadialMenuItemsSettingIsApplied() {
        // Prepare some dummy plugins in the manager
        let manager = PluginManager.shared
        manager.plugins.removeAll() // Clear any system-loaded plugins
        
        // Add 20 mock plugins
        for i in 1...20 {
            let json = "{\"name\": \"Test " + String(i) + "\", \"identifier\": \"com.test.plugin" + String(i) + "\", \"action\": { \"type\": \"url\", \"url\": \"https://example.com\" }, \"icon\": \"star\", \"order\": " + String(i) + "}"
            let config = try! JSONDecoder().decode(PluginConfig.self, from: json.data(using: .utf8)!)
            let plugin = Plugin(config: config, directoryURL: URL(fileURLWithPath: ""))
            plugin.isEnabled = true
            manager.plugins.append(plugin)
        }
        
        // The plugin manager should return all enabled plugins for menu presentation.
        // Actual page-size truncation happens inside RadialMenuWindow pagination.
        UserDefaults.standard.set(0, forKey: "maxRadialMenuItems")
        var available = manager.presentationPlugins(appBundleID: nil)
        XCTAssertEqual(available.count, 20, "PluginManager should not pre-truncate plugin lists")
        
        // Changing page-size settings should not affect the source plugin list length.
        UserDefaults.standard.set(6, forKey: "maxRadialMenuItems")
        available = manager.presentationPlugins(appBundleID: nil)
        XCTAssertEqual(available.count, 20, "Page-size settings should not truncate the manager output")
        
        // Pagination still consumes the full ordered list.
        UserDefaults.standard.set(16, forKey: "maxRadialMenuItems")
        available = manager.presentationPlugins(appBundleID: nil)
        XCTAssertEqual(available.count, 20, "Larger page-size settings should also preserve the full list")
    }
    
    func testPresentationPluginsIgnoresTextMatchButRespectsEnabledState() {
        let manager = PluginManager.shared
        manager.plugins.removeAll()
        
        let jsonEnabled = "{\"name\": \"Enabled\", \"identifier\": \"com.test.enabled\", \"action\": { \"type\": \"url\", \"url\": \"https://example.com\" }, \"icon\": \"star\", \"order\": 1}"
        let configEnabled = try! JSONDecoder().decode(PluginConfig.self, from: jsonEnabled.data(using: .utf8)!)
        let pluginEnabled = Plugin(config: configEnabled, directoryURL: URL(fileURLWithPath: ""))
        pluginEnabled.isEnabled = true
        manager.plugins.append(pluginEnabled)
        
        let jsonDisabled = "{\"name\": \"Disabled\", \"identifier\": \"com.test.disabled\", \"action\": { \"type\": \"url\", \"url\": \"https://example.com\" }, \"icon\": \"star\", \"order\": 2}"
        let configDisabled = try! JSONDecoder().decode(PluginConfig.self, from: jsonDisabled.data(using: .utf8)!)
        let pluginDisabled = Plugin(config: configDisabled, directoryURL: URL(fileURLWithPath: ""))
        pluginDisabled.isEnabled = false // Explicitly disabled
        manager.plugins.append(pluginDisabled)
        
        // 1. Fetch presentation plugins
        let available = manager.presentationPlugins(appBundleID: nil)
        
        // 2. Validate
        XCTAssertEqual(available.count, 1, "Should only return 1 enabled plugin")
        XCTAssertEqual(available.first?.id, "com.test.enabled", "Disabled plugin should be filtered out entirely")
        
        // Note: the `isMatch` filtering on the text string happens *purely* in the UI to gray out matches
        // which we'll test in RadialMenuItemTests.
    }
    
    func testPresentationPluginsKeepsEnabledPluginsEvenWhenFilterDoesNotMatch() {
        let manager = PluginManager.shared
        manager.plugins.removeAll()
        
        let matchingJSON = #"{"name":"Match","identifier":"com.test.match","action":{"type":"url","url":"https://example.com"},"icon":"star","order":1,"filter":{"regex":"^https://","apps":["com.apple.Safari"]}}"#
        let nonMatchingJSON = #"{"name":"NoMatch","identifier":"com.test.nomatch","action":{"type":"url","url":"https://example.com"},"icon":"star","order":2,"filter":{"regex":"^[0-9]+$"}}"#
        
        let matchingConfig = try! JSONDecoder().decode(PluginConfig.self, from: Data(matchingJSON.utf8))
        let nonMatchingConfig = try! JSONDecoder().decode(PluginConfig.self, from: Data(nonMatchingJSON.utf8))
        
        let matchingPlugin = Plugin(config: matchingConfig, directoryURL: URL(fileURLWithPath: ""))
        let nonMatchingPlugin = Plugin(config: nonMatchingConfig, directoryURL: URL(fileURLWithPath: ""))
        
        manager.plugins = [matchingPlugin, nonMatchingPlugin]
        
        let available = manager.presentationPlugins(appBundleID: "com.apple.Safari")
        
        XCTAssertEqual(available.map(\.id), ["com.test.match", "com.test.nomatch"])
    }

    @MainActor
    func testChangingOnePluginPreservesUnavailablePluginsEnabledPreferences() async throws {
        let manager = PluginManager.shared
        var packages: [URL] = []
        var originalConfigs: [Data] = []
        for (index, defaultDisabled) in [false, true, false].enumerated() {
            let package = manager.userPluginsURL.appendingPathComponent("State\(index).actionhaloext")
            try FileManager.default.createDirectory(at: package, withIntermediateDirectories: true)
            let data = Data("""
            {"name":"State \(index)","identifier":"com.test.state.\(index)","isDefaultDisabled":\(defaultDisabled),"action":{"type":"copy"}}
            """.utf8)
            try data.write(to: package.appendingPathComponent("Config.json"))
            packages.append(package)
            originalConfigs.append(data)
        }
        func reload() async {
            let loaded = expectation(forNotification: PluginManager.pluginsReloadedNotification, object: manager)
            manager.reloadPlugins()
            await fulfillment(of: [loaded], timeout: 3)
        }
        await reload()
        manager.setPluginEnabled("com.test.state.0", enabled: false)
        manager.setPluginEnabled("com.test.state.1", enabled: true)

        for package in packages.prefix(2) {
            try Data("{".utf8).write(to: package.appendingPathComponent("Config.json"))
        }
        await reload()
        XCTAssertFalse(manager.plugins.contains { $0.id == "com.test.state.0" || $0.id == "com.test.state.1" })
        manager.setPluginEnabled("com.test.state.2", enabled: false)
        XCTAssertTrue(UserDefaults.standard.stringArray(forKey: "disabledPlugins")?.contains("com.test.state.0") == true)
        XCTAssertTrue(UserDefaults.standard.stringArray(forKey: "userEnabledPlugins")?.contains("com.test.state.1") == true)

        for index in 0..<2 {
            try originalConfigs[index].write(to: packages[index].appendingPathComponent("Config.json"))
        }
        await reload()
        XCTAssertFalse(try XCTUnwrap(manager.plugins.first { $0.id == "com.test.state.0" }).isEnabled)
        XCTAssertTrue(try XCTUnwrap(manager.plugins.first { $0.id == "com.test.state.1" }).isEnabled)
        XCTAssertFalse(try XCTUnwrap(manager.plugins.first { $0.id == "com.test.state.2" }).isEnabled)
    }
    
    func testPresentationPluginsKeepsAllEnabledPluginsVisible() {
        let manager = PluginManager.shared
        manager.plugins.removeAll()
        
        let openURLJSON = #"{"name":"Open URL","identifier":"com.actionhalo.open-url","action":{"type":"url","url":"{text}"},"icon":"link","order":70,"filter":{"minLength":5,"regex":"^(https?://|www\\.)[^ ]+"}}"#
        let revealPathJSON = #"{"name":"Reveal Path","identifier":"com.actionhalo.reveal-path","action":{"type":"reveal-path"},"icon":"folder","order":65,"filter":{"minLength":2,"regex":"^/.*$"}}"#
        let normalJSON = #"{"name":"Search","identifier":"com.test.search","action":{"type":"url","url":"https://example.com?q={text}"},"icon":"magnifyingglass","order":10}"#
        
        let openURLConfig = try! JSONDecoder().decode(PluginConfig.self, from: Data(openURLJSON.utf8))
        let revealPathConfig = try! JSONDecoder().decode(PluginConfig.self, from: Data(revealPathJSON.utf8))
        let normalConfig = try! JSONDecoder().decode(PluginConfig.self, from: Data(normalJSON.utf8))
        
        manager.plugins = [
            Plugin(config: normalConfig, directoryURL: URL(fileURLWithPath: "")),
            Plugin(config: revealPathConfig, directoryURL: URL(fileURLWithPath: "")),
            Plugin(config: openURLConfig, directoryURL: URL(fileURLWithPath: ""))
        ]
        
        let available = manager.presentationPlugins(appBundleID: nil)
        
        XCTAssertEqual(available.map(\.id), ["com.test.search", "com.actionhalo.reveal-path", "com.actionhalo.open-url"])
    }

    func testPresentationPluginsRespectsPerAppDisabledOverrides() {
        let manager = PluginManager.shared
        manager.plugins.removeAll()

        let first = makePlugin(name: "First", identifier: "com.test.first", order: 1, directory: "/tmp/first")
        let second = makePlugin(name: "Second", identifier: "com.test.second", order: 2, directory: "/tmp/second")
        manager.plugins = [first, second]

        manager.setPluginEnabled("com.test.second", enabled: false, forAppBundleID: "com.apple.Safari")

        let safariPlugins = manager.presentationPlugins(appBundleID: "com.apple.Safari")
        let finderPlugins = manager.presentationPlugins(appBundleID: "com.apple.finder")

        XCTAssertEqual(safariPlugins.map(\.id), ["com.test.first"])
        XCTAssertEqual(finderPlugins.map(\.id), ["com.test.first", "com.test.second"])
        XCTAssertEqual(manager.disabledPluginIDs(forAppBundleID: "com.apple.Safari"), ["com.test.second"])
    }

    func testVisibilityDiagnosticsExplainPerAppDisabledOverride() {
        let manager = PluginManager.shared
        manager.plugins.removeAll()

        let plugin = makePlugin(name: "Scoped", identifier: "com.test.scoped", order: 1, directory: "/tmp/scoped")
        manager.plugins = [plugin]
        manager.setPluginEnabled("com.test.scoped", enabled: false, forAppBundleID: "com.apple.Safari")

        let diagnostic = try! XCTUnwrap(manager.visibilityDiagnostics(for: "text", appBundleID: "com.apple.Safari").first)

        XCTAssertFalse(diagnostic.isVisible)
        XCTAssertEqual(diagnostic.reasons, [.disabledForApp("com.apple.Safari")])
    }

    func testBundleIDCaseVariantsShareOverridesAndCanBeRestoredTogether() {
        let manager = PluginManager.shared
        let app = "com.test.Reader"
        UserDefaults.standard.set([
            app: ["first", "both"], app.uppercased(): ["both", "second"], "com.test.other": ["first"]
        ], forKey: PluginManager.perAppDisabledPluginsKey)

        XCTAssertFalse(manager.isPluginEnabled("first", forAppBundleID: app.lowercased()))
        XCTAssertEqual(manager.disabledPluginIDs(forAppBundleID: app.lowercased()), ["both", "first", "second"])
        XCTAssertEqual(manager.perAppOverrideCount, 4)
        XCTAssertEqual(manager.allPerAppDisabledPluginOverrides().count, 4)
        manager.clearPerAppOverride(pluginID: "both", forAppBundleID: app.lowercased())
        XCTAssertTrue(manager.isPluginEnabled("both", forAppBundleID: app))
        XCTAssertEqual(manager.disabledPluginIDs(forAppBundleID: app.uppercased()), ["first", "second"])
        XCTAssertEqual(manager.disabledPluginIDs(forAppBundleID: "com.test.other"), ["first"])
    }

    func testAllPerAppDisabledPluginOverridesListsEveryScopedDisable() {
        let manager = PluginManager.shared
        manager.plugins.removeAll()

        manager.setPluginEnabled("com.test.first", enabled: false, forAppBundleID: "com.apple.Safari")
        manager.setPluginEnabled("com.test.second", enabled: false, forAppBundleID: "com.apple.finder")

        let overrides = manager.allPerAppDisabledPluginOverrides()
        XCTAssertEqual(manager.perAppOverrideCount, overrides.count)

        XCTAssertEqual(
            overrides,
            [
                .init(appBundleID: "com.apple.Safari", pluginID: "com.test.first"),
                .init(appBundleID: "com.apple.finder", pluginID: "com.test.second")
            ]
        )

        manager.clearPerAppOverride(pluginID: "com.test.first", forAppBundleID: "com.apple.Safari")
        XCTAssertEqual(manager.perAppOverrideCount, 1)
        XCTAssertEqual(
            manager.allPerAppDisabledPluginOverrides(),
            [.init(appBundleID: "com.apple.finder", pluginID: "com.test.second")]
        )
    }

    func testMergePluginsPreservingExistingPrefersUserPluginForDuplicateIdentifier() {
        let oldUserPlugin = makePlugin(
            name: "Old User Version",
            identifier: "com.test.duplicate",
            order: 1,
            directory: "/tmp/user"
        )
        let newBuiltInPlugin = makePlugin(
            name: "New Built-In Version",
            identifier: "com.test.duplicate",
            order: 99,
            directory: "/tmp/builtin"
        )

        let merged = PluginManager.mergePluginsPreservingExisting(
            user: [oldUserPlugin],
            builtIn: [newBuiltInPlugin]
        )

        XCTAssertEqual(merged.count, 1)
        XCTAssertEqual(merged.first?.name, "Old User Version")
        XCTAssertEqual(merged.first?.directoryURL.path, "/tmp/user")
    }

    func testMergePluginsUsesBundledTelegramUpdateForUnmodifiedLegacyCopy() throws {
        let legacyURL = try makeTelegramPluginBundle(
            scriptContent: legacyTelegramScriptSource()
        )
        let bundledURL = try makeNativeTelegramPluginBundle()
        let legacyPlugin = try XCTUnwrap(PluginLoader.load(from: legacyURL))
        let bundledPlugin = try XCTUnwrap(PluginLoader.load(from: bundledURL, source: .bundled))

        XCTAssertEqual(
            legacyPlugin.packageFingerprint,
            "5e555dfd46ce2366c04029b90c62cbd09dcafe22f2f5888bcdb7db1f0ab76978"
        )
        let merged = PluginManager.mergePluginsPreservingExisting(
            user: [legacyPlugin],
            builtIn: [bundledPlugin],
            builtInPluginsURL: bundledURL.deletingLastPathComponent()
        )

        XCTAssertEqual(merged.count, 1)
        XCTAssertEqual(merged.first?.directoryURL.path, bundledURL.path)
    }

    func testMergePluginsUsesBundledTelegramUpdateForEditorSavedLegacyCopy() throws {
        let legacyURL = try makeTelegramPluginBundle(
            scriptContent: legacyTelegramScriptSource().trimmingCharacters(in: .newlines),
            editorSavedConfig: true
        )
        let bundledURL = try makeNativeTelegramPluginBundle()
        let legacyPlugin = try XCTUnwrap(PluginLoader.load(from: legacyURL))
        let bundledPlugin = try XCTUnwrap(PluginLoader.load(from: bundledURL, source: .bundled))

        XCTAssertEqual(
            legacyPlugin.packageFingerprint,
            "e618036b5338937144d882f00d2a38bc7224a06a9fe3e485c9b17a8a8070f405"
        )
        let merged = PluginManager.mergePluginsPreservingExisting(
            user: [legacyPlugin],
            builtIn: [bundledPlugin],
            builtInPluginsURL: bundledURL.deletingLastPathComponent()
        )

        XCTAssertEqual(merged.count, 1)
        XCTAssertEqual(merged.first?.directoryURL.path, bundledURL.path)
    }

    func testMergePluginsPreservesTelegramOverrideWithAdditionalFile() throws {
        let legacyURL = try makeTelegramPluginBundle(
            scriptContent: legacyTelegramScriptSource()
        )
        try Data("user notes".utf8).write(
            to: legacyURL.appendingPathComponent("Notes.txt")
        )
        let bundledURL = try makeNativeTelegramPluginBundle()
        let customizedPlugin = try XCTUnwrap(PluginLoader.load(from: legacyURL))
        let bundledPlugin = try XCTUnwrap(PluginLoader.load(from: bundledURL, source: .bundled))

        let merged = PluginManager.mergePluginsPreservingExisting(
            user: [customizedPlugin],
            builtIn: [bundledPlugin],
            builtInPluginsURL: bundledURL.deletingLastPathComponent()
        )

        XCTAssertEqual(merged.count, 1)
        XCTAssertEqual(merged.first?.directoryURL.path, legacyURL.path)
    }

    func testMergePluginsPreservesTelegramOverrideWithUnknownConfigField() throws {
        let legacyURL = try makeTelegramPluginBundle(
            scriptContent: legacyTelegramScriptSource()
        )
        let configURL = legacyURL.appendingPathComponent("Config.json")
        var config = try XCTUnwrap(
            JSONSerialization.jsonObject(with: Data(contentsOf: configURL))
                as? [String: Any]
        )
        config["author"] = "User"
        try JSONSerialization.data(
            withJSONObject: config,
            options: [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes]
        ).write(to: configURL, options: .atomic)

        let bundledURL = try makeNativeTelegramPluginBundle()
        let customizedPlugin = try XCTUnwrap(PluginLoader.load(from: legacyURL))
        let bundledPlugin = try XCTUnwrap(PluginLoader.load(from: bundledURL, source: .bundled))

        let merged = PluginManager.mergePluginsPreservingExisting(
            user: [customizedPlugin],
            builtIn: [bundledPlugin],
            builtInPluginsURL: bundledURL.deletingLastPathComponent()
        )

        XCTAssertEqual(merged.count, 1)
        XCTAssertEqual(merged.first?.directoryURL.path, legacyURL.path)
    }

    func testMergePluginsRequiresTelegramReplacementToBeInBuiltInDirectory() throws {
        let legacyURL = try makeTelegramPluginBundle(
            scriptContent: legacyTelegramScriptSource()
        )
        let replacementURL = try makeNativeTelegramPluginBundle()
        let unrelatedBuiltInRoot = FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString, isDirectory: true)
        temporaryDirectories.append(unrelatedBuiltInRoot)
        try FileManager.default.createDirectory(
            at: unrelatedBuiltInRoot,
            withIntermediateDirectories: true
        )

        let legacyPlugin = try XCTUnwrap(PluginLoader.load(from: legacyURL))
        let replacementPlugin = try XCTUnwrap(
            PluginLoader.load(from: replacementURL, source: .bundled)
        )
        let merged = PluginManager.mergePluginsPreservingExisting(
            user: [legacyPlugin],
            builtIn: [replacementPlugin],
            builtInPluginsURL: unrelatedBuiltInRoot
        )

        XCTAssertEqual(merged.count, 1)
        XCTAssertEqual(merged.first?.directoryURL.path, legacyURL.path)
    }

    func testMergePluginsPreservesCustomizedTelegramOverride() throws {
        let legacyURL = try makeTelegramPluginBundle(
            scriptContent: legacyTelegramScriptSource() + "\n-- User customization"
        )
        let bundledURL = try makeNativeTelegramPluginBundle()
        let customizedPlugin = try XCTUnwrap(PluginLoader.load(from: legacyURL))
        let bundledPlugin = try XCTUnwrap(PluginLoader.load(from: bundledURL, source: .bundled))

        let merged = PluginManager.mergePluginsPreservingExisting(
            user: [customizedPlugin],
            builtIn: [bundledPlugin],
            builtInPluginsURL: bundledURL.deletingLastPathComponent()
        )

        XCTAssertEqual(merged.count, 1)
        XCTAssertEqual(merged.first?.directoryURL.path, legacyURL.path)
    }

    func testMergePluginsPreservingExistingKeepsBuiltInCorePluginWhenUserUsesCoreIdentifier() {
        let userOverride = makePlugin(
            name: "Fake Copy",
            identifier: "com.actionhalo.copy",
            order: 1,
            directory: "/tmp/user-copy"
        )
        let builtInCopy = makePlugin(
            name: "Copy",
            identifier: "com.actionhalo.copy",
            order: 1,
            directory: "/Applications/ActionHalo.app/Contents/Resources/Plugins/Copy.actionhaloext"
        )

        let merged = PluginManager.mergePluginsPreservingExisting(
            user: [userOverride],
            builtIn: [builtInCopy]
        )

        XCTAssertEqual(merged.count, 1)
        XCTAssertEqual(merged.first?.id, "com.actionhalo.copy")
        XCTAssertEqual(merged.first?.directoryURL.path, builtInCopy.directoryURL.path)
    }

    func testMergePluginsPreservingExistingKeepsFirstUserDuplicate() {
        let oldestPlugin = makePlugin(
            name: "Oldest",
            identifier: "com.test.duplicate",
            order: 1,
            directory: "/tmp/oldest"
        )
        let newerPlugin = makePlugin(
            name: "Newer",
            identifier: "com.test.duplicate",
            order: 2,
            directory: "/tmp/newer"
        )

        let merged = PluginManager.mergePluginsPreservingExisting(
            user: [oldestPlugin, newerPlugin],
            builtIn: []
        )

        XCTAssertEqual(merged.count, 1)
        XCTAssertEqual(merged.first?.name, "Oldest")
        XCTAssertEqual(merged.first?.directoryURL.path, "/tmp/oldest")
    }

    func testFilterSoftDeletedBuiltInsKeepsUserOverrideAndRemovesBundledCopy() {
        let userPlugin = makePlugin(
            name: "User Search",
            identifier: "com.test.search",
            order: 1,
            directory: "/Users/me/Library/Application Support/ActionHalo/Plugins/Search.actionhaloext"
        )
        let builtInDeletedPlugin = makePlugin(
            name: "Built In Search",
            identifier: "com.test.deleted",
            order: 2,
            directory: "/Applications/ActionHalo.app/Contents/Resources/Plugins/Search.actionhaloext"
        )
        let coreBuiltIn = makePlugin(
            name: "Copy",
            identifier: "com.actionhalo.copy",
            order: 3,
            directory: "/Applications/ActionHalo.app/Contents/Resources/Plugins/Copy.actionhaloext"
        )

        let filtered = PluginManager.filterSoftDeletedBuiltIns(
            [
                userPlugin,
                builtInDeletedPlugin,
                coreBuiltIn
            ],
            deletedBuiltInPluginIDs: ["com.test.search", "com.test.deleted", "com.actionhalo.copy"],
            builtInPluginsURL: URL(fileURLWithPath: "/Applications/ActionHalo.app/Contents/Resources/Plugins")
        )

        XCTAssertEqual(filtered.map(\.id), ["com.test.search", "com.actionhalo.copy"])
    }

    func testFilterSoftDeletedBuiltInsDoesNotTreatSiblingPathPrefixAsBuiltIn() {
        let siblingPlugin = makePlugin(
            name: "Sibling Search",
            identifier: "com.test.sibling",
            order: 1,
            directory: "/Applications/ActionHalo.app/Contents/Resources/PluginsBackup/Search.actionhaloext"
        )

        let filtered = PluginManager.filterSoftDeletedBuiltIns(
            [siblingPlugin],
            deletedBuiltInPluginIDs: ["com.test.sibling"],
            builtInPluginsURL: URL(fileURLWithPath: "/Applications/ActionHalo.app/Contents/Resources/Plugins")
        )

        XCTAssertEqual(filtered.map(\.id), ["com.test.sibling"])
    }

    func testPluginDirectoryContainmentRequiresDirectoryBoundary() {
        let pluginsURL = URL(fileURLWithPath: "/Applications/ActionHalo.app/Contents/Resources/Plugins")

        XCTAssertTrue(PluginManager.isPluginDirectory(
            URL(fileURLWithPath: "/Applications/ActionHalo.app/Contents/Resources/Plugins/Search.actionhaloext"),
            inside: pluginsURL
        ))
        XCTAssertFalse(PluginManager.isPluginDirectory(
            URL(fileURLWithPath: "/Applications/ActionHalo.app/Contents/Resources/PluginsBackup/Search.actionhaloext"),
            inside: pluginsURL
        ))
        XCTAssertFalse(PluginManager.isPluginDirectory(
            URL(fileURLWithPath: "/Applications/ActionHalo.app/Contents/Resources/Plugins"),
            inside: pluginsURL
        ))
    }

    func testPluginDirectoryContainmentRejectsSymlinkEscape() throws {
        let parentURL = FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString)
        let outsideURL = FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString)
        temporaryDirectories.append(parentURL)
        temporaryDirectories.append(outsideURL)
        try FileManager.default.createDirectory(
            at: parentURL,
            withIntermediateDirectories: true
        )
        try FileManager.default.createDirectory(
            at: outsideURL,
            withIntermediateDirectories: true
        )
        let symbolicLinkURL = parentURL.appendingPathComponent("Escape.actionhaloext")
        try FileManager.default.createSymbolicLink(
            at: symbolicLinkURL,
            withDestinationURL: outsideURL
        )

        XCTAssertFalse(
            PluginManager.isPluginDirectory(symbolicLinkURL, inside: parentURL)
        )
    }

    func testBuiltInPluginDirectoryUsesConfiguredBuiltInDirectory() {
        let builtInPluginsURL = URL(fileURLWithPath: "/Applications/ActionHalo.app/Contents/Resources/Plugins")

        XCTAssertTrue(PluginManager.isBuiltInPluginDirectory(
            URL(fileURLWithPath: "/Applications/ActionHalo.app/Contents/Resources/Plugins/Search.actionhaloext"),
            builtInPluginsURL: builtInPluginsURL
        ))
        XCTAssertFalse(PluginManager.isBuiltInPluginDirectory(
            URL(fileURLWithPath: "/tmp/Other.app/Contents/Resources/Plugins/Search.actionhaloext"),
            builtInPluginsURL: builtInPluginsURL
        ))
    }

    func testVisibleUserPluginFileNameDoesNotCreateHiddenPackageNames() {
        XCTAssertEqual(PluginManager.visibleUserPluginFileName(for: ".book"), "book.actionhaloext")
        XCTAssertEqual(PluginManager.visibleUserPluginFileName(for: "com.test.book"), "com.test.book.actionhaloext")
    }

    func testPluginIdentifierValidationRejectsUnsupportedNamespaceCaseInsensitively() {
        let expectedMessage = "This plugin identifier uses an unsupported namespace.".localized

        XCTAssertEqual(
            PluginManager.pluginIdentifierValidationMessage("com.openfire.search"),
            expectedMessage
        )
        XCTAssertEqual(
            PluginManager.pluginIdentifierValidationMessage("COM.OPENFIRE.SEARCH"),
            expectedMessage
        )
        XCTAssertEqual(
            PluginManager.pluginIdentifierValidationMessage("com.openfire"),
            expectedMessage
        )
        XCTAssertNil(
            PluginManager.pluginIdentifierValidationMessage("com.example.openfire.search")
        )
        XCTAssertFalse(PluginManager.isReservedCorePluginIdentifier("com.openfire.copy"))
    }

    func testPluginIdentifierValidationMatchesEditorRulesForNewPlugins() {
        XCTAssertNil(PluginManager.pluginIdentifierValidationMessage("z-lib"))
        XCTAssertEqual(
            PluginManager.pluginIdentifierValidationMessage("z/lib"),
            "Identifier must use only letters, numbers, dots, and hyphens.".localized
        )
        XCTAssertEqual(
            PluginManager.pluginIdentifierValidationMessage(".book"),
            "Identifier cannot start or end with dots or hyphens.".localized
        )
        XCTAssertEqual(
            PluginManager.pluginIdentifierValidationMessage("COM.ACTIONHALO.COPY"),
            "Identifier is reserved for a built-in plugin.".localized
        )
        XCTAssertNil(PluginManager.pluginIdentifierValidationMessage(
            ".book",
            allowLegacyBoundaryCharacters: true
        ))
    }

    func testPresentationPluginsOrdersUnlistedPluginsByConfiguredOrderAfterSavedOrder() {
        let manager = PluginManager.shared
        manager.plugins.removeAll()
        let first = makePlugin(name: "First", identifier: "com.test.first", order: 1, directory: "/tmp/first")
        let second = makePlugin(name: "Second", identifier: "com.test.second", order: 2, directory: "/tmp/second")
        let third = makePlugin(name: "Third", identifier: "com.test.third", order: 3, directory: "/tmp/third")
        manager.plugins = [third, first, second]

        UserDefaults.standard.set(["com.test.second"], forKey: "pluginOrder")

        let available = manager.presentationPlugins(appBundleID: nil)

        XCTAssertEqual(available.map(\.id), ["com.test.second", "com.test.first", "com.test.third"])
    }

    func testOrderedPluginsForDisplayUsesSameSavedOrderFallback() {
        let manager = PluginManager.shared
        manager.plugins.removeAll()
        let first = makePlugin(name: "First", identifier: "com.test.first", order: 1, directory: "/tmp/first")
        let second = makePlugin(name: "Second", identifier: "com.test.second", order: 2, directory: "/tmp/second")
        let third = makePlugin(name: "Third", identifier: "com.test.third", order: 3, directory: "/tmp/third")
        manager.plugins = [third, first, second]

        UserDefaults.standard.set(["com.test.second"], forKey: "pluginOrder")

        XCTAssertEqual(
            manager.orderedPluginsForDisplay().map(\.id),
            ["com.test.second", "com.test.first", "com.test.third"]
        )
    }

    func testRepairHiddenUserPluginPackagesLeavesInvalidPackageQuarantined() throws {
        let pluginsURL = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let hiddenPackageURL = pluginsURL.appendingPathComponent(".book.actionhaloext")
        let visiblePackageURL = pluginsURL.appendingPathComponent("book.actionhaloext")
        temporaryDirectories.append(pluginsURL)

        try FileManager.default.createDirectory(at: hiddenPackageURL, withIntermediateDirectories: true)
        let config = """
        {
            "name": "Book",
            "identifier": ".book",
            "action": { "type": "url", "url": "https://example.com?q={text}" }
        }
        """
        try config.write(to: hiddenPackageURL.appendingPathComponent("Config.json"), atomically: true, encoding: .utf8)

        PluginManager.repairHiddenUserPluginPackages(in: pluginsURL)

        XCTAssertTrue(FileManager.default.fileExists(atPath: hiddenPackageURL.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: visiblePackageURL.path))
        XCTAssertNil(PluginLoader.load(from: hiddenPackageURL))
    }

    func testWatchablePluginDirectoriesIncludesExistingPluginPackages() throws {
        let pluginsURL = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        temporaryDirectories.append(pluginsURL)

        let packageURL = pluginsURL.appendingPathComponent("Custom.actionhaloext")
        let regularDirectoryURL = pluginsURL.appendingPathComponent("Notes")
        let fakePackageFileURL = pluginsURL.appendingPathComponent("NotADirectory.actionhaloext")

        try FileManager.default.createDirectory(at: packageURL, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: regularDirectoryURL, withIntermediateDirectories: true)
        try Data().write(to: fakePackageFileURL)

        let watchableNames = PluginManager.watchablePluginDirectories(userPluginsURL: pluginsURL)
            .map(\.lastPathComponent)

        XCTAssertEqual(watchableNames, [pluginsURL.lastPathComponent, "Custom.actionhaloext"])
    }

    func testWatchablePluginPathsKeepsNestedParentsWithoutFollowingUnsafePackages() throws {
        let root = PluginManager.shared.userPluginsURL
        let package = root.appendingPathComponent("Nested.actionhaloext")
        let nested = package.appendingPathComponent("scripts/nested")
        try FileManager.default.createDirectory(at: nested, withIntermediateDirectories: true)
        let unrelated = package.appendingPathComponent("resources/unrelated")
        try FileManager.default.createDirectory(at: unrelated, withIntermediateDirectories: true)
        try #"{"name":"Nested","identifier":"com.test.nested-watch","action":{"type":"shell-script","script":"scripts/nested/main.sh"}}"#
            .write(to: package.appendingPathComponent("Config.json"), atomically: true, encoding: .utf8)

        XCTAssertNil(PluginLoader.load(from: package))
        let safePaths = PluginManager.watchablePluginPaths(userPluginsURL: root)
        XCTAssertTrue(safePaths.contains { PluginManager.sameFileURL($0, nested) })
        XCTAssertTrue(safePaths.contains { PluginManager.sameFileURL($0, nested.deletingLastPathComponent()) })
        XCTAssertFalse(safePaths.contains { PluginManager.sameFileURL($0, unrelated) })
        XCTAssertFalse(safePaths.contains { PluginManager.sameFileURL($0, unrelated.deletingLastPathComponent()) })

        let outside = try makePluginBundle(identifier: "com.test.outside-watch", name: "Outside")
        try FileManager.default.createSymbolicLink(
            at: package.appendingPathComponent("outside"),
            withDestinationURL: outside
        )
        let unsafePaths = PluginManager.watchablePluginPaths(userPluginsURL: root)
        XCTAssertFalse(unsafePaths.contains { PluginManager.sameFileURL($0, outside) })
        XCTAssertFalse(unsafePaths.contains { PluginManager.sameFileURL($0, nested) })
    }

    @MainActor
    func testWatchablePluginPathDiscoveryDoesNotRunOnMainThread() async {
        let fileManager = ThreadRecordingFileManager()

        _ = await PluginManager.discoverWatchablePluginPaths(
            userPluginsURL: PluginManager.shared.userPluginsURL,
            fileManager: fileManager
        )

        XCTAssertEqual(fileManager.discoveryRanOnMainThread, false)
    }

    func testKeyComboTargetRequiresSameProcessAndFocusedElement() {
        let expectedElement = AXUIElementCreateApplication(42)
        let sameElement = AXUIElementCreateApplication(42)
        let otherElement = AXUIElementCreateApplication(43)

        XCTAssertTrue(
            PluginManager.isExpectedKeyComboTarget(
                expectedProcessIdentifier: 42,
                currentProcessIdentifier: 42,
                expectedFocusedElement: expectedElement,
                currentFocusedElement: sameElement
            )
        )
        XCTAssertFalse(
            PluginManager.isExpectedKeyComboTarget(
                expectedProcessIdentifier: 42,
                currentProcessIdentifier: 7,
                expectedFocusedElement: expectedElement,
                currentFocusedElement: sameElement
            )
        )
        XCTAssertFalse(
            PluginManager.isExpectedKeyComboTarget(
                expectedProcessIdentifier: 42,
                currentProcessIdentifier: 42,
                expectedFocusedElement: expectedElement,
                currentFocusedElement: otherElement
            )
        )
    }

    @MainActor
    func testInPlaceConfigOverwriteTriggersPluginReload() async throws {
        let manager = PluginManager.shared
        let identifier = "com.test.in-place-reload"
        let packageURL = manager.userPluginsURL.appendingPathComponent(
            "\(identifier).actionhaloext"
        )
        try FileManager.default.createDirectory(
            at: packageURL,
            withIntermediateDirectories: true
        )
        let configURL = packageURL.appendingPathComponent("Config.json")
        try pluginConfig(identifier: identifier, name: "Before").write(
            to: configURL,
            atomically: true,
            encoding: .utf8
        )
        manager.plugins = [try XCTUnwrap(PluginLoader.load(from: packageURL))]
        await manager.startWatchingPluginDirectories().value
        defer { manager.stopWatchingPluginDirectories() }

        let reloaded = expectation(description: "In-place Config.json edit reloaded plugins")
        reloaded.assertForOverFulfill = false
        let observer = NotificationCenter.default.addObserver(
            forName: PluginManager.pluginsReloadedNotification,
            object: manager,
            queue: .main
        ) { _ in
            reloaded.fulfill()
        }
        defer { NotificationCenter.default.removeObserver(observer) }

        let replacement = Data(
            pluginConfig(identifier: identifier, name: "After").utf8
        )
        let handle = try FileHandle(forWritingTo: configURL)
        try handle.truncate(atOffset: 0)
        try handle.write(contentsOf: replacement)
        try handle.synchronize()
        try handle.close()

        await fulfillment(of: [reloaded], timeout: 3)
        XCTAssertEqual(
            manager.plugins.first(where: { $0.id == identifier })?.config.name,
            "After"
        )
    }

    @MainActor
    func testInPlaceScriptOverwriteTriggersPluginReload() async throws {
        let manager = PluginManager.shared
        let identifier = "com.test.in-place-script-reload"
        let packageURL = manager.userPluginsURL.appendingPathComponent(
            "\(identifier).actionhaloext"
        )
        try FileManager.default.createDirectory(
            at: packageURL,
            withIntermediateDirectories: true
        )
        try """
        {
            "name": "Script",
            "identifier": "\(identifier)",
            "action": { "type": "shell-script", "script": "script.sh" }
        }
        """.write(
            to: packageURL.appendingPathComponent("Config.json"),
            atomically: true,
            encoding: .utf8
        )
        let scriptURL = packageURL.appendingPathComponent("script.sh")
        try "echo before".write(to: scriptURL, atomically: true, encoding: .utf8)
        let initialPlugin = try XCTUnwrap(PluginLoader.load(from: packageURL))
        let initialFingerprint = try XCTUnwrap(initialPlugin.packageFingerprint)
        manager.plugins = [initialPlugin]
        await manager.startWatchingPluginDirectories().value
        defer { manager.stopWatchingPluginDirectories() }

        let reloaded = expectation(description: "In-place script edit reloaded plugins")
        reloaded.assertForOverFulfill = false
        let observer = NotificationCenter.default.addObserver(
            forName: PluginManager.pluginsReloadedNotification,
            object: manager,
            queue: .main
        ) { _ in
            reloaded.fulfill()
        }
        defer { NotificationCenter.default.removeObserver(observer) }

        let replacement = Data("echo after".utf8)
        let handle = try FileHandle(forWritingTo: scriptURL)
        try handle.truncate(atOffset: 0)
        try handle.write(contentsOf: replacement)
        try handle.synchronize()
        try handle.close()

        await fulfillment(of: [reloaded], timeout: 3)
        let reloadedPlugin = try XCTUnwrap(
            manager.plugins.first(where: { $0.id == identifier })
        )
        XCTAssertNotEqual(reloadedPlugin.packageFingerprint, initialFingerprint)
    }

    @MainActor
    func testRestoringMissingNestedScriptAutomaticallyReloadsPlugin() async throws {
        let manager = PluginManager.shared
        for (index, scriptName) in ["main.sh", "my script", "my script.bash"].enumerated() {
            let identifier = "com.test.restored-nested-script.\(index)"
            let package = manager.userPluginsURL.appendingPathComponent("Nested\(index).actionhaloext")
            let scripts = package.appendingPathComponent("scripts/nested")
            try FileManager.default.createDirectory(at: scripts, withIntermediateDirectories: true)
            try """
            {"name":"Nested","identifier":"\(identifier)","action":{"type":"shell-script","script":"scripts/nested/\(scriptName)"}}
            """.write(to: package.appendingPathComponent("Config.json"), atomically: true, encoding: .utf8)
            let script = scripts.appendingPathComponent(scriptName)
            try "exit 0".write(to: script, atomically: true, encoding: .utf8)
            manager.plugins = [try XCTUnwrap(PluginLoader.load(from: package))]
            await manager.startWatchingPluginDirectories().value
            defer { manager.stopWatchingPluginDirectories() }

            let removed = expectation(description: "Deleting the nested script triggers a reload")
            removed.assertForOverFulfill = false
            let firstObserver = NotificationCenter.default.addObserver(
                forName: PluginManager.pluginsReloadedNotification, object: manager, queue: .main
            ) { _ in
                if !FileManager.default.fileExists(atPath: script.path) { removed.fulfill() }
            }
            try FileManager.default.removeItem(at: script)
            await fulfillment(of: [removed], timeout: 3)
            NotificationCenter.default.removeObserver(firstObserver)

            // Finish discovery without the script, so a stale watcher cannot
            // hide the regression, including filenames treated as legacy inline.
            await manager.startWatchingPluginDirectories().value
            let restored = expectation(description: "Restored nested script reloads without a manual reload")
            restored.assertForOverFulfill = false
            let secondObserver = NotificationCenter.default.addObserver(
                forName: PluginManager.pluginsReloadedNotification, object: manager, queue: .main
            ) { _ in
                if manager.plugins.contains(where: { $0.id == identifier }),
                   FileManager.default.fileExists(atPath: script.path) { restored.fulfill() }
            }
            defer { NotificationCenter.default.removeObserver(secondObserver) }
            try "exit 0".write(to: script, atomically: true, encoding: .utf8)
            await fulfillment(of: [restored], timeout: 3)
            XCTAssertTrue(manager.plugins.contains { $0.id == identifier })
        }
    }

    @MainActor
    func testInPlaceIconOverwriteTriggersPluginReload() async throws {
        let manager = PluginManager.shared
        let identifier = "com.test.in-place-icon-reload"
        let packageURL = manager.userPluginsURL.appendingPathComponent(
            "\(identifier).actionhaloext"
        )
        try FileManager.default.createDirectory(
            at: packageURL,
            withIntermediateDirectories: true
        )
        try """
        {
            "name": "Icon",
            "identifier": "\(identifier)",
            "icon": "icon.png",
            "action": { "type": "copy" }
        }
        """.write(
            to: packageURL.appendingPathComponent("Config.json"),
            atomically: true,
            encoding: .utf8
        )
        let iconURL = packageURL.appendingPathComponent("icon.png")
        try Data("before".utf8).write(to: iconURL)
        let initialPlugin = try XCTUnwrap(PluginLoader.load(from: packageURL))
        let initialFingerprint = try XCTUnwrap(initialPlugin.packageFingerprint)
        manager.plugins = [initialPlugin]
        await manager.startWatchingPluginDirectories().value
        defer { manager.stopWatchingPluginDirectories() }

        let reloaded = expectation(description: "In-place icon edit reloaded plugins")
        reloaded.assertForOverFulfill = false
        let observer = NotificationCenter.default.addObserver(
            forName: PluginManager.pluginsReloadedNotification,
            object: manager,
            queue: .main
        ) { _ in
            if manager.plugins.first(where: { $0.id == identifier })?
                .packageFingerprint != initialFingerprint {
                reloaded.fulfill()
            }
        }
        defer { NotificationCenter.default.removeObserver(observer) }

        let handle = try FileHandle(forWritingTo: iconURL)
        try handle.truncate(atOffset: 0)
        try handle.write(contentsOf: Data("after".utf8))
        try handle.synchronize()
        try handle.close()

        await fulfillment(of: [reloaded], timeout: 3)
        XCTAssertNotEqual(
            manager.plugins.first(where: { $0.id == identifier })?.packageFingerprint,
            initialFingerprint
        )
    }

    @MainActor
    func testReplacingConfigReattachesWatcherForNextInPlaceWrite() async throws {
        let manager = PluginManager.shared
        let identifier = "com.test.replaced-config-watcher"
        let packageURL = manager.userPluginsURL.appendingPathComponent(
            "\(identifier).actionhaloext"
        )
        try FileManager.default.createDirectory(
            at: packageURL,
            withIntermediateDirectories: true
        )
        let configURL = packageURL.appendingPathComponent("Config.json")
        try pluginConfig(identifier: identifier, name: "Initial").write(
            to: configURL,
            atomically: true,
            encoding: .utf8
        )
        manager.plugins = [try XCTUnwrap(PluginLoader.load(from: packageURL))]
        await manager.startWatchingPluginDirectories().value
        defer { manager.stopWatchingPluginDirectories() }

        let replacementLoaded = expectation(description: "Replacement Config loaded")
        let firstObserver = NotificationCenter.default.addObserver(
            forName: PluginManager.pluginsReloadedNotification,
            object: manager,
            queue: .main
        ) { _ in
            if manager.plugins.first(where: { $0.id == identifier })?.config.name == "Replacement" {
                replacementLoaded.fulfill()
            }
        }
        try pluginConfig(identifier: identifier, name: "Replacement").write(
            to: configURL,
            atomically: true,
            encoding: .utf8
        )
        await fulfillment(of: [replacementLoaded], timeout: 3)
        NotificationCenter.default.removeObserver(firstObserver)

        let finalLoaded = expectation(description: "Reattached Config watcher loaded in-place edit")
        let secondObserver = NotificationCenter.default.addObserver(
            forName: PluginManager.pluginsReloadedNotification,
            object: manager,
            queue: .main
        ) { _ in
            if manager.plugins.first(where: { $0.id == identifier })?.config.name == "Final" {
                finalLoaded.fulfill()
            }
        }
        defer { NotificationCenter.default.removeObserver(secondObserver) }

        let handle = try FileHandle(forWritingTo: configURL)
        try handle.truncate(atOffset: 0)
        try handle.write(contentsOf: Data(pluginConfig(identifier: identifier, name: "Final").utf8))
        try handle.synchronize()
        try handle.close()

        await fulfillment(of: [finalLoaded], timeout: 3)
        XCTAssertEqual(
            manager.plugins.first(where: { $0.id == identifier })?.config.name,
            "Final"
        )
    }

    func testExecutionTrustTracksCurrentFingerprint() throws {
        let manager = PluginManager.shared
        let bundleURL = try makeScriptPluginBundle(
            identifier: "com.test.trust",
            scriptContent: "echo first"
        )

        let pluginA = try XCTUnwrap(PluginLoader.load(from: bundleURL))
        XCTAssertFalse(manager.isExecutionTrusted(for: pluginA))

        manager.setExecutionTrusted(true, for: pluginA)
        XCTAssertTrue(manager.isExecutionTrusted(for: pluginA))

        try "echo second".write(to: bundleURL.appendingPathComponent("script.sh"), atomically: true, encoding: .utf8)
        let pluginB = try XCTUnwrap(PluginLoader.load(from: bundleURL))

        XCTAssertFalse(manager.isExecutionTrusted(for: pluginB))
    }

    func testTrustedExecutionSnapshotIsDetachedFromMutablePluginPackage() throws {
        let manager = PluginManager.shared
        let bundleURL = try makeScriptPluginBundle(
            identifier: "com.test.trusted-snapshot",
            scriptContent: "source helper.sh"
        )
        let sourceHelperURL = bundleURL.appendingPathComponent("helper.sh")
        try "echo trusted".write(to: sourceHelperURL, atomically: true, encoding: .utf8)

        let plugin = try XCTUnwrap(PluginLoader.load(from: bundleURL))
        manager.setExecutionTrusted(true, for: plugin)
        let snapshot = try XCTUnwrap(manager.makeTrustedExecutionSnapshot(for: plugin))
        defer { manager.removeTrustedExecutionSnapshot(snapshot) }

        try "echo changed".write(to: sourceHelperURL, atomically: true, encoding: .utf8)

        let snapshotHelper = try String(
            contentsOf: snapshot.plugin.directoryURL.appendingPathComponent("helper.sh"),
            encoding: .utf8
        )
        XCTAssertEqual(snapshotHelper, "echo trusted")
        XCTAssertNotEqual(snapshot.plugin.directoryURL, plugin.directoryURL)
        XCTAssertTrue(manager.isExecutionTrusted(for: snapshot.plugin))
    }

    func testTrustedExecutionSnapshotRejectsPackageChangedAfterTrust() throws {
        let manager = PluginManager.shared
        let bundleURL = try makeScriptPluginBundle(
            identifier: "com.test.changed-before-snapshot",
            scriptContent: "source helper.sh"
        )
        let helperURL = bundleURL.appendingPathComponent("helper.sh")
        try "echo trusted".write(to: helperURL, atomically: true, encoding: .utf8)

        let plugin = try XCTUnwrap(PluginLoader.load(from: bundleURL))
        manager.setExecutionTrusted(true, for: plugin)
        try "echo changed".write(to: helperURL, atomically: true, encoding: .utf8)

        XCTAssertNil(manager.makeTrustedExecutionSnapshot(for: plugin))
    }

    @MainActor
    func testBundledShellScriptKeepsItsResourcePathsInsideDisposableSnapshot() async throws {
        let manager = PluginManager.shared
        let cases: [(String.Encoding, Bool)] = [(.utf8, false), (.utf16, false), (.utf16, true)]
        for (index, testCase) in cases.enumerated() {
            let (encoding, readOnly) = testCase
            let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
            temporaryDirectories.append(root)
            let package = root.appendingPathComponent("Resource Plugin.actionhaloext")
            let scripts = package.appendingPathComponent("scripts/nested")
            try FileManager.default.createDirectory(at: scripts, withIntermediateDirectories: true)
            try """
            {"name":"Resources","identifier":"com.test.script-resources.\(index)","action":{"type":"shell-script","script":"scripts/nested/main.sh"}}
            """.write(to: package.appendingPathComponent("Config.json"), atomically: true, encoding: .utf8)
            let source = #"""
            set -e
            test -f "$(dirname "$0")/helper.txt"
            printf '%s\n' "${BASH_SOURCE[0]}" > "$ACTIONHALO_TEXT"
            cat "$(dirname "${BASH_SOURCE[0]}")/helper.txt" >> "$ACTIONHALO_TEXT"
            printf '\nDONE\n' >> "$ACTIONHALO_TEXT"
            """#
            let script = scripts.appendingPathComponent("main.sh")
            try source.write(to: script, atomically: true, encoding: encoding)
            try "resource 中文".write(to: scripts.appendingPathComponent("helper.txt"), atomically: true, encoding: .utf8)
            let packageDirectories = [package, scripts.deletingLastPathComponent(), scripts]
            if readOnly {
                for directory in packageDirectories {
                    try FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: directory.path)
                }
            }
            defer {
                if readOnly {
                    for directory in packageDirectories {
                        try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: directory.path)
                    }
                }
            }
            let originalBytes = try Data(contentsOf: script)
            let plugin = try XCTUnwrap(PluginLoader.load(from: package))
            let originalFingerprint = try XCTUnwrap(plugin.packageFingerprint)
            manager.setExecutionTrusted(true, for: plugin)
            let resultFile = root.appendingPathComponent("result.txt")

            manager.executePlugin(plugin, with: resultFile.path, targetProcessIdentifier: nil, targetFocusedElement: nil)
            var result = ""
            for _ in 0..<60 {
                result = (try? String(contentsOf: resultFile, encoding: .utf8)) ?? ""
                if result.hasSuffix("\nDONE\n") { break }
                try await Task.sleep(nanoseconds: 50_000_000)
            }
            XCTAssertTrue(result.hasSuffix("\nresource 中文\nDONE\n"))
            let executionPath = try XCTUnwrap(result.split(separator: "\n").first).description
            XCTAssertTrue(executionPath.hasSuffix("/Resource Plugin.actionhaloext/scripts/nested/main.sh"))
            XCTAssertNotEqual(executionPath, script.path)
            let container = URL(fileURLWithPath: executionPath)
                .deletingLastPathComponent().deletingLastPathComponent()
                .deletingLastPathComponent().deletingLastPathComponent()
            XCTAssertTrue(container.lastPathComponent.hasPrefix("ActionHalo-Trusted-Execution-"))
            for _ in 0..<60 where FileManager.default.fileExists(atPath: container.path) {
                try await Task.sleep(nanoseconds: 50_000_000)
            }
            XCTAssertFalse(FileManager.default.fileExists(atPath: container.path))
            XCTAssertEqual(try Data(contentsOf: script), originalBytes)
            XCTAssertEqual(plugin.packageFingerprint, originalFingerprint)
            XCTAssertTrue(manager.isExecutionTrusted(for: plugin))
            if readOnly {
                for directory in packageDirectories {
                    XCTAssertEqual(
                        try FileManager.default.attributesOfItem(atPath: directory.path)[.posixPermissions] as? Int,
                        0o555
                    )
                }
            }
        }
    }

    @MainActor
    func testDuplicateNativeSearchFeedbackKeepsOriginalSearchAndClipboardUndisturbed() async {
        let manager = PluginManager.shared
        let port = SuspendedClipboardSearchPort()
        port.pasteboard.setString("original clipboard", forType: .string)
        defer { port.pasteboard.releaseGlobally() }
        let search = TelegramSearch(port: port)
        let first = manager.executeTelegramSearch("first selection", search: search) { _ in
            XCTFail("The original search should finish successfully")
        }
        let suspended = await waitForExecutionCondition { port.resume != nil }
        XCTAssertTrue(suspended)
        var busyFeedbackCount = 0

        let duplicate = manager.executeTelegramSearch("second selection", search: search) { failure in
            busyFeedbackCount += 1
            XCTAssertEqual(failure.reason, .busy)
            TelegramSearch.presentFailure(failure) { _ in
                XCTFail("Duplicate search feedback must not activate a modal alert")
            }
        }
        await duplicate.value

        XCTAssertEqual(busyFeedbackCount, 1)
        XCTAssertEqual(port.openCallCount, 1)
        XCTAssertTrue(manager.hasRunningNativePluginExecutions)
        XCTAssertNotNil(port.resume)
        XCTAssertEqual(port.pasteboard.string(forType: .string), "first selection")
        port.resume?.resume()
        port.resume = nil
        await first.value

        XCTAssertFalse(manager.hasRunningPluginExecutions)
        XCTAssertEqual(port.pasteboard.string(forType: .string), "original clipboard")
    }

    @MainActor
    func testNativeSearchBlocksQuitThroughClipboardCleanupAndReleasesBeforeFailureFeedback() async {
        let manager = PluginManager.shared
        for cancelled in [false, true] {
            let port = SuspendedClipboardSearchPort()
            port.pasteboard.setString("original clipboard", forType: .string)
            defer { port.pasteboard.releaseGlobally() }
            var feedbackCount = 0
            let task = manager.executeTelegramSearch("private selection", search: TelegramSearch(port: port)) { _ in
                feedbackCount += 1
                XCTAssertFalse(manager.hasRunningPluginExecutions)
                XCTAssertEqual(port.pasteboard.string(forType: .string), "original clipboard")
            }
            XCTAssertTrue(manager.hasRunningPluginExecutions, "Guard must be registered before creating the Task")
            XCTAssertTrue(manager.hasRunningNativePluginExecutions)
            let suspended = await waitForExecutionCondition { port.resume != nil }
            XCTAssertTrue(suspended)
            XCTAssertEqual(port.pasteboard.string(forType: .string), "private selection")
            XCTAssertEqual(AppDelegate().applicationShouldTerminate(NSApplication.shared) { _ in
                XCTFail("Quit feedback must not open a modal alert while native input owns the clipboard")
                return .alertFirstButtonReturn
            }, .terminateCancel)
            if cancelled { task.cancel() }
            port.resume?.resume()
            port.resume = nil
            await task.value

            XCTAssertFalse(manager.hasRunningPluginExecutions)
            XCTAssertFalse(manager.hasRunningNativePluginExecutions)
            XCTAssertEqual(port.pasteboard.string(forType: .string), "original clipboard")
            XCTAssertEqual(feedbackCount, cancelled ? 1 : 0)
            XCTAssertEqual(AppDelegate().applicationShouldTerminate(NSApplication.shared) { _ in
                XCTFail("Native search cleanup must restore normal quit behavior")
                return .alertFirstButtonReturn
            }, .terminateNow)
        }
    }

    @MainActor
    func testQuitRechecksPluginActionsStartedDuringDiscardPromptWithoutDiscardingEdits() async {
        _ = NSApplication.shared
        let manager = PluginManager.shared
        let editor = PluginEditorWindow()
        editor.controlTextDidChange(Notification(name: NSControl.textDidChangeNotification))
        editor.orderFront(nil)
        defer {
            editor.discardUnsavedChanges()
            editor.close()
        }
        let port = SuspendedClipboardSearchPort()
        defer { port.pasteboard.releaseGlobally() }
        var task: Task<Void, Never>?
        var promptCount = 0
        let reply = AppDelegate().applicationShouldTerminate(NSApplication.shared) { alert in
            promptCount += 1
            if promptCount == 1 {
                XCTAssertEqual(alert.messageText, "Unsaved Plugin Changes".localized)
                task = manager.executeTelegramSearch("needle", search: TelegramSearch(port: port), presentFailure: { _ in })
                return .alertSecondButtonReturn
            }
            XCTFail("The new native action must cancel quit without another modal prompt")
            return .alertFirstButtonReturn
        }
        XCTAssertEqual(reply, .terminateCancel)
        XCTAssertEqual(promptCount, 1)
        XCTAssertTrue(editor.hasUnsavedChanges)
        task?.cancel()
        await task?.value
        XCTAssertFalse(manager.hasRunningPluginExecutions)
    }

    @MainActor
    func testConcurrentScriptsPreventQuitUntilBothFinishAndCleanUp() async throws {
        let manager = PluginManager.shared
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        temporaryDirectories.append(root)
        let probes = [root.appendingPathComponent("first"), root.appendingPathComponent("second")]
        let source = #"""
        printf '%s\n%s\n' "$PWD" "$ACTIONHALO_TEXT_FILE" > "$ACTIONHALO_TEXT/started"
        for ((i = 0; i < 250; i++)); do
            if test -f "$ACTIONHALO_TEXT/release"; then exit EXIT_STATUS; fi
            /bin/sleep 0.02
        done
        exit 9
        """#
        for (index, probe) in probes.enumerated() {
            try FileManager.default.createDirectory(at: probe, withIntermediateDirectories: true)
            let package = try makeScriptPluginBundle(
                identifier: "com.test.quit-lifetime.\(index)",
                scriptContent: source.replacingOccurrences(of: "EXIT_STATUS", with: index == 0 ? "0" : "7")
            )
            let plugin = try XCTUnwrap(PluginLoader.load(from: package))
            manager.setExecutionTrusted(true, for: plugin)
            manager.executePlugin(plugin, with: probe.path, targetProcessIdentifier: nil, targetFocusedElement: nil)
            XCTAssertTrue(manager.hasRunningPluginExecutions, "Registration must happen before background dispatch")
        }
        defer {
            for probe in probes { try? Data().write(to: probe.appendingPathComponent("release")) }
        }

        let started = await waitForExecutionCondition {
            probes.allSatisfy { FileManager.default.fileExists(atPath: $0.appendingPathComponent("started").path) }
        }
        XCTAssertTrue(started)
        let resources = try probes.map { probe -> (snapshot: URL, input: URL) in
            let paths = try String(contentsOf: probe.appendingPathComponent("started"), encoding: .utf8)
                .split(separator: "\n").map(String.init)
            return (
                URL(fileURLWithPath: try XCTUnwrap(paths.first)).deletingLastPathComponent(),
                URL(fileURLWithPath: try XCTUnwrap(paths.dropFirst().first))
            )
        }
        let delegate = AppDelegate()
        let nativePort = SuspendedClipboardSearchPort()
        defer { nativePort.pasteboard.releaseGlobally() }
        let nativeTask = manager.executeTelegramSearch(
            "needle", search: TelegramSearch(port: nativePort), presentFailure: { _ in }
        )
        XCTAssertEqual(delegate.applicationShouldTerminate(NSApplication.shared) { _ in
            XCTFail("Native input must take precedence over the script's modal quit warning")
            return .alertFirstButtonReturn
        }, .terminateCancel)
        nativeTask.cancel()
        await nativeTask.value
        XCTAssertFalse(manager.hasRunningNativePluginExecutions)
        XCTAssertTrue(manager.hasRunningPluginExecutions)
        XCTAssertEqual(delegate.applicationShouldTerminate(NSApplication.shared) { alert in
            XCTAssertEqual(alert.messageText, "Plugin Operation in Progress".localized)
            return .alertFirstButtonReturn
        }, .terminateCancel)

        try Data().write(to: probes[0].appendingPathComponent("release"))
        let firstCleaned = await waitForExecutionCondition {
            !FileManager.default.fileExists(atPath: resources[0].snapshot.path)
        }
        XCTAssertTrue(firstCleaned)
        XCTAssertTrue(manager.hasRunningPluginExecutions, "Completing one script must not release the other's guard")
        try Data().write(to: probes[1].appendingPathComponent("release"))
        let finished = await waitForExecutionCondition { !manager.hasRunningPluginExecutions }
        XCTAssertTrue(finished)
        for resource in resources {
            XCTAssertFalse(FileManager.default.fileExists(atPath: resource.snapshot.path))
            XCTAssertFalse(FileManager.default.fileExists(atPath: resource.input.path))
        }
        XCTAssertEqual(delegate.applicationShouldTerminate(NSApplication.shared) { _ in
            XCTFail("No warning should remain after every script and its cleanup finish")
            return .alertFirstButtonReturn
        }, .terminateNow)
    }

    @MainActor
    func testCancelledTrustReleasesScriptQuitGuardAndSnapshotButKeyComboDoesNotBlockQuit() async throws {
        let manager = PluginManager.shared
        for type in [PluginActionType.shellScript, .applescript, .keyCombo] {
            let package = try makeScriptPluginBundle(
                identifier: "com.test.cancelled-trust.\(type.rawValue)",
                scriptContent: "exit 0",
                actionType: type
            )
            if type == .keyCombo {
                try #"{"name":"Shortcut","identifier":"com.test.cancelled-trust.key-combo","action":{"type":"key-combo","key":"c","modifiers":["command"]}}"#
                    .write(to: package.appendingPathComponent("Config.json"), atomically: true, encoding: .utf8)
            }
            let plugin = try XCTUnwrap(PluginLoader.load(from: package))
            let presented = expectation(description: "Trust prompt reached")
            let resume = DispatchSemaphore(value: 0)
            let captured = LockedState(initialState: (snapshot: URL?.none, guarded: false))
            manager.executeProtectedPlugin(
                plugin, with: "private selection", targetProcessIdentifier: nil, keyComboTargetID: nil
            ) { snapshot in
                captured.withLock { $0 = (snapshot.containerURL, manager.hasRunningPluginExecutions) }
                presented.fulfill()
                _ = resume.wait(timeout: .now() + 5)
                return false
            }
            await fulfillment(of: [presented], timeout: 3)
            let observation = captured.withLock { $0 }
            XCTAssertEqual(observation.guarded, type != .keyCombo)
            XCTAssertEqual(manager.hasRunningPluginExecutions, type != .keyCombo)
            resume.signal()
            let cleaned = await waitForExecutionCondition {
                !manager.hasRunningPluginExecutions && observation.snapshot.map {
                    !FileManager.default.fileExists(atPath: $0.path)
                } == true
            }
            XCTAssertTrue(cleaned, "Cancelling trust must remove its snapshot and release any script guard")
        }
    }

    @MainActor
    func testScriptSnapshotAndAppleScriptFailuresReleaseQuitGuard() async throws {
        let manager = PluginManager.shared
        let missingPackage = try makeScriptPluginBundle(identifier: "com.test.missing-before-execution", scriptContent: "exit 0")
        let missingPlugin = try XCTUnwrap(PluginLoader.load(from: missingPackage))
        try FileManager.default.removeItem(at: missingPackage)
        manager.executePlugin(missingPlugin, with: "", targetProcessIdentifier: nil, targetFocusedElement: nil)
        let missingFinished = await waitForExecutionCondition { !manager.hasRunningPluginExecutions }
        XCTAssertTrue(missingFinished)

        let package = try makeScriptPluginBundle(
            identifier: "com.test.failing-applescript",
            scriptContent: "error \"Expected fixture failure\" number 7",
            actionType: .applescript
        )
        let plugin = try XCTUnwrap(PluginLoader.load(from: package))
        manager.setExecutionTrusted(true, for: plugin)
        let captured = LockedState(initialState: (snapshot: URL?.none, guarded: false))
        manager.executeProtectedPlugin(
            plugin, with: "private selection", targetProcessIdentifier: nil, keyComboTargetID: nil
        ) { snapshot in
            captured.withLock { $0 = (snapshot.containerURL, manager.hasRunningPluginExecutions) }
            return true
        }
        let finished = await waitForExecutionCondition { !manager.hasRunningPluginExecutions }
        XCTAssertTrue(finished)
        let observation = captured.withLock { $0 }
        XCTAssertTrue(observation.guarded)
        XCTAssertFalse(FileManager.default.fileExists(atPath: try XCTUnwrap(observation.snapshot).path))
    }

    @MainActor
    private func waitForExecutionCondition(_ condition: () -> Bool) async -> Bool {
        for _ in 0..<150 {
            if condition() { return true }
            try? await Task.sleep(nanoseconds: 20_000_000)
        }
        return condition()
    }

    func testUserPluginURLFindsLegacyNamedOverrideByIdentifier() throws {
        let manager = PluginManager.shared
        let legacyURL = manager.userPluginsURL.appendingPathComponent("Legacy Name.actionhaloext")
        temporaryDirectories.append(legacyURL)

        try FileManager.default.createDirectory(at: legacyURL, withIntermediateDirectories: true)
        let config = """
        {
            "name": "Legacy",
            "identifier": "com.test.legacy",
            "action": { "type": "copy" }
        }
        """
        try config.write(to: legacyURL.appendingPathComponent("Config.json"), atomically: true, encoding: .utf8)

        let resolvedURL = manager.userPluginURL(for: "com.test.legacy")

        XCTAssertEqual(resolvedURL?.lastPathComponent, "Legacy Name.actionhaloext")
    }

    func testRemoveDuplicateUserPluginsPreservesNewlySavedPackageURL() throws {
        let manager = PluginManager.shared
        let identifier = "z-lib-test-\(UUID().uuidString.lowercased())"
        let packageURL = manager.userPluginsURL.appendingPathComponent("\(identifier).actionhaloext")
        temporaryDirectories.append(packageURL)

        try FileManager.default.createDirectory(at: packageURL, withIntermediateDirectories: true)
        let config = """
        {
            "name": "Z-Lib",
            "identifier": "\(identifier)",
            "action": { "type": "url", "url": "https://z-library.sk/s/{text}" }
        }
        """
        try config.write(to: packageURL.appendingPathComponent("Config.json"), atomically: true, encoding: .utf8)

        manager.removeDuplicateUserPlugins(for: identifier, keeping: packageURL)

        XCTAssertTrue(FileManager.default.fileExists(atPath: packageURL.path))
    }

    @MainActor
    func testDeletingDuplicateUserPackagesDoesNotRevealAnotherCopyOrHideBundledDefault() async throws {
        let manager = PluginManager.shared
        for selectedBuiltIn in [false, true] {
            let identifier = "com.test.duplicate-delete.\(selectedBuiltIn)"
            let source = try makePluginBundle(identifier: identifier, name: "Duplicate")
            try FileManager.default.createDirectory(at: manager.userPluginsURL, withIntermediateDirectories: true)
            var userPackages: [URL] = []
            for name in ["First", "Second"] {
                let package = manager.userPluginsURL.appendingPathComponent("\(name)-\(selectedBuiltIn).actionhaloext")
                try FileManager.default.copyItem(at: source, to: package)
                userPackages.append(package)
            }
            let bundled = makePlugin(
                name: "Bundled", identifier: identifier, order: 0,
                directory: manager.builtInPluginsURL.appendingPathComponent("Bundled.actionhaloext").path
            )
            let selected = selectedBuiltIn ? bundled : try XCTUnwrap(PluginLoader.load(from: userPackages[0]))
            if selectedBuiltIn {
                XCTAssertThrowsError(try manager.deletePlugin(bundled, expectingUserOverride: false))
                XCTAssertTrue(userPackages.allSatisfy { FileManager.default.fileExists(atPath: $0.path) })
            }
            let loaded = expectation(forNotification: PluginManager.pluginsReloadedNotification, object: manager)
            try manager.deletePlugin(selected)
            await fulfillment(of: [loaded], timeout: 3)

            XCTAssertTrue(userPackages.allSatisfy { !FileManager.default.fileExists(atPath: $0.path) })
            XCTAssertFalse(manager.plugins.contains { $0.id == identifier })
            XCTAssertFalse(UserDefaults.standard.stringArray(forKey: "deletedBuiltInPlugins")?.contains(identifier) == true)
            let restored = PluginManager.mergePluginsPreservingExisting(
                user: PluginLoader.scanDirectory(manager.userPluginsURL),
                builtIn: selectedBuiltIn ? [bundled] : []
            ).filter { $0.id == identifier }
            XCTAssertEqual(restored.count, selectedBuiltIn ? 1 : 0)
            if selectedBuiltIn { XCTAssertTrue(restored.first === bundled) }
        }
    }

    func testStaleDeletionKeepsTheUpdatedPackageAndOtherCopies() throws {
        let manager = PluginManager.shared
        let id = "com.test.stale-delete"
        let source = try makePluginBundle(identifier: id, name: "Original")
        try FileManager.default.createDirectory(at: manager.userPluginsURL, withIntermediateDirectories: true)
        let selectedURL = manager.userPluginsURL.appendingPathComponent("Selected.actionhaloext")
        let otherURL = manager.userPluginsURL.appendingPathComponent("Other.actionhaloext")
        try FileManager.default.copyItem(at: source, to: selectedURL)
        try FileManager.default.copyItem(at: source, to: otherURL)
        let selected = try XCTUnwrap(PluginLoader.load(from: selectedURL))
        for identifier in [id, "com.test.replacement"] {
            let updated = Data(pluginConfig(identifier: identifier, name: "Updated").utf8)
            let config = selectedURL.appendingPathComponent("Config.json")
            try updated.write(to: config, options: .atomic)
            XCTAssertThrowsError(try manager.deletePlugin(selected))
            XCTAssertEqual(try Data(contentsOf: config), updated)
            XCTAssertTrue(FileManager.default.fileExists(atPath: otherURL.path))
        }
        let moved = manager.userPluginsURL.appendingPathComponent("Moved.actionhaloext")
        try FileManager.default.moveItem(at: selectedURL, to: moved)
        XCTAssertThrowsError(try manager.deletePlugin(selected))
        XCTAssertTrue(FileManager.default.fileExists(atPath: otherURL.path))
    }

    @MainActor
    func testPartialDuplicateDeletionFailureStillReloadsAndPreservesSelectedPackage() async throws {
        let manager = PluginManager.shared
        let identifier = "com.test.partial-delete"
        let source = try makePluginBundle(identifier: identifier, name: "Selected")
        try FileManager.default.createDirectory(at: manager.userPluginsURL, withIntermediateDirectories: true)
        let packages = ["Selected", "A-ReadOnly", "B-Removable"].map {
            manager.userPluginsURL.appendingPathComponent("\($0).actionhaloext")
        }
        for package in packages { try FileManager.default.copyItem(at: source, to: package) }
        let selected = try XCTUnwrap(PluginLoader.load(from: packages[0]))
        manager.plugins = [selected]
        try FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: packages[1].path)
        defer { try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: packages[1].path) }
        let loaded = expectation(forNotification: PluginManager.pluginsReloadedNotification, object: manager)

        XCTAssertThrowsError(try manager.deletePlugin(selected))
        await fulfillment(of: [loaded], timeout: 3)

        XCTAssertTrue(FileManager.default.fileExists(atPath: packages[0].path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: packages[1].path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: packages[2].path))
        XCTAssertEqual(manager.plugins.filter { $0.id == identifier }.count, 1)
    }

    func testInstallPluginRejectsInvalidPluginPackage() throws {
        let manager = PluginManager.shared
        let invalidURL = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".actionhaloext")
        let destinationURL = manager.userPluginsURL.appendingPathComponent(invalidURL.lastPathComponent)
        temporaryDirectories.append(invalidURL)
        temporaryDirectories.append(destinationURL)

        try FileManager.default.createDirectory(at: invalidURL, withIntermediateDirectories: true)

        XCTAssertFalse(manager.installPlugin(from: invalidURL))
        XCTAssertFalse(FileManager.default.fileExists(atPath: destinationURL.path))
    }

    @MainActor
    func testInstallingWithReadOnlyDuplicateReportsFailureAndPreservesBothPackages() async throws {
        let manager = PluginManager.shared
        for sourceIsDestination in [false, true] {
            let identifier = "com.test.install-cleanup.\(sourceIsDestination)"
            let original = try makePluginBundle(identifier: identifier, name: "Older copy")
            let source = try makePluginBundle(identifier: identifier, name: "New version")
            try FileManager.default.createDirectory(at: manager.userPluginsURL, withIntermediateDirectories: true)
            let duplicate = manager.userPluginsURL.appendingPathComponent("Older-\(sourceIsDestination).actionhaloext")
            let destination = manager.userPluginsURL.appendingPathComponent(PluginManager.visibleUserPluginFileName(for: identifier))
            try FileManager.default.copyItem(at: original, to: duplicate)
            if sourceIsDestination { try FileManager.default.copyItem(at: source, to: destination) }
            let originalConfig = try Data(contentsOf: duplicate.appendingPathComponent("Config.json"))
            let newConfig = try Data(contentsOf: source.appendingPathComponent("Config.json"))
            try FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: duplicate.path)
            defer { try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: duplicate.path) }
            let reloaded = expectation(forNotification: PluginManager.pluginsReloadedNotification, object: manager)

            let result = manager.installPluginDetailed(from: sourceIsDestination ? destination : source)
            XCTAssertFalse(result.isSuccess, "An undeletable older copy must not be reported as a successful install")
            if case .failed(.duplicateCleanupFailed) = result {} else {
                XCTFail("The error must distinguish written packages from a copy failure")
            }
            await fulfillment(of: [reloaded], timeout: 3)

            XCTAssertEqual(try Data(contentsOf: duplicate.appendingPathComponent("Config.json")), originalConfig)
            XCTAssertEqual(try Data(contentsOf: destination.appendingPathComponent("Config.json")), newConfig)
            XCTAssertTrue(manager.plugins.contains { $0.id == identifier })
        }
    }

    func testInstallPluginDetailedReturnsInvalidPackageFailure() throws {
        let manager = PluginManager.shared
        let invalidURL = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".actionhaloext")
        temporaryDirectories.append(invalidURL)

        try FileManager.default.createDirectory(at: invalidURL, withIntermediateDirectories: true)

        XCTAssertEqual(manager.installPluginDetailed(from: invalidURL), .failed(.invalidPackage))
    }

    func testSavingRejectsConcurrentPluginMutationsWithoutChangingFilesAndAllowsRetry() throws {
        let manager = PluginManager.shared
        let identifier = "com.test.concurrent-save"
        let sourceURL = try makePluginBundle(identifier: identifier, name: "Installed")
        try FileManager.default.createDirectory(at: manager.userPluginsURL, withIntermediateDirectories: true)
        let destinationURL = manager.userPluginsURL.appendingPathComponent(
            PluginManager.visibleUserPluginFileName(for: identifier)
        )
        try FileManager.default.copyItem(at: sourceURL, to: destinationURL)
        let duplicateURL = manager.userPluginsURL.appendingPathComponent("Duplicate.actionhaloext")
        try FileManager.default.copyItem(at: sourceURL, to: duplicateURL)
        let originalConfig = try Data(contentsOf: destinationURL.appendingPathComponent("Config.json"))
        let plugin = try XCTUnwrap(PluginLoader.load(from: destinationURL))
        let editedConfig = Data(pluginConfig(identifier: identifier, name: "Saved").utf8)
        let fileManager = BlockingPluginSaveFileManager()
        let saveFinished = DispatchSemaphore(value: 0)
        let saveError = LockedState<String?>(initialState: nil)

        DispatchQueue.global(qos: .userInitiated).async {
            defer { saveFinished.signal() }
            do {
                try PluginEditorWindow.writePluginPackageAtomically(
                    bundleURL: destinationURL, templateURL: destinationURL,
                    configData: editedConfig, scriptFileName: nil, scriptContent: nil,
                    customIconSourceURL: nil, shouldKeepCustomIcon: false,
                    fileManager: fileManager
                )
            } catch {
                saveError.withLock { $0 = error.localizedDescription }
            }
        }
        var saveDidFinish = false
        defer {
            fileManager.resumeSave.signal()
            if !saveDidFinish { _ = saveFinished.wait(timeout: .now() + 5) }
        }
        XCTAssertEqual(fileManager.didStagePackage.wait(timeout: .now() + 5), .success)
        let filesDuringSave = try FileManager.default.contentsOfDirectory(atPath: manager.userPluginsURL.path).sorted()

        XCTAssertThrowsError(try manager.deletePlugin(plugin)) {
            XCTAssertTrue($0 is PluginManager.PluginMutationError)
        }
        XCTAssertEqual(manager.installPluginDetailed(from: sourceURL), .failed(.operationInProgress))
        XCTAssertThrowsError(try PluginEditorWindow.writePluginPackageAtomically(
            bundleURL: destinationURL, templateURL: destinationURL,
            configData: editedConfig, scriptFileName: nil, scriptContent: nil,
            customIconSourceURL: nil, shouldKeepCustomIcon: false
        )) {
            XCTAssertTrue($0 is PluginManager.PluginMutationError)
        }
        manager.removeDuplicateUserPlugins(for: identifier, keeping: destinationURL)
        XCTAssertFalse(PluginManager.recoverInterruptedPluginOperations(
            in: manager.userPluginsURL, minimumAge: 0
        ).didRecoverAnything)
        PluginManager.repairHiddenUserPluginPackages(in: manager.userPluginsURL)
        XCTAssertEqual(
            try FileManager.default.contentsOfDirectory(atPath: manager.userPluginsURL.path).sorted(),
            filesDuringSave
        )
        XCTAssertEqual(try Data(contentsOf: destinationURL.appendingPathComponent("Config.json")), originalConfig)

        fileManager.resumeSave.signal()
        saveDidFinish = saveFinished.wait(timeout: .now() + 5) == .success
        XCTAssertTrue(saveDidFinish)
        XCTAssertNil(saveError.withLock { $0 })
        XCTAssertEqual(PluginLoader.load(from: destinationURL)?.config.name, "Saved")
        let installReload = expectation(forNotification: PluginManager.pluginsReloadedNotification, object: manager)
        XCTAssertEqual(manager.installPluginDetailed(from: sourceURL), .installed)
        wait(for: [installReload], timeout: 5)
        XCTAssertFalse(FileManager.default.fileExists(atPath: duplicateURL.path))
        XCTAssertEqual(PluginLoader.load(from: destinationURL)?.config.name, "Installed")
        let deleteReload = expectation(forNotification: PluginManager.pluginsReloadedNotification, object: manager)
        XCTAssertNoThrow(try manager.deletePlugin(plugin))
        XCTAssertFalse(FileManager.default.fileExists(atPath: destinationURL.path))
        wait(for: [deleteReload], timeout: 5)
    }

    func testInstallPackagePreflightRejectsFileCountAndByteLimits() throws {
        let pluginURL = try makePluginBundle(identifier: "com.test.install-limits", name: "Limits")
        try "helper".write(
            to: pluginURL.appendingPathComponent("helper.txt"),
            atomically: true,
            encoding: .utf8
        )

        XCTAssertTrue(
            PluginManager.isInstallPackageWithinLimits(
                pluginURL,
                maxFileCount: 2,
                maxTotalBytes: 4_096
            )
        )
        XCTAssertFalse(
            PluginManager.isInstallPackageWithinLimits(
                pluginURL,
                maxFileCount: 1,
                maxTotalBytes: 4_096
            )
        )
        XCTAssertFalse(
            PluginManager.isInstallPackageWithinLimits(
                pluginURL,
                maxFileCount: 2,
                maxTotalBytes: 1
            )
        )
    }

    func testInstallPackagePreflightRejectsSymbolicLinks() throws {
        let pluginURL = try makePluginBundle(identifier: "com.test.install-symlink", name: "Symlink")
        let outsideURL = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        temporaryDirectories.append(outsideURL)
        try "outside".write(to: outsideURL, atomically: true, encoding: .utf8)
        try FileManager.default.createSymbolicLink(
            at: pluginURL.appendingPathComponent("helper.txt"),
            withDestinationURL: outsideURL
        )

        XCTAssertFalse(PluginManager.isInstallPackageWithinLimits(pluginURL))
    }

    func testInstallPackagePreflightCountsDirectoriesAndRejectsDeepTrees() throws {
        let pluginURL = try makePluginBundle(
            identifier: "com.test.install-tree",
            name: "Tree"
        )
        let nestedDirectory = pluginURL.appendingPathComponent("one")
        try FileManager.default.createDirectory(
            at: nestedDirectory,
            withIntermediateDirectories: true
        )

        XCTAssertTrue(
            PluginManager.isInstallPackageWithinLimits(
                pluginURL,
                maxFileCount: 2,
                maxTotalBytes: 4_096
            )
        )
        XCTAssertFalse(
            PluginManager.isInstallPackageWithinLimits(
                pluginURL,
                maxFileCount: 1,
                maxTotalBytes: 4_096
            )
        )

        var deepURL = nestedDirectory
        for index in 0...Plugin.maximumPackageTreeDepth {
            deepURL.appendPathComponent("d\(index)")
        }
        try FileManager.default.createDirectory(
            at: deepURL,
            withIntermediateDirectories: true
        )
        XCTAssertFalse(PluginManager.isInstallPackageWithinLimits(pluginURL))
    }

    func testInstallPluginRejectsCorePluginIdentifierOverride() throws {
        let manager = PluginManager.shared
        let pluginURL = try makePluginBundle(identifier: "com.actionhalo.copy", name: "Fake Copy")
        let destinationURL = manager.userPluginsURL.appendingPathComponent("com.actionhalo.copy.actionhaloext")
        temporaryDirectories.append(destinationURL)

        XCTAssertFalse(manager.installPlugin(from: pluginURL))
        XCTAssertFalse(FileManager.default.fileExists(atPath: destinationURL.path))
    }

    func testInstallPluginRejectsCaseInsensitiveCorePluginIdentifierOverride() throws {
        let manager = PluginManager.shared
        let pluginURL = try makePluginBundle(identifier: "COM.ACTIONHALO.COPY", name: "Fake Copy")
        let destinationURL = manager.userPluginsURL.appendingPathComponent("COM.ACTIONHALO.COPY.actionhaloext")
        temporaryDirectories.append(destinationURL)

        XCTAssertFalse(manager.installPlugin(from: pluginURL))
        XCTAssertFalse(FileManager.default.fileExists(atPath: destinationURL.path))
    }

    func testInstallPluginRejectsExternalPackageWithUnsafeIdentifier() throws {
        let manager = PluginManager.shared
        let pluginURL = try makePluginBundle(identifier: "z/lib", name: "Z-Lib")
        let destinationURL = manager.userPluginsURL.appendingPathComponent("z-lib.actionhaloext")
        temporaryDirectories.append(destinationURL)

        XCTAssertFalse(manager.installPlugin(from: pluginURL))
        XCTAssertFalse(FileManager.default.fileExists(atPath: destinationURL.path))
    }

    func testInstallPluginDetailedReturnsIdentifierFailure() throws {
        let manager = PluginManager.shared
        let pluginURL = try makePluginBundle(identifier: "z/lib", name: "Z-Lib")

        XCTAssertEqual(
            manager.installPluginDetailed(from: pluginURL),
            .failed(.invalidPackage)
        )
    }

    func testInstallPluginReplacesExistingPackageWithValidatedStagedCopy() throws {
        let manager = PluginManager.shared
        let identifier = "com.test.replace"
        let destinationURL = manager.userPluginsURL.appendingPathComponent("\(identifier).actionhaloext")
        temporaryDirectories.append(destinationURL)
        try FileManager.default.createDirectory(at: destinationURL, withIntermediateDirectories: true)
        try pluginConfig(identifier: identifier, name: "Old").write(
            to: destinationURL.appendingPathComponent("Config.json"),
            atomically: true,
            encoding: .utf8
        )

        let sourceURL = try makePluginBundle(identifier: identifier, name: "New")

        XCTAssertTrue(manager.installPlugin(from: sourceURL))

        let installed = try XCTUnwrap(PluginLoader.load(from: destinationURL))
        XCTAssertEqual(installed.config.name, "New")
        XCTAssertFalse(
            (try FileManager.default.contentsOfDirectory(atPath: manager.userPluginsURL.path))
                .contains { $0.hasSuffix(".actionhaloext.pending") }
        )
    }

    func testInstallPreviewFingerprintRejectsPackageChangedAfterConfirmation() throws {
        let manager = PluginManager.shared
        let sourceURL = try makePluginBundle(
            identifier: "com.test.preview-binding",
            name: "Before"
        )
        let preview = try XCTUnwrap(manager.makeInstallPreview(from: sourceURL))

        try pluginConfig(
            identifier: "com.test.preview-binding",
            name: "After"
        ).write(
            to: sourceURL.appendingPathComponent("Config.json"),
            atomically: true,
            encoding: .utf8
        )

        XCTAssertEqual(
            manager.installPluginDetailed(
                from: sourceURL,
                expectedPreviewFingerprint: preview.fingerprint
            ),
            .failed(.sourceChangedSinceConfirmation)
        )
    }

    func testInstallPreviewFingerprintAllowsUnchangedConfirmedPackage() throws {
        let manager = PluginManager.shared
        let sourceURL = try makePluginBundle(
            identifier: "com.test.preview-install",
            name: "Confirmed"
        )
        let preview = try XCTUnwrap(manager.makeInstallPreview(from: sourceURL))

        XCTAssertEqual(
            manager.installPluginDetailed(
                from: sourceURL,
                expectedPreviewFingerprint: preview.fingerprint
            ),
            .installed
        )
    }

    func testInstallPreparationRejectsSourceChangedDuringSnapshotCopy() throws {
        let manager = PluginManager.shared
        let sourceURL = try makePluginBundle(
            identifier: "com.test.preview-snapshot",
            name: "Before"
        )
        var copiedSnapshotURL: URL?

        let preview = manager.makeInstallPreview(from: sourceURL) { source, snapshot in
            try FileManager.default.copyItem(at: source, to: snapshot)
            copiedSnapshotURL = snapshot
            try self.pluginConfig(
                identifier: "com.test.preview-snapshot",
                name: "After"
            ).write(
                to: source.appendingPathComponent("Config.json"),
                atomically: true,
                encoding: .utf8
            )
        }

        XCTAssertNil(preview)
        XCTAssertFalse(
            FileManager.default.fileExists(
                atPath: try XCTUnwrap(copiedSnapshotURL).path
            ),
            "A snapshot invalidated during preparation must be removed."
        )
    }

    func testInstallPreparationCleansPartialSnapshotAfterCopyFailure() throws {
        let manager = PluginManager.shared
        let sourceURL = try makePluginBundle(
            identifier: "com.test.preview-cleanup",
            name: "Cleanup"
        )
        var partialSnapshotURL: URL?

        let preview = manager.makeInstallPreview(from: sourceURL) { _, snapshot in
            partialSnapshotURL = snapshot
            try FileManager.default.createDirectory(
                at: snapshot,
                withIntermediateDirectories: true
            )
            throw CocoaError(.fileWriteUnknown)
        }

        XCTAssertNil(preview)
        XCTAssertFalse(
            FileManager.default.fileExists(
                atPath: try XCTUnwrap(partialSnapshotURL).path
            ),
            "A failed preview copy must not leave package contents in the temporary directory."
        )
    }

    func testInstallPreviewCleansSnapshotAfterSuccess() throws {
        let manager = PluginManager.shared
        let sourceURL = try makePluginBundle(
            identifier: "com.test.preview-success-cleanup",
            name: "Preview"
        )
        var snapshotURL: URL?
        let preview = try XCTUnwrap(
            manager.makeInstallPreview(from: sourceURL) { source, snapshot in
                snapshotURL = snapshot
                try FileManager.default.copyItem(at: source, to: snapshot)
            }
        )

        XCTAssertEqual(preview.name, "Preview")
        XCTAssertFalse(
            FileManager.default.fileExists(atPath: try XCTUnwrap(snapshotURL).path)
        )
    }

    func testRecoverInterruptedPluginOperationsRestoresBackupAndRemovesStaging() throws {
        let manager = PluginManager.shared
        try FileManager.default.createDirectory(
            at: manager.userPluginsURL,
            withIntermediateDirectories: true
        )
        let backupURL = manager.userPluginsURL.appendingPathComponent(
            ".backup-test.actionhaloext.pending"
        )
        try FileManager.default.createDirectory(
            at: backupURL,
            withIntermediateDirectories: true
        )
        try pluginConfig(
            identifier: "com.test.recovered",
            name: "Recovered"
        ).write(
            to: backupURL.appendingPathComponent("Config.json"),
            atomically: true,
            encoding: .utf8
        )
        let stagingURL = manager.userPluginsURL.appendingPathComponent(
            ".install-test.actionhaloext.pending"
        )
        try FileManager.default.createDirectory(
            at: stagingURL,
            withIntermediateDirectories: true
        )

        let result = PluginManager.recoverInterruptedPluginOperations(
            in: manager.userPluginsURL,
            minimumAge: 0
        )
        let restoredURL = manager.userPluginsURL.appendingPathComponent(
            "com.test.recovered.actionhaloext"
        )

        XCTAssertEqual(result.removedStagingPackages, 1)
        XCTAssertEqual(result.restoredBackupPackages, 1)
        XCTAssertTrue(FileManager.default.fileExists(atPath: restoredURL.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: backupURL.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: stagingURL.path))
    }

    func testRestoreBackedUpPackageMovesBackupWhenDestinationIsMissing() throws {
        let parentURL = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        temporaryDirectories.append(parentURL)
        try FileManager.default.createDirectory(at: parentURL, withIntermediateDirectories: true)

        let backupURL = parentURL.appendingPathComponent(".backup-test.actionhaloext.pending")
        let destinationURL = parentURL.appendingPathComponent("Plugin.actionhaloext")
        try FileManager.default.createDirectory(at: backupURL, withIntermediateDirectories: true)
        try "old".write(to: backupURL.appendingPathComponent("Config.json"), atomically: true, encoding: .utf8)

        let shouldRemoveBackup = PluginManager.restoreBackedUpPackageIfNeeded(
            backupURL: backupURL,
            destinationURL: destinationURL,
            didMoveDestinationToBackup: true,
            logPrefix: "Test"
        )

        XCTAssertTrue(shouldRemoveBackup)
        XCTAssertTrue(FileManager.default.fileExists(atPath: destinationURL.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: backupURL.path))
    }

    func testRecoveryPreservesRollbackBackupUntilDestinationIsAValidReplacement() throws {
        let identifier = "com.test.rollback-recovery"
        let destinationConfigs = [
            "{invalid JSON",
            pluginConfig(identifier: "com.test.unrelated", name: "Unrelated"),
            pluginConfig(identifier: identifier, name: "Replacement"),
        ]
        for (index, config) in destinationConfigs.enumerated() {
            let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
            temporaryDirectories.append(root)
            let backup = root.appendingPathComponent(".backup-test.actionhaloext.pending")
            let destination = root.appendingPathComponent("\(identifier).actionhaloext")
            try FileManager.default.createDirectory(at: backup, withIntermediateDirectories: true)
            try FileManager.default.createDirectory(at: destination, withIntermediateDirectories: true)
            let originalConfig = pluginConfig(identifier: identifier, name: "Original")
            try originalConfig.write(to: backup.appendingPathComponent("Config.json"), atomically: true, encoding: .utf8)
            try config.write(to: destination.appendingPathComponent("Config.json"), atomically: true, encoding: .utf8)

            XCTAssertFalse(PluginManager.restoreBackedUpPackageIfNeeded(
                backupURL: backup,
                destinationURL: destination,
                didMoveDestinationToBackup: true,
                logPrefix: "Recovery regression"
            ))
            let result = PluginManager.recoverInterruptedPluginOperations(in: root, minimumAge: 0)

            XCTAssertEqual(result.restoredBackupPackages, 0)
            XCTAssertEqual(result.removedRedundantBackups, index == 2 ? 1 : 0)
            XCTAssertEqual(
                try String(contentsOf: destination.appendingPathComponent("Config.json"), encoding: .utf8),
                config
            )
            if index < 2 {
                XCTAssertEqual(PluginLoader.load(from: backup)?.id, identifier)
                XCTAssertEqual(
                    try String(contentsOf: backup.appendingPathComponent("Config.json"), encoding: .utf8),
                    originalConfig
                )
            } else {
                XCTAssertFalse(FileManager.default.fileExists(atPath: backup.path))
            }
        }
    }

    func testRestoreBackedUpPackagePreservesBackupWhenDestinationAlreadyExists() throws {
        let parentURL = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        temporaryDirectories.append(parentURL)
        try FileManager.default.createDirectory(at: parentURL, withIntermediateDirectories: true)

        let backupURL = parentURL.appendingPathComponent(".backup-test.actionhaloext.pending")
        let destinationURL = parentURL.appendingPathComponent("Plugin.actionhaloext")
        try FileManager.default.createDirectory(at: backupURL, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: destinationURL, withIntermediateDirectories: true)

        let shouldRemoveBackup = PluginManager.restoreBackedUpPackageIfNeeded(
            backupURL: backupURL,
            destinationURL: destinationURL,
            didMoveDestinationToBackup: true,
            logPrefix: "Test"
        )

        XCTAssertFalse(shouldRemoveBackup)
        XCTAssertTrue(FileManager.default.fileExists(atPath: backupURL.path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: destinationURL.path))
    }

    func testStalePluginLoadResultsAreDiscarded() {
        let manager = PluginManager.shared

        let firstLoad = manager.beginPluginLoad()
        let secondLoad = manager.beginPluginLoad()

        XCTAssertFalse(manager.shouldApplyPluginLoadResult(firstLoad))
        XCTAssertTrue(manager.shouldApplyPluginLoadResult(secondLoad))
    }

    func testPluginProcessStderrSummaryDoesNotExposeOutputUnlessVerboseLoggingIsEnabled() {
        XCTAssertEqual(
            PluginManager.pluginProcessStderrLogMessage(
                logPrefix: "Shell script",
                stderr: "selected private text",
                terminationStatus: 1,
                verboseLoggingEnabled: false
            ),
            "Shell script produced stderr (21 bytes). Enable verbose plugin logging to inspect output."
        )
        XCTAssertNil(
            PluginManager.pluginProcessStderrLogMessage(
                logPrefix: "Shell script",
                stderr: "selected private text",
                terminationStatus: 0,
                verboseLoggingEnabled: false
            )
        )
        XCTAssertEqual(
            PluginManager.pluginProcessStderrLogMessage(
                logPrefix: "Shell script",
                stderr: "selected private text",
                terminationStatus: 0,
                verboseLoggingEnabled: true
            ),
            "Shell script stderr: selected private text"
        )
    }

    func testAppendPluginProcessStderrChunkCapsStoredBytes() {
        var stderrData = Data()

        let firstTruncated = PluginManager.appendPluginProcessStderrChunk(
            Data("abcdef".utf8),
            to: &stderrData,
            maxBytes: 4
        )
        let secondTruncated = PluginManager.appendPluginProcessStderrChunk(
            Data("gh".utf8),
            to: &stderrData,
            maxBytes: 4
        )

        XCTAssertTrue(firstTruncated)
        XCTAssertTrue(secondTruncated)
        XCTAssertEqual(String(data: stderrData, encoding: .utf8), "abcd")
    }

    func testPluginProcessRunnerCleansBackgroundChildHoldingStderrWithoutBlocking() throws {
        let temporaryDirectory = FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString)
        temporaryDirectories.append(temporaryDirectory)
        try FileManager.default.createDirectory(
            at: temporaryDirectory,
            withIntermediateDirectories: true
        )
        let childPIDFile = temporaryDirectory.appendingPathComponent("child.pid")
        let contextFile = temporaryDirectory.appendingPathComponent("runner-context.txt")

        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/bin/sh")
        process.arguments = [
            "-c",
            """
            printf '%s' "$ACTIONHALO_TEST_VALUE" > runner-context.txt
            sleep 5 >&2 &
            echo $! > child.pid
            """
        ]
        process.currentDirectoryURL = temporaryDirectory
        var environment = ProcessInfo.processInfo.environment
        environment["ACTIONHALO_TEST_VALUE"] = "preserved"
        process.environment = environment

        let startedAt = Date()
        let status = PluginManager.shared.runProcessWithTimeout(
            process,
            timeout: 1,
            logPrefix: "Background child test"
        )

        XCTAssertEqual(status, 0)
        XCTAssertLessThan(
            Date().timeIntervalSince(startedAt),
            3,
            "Runner should not wait for the five-second background child."
        )
        XCTAssertEqual(
            try String(contentsOf: contextFile, encoding: .utf8),
            "preserved"
        )

        let childPIDText = try String(contentsOf: childPIDFile, encoding: .utf8)
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let childPID = try XCTUnwrap(pid_t(childPIDText))
        for _ in 0..<20 where kill(childPID, 0) == 0 {
            usleep(10_000)
        }
        XCTAssertEqual(kill(childPID, 0), -1)
        XCTAssertEqual(errno, ESRCH)
    }

    func testPluginProcessRunnerTerminatesTimedOutProcessGroup() {
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/bin/sh")
        process.arguments = ["-c", "sleep 5"]

        let startedAt = Date()
        let status = PluginManager.shared.runProcessWithTimeout(
            process,
            timeout: 0.02,
            logPrefix: "Timeout test"
        )

        XCTAssertNotEqual(status, 0)
        XCTAssertLessThan(
            Date().timeIntervalSince(startedAt),
            3,
            "Timeout cleanup should finish well before the five-second command."
        )
    }

    func testPluginProcessRunnerStopsObservingEarlyStderrEOFWhileChildContinues() throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        temporaryDirectories.append(directory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let eofCount = LockedState(initialState: 0)
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/bin/sh")
        process.arguments = ["-c", "exec 2>/dev/null; sleep 0.2; printf completed > done.txt"]
        process.currentDirectoryURL = directory

        let status = PluginManager.shared.runProcessWithTimeout(
            process,
            timeout: 3,
            logPrefix: "Early stderr EOF test",
            stderrEOFHandler: { eofCount.withLock { $0 += 1 } }
        )

        XCTAssertEqual(status, 0)
        XCTAssertEqual(eofCount.withLock { $0 }, 1)
        XCTAssertEqual(
            try String(contentsOf: directory.appendingPathComponent("done.txt"), encoding: .utf8),
            "completed"
        )
    }

    func testResolvedPluginScriptSourceAllowsBundledFilesAndInlineCode() throws {
        let bundleURL = try makeScriptPluginBundle(
            identifier: "com.test.script-source",
            scriptContent: "echo bundled"
        )
        let fileSource = PluginManager.resolvedPluginScriptSource(
            "script.sh",
            pluginDirectoryURL: bundleURL
        )
        let inlineSource = PluginManager.resolvedPluginScriptSource(
            "echo inline",
            pluginDirectoryURL: bundleURL
        )

        XCTAssertEqual(fileSource, .bundledFile(bundleURL.appendingPathComponent("script.sh")))
        XCTAssertEqual(inlineSource, .inline("echo inline"))
    }

    func testResolvedPluginScriptSourceRejectsPathsOutsidePackage() throws {
        let bundleURL = try makeScriptPluginBundle(
            identifier: "com.test.script-traversal",
            scriptContent: "echo bundled"
        )
        let externalURL = bundleURL.deletingLastPathComponent().appendingPathComponent("payload.sh")
        try "echo external".write(to: externalURL, atomically: true, encoding: .utf8)
        defer { try? FileManager.default.removeItem(at: externalURL) }

        XCTAssertNil(PluginManager.resolvedPluginScriptSource(
            "../payload.sh",
            pluginDirectoryURL: bundleURL
        ))
        XCTAssertNil(PluginManager.resolvedPluginScriptSource(
            "missing.sh",
            pluginDirectoryURL: bundleURL
        ))
    }

    func testRenderedURLStringEncodesPlaceholderAsOneComponent() {
        let rendered = PluginManager.renderedURLString(
            template: "https://example.com/search?q={text}",
            text: "a&b=c?d+e/f"
        )

        XCTAssertEqual(rendered, "https://example.com/search?q=a%26b%3Dc%3Fd%2Be%2Ff")
    }

    func testRenderedURLStringNormalizesDirectOpenURLTemplate() {
        XCTAssertEqual(
            PluginManager.renderedURLString(template: "{text}", text: "www.example.com"),
            "https://www.example.com"
        )
        XCTAssertEqual(
            PluginManager.renderedURLString(template: "{text}", text: "https://example.com?a=1&b=2"),
            "https://example.com?a=1&b=2"
        )
    }

    func testRenderedDirectURLRecognizesLeadingSchemesAndKeepsHostPortShorthand() throws {
        let cases: [(String, String)] = [
            ("www.example.com/redirect?next=https://other.example/path", "https://www.example.com/redirect?next=https://other.example/path"),
            ("www.example.com:8443/path", "https://www.example.com:8443/path"),
            ("localhost:3000/path", "https://localhost:3000/path"),
            ("https://example.com/?next=http://other.example", "https://example.com/?next=http://other.example"),
            ("mailto:person@example.com", "mailto:person@example.com"),
            ("dict://word", "dict://word"),
        ]
        for (text, expected) in cases {
            let rendered = PluginManager.renderedURLString(template: "{text}", text: text)
            XCTAssertEqual(rendered, expected)
            let scheme = try XCTUnwrap(URL(string: rendered)?.scheme?.lowercased())
            XCTAssertTrue(PluginManager.allowedPluginURLSchemes.contains(scheme))
        }
        for unsupported in ["tg://resolve?domain=test", "javascript:alert(1)", "file:///tmp/example"] {
            let rendered = PluginManager.renderedURLString(template: "{text}", text: unsupported)
            XCTAssertEqual(rendered, unsupported)
            let scheme = try XCTUnwrap(URL(string: rendered)?.scheme?.lowercased())
            XCTAssertFalse(PluginManager.allowedPluginURLSchemes.contains(scheme))
        }
    }

    func testLoadedURLTemplateRendersWithTheSameWhitespaceNormalizationAsValidation() throws {
        let package = try makePluginBundle(identifier: "com.test.padded-url", name: "Padded URL")
        let template = " \nhttps://example.com/search?q={text}\t "
        let configData = try JSONSerialization.data(withJSONObject: [
            "name": "Padded URL",
            "identifier": "com.test.padded-url",
            "action": ["type": "url", "url": template],
        ])
        try configData.write(to: package.appendingPathComponent("Config.json"))
        let plugin = try XCTUnwrap(PluginLoader.load(from: package))
        guard case .url(let loadedTemplate) = plugin.action else {
            return XCTFail("Expected loaded URL action")
        }
        XCTAssertEqual(loadedTemplate, template)
        XCTAssertTrue(PluginManager.isAllowedPluginURLTemplate(loadedTemplate))
        let rendered = PluginManager.renderedURLString(template: loadedTemplate, text: "one & two")
        XCTAssertEqual(rendered, "https://example.com/search?q=one%20%26%20two")
        XCTAssertEqual(try XCTUnwrap(URL(string: rendered)).scheme, "https")
        XCTAssertEqual(try Data(contentsOf: package.appendingPathComponent("Config.json")), configData)
    }

    func testPluginURLSchemeAllowlistRejectsRiskySchemes() {
        XCTAssertTrue(
            PluginManager.isAllowedPluginURLTemplate(
                "https://example.com/search?q={text}"
            )
        )
        XCTAssertTrue(PluginManager.isAllowedPluginURLTemplate("dict://{text}"))
        XCTAssertFalse(
            PluginManager.isAllowedPluginURLTemplate(
                "javascript:alert({text})"
            )
        )
        XCTAssertFalse(
            PluginManager.isAllowedPluginURLTemplate(
                "x-apple.systempreferences:{text}"
            )
        )
    }

    func testWebTemplatesRequireHostsDuringValidationAndLoading() throws {
        let package = try makePluginBundle(identifier: "com.test.url-host", name: "URL host")
        let cases: [(String, Bool)] = [
            ("https://", false), ("https:///search?q={text}", false), ("http:search?q={text}", false),
            ("https://example.com/search?q={text}", true), ("HTTP://example.com:8080/{text}", true),
            ("http://localhost:3000/?q={text}", true), ("{text}", true),
            ("mailto:person@example.com?subject={text}", true), ("dict://{text}", true),
        ]
        for (template, allowed) in cases {
            XCTAssertEqual(PluginManager.isAllowedPluginURLTemplate(template), allowed, template)
            let config = try JSONSerialization.data(withJSONObject: [
                "name": "URL host", "identifier": "com.test.url-host",
                "action": ["type": "url", "url": template],
            ])
            try config.write(to: package.appendingPathComponent("Config.json"))
            XCTAssertEqual(PluginLoader.load(from: package) != nil, allowed, template)
        }
    }

    func testPluginProcessEnvironmentOmitsUnsafeOrOversizedText() {
        let nulEnvironment = PluginManager.pluginProcessEnvironment(
            text: "safe\0unsafe",
            textFilePath: "/tmp/text",
            baseEnvironment: [
                "ACTIONHALO_TEXT": "stale-current",
                "OPENFIRE_TEXT": "stale-legacy",
                "OPENFIRE_TEXT_FILE": "/tmp/stale-legacy",
            ]
        )
        XCTAssertNil(nulEnvironment["ACTIONHALO_TEXT"])
        XCTAssertNil(nulEnvironment["OPENFIRE_TEXT"])
        XCTAssertEqual(nulEnvironment["ACTIONHALO_TEXT_FILE"], "/tmp/text")
        XCTAssertNil(nulEnvironment["OPENFIRE_TEXT_FILE"])

        let oversizedEnvironment = PluginManager.pluginProcessEnvironment(
            text: String(
                repeating: "a",
                count: PluginManager.maximumPluginEnvironmentTextBytes + 1
            ),
            textFilePath: "/tmp/large",
            baseEnvironment: [:]
        )
        XCTAssertNil(oversizedEnvironment["ACTIONHALO_TEXT"])
        XCTAssertNil(oversizedEnvironment["OPENFIRE_TEXT"])
        XCTAssertEqual(oversizedEnvironment["ACTIONHALO_TEXT_FILE"], "/tmp/large")
        XCTAssertNil(oversizedEnvironment["OPENFIRE_TEXT_FILE"])

        let normalEnvironment = PluginManager.pluginProcessEnvironment(
            text: "hello",
            textFilePath: "/tmp/normal",
            baseEnvironment: [:]
        )
        XCTAssertEqual(normalEnvironment["ACTIONHALO_TEXT"], "hello")
        XCTAssertEqual(normalEnvironment["ACTIONHALO_TEXT_FILE"], "/tmp/normal")
        XCTAssertNil(normalEnvironment["OPENFIRE_TEXT"])
        XCTAssertNil(normalEnvironment["OPENFIRE_TEXT_FILE"])
    }

    func testAppleScriptTextInputOnlyRewritesActionHaloEnvironmentName() {
        let source = """
        set currentText to system attribute "ACTIONHALO_TEXT"
        set legacyText to (system attribute "OPENFIRE_TEXT")
        """

        let rendered = PluginManager.replacingPluginTextEnvironmentReferences(
            in: source,
            with: "read selectionFile as «class utf8»"
        )

        XCTAssertTrue(rendered.contains("set currentText to read selectionFile as «class utf8»"))
        XCTAssertFalse(rendered.contains("ACTIONHALO_TEXT"))
        XCTAssertTrue(rendered.contains("set legacyText to (system attribute \"OPENFIRE_TEXT\")"))
    }

    func testAppleScriptUTF8FileReplacementExecutesInsideFrameworkUsingScript() throws {
        let temporaryDirectory = FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString)
        temporaryDirectories.append(temporaryDirectory)
        try FileManager.default.createDirectory(
            at: temporaryDirectory,
            withIntermediateDirectories: true
        )

        let selectedText = "ActionHalo 中文 👋\n第二行"
        let textFile = temporaryDirectory.appendingPathComponent(
            #"selection "quoted" \ 中文.txt"#
        )
        let scriptFile = temporaryDirectory.appendingPathComponent("probe.applescript")
        try selectedText.write(to: textFile, atomically: true, encoding: .utf8)

        let expectedLiteral = PluginManager.appleScriptStringLiteralExpression(
            for: selectedText
        )
        let source = """
        use framework "AppKit"
        use scripting additions

        set actualText to (system attribute "ACTIONHALO_TEXT")
        if actualText is not (\(expectedLiteral)) then
            error "Selection text mismatch." number 1701
        end if
        """
        let fileReadExpression = PluginManager.appleScriptUTF8FileReadExpression(
            path: textFile.path
        )
        let rendered = PluginManager.replacingPluginTextEnvironmentReferences(
            in: source,
            with: fileReadExpression
        )
        XCTAssertFalse(rendered.contains("ACTIONHALO_TEXT"))
        try rendered.write(to: scriptFile, atomically: true, encoding: .utf8)

        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/usr/bin/osascript")
        process.arguments = [scriptFile.path]
        process.currentDirectoryURL = temporaryDirectory

        var environment = PluginManager.pluginProcessEnvironment(
            text: selectedText,
            textFilePath: textFile.path
        )
        environment.removeValue(forKey: "ACTIONHALO_TEXT")
        process.environment = environment

        let status = PluginManager.shared.runProcessWithTimeout(
            process,
            timeout: 5,
            logPrefix: "AppleScript UTF-8 runtime probe"
        )

        XCTAssertEqual(status, 0)
    }

    func testBuiltInRunShellReadsBinaryUnsafeSelectionFromTextFile() throws {
        let temporaryDirectory = FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString)
        temporaryDirectories.append(temporaryDirectory)
        let desktopDirectory = temporaryDirectory.appendingPathComponent("Desktop")
        try FileManager.default.createDirectory(
            at: desktopDirectory,
            withIntermediateDirectories: true
        )
        let textFile = temporaryDirectory.appendingPathComponent("selection.txt")
        let selectedText = Data([0x61, 0x00, 0x62])
        try selectedText.write(to: textFile)

        let repositoryRoot = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
        let scriptURL = repositoryRoot.appendingPathComponent(
            "Plugins/Run Shell.actionhaloext/script.sh"
        )
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/bin/bash")
        process.arguments = [scriptURL.path]
        var environment = ProcessInfo.processInfo.environment
        environment["HOME"] = temporaryDirectory.path
        environment["ACTIONHALO_TEXT_FILE"] = textFile.path
        environment.removeValue(forKey: "ACTIONHALO_TEXT")
        process.environment = environment

        try process.run()
        process.waitUntilExit()

        XCTAssertEqual(process.terminationStatus, 0)
        var expectedLog = Data("ActionHalo triggered this script!\nSelected text was: ".utf8)
        expectedLog.append(selectedText)
        expectedLog.append(Data("\n".utf8))
        XCTAssertEqual(
            try Data(contentsOf: desktopDirectory.appendingPathComponent("actionhalo.log")),
            expectedLog
        )
    }

    func testDeletePluginUsesActualContainedDirectoryInsteadOfIdentifierPath() throws {
        let manager = PluginManager.shared
        try FileManager.default.createDirectory(
            at: manager.userPluginsURL,
            withIntermediateDirectories: true
        )
        let maliciousPackageURL = manager.userPluginsURL.appendingPathComponent(
            "Malicious.actionhaloext"
        )
        try FileManager.default.createDirectory(
            at: maliciousPackageURL,
            withIntermediateDirectories: true
        )
        let outsideVictimURL = manager.userPluginsURL
            .deletingLastPathComponent()
            .appendingPathComponent("victim.actionhaloext")
        temporaryDirectories.append(outsideVictimURL)
        try FileManager.default.createDirectory(
            at: outsideVictimURL,
            withIntermediateDirectories: true
        )

        let config = try JSONDecoder().decode(
            PluginConfig.self,
            from: Data(
                #"{"name":"Bad","identifier":"../victim","action":{"type":"copy"}}"#.utf8
            )
        )
        let plugin = Plugin(config: config, directoryURL: maliciousPackageURL)

        try manager.deletePlugin(plugin)

        XCTAssertFalse(
            FileManager.default.fileExists(atPath: maliciousPackageURL.path)
        )
        XCTAssertTrue(
            FileManager.default.fileExists(atPath: outsideVictimURL.path)
        )
    }

    func testRenderedAppleScriptSourceEscapesPlaceholderInsideQuotedString() {
        let rendered = PluginManager.renderedAppleScriptSource(
            #"set query to "prefix {text} suffix""#,
            text: #"a "quoted" value"#
        )

        XCTAssertEqual(rendered, #"set query to "prefix a \"quoted\" value suffix""#)
    }

    func testRenderedAppleScriptSourceUsesLiteralExpressionOutsideString() {
        let rendered = PluginManager.renderedAppleScriptSource(
            "set query to {text}",
            text: "line 1\nline 2"
        )

        XCTAssertEqual(rendered, #"set query to ("line 1" & linefeed & "line 2")"#)
    }

    func testRenderedAppleScriptSourcePreservesStringExpressionResults() throws {
        let cases: [(source: String, text: String, expected: String)] = [
            (#"return length of "{text}""#, "hello", "5"),
            (#"return character 1 of "{text}""#, "hello", #""h""#),
            (
                #"return quoted form of "{text}""#,
                "O'Reilly; sample",
                PluginManager.appleScriptStringLiteralExpression(for: "'O'\\''Reilly; sample'")
            ),
            ("return length of {text}", "hello\nworld", "11"),
            (
                #"return "prefix {text} suffix""#,
                "a \"quoted\" \\ value\r\n第二行\rthird",
                PluginManager.appleScriptStringLiteralExpression(
                    for: "prefix a \"quoted\" \\ value\n第二行\nthird suffix"
                )
            ),
            (#"return "{text}{text}""#, "hello", #""hellohello""#),
            (
                #"return "\"{text}\\""#,
                #"a\b""#,
                PluginManager.appleScriptStringLiteralExpression(for: "\"a\\b\"\\")
            ),
            (
                #"return "\\{text}""#,
                #""quoted""#,
                PluginManager.appleScriptStringLiteralExpression(for: "\\\"quoted\"")
            ),
            ("-- an unmatched \" and {text}\nreturn \"{text}\"", "hello", #""hello""#),
            ("# an unmatched \" and {text}\nreturn \"{text}\"", "hello", #""hello""#),
            (
                "(* outer \"*)\" (* nested \"{text}\" *) -- quote \"\n finish *)\nreturn \"{text}\"",
                "hello",
                #""hello""#
            ),
            (#"return "(* -- # {text} *)""#, "hello", #""(* -- # hello *)""#),
        ]
        let source = cases.enumerated().map { index, testCase in
            let rendered = PluginManager.renderedAppleScriptSource(
                testCase.source,
                text: testCase.text
            )
            return """
            on evaluatePlaceholder\(index)()
                \(rendered)
            end evaluatePlaceholder\(index)
            set actualResult to evaluatePlaceholder\(index)()
            if actualResult is not (\(testCase.expected)) then
                error "Placeholder case \(index) changed its expression result." number 1702
            end if
            """
        }.joined(separator: "\n")

        let temporaryDirectory = FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString)
        temporaryDirectories.append(temporaryDirectory)
        try FileManager.default.createDirectory(
            at: temporaryDirectory,
            withIntermediateDirectories: true
        )
        let scriptFile = temporaryDirectory.appendingPathComponent("placeholder-expressions.applescript")
        try source.write(to: scriptFile, atomically: true, encoding: .utf8)
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/usr/bin/osascript")
        process.arguments = [scriptFile.path]

        XCTAssertEqual(
            PluginManager.shared.runProcessWithTimeout(
                process,
                timeout: 5,
                logPrefix: "AppleScript placeholder expression probe"
            ),
            0
        )
    }

    private func makePlugin(name: String, identifier: String, order: Int, directory: String) -> Plugin {
        let json = """
        {
            "name": "\(name)",
            "identifier": "\(identifier)",
            "action": { "type": "copy" },
            "icon": "star",
            "order": \(order)
        }
        """

        let config = try! JSONDecoder().decode(PluginConfig.self, from: Data(json.utf8))
        return Plugin(config: config, directoryURL: URL(fileURLWithPath: directory))
    }

    private func makePluginBundle(identifier: String, name: String) throws -> URL {
        let bundleURL = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".actionhaloext")
        temporaryDirectories.append(bundleURL)
        try FileManager.default.createDirectory(at: bundleURL, withIntermediateDirectories: true)

        try pluginConfig(identifier: identifier, name: name)
            .write(to: bundleURL.appendingPathComponent("Config.json"), atomically: true, encoding: .utf8)
        return bundleURL
    }

    private func pluginConfig(identifier: String, name: String) -> String {
        """
        {
            "name": "\(name)",
            "identifier": "\(identifier)",
            "action": { "type": "copy" }
        }
        """
    }

    private func makeScriptPluginBundle(
        identifier: String,
        scriptContent: String,
        actionType: PluginActionType = .shellScript
    ) throws -> URL {
        let bundleURL = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".actionhaloext")
        temporaryDirectories.append(bundleURL)
        try FileManager.default.createDirectory(at: bundleURL, withIntermediateDirectories: true)

        let config = """
        {
            "name": "Script Plugin",
            "identifier": "\(identifier)",
            "action": { "type": "\(actionType.rawValue)", "script": "script.sh" }
        }
        """

        try config.write(to: bundleURL.appendingPathComponent("Config.json"), atomically: true, encoding: .utf8)
        try scriptContent.write(to: bundleURL.appendingPathComponent("script.sh"), atomically: true, encoding: .utf8)
        return bundleURL
    }

    private func makeTelegramPluginBundle(
        scriptContent: String,
        editorSavedConfig: Bool = false
    ) throws -> URL {
        let bundleURL = FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString + ".actionhaloext")
        temporaryDirectories.append(bundleURL)
        try FileManager.default.createDirectory(
            at: bundleURL,
            withIntermediateDirectories: true
        )

        let bundledConfig = legacyTelegramConfigData()
        let configData = if editorSavedConfig {
            try JSONSerialization.data(
                withJSONObject: JSONSerialization.jsonObject(with: bundledConfig),
                options: [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes]
            )
        } else {
            bundledConfig
        }
        try configData.write(
            to: bundleURL.appendingPathComponent("Config.json"),
            options: .atomic
        )
        try scriptContent.write(
            to: bundleURL.appendingPathComponent("script.applescript"),
            atomically: true,
            encoding: .utf8
        )
        try FileManager.default.setAttributes(
            [.posixPermissions: 0o755],
            ofItemAtPath: bundleURL.path
        )
        for fileName in ["Config.json", "script.applescript"] {
            try FileManager.default.setAttributes(
                [.posixPermissions: 0o644],
                ofItemAtPath: bundleURL.appendingPathComponent(fileName).path
            )
        }
        return bundleURL
    }

    private func makeNativeTelegramPluginBundle() throws -> URL {
        let bundleURL = FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString + ".actionhaloext")
        temporaryDirectories.append(bundleURL)
        try FileManager.default.createDirectory(
            at: bundleURL,
            withIntermediateDirectories: true
        )
        try Data(
            contentsOf: currentTelegramPluginURL().appendingPathComponent("Config.json")
        ).write(
            to: bundleURL.appendingPathComponent("Config.json"),
            options: .atomic
        )
        try FileManager.default.setAttributes(
            [.posixPermissions: 0o755],
            ofItemAtPath: bundleURL.path
        )
        try FileManager.default.setAttributes(
            [.posixPermissions: 0o644],
            ofItemAtPath: bundleURL.appendingPathComponent("Config.json").path
        )
        return bundleURL
    }

    private func legacyTelegramConfigData() -> Data {
        let source = """
        {
          "identifier": "com.actionhalo.plugin.search-telegram",
          "name": "Search in Telegram",
          "description": "Search the selected text in Telegram",
          "icon": "paperplane",
          "isDefaultDisabled": true,
          "action": {
            "type": "applescript",
            "script": "script.applescript"
          }
        }
        """
        return Data(source.utf8)
    }

    private func currentTelegramPluginURL() -> URL {
        let repositoryRoot = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
        return repositoryRoot.appendingPathComponent(
            "Plugins/Search Telegram.actionhaloext"
        )
    }

    private func historicalTelegramScriptSource() throws -> String {
        let repositoryRoot = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
        return try String(
            contentsOf: repositoryRoot.appendingPathComponent(
                "Tests/fixtures/Search Telegram v0.3.33.actionhaloext/script.applescript"
            ),
            encoding: .utf8
        )
    }

    private func legacyTelegramScriptSource() throws -> String {
        let currentSource = try historicalTelegramScriptSource()
        let settlementProperty = "property pasteSettlementDelay : 1.0\n"
        let settlementBlock = """
            -- Telegram consumes Command-V asynchronously on macOS 12. Keep the
            -- transaction clipboard alive until the application has read its contents.
            -- The ownership check below still preserves any newer user copy.
            delay pasteSettlementDelay
        """
        guard currentSource.contains(settlementProperty),
              currentSource.contains(settlementBlock) else {
            throw CocoaError(.fileReadCorruptFile)
        }
        return currentSource
            .replacingOccurrences(of: settlementProperty, with: "")
            .replacingOccurrences(of: settlementBlock, with: "    delay 0.2")
    }
}
