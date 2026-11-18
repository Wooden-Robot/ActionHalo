import Cocoa
import Darwin
import JavaScriptCore

private struct PluginWatcherFileManager: @unchecked Sendable {
    let value: FileManager
}

/// Bounded stderr storage shared by `FileHandle`'s callback and the process
/// waiter. The callback can run on an arbitrary queue, so both fields are
/// guarded by one lock and are never captured as unsynchronized local vars.
private final class PluginProcessStderrAccumulator: Sendable {
    private struct State: Sendable {
        var data = Data()
        var isTruncated = false
    }

    private let state = LockedState(initialState: State())

    func append(_ chunk: Data) {
        state.withLock {
            $0.isTruncated =
                PluginManager.appendPluginProcessStderrChunk(chunk, to: &$0.data) ||
                $0.isTruncated
        }
    }

    func snapshot() -> (data: Data, isTruncated: Bool) {
        state.withLock { ($0.data, $0.isTruncated) }
    }
}

/// Manages plugin lifecycle: loading, execution, filtering, and hot-reload
///
/// Mutable manager state is protected by `state`, `trustStateQueue`, or the
/// main actor. Plugins provide a lock-protected enabled flag and main-actor
/// icon cache, so worker queues only exchange safe snapshots.
final class PluginManager: Sendable {
    struct PerAppPluginOverride: Equatable, Sendable {
        let appBundleID: String
        let pluginID: String
    }

    struct TrustedExecutionSnapshot: Sendable {
        let plugin: Plugin
        let containerURL: URL
        let fingerprint: String
    }

    struct PluginInstallPreview: Equatable, Sendable {
        let name: String
        let description: String?
        let actionType: PluginActionType
        let requiresExecutionTrust: Bool
        let fingerprint: String
    }

    struct PendingOperationRecoveryResult: Equatable, Sendable {
        var removedStagingPackages = 0
        var restoredBackupPackages = 0
        var removedRedundantBackups = 0

        var didRecoverAnything: Bool {
            removedStagingPackages > 0 ||
                restoredBackupPackages > 0 ||
                removedRedundantBackups > 0
        }
    }

    enum PluginScriptSource: Equatable, Sendable {
        case bundledFile(URL)
        case inline(String)
    }

    enum ExecutionPolicy: Equatable, Sendable {
        case standard
        case directKeyCombo
        case protected
    }

    enum PluginInstallFailure: Equatable, Sendable {
        case operationInProgress
        case invalidPackage
        case invalidIdentifier(String)
        case destinationIdentifierConflict(existingIdentifier: String)
        case sourceChangedSinceConfirmation
        case stagedValidationFailed
        case fileOperationFailed(String)
        case duplicateCleanupFailed(String)

        func localizedMessage(sourcePath: String) -> String {
            switch self {
            case .operationInProgress:
                return PluginMutationError.busy.localizedDescription
            case .invalidPackage:
                return "Invalid plugin package. Make sure the .actionhaloext folder contains a valid Config.json.".localized
            case .invalidIdentifier(let message):
                return String(format: "Plugin identifier is invalid: %@".localized, message)
            case .destinationIdentifierConflict(let existingIdentifier):
                return String(
                    format: "Installing this plugin would replace a different plugin (%@). Rename one of the plugins and try again.".localized,
                    existingIdentifier
                )
            case .sourceChangedSinceConfirmation:
                return "The plugin changed after the install confirmation was shown. Review it and try again.".localized
            case .stagedValidationFailed:
                return "Plugin validation failed after copying. The package may have changed during installation.".localized
            case .fileOperationFailed(let message):
                return String(
                    format: "Failed to copy plugin to installation directory. Check permissions.\n(%@)\n%@".localized,
                    sourcePath,
                    message
                )
            case .duplicateCleanupFailed(let message):
                return String(
                    format: "The plugin was written, but older copies could not be removed. Check permissions and try again.\n%@".localized,
                    message
                )
            }
        }
    }

    enum PluginMutationError: LocalizedError, Sendable {
        case busy
        case selectionChanged

        var errorDescription: String? {
            switch self {
            case .busy: return "Another plugin operation is in progress. Please try again shortly.".localized
            case .selectionChanged: return "The selected plugin changed or was moved. Review the plugin list and try again.".localized
            }
        }
    }

    // ponytail: One nonblocking lock serializes all in-process plugin writes,
    // even for different plugins. Recursive entry keeps nested cleanup atomic;
    // external file editors are outside this guarantee.
    private static let pluginMutationLock = NSRecursiveLock()

    static func tryBeginPluginMutation() -> Bool { pluginMutationLock.try() }
    static func endPluginMutation() { pluginMutationLock.unlock() }

    enum PluginInstallResult: Equatable, Sendable {
        case installed
        case failed(PluginInstallFailure)

        var isSuccess: Bool {
            if case .installed = self {
                return true
            }
            return false
        }
    }
    
    static let shared = PluginManager()
    
    /// Notification posted when plugins are reloaded
    static let pluginsReloadedNotification = Notification.Name("ActionHaloPluginsReloaded")
    static let trustedPluginFingerprintsKey = "trustedPluginFingerprints"
    static let perAppDisabledPluginsKey = "perAppDisabledPlugins"
    static let verbosePluginLoggingKey = "VerbosePluginLoggingEnabled"
    static let maxPluginProcessStderrBytes = 64 * 1024
    static let maximumInstallPackageFileCount = Plugin.maximumTrustedPackageFileCount
    static let maximumInstallPackageBytes = Plugin.maximumTrustedPackageBytes
    static let maximumPluginEnvironmentTextBytes = 32 * 1024
    static let pendingOperationRecoveryMinimumAge: TimeInterval = 30
    private static let telegramPluginIdentifier = "com.actionhalo.plugin.search-telegram"
    // Exact v0.3.32 package fingerprints: bundled bytes, then the same package
    // saved without edits by ActionHalo's plugin editor.
    private static let legacyBundledTelegramPackageFingerprints: Set<String> = [
        "5e555dfd46ce2366c04029b90c62cbd09dcafe22f2f5888bcdb7db1f0ab76978",
        "e618036b5338937144d882f00d2a38bc7224a06a9fe3e485c9b17a8a8070f405",
    ]
    private static let appleScriptUTF8FileReaderSource = """
    on run argv
        return read (POSIX file (item 1 of argv)) as «class utf8»
    end run
    """

    static let unsupportedPluginIdentifierNamespace = "com.openfire"
    static let allowedPluginURLSchemes: Set<String> = [
        "http",
        "https",
        "mailto",
        "dict",
    ]
    
    /// Core default plugins that can never be deleted
    static let coreDefaultPluginIDs: Set<String> = [
        "com.actionhalo.copy",
        "com.actionhalo.builtin.paste",
        "com.actionhalo.cut",
        "com.actionhalo.delete",
        "com.actionhalo.translate",
        "com.actionhalo.search",
        "com.actionhalo.dictionary",
        "com.actionhalo.open-url",
        "com.actionhalo.reveal-path"
    ]

    private struct State: Sendable {
        var plugins: [Plugin] = []
        var userPluginsDirectoryOverride: URL?
        var latestScheduledLoadID: UInt64 = 0
        var recoveredPluginDirectoryPaths: Set<String> = []
        var runningScriptExecutions = 0
        var runningNativeExecutions = 0
    }

    private struct PluginPathWatcher {
        let id: UUID
        let source: DispatchSourceFileSystemObject
    }

    private let state = LockedState(initialState: State())
    @MainActor private var pathWatchers: [String: PluginPathWatcher] = [:]
    @MainActor private var isWatchingPluginDirectories = false
    @MainActor private var latestWatcherRefreshID: UInt64 = 0
    @MainActor private var pendingReloadWorkItem: DispatchWorkItem?
    @MainActor private var pendingWatcherRefreshWorkItem: DispatchWorkItem?
    @MainActor private var pendingKeyComboTargets: [UUID: AXUIElement] = [:]

    var plugins: [Plugin] {
        get { state.withLock { $0.plugins } }
        set { state.withLock { $0.plugins = newValue } }
    }

    var hasRunningPluginExecutions: Bool {
        state.withLock { $0.runningScriptExecutions > 0 || $0.runningNativeExecutions > 0 }
    }

    var hasRunningNativePluginExecutions: Bool {
        state.withLock { $0.runningNativeExecutions > 0 }
    }

    private let trustStateQueue = DispatchQueue(label: "com.actionhalo.plugin-trust-state")
    var userPluginsDirectoryOverride: URL? {
        get { state.withLock { $0.userPluginsDirectoryOverride } }
        set { state.withLock { $0.userPluginsDirectoryOverride = newValue } }
    }
    
    /// User plugins directory
    var userPluginsURL: URL {
        if let userPluginsDirectoryOverride {
            return userPluginsDirectoryOverride
        }
        let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first!
        return appSupport.appendingPathComponent("ActionHalo/Plugins")
    }

    /// Built-in plugins directory
    var builtInPluginsURL: URL {
        // When packaged as a .app bundle, look in Contents/Resources/Plugins
        if let resourceURL = Bundle.main.resourceURL {
            let pluginsDir = resourceURL.appendingPathComponent("Plugins")
            if FileManager.default.fileExists(atPath: pluginsDir.path) {
                return pluginsDir
            }
        }
        // Fallback or dev: next to executable
        let executableURL = Bundle.main.executableURL ?? URL(fileURLWithPath: ProcessInfo.processInfo.arguments[0])
        return executableURL.deletingLastPathComponent().appendingPathComponent("Plugins")
    }
    
    private init() {}

    static func mergePluginsPreservingExisting(
        user: [Plugin],
        builtIn: [Plugin],
        builtInPluginsURL: URL = PluginManager.shared.builtInPluginsURL
    ) -> [Plugin] {
        var builtInByID: [String: Plugin] = [:]
        for plugin in builtIn where builtInByID[plugin.id] == nil {
            builtInByID[plugin.id] = plugin
        }

        var merged: [Plugin] = []
        var seenIDs: Set<String> = []

        for plugin in builtIn where coreDefaultPluginIDs.contains(plugin.id) && !seenIDs.contains(plugin.id) {
            merged.append(plugin)
            seenIDs.insert(plugin.id)
        }

        for plugin in user where !coreDefaultPluginIDs.contains(plugin.id) && !seenIDs.contains(plugin.id) {
            if let replacement = builtInByID[plugin.id],
               shouldPreferBundledTelegramPlugin(
                   user: plugin,
                   replacement: replacement,
                   builtInPluginsURL: builtInPluginsURL
               ) {
                continue
            }

            merged.append(plugin)
            seenIDs.insert(plugin.id)
        }

        for plugin in builtIn where !seenIDs.contains(plugin.id) {
            merged.append(plugin)
            seenIDs.insert(plugin.id)
        }

        return merged
    }

    private static func shouldPreferBundledTelegramPlugin(
        user: Plugin,
        replacement: Plugin,
        builtInPluginsURL: URL
    ) -> Bool {
        guard user.id == telegramPluginIdentifier,
              replacement.id == telegramPluginIdentifier,
              isBuiltInPluginDirectory(
                replacement.directoryURL,
                builtInPluginsURL: builtInPluginsURL
              ),
              let fingerprint = user.packageFingerprint else {
            return false
        }

        return legacyBundledTelegramPackageFingerprints.contains(fingerprint)
    }

    static func isVerbosePluginLoggingEnabled(userDefaults: UserDefaults = .standard) -> Bool {
        userDefaults.bool(forKey: verbosePluginLoggingKey)
    }

    private static func verboseLog(_ message: @autoclosure () -> String) {
        guard isVerbosePluginLoggingEnabled() else { return }
        NSLog("[ActionHalo-Debug] %@", message())
    }

    static func pluginProcessEnvironment(
        text: String,
        textFilePath: String,
        baseEnvironment: [String: String] = ProcessInfo.processInfo.environment
    ) -> [String: String] {
        var environment = baseEnvironment
        environment.removeValue(forKey: "ACTIONHALO_TEXT")
        environment.removeValue(forKey: "OPENFIRE_TEXT")
        environment.removeValue(forKey: "OPENFIRE_TEXT_FILE")
        environment["ACTIONHALO_TEXT_FILE"] = textFilePath

        if !text.contains("\0"),
           text.utf8.count <= maximumPluginEnvironmentTextBytes {
            environment["ACTIONHALO_TEXT"] = text
        }

        return environment
    }

    static func replacingPluginTextEnvironmentReferences(
        in source: String,
        with fileReadExpression: String
    ) -> String {
        source
            .replacingOccurrences(
                of: "(system attribute \"ACTIONHALO_TEXT\")",
                with: "(\(fileReadExpression))"
            )
            .replacingOccurrences(
                of: "system attribute \"ACTIONHALO_TEXT\"",
                with: fileReadExpression
            )
    }

    // Keep Standard Additions' `read` command out of the host script so
    // AppleScriptObjC cannot resolve it against `current application`.
    static func appleScriptUTF8FileReadExpression(path: String) -> String {
        let readerLiteral = appleScriptStringLiteralExpression(
            for: appleScriptUTF8FileReaderSource
        )
        let pathLiteral = appleScriptStringLiteralExpression(for: path)
        return "run script (\(readerLiteral)) with parameters {\(pathLiteral)}"
    }

    static func isAllowedPluginURLTemplate(_ template: String) -> Bool {
        let trimmed = template.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return false }

        let sample = renderedURLString(template: trimmed, text: "actionhalo")
        guard let components = URLComponents(string: sample),
              let scheme = components.scheme?.lowercased(),
              allowedPluginURLSchemes.contains(scheme) else {
            return false
        }
        if scheme == "http" || scheme == "https" {
            return components.host?.isEmpty == false
        }

        return true
    }

    static func executionPolicy(for plugin: Plugin) -> ExecutionPolicy {
        switch plugin.action {
        case .shellScript, .appleScript:
            return .protected
        case .keyCombo:
            return plugin.requiresExecutionTrust ? .protected : .directKeyCombo
        default:
            return .standard
        }
    }

    static func pluginProcessStderrLogMessage(
        logPrefix: String,
        stderr: String,
        terminationStatus: Int32,
        verboseLoggingEnabled: Bool
    ) -> String? {
        let trimmed = stderr.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }

        if verboseLoggingEnabled {
            return "\(logPrefix) stderr: \(stderr)"
        }

        guard terminationStatus != 0 else { return nil }
        return "\(logPrefix) produced stderr (\(stderr.utf8.count) bytes). Enable verbose plugin logging to inspect output."
    }

    static func filterSoftDeletedBuiltIns(
        _ plugins: [Plugin],
        deletedBuiltInPluginIDs: [String],
        builtInPluginsURL: URL
    ) -> [Plugin] {
        let deletedIDs = Set(deletedBuiltInPluginIDs).subtracting(coreDefaultPluginIDs)
        guard !deletedIDs.isEmpty else { return plugins }

        return plugins.filter { plugin in
            guard deletedIDs.contains(plugin.id),
                  isBuiltInPluginDirectory(plugin.directoryURL, builtInPluginsURL: builtInPluginsURL) else {
                return true
            }
            return false
        }
    }

    static func isPluginDirectory(_ pluginURL: URL, inside parentURL: URL) -> Bool {
        let parentPath = parentURL.standardizedFileURL.resolvingSymlinksInPath().path
        let pluginPath = pluginURL.standardizedFileURL.resolvingSymlinksInPath().path
        let parentPrefix = parentPath.hasSuffix("/") ? parentPath : parentPath + "/"

        return pluginPath.hasPrefix(parentPrefix)
    }

    static func isBuiltInPluginDirectory(
        _ pluginURL: URL,
        builtInPluginsURL: URL = PluginManager.shared.builtInPluginsURL
    ) -> Bool {
        isPluginDirectory(pluginURL, inside: builtInPluginsURL)
    }

    static func pluginPackageDirectories(
        in directoryURL: URL,
        fileManager: FileManager = .default
    ) -> [URL] {
        let contents = (try? fileManager.contentsOfDirectory(
            at: directoryURL,
            includingPropertiesForKeys: [.isDirectoryKey, .isSymbolicLinkKey],
            options: [.skipsHiddenFiles]
        )) ?? []

        return contents
            .filter { url in
                guard PluginLoader.isSupportedPackageURL(url) else { return false }
                guard let values = try? url.resourceValues(
                    forKeys: [.isDirectoryKey, .isSymbolicLinkKey]
                ) else {
                    return false
                }
                return values.isDirectory == true && values.isSymbolicLink != true
            }
            .sorted {
                $0.lastPathComponent.localizedStandardCompare($1.lastPathComponent) == .orderedAscending
            }
    }

    static func watchablePluginDirectories(
        userPluginsURL: URL,
        fileManager: FileManager = .default
    ) -> [URL] {
        [userPluginsURL] + pluginPackageDirectories(in: userPluginsURL, fileManager: fileManager)
    }

    static func watchablePluginPaths(
        userPluginsURL: URL,
        fileManager: FileManager = .default
    ) -> [URL] {
        let packageURLs = pluginPackageDirectories(
            in: userPluginsURL,
            fileManager: fileManager
        )
        var paths = [userPluginsURL]

        for packageURL in packageURLs {
            paths.append(packageURL)
            for fileName in ["Config.json", "icon.png"] {
                let fileURL = packageURL.appendingPathComponent(fileName)
                if let values = try? fileURL.resourceValues(
                    forKeys: [.isRegularFileKey, .isSymbolicLinkKey]
                ),
                   values.isRegularFile == true,
                   values.isSymbolicLink != true {
                    paths.append(fileURL)
                }
            }

            // Read the reference even when its file is temporarily missing.
            // The same bounded package inspection keeps unsafe trees unwatched.
            let configURL = packageURL.appendingPathComponent("Config.json")
            guard let directories = packageDirectoriesWithinLimits(packageURL, fileManager: fileManager),
                  let values = try? configURL.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey]),
                  values.isRegularFile == true, values.isSymbolicLink != true,
                  let size = values.fileSize, size <= PluginLoader.maximumConfigBytes,
                  let data = try? Data(contentsOf: configURL),
                  let config = try? JSONDecoder().decode(PluginConfig.self, from: data),
                  let action = PluginAction(config: config.action, allowNativeCommands: false),
                  let scriptValue = action.scriptReference else { continue }

            // Canonicalize the existing root before appending a missing file.
            // Foundation keeps /private aliases for nonexistent URLs, while
            // canonicalizing the existing package and its parent directories.
            let rootURL = packageURL.standardizedFileURL.resolvingSymlinksInPath()
            let reference = scriptValue.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !["/", "~/", "../"].contains(where: { reference.hasPrefix($0) }) else { continue }
            let scriptURL = rootURL.appendingPathComponent(reference).standardizedFileURL
            guard scriptURL.path.hasPrefix(rootURL.path + "/") else { continue }

            switch resolvedPluginScriptSource(scriptValue, pluginDirectoryURL: packageURL, fileManager: fileManager) {
            case .bundledFile(let url):
                paths.append(url)
            case .inline:
                // Missing filenames with spaces are legacy inline candidates.
                // Keep their existing parent chain without changing execution.
                guard !scriptValue.contains(where: \.isNewline), scriptValue.contains("/") else { continue }
            case nil:
                break
            }
            // Only ancestors of the configured script need descriptors, not
            // unrelated resource directories (at most the package depth limit).
            paths.append(contentsOf: directories.filter {
                scriptURL.path.hasPrefix($0.standardizedFileURL.resolvingSymlinksInPath().path + "/")
            })
        }

        var seenPaths: Set<String> = []
        return paths.filter {
            seenPaths.insert(watchPath(for: $0)).inserted
        }
    }

    static func discoverWatchablePluginPaths(
        userPluginsURL: URL,
        fileManager: FileManager = .default
    ) async -> [URL] {
        // Foundation documents distinct FileManager operations as safe to use
        // concurrently. Keep the unchecked boundary narrow so test doubles can
        // still verify which thread performs discovery.
        let transferableFileManager = PluginWatcherFileManager(value: fileManager)
        return await Task.detached(priority: .utility) {
            watchablePluginPaths(
                userPluginsURL: userPluginsURL,
                fileManager: transferableFileManager.value
            )
        }.value
    }

    static func sameFileURL(_ lhs: URL, _ rhs: URL) -> Bool {
        lhs.standardizedFileURL.resolvingSymlinksInPath().path ==
            rhs.standardizedFileURL.resolvingSymlinksInPath().path
    }

    static func isReservedCorePluginIdentifier(_ identifier: String) -> Bool {
        let normalized = identifier.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return coreDefaultPluginIDs.contains(normalized)
    }

    static func pluginIdentifierValidationMessage(
        _ identifier: String,
        allowReservedCoreIdentifier: Bool = false,
        allowLegacyBoundaryCharacters: Bool = false
    ) -> String? {
        let id = identifier.trimmingCharacters(in: .whitespacesAndNewlines)

        guard !id.isEmpty else {
            return "Name and Identifier cannot be empty.".localized
        }

        if id != identifier || id.count > 128 {
            return "Identifier must use only letters, numbers, dots, and hyphens.".localized
        }

        let identifierPattern = #"^[A-Za-z0-9.-]+$"#
        if id.range(of: identifierPattern, options: .regularExpression) == nil {
            return "Identifier must use only letters, numbers, dots, and hyphens.".localized
        }

        let normalizedID = id.lowercased()
        if normalizedID == unsupportedPluginIdentifierNamespace ||
            normalizedID.hasPrefix(unsupportedPluginIdentifierNamespace + ".") {
            return "This plugin identifier uses an unsupported namespace.".localized
        }

        if !allowLegacyBoundaryCharacters,
           (id.hasPrefix(".") || id.hasPrefix("-") || id.hasSuffix(".") || id.hasSuffix("-") || id.contains("..")) {
            return "Identifier cannot start or end with dots or hyphens.".localized
        }

        if !allowReservedCoreIdentifier, isReservedCorePluginIdentifier(id) {
            return "Identifier is reserved for a built-in plugin.".localized
        }

        return nil
    }

    static func visibleUserPluginFileName(for identifier: String) -> String {
        let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: ".-"))
        let sanitizedScalars = identifier.unicodeScalars.map { scalar -> String in
            allowed.contains(scalar) ? String(scalar) : "-"
        }
        let sanitized = sanitizedScalars.joined()
        let visibleBase = sanitized
            .trimmingCharacters(in: CharacterSet(charactersIn: ".-"))
            .isEmpty ? "custom-plugin" : sanitized.trimmingCharacters(in: CharacterSet(charactersIn: ".-"))

        return "\(visibleBase).actionhaloext"
    }

    static func pendingPluginPackageURL(
        in directoryURL: URL,
        prefix: String
    ) -> URL {
        let timestamp = Int(Date().timeIntervalSince1970)
        return directoryURL.appendingPathComponent(
            ".\(prefix)-t\(timestamp)-\(UUID().uuidString).actionhaloext.pending"
        )
    }

    static func repairHiddenUserPluginPackages(in userPluginsURL: URL, fileManager: FileManager = .default) {
        guard tryBeginPluginMutation() else { return }
        defer { endPluginMutation() }
        let contents = (try? fileManager.contentsOfDirectory(
            at: userPluginsURL,
            includingPropertiesForKeys: [.isDirectoryKey],
            options: []
        )) ?? []

        for packageURL in contents
        where packageURL.lastPathComponent.hasPrefix(".") && PluginLoader.isSupportedPackageURL(packageURL) {
            guard (try? packageURL.resourceValues(forKeys: [.isDirectoryKey]).isDirectory) == true,
                  let plugin = PluginLoader.load(from: packageURL) else {
                continue
            }

            let visibleURL = userPluginsURL.appendingPathComponent(visibleUserPluginFileName(for: plugin.id))
            guard !Self.sameFileURL(visibleURL, packageURL),
                  !fileManager.fileExists(atPath: visibleURL.path) else {
                continue
            }

            do {
                try Self.movePluginPackagePreservingPermissions(at: packageURL, to: visibleURL, fileManager: fileManager)
                NSLog("[ActionHalo] Repaired hidden plugin package: \(packageURL.lastPathComponent) -> \(visibleURL.lastPathComponent)")
            } catch {
                NSLog("[ActionHalo] Failed to repair hidden plugin package \(packageURL.path): \(error.localizedDescription)")
            }
        }
    }

    @discardableResult
    static func recoverInterruptedPluginOperations(
        in userPluginsURL: URL,
        fileManager: FileManager = .default,
        minimumAge: TimeInterval = pendingOperationRecoveryMinimumAge,
        now: Date = Date()
    ) -> PendingOperationRecoveryResult {
        guard tryBeginPluginMutation() else { return PendingOperationRecoveryResult() }
        defer { endPluginMutation() }
        var result = PendingOperationRecoveryResult()
        let contents = (try? fileManager.contentsOfDirectory(
            at: userPluginsURL,
            includingPropertiesForKeys: [.contentModificationDateKey, .creationDateKey],
            options: []
        )) ?? []

        for pendingURL in contents {
            let name = pendingURL.lastPathComponent
            let isStaging = name.hasPrefix(".install-") || name.hasPrefix(".save-")
            let isBackup = name.hasPrefix(".backup-")
            let hasSupportedPendingSuffix = PluginLoader.supportedPackageExtensions.contains {
                name.hasSuffix(".\($0).pending")
            }
            guard (isStaging || isBackup), hasSupportedPendingSuffix else {
                continue
            }

            guard minimumAge <= 0 || {
                let encodedTimestamp = name
                    .split(separator: "-")
                    .first(where: { $0.hasPrefix("t") })
                    .flatMap { TimeInterval($0.dropFirst()) }
                    .map(Date.init(timeIntervalSince1970:))
                if let encodedTimestamp {
                    return now.timeIntervalSince(encodedTimestamp) >= minimumAge
                }

                guard let values = try? pendingURL.resourceValues(
                    forKeys: [.contentModificationDateKey, .creationDateKey]
                ) else {
                    return false
                }
                let timestamps = [
                    values.contentModificationDate,
                    values.creationDate,
                ].compactMap { $0 }
                guard let newestTimestamp = timestamps.max() else { return false }
                return now.timeIntervalSince(newestTimestamp) >= minimumAge
            }() else {
                continue
            }

            if isStaging {
                if (try? fileManager.removeItem(at: pendingURL)) != nil {
                    result.removedStagingPackages += 1
                }
                continue
            }

            // A backup is only moved after the original destination was removed.
            // Its validated identifier gives us a safe, canonical recovery target.
            guard let backupPlugin = PluginLoader.load(from: pendingURL) else {
                continue
            }
            let destinationURL = userPluginsURL.appendingPathComponent(
                visibleUserPluginFileName(for: backupPlugin.id)
            )
            guard isPluginDirectory(destinationURL, inside: userPluginsURL) else {
                continue
            }

            if fileManager.fileExists(atPath: destinationURL.path) {
                guard let destinationPlugin = PluginLoader.load(from: destinationURL),
                      destinationPlugin.id == backupPlugin.id else {
                    // A failed rollback deliberately preserves this backup if
                    // another item occupies the destination. Keep that recovery
                    // copy until a valid replacement for the same plugin exists.
                    continue
                }
                if (try? fileManager.removeItem(at: pendingURL)) != nil {
                    result.removedRedundantBackups += 1
                }
            } else if (try? Self.movePluginPackagePreservingPermissions(at: pendingURL, to: destinationURL, fileManager: fileManager)) != nil {
                result.restoredBackupPackages += 1
            }
        }

        return result
    }
    
    // MARK: - Loading

    func beginPluginLoad() -> UInt64 {
        state.withLock {
            $0.latestScheduledLoadID += 1
            return $0.latestScheduledLoadID
        }
    }

    func shouldApplyPluginLoadResult(_ loadID: UInt64) -> Bool {
        state.withLock {
            loadID == $0.latestScheduledLoadID
        }
    }

    private func shouldRecoverInterruptedOperations(in directoryURL: URL) -> Bool {
        let path = directoryURL.standardizedFileURL.resolvingSymlinksInPath().path
        return state.withLock {
            $0.recoveredPluginDirectoryPaths.insert(path).inserted
        }
    }
    
    func loadAllPlugins() {
        let loadID = beginPluginLoad()

        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            guard let self = self else { return }
            
            // Load built-in plugins
            let builtIn = PluginLoader.scanDirectory(
                self.builtInPluginsURL,
                source: .bundled
            )
            
            // Load user plugins
            if self.shouldRecoverInterruptedOperations(in: self.userPluginsURL) {
                let recoveryDirectoryURL = self.userPluginsURL
                Self.recoverInterruptedPluginOperations(in: recoveryDirectoryURL)

                // A crash may have happened less than the safety age ago. Retry
                // once after the age expires, while avoiding active staging dirs.
                DispatchQueue.global(qos: .utility).asyncAfter(
                    deadline: .now() + Self.pendingOperationRecoveryMinimumAge
                ) { [weak self] in
                    let result = Self.recoverInterruptedPluginOperations(
                        in: recoveryDirectoryURL
                    )
                    guard result.didRecoverAnything else { return }
                    self?.reloadPlugins()
                }
            }
            Self.repairHiddenUserPluginPackages(in: self.userPluginsURL)
            let user = PluginLoader.scanDirectory(self.userPluginsURL)
            
            let mergedPlugins = Self.mergePluginsPreservingExisting(
                user: user,
                builtIn: builtIn,
                builtInPluginsURL: self.builtInPluginsURL
            )
            let deletedBuiltIns = UserDefaults.standard.stringArray(forKey: "deletedBuiltInPlugins") ?? []
            let newPlugins = Self.filterSoftDeletedBuiltIns(
                mergedPlugins,
                deletedBuiltInPluginIDs: deletedBuiltIns,
                builtInPluginsURL: self.builtInPluginsURL
            )
            
            DispatchQueue.main.async {
                guard self.shouldApplyPluginLoadResult(loadID) else {
                    NSLog("[ActionHalo] Discarding stale plugin load result #\(loadID)")
                    return
                }

                self.plugins = newPlugins
                
                // Prewarm assets to eliminate first-launch stutter
                RadialMenuView.prewarm(plugins: newPlugins)
                
                // Restore enabled/disabled state from UserDefaults
                self.restorePluginStates()

                // A Config.json write can briefly expose an incomplete file.
                // Rebuild file watchers from the final applied configuration so
                // a newly selected action script is never left unwatched.
                if self.isWatchingPluginDirectories {
                    self.scheduleUserPluginPackageWatcherRefresh()
                }
                
                NSLog("[ActionHalo] Loaded \(self.plugins.count) plugins total (\(builtIn.count) built-in, \(user.count) user)")
                
                NotificationCenter.default.post(name: PluginManager.pluginsReloadedNotification, object: self)
            }
        }
    }
    
    /// Reload plugins (e.g., after directory change)
    func reloadPlugins() {
        loadAllPlugins()
    }

    @MainActor
    private func scheduleReloadPlugins(after delay: TimeInterval = 0.2) {
        pendingReloadWorkItem?.cancel()

        let workItem = DispatchWorkItem { [weak self] in
            self?.loadAllPlugins()
        }
        pendingReloadWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: workItem)
    }
    
    // MARK: - Filtering
    
    /// Get enabled plugins that should be shown in the menu for the app context.
    /// Text-specific filters are evaluated later so mismatched plugins can remain visible but disabled.
    func presentationPlugins(appBundleID: String?) -> [Plugin] {
        let disabled = disabledPluginSet(forAppBundleID: appBundleID)
        return orderedPluginsForDisplay().filter { plugin in
            plugin.isEnabled && !disabled.contains(plugin.id)
        }
    }

    func visibilityDiagnostics(for text: String, appBundleID: String?) -> [PluginVisibilityDiagnostic] {
        let disabled = disabledPluginSet(forAppBundleID: appBundleID)
        return orderedPluginsForDisplay().map { plugin in
            var diagnostic = plugin.visibilityDiagnostic(text: text, appBundleID: appBundleID)
            if let appBundleID, plugin.isEnabled, disabled.contains(plugin.id) {
                diagnostic = PluginVisibilityDiagnostic(
                    plugin: plugin,
                    reasons: [.disabledForApp(appBundleID)] + diagnostic.reasons
                )
            }
            return diagnostic
        }
    }
    
    // MARK: - Plugin State
    
    func setPluginEnabled(_ identifier: String, enabled: Bool) {
        if let plugin = plugins.first(where: { $0.id == identifier }) {
            plugin.isEnabled = enabled
            savePluginState(plugin)
            NotificationCenter.default.post(name: PluginManager.pluginsReloadedNotification, object: self)
        }
    }

    func isPluginEnabled(_ identifier: String, forAppBundleID appBundleID: String?) -> Bool {
        !disabledPluginSet(forAppBundleID: appBundleID).contains(identifier)
    }

    func setPluginEnabled(_ identifier: String, enabled: Bool, forAppBundleID appBundleID: String) {
        let key = AppExclusionStore.canonicalBundleID(appBundleID)
        guard !key.isEmpty else { return }
        var allOverrides = perAppDisabledPlugins()
        var group = allOverrides[key] ?? AppOverrides(bundleID: appBundleID)

        if enabled {
            group.pluginIDs.remove(identifier)
        } else {
            group.pluginIDs.insert(identifier)
        }
        allOverrides[key] = group.pluginIDs.isEmpty ? nil : group
        let saved = Dictionary(uniqueKeysWithValues: allOverrides.values.map { ($0.bundleID, $0.pluginIDs.sorted()) })
        UserDefaults.standard.set(saved, forKey: Self.perAppDisabledPluginsKey)
        NotificationCenter.default.post(name: PluginManager.pluginsReloadedNotification, object: self)
    }

    func disabledPluginIDs(forAppBundleID appBundleID: String?) -> [String] {
        disabledPluginSet(forAppBundleID: appBundleID).sorted()
    }

    func disabledPluginSet(forAppBundleID appBundleID: String?) -> Set<String> {
        guard let appBundleID else { return [] }
        let key = AppExclusionStore.canonicalBundleID(appBundleID)
        return perAppDisabledPlugins(matching: key)[key]?.pluginIDs ?? []
    }

    var perAppOverrideCount: Int {
        perAppDisabledPlugins().values.reduce(0) { $0 + $1.pluginIDs.count }
    }

    func allPerAppDisabledPluginOverrides() -> [PerAppPluginOverride] {
        perAppDisabledPlugins().values
            .flatMap { group in
                group.pluginIDs.map { PerAppPluginOverride(appBundleID: group.bundleID, pluginID: $0) }
            }
            .sorted {
                if $0.pluginID == $1.pluginID {
                    return $0.appBundleID.localizedCaseInsensitiveCompare($1.appBundleID) == .orderedAscending
                }
                return $0.pluginID.localizedCaseInsensitiveCompare($1.pluginID) == .orderedAscending
            }
    }

    func clearPerAppOverride(pluginID: String, forAppBundleID appBundleID: String) {
        setPluginEnabled(pluginID, enabled: true, forAppBundleID: appBundleID)
    }

    func isExecutionTrusted(for plugin: Plugin) -> Bool {
        guard plugin.requiresExecutionTrust else { return true }
        guard let fingerprint = plugin.executionTrustFingerprint else { return false }
        return isStoredExecutionTrustValid(pluginID: plugin.id, fingerprint: fingerprint)
    }

    func setExecutionTrusted(_ trusted: Bool, for plugin: Plugin) {
        guard plugin.requiresExecutionTrust else { return }
        let fingerprint = trusted ? plugin.executionTrustFingerprint : nil
        storeExecutionTrust(trusted, pluginID: plugin.id, fingerprint: fingerprint)
    }

    private func isStoredExecutionTrustValid(pluginID: String, fingerprint: String) -> Bool {
        trustStateQueue.sync {
            let stored = UserDefaults.standard.dictionary(
                forKey: Self.trustedPluginFingerprintsKey
            ) as? [String: String] ?? [:]
            return stored[pluginID] == fingerprint
        }
    }

    private func storeExecutionTrust(
        _ trusted: Bool,
        pluginID: String,
        fingerprint: String?
    ) {
        trustStateQueue.sync {
            var stored = UserDefaults.standard.dictionary(
                forKey: Self.trustedPluginFingerprintsKey
            ) as? [String: String] ?? [:]
            if trusted, let fingerprint {
                stored[pluginID] = fingerprint
            } else {
                stored.removeValue(forKey: pluginID)
            }
            UserDefaults.standard.set(stored, forKey: Self.trustedPluginFingerprintsKey)
        }
    }

    func makeTrustedExecutionSnapshot(for plugin: Plugin) -> TrustedExecutionSnapshot? {
        guard let snapshot = makeProtectedExecutionSnapshot(for: plugin) else { return nil }
        guard isStoredExecutionTrustValid(
            pluginID: snapshot.plugin.id,
            fingerprint: snapshot.fingerprint
        ) else {
            removeTrustedExecutionSnapshot(snapshot)
            return nil
        }
        return snapshot
    }

    func removeTrustedExecutionSnapshot(_ snapshot: TrustedExecutionSnapshot) {
        Self.removeDisposablePluginDirectory(snapshot.containerURL)
    }

    static func removeDisposablePluginDirectory(
        _ directoryURL: URL,
        fileManager: FileManager = .default
    ) {
        do {
            try fileManager.removeItem(at: directoryURL)
        } catch {
            // Copies preserve read-only directory permissions. Only make this
            // disposable tree writable after execution, then retry its removal.
            let keys: Set<URLResourceKey> = [.isDirectoryKey, .isSymbolicLinkKey]
            guard let values = try? directoryURL.resourceValues(forKeys: keys),
                  values.isDirectory == true, values.isSymbolicLink != true else { return }
            do {
                try Self.makeSnapshotDirectoryWritable(directoryURL, fileManager: fileManager)
                if let items = fileManager.enumerator(
                    at: directoryURL, includingPropertiesForKeys: Array(keys)
                ) {
                    for case let directory as URL in items {
                        guard let values = try? directory.resourceValues(forKeys: keys),
                              values.isDirectory == true, values.isSymbolicLink != true,
                              Self.isPluginDirectory(directory, inside: directoryURL) else { continue }
                        try Self.makeSnapshotDirectoryWritable(directory, fileManager: fileManager)
                    }
                }
                try fileManager.removeItem(at: directoryURL)
            } catch {
                NSLog("[ActionHalo] Failed to remove disposable plugin directory: \(error.localizedDescription)")
            }
        }
    }

    private func makeProtectedExecutionSnapshot(for plugin: Plugin) -> TrustedExecutionSnapshot? {
        guard plugin.canCreateProtectedExecutionSnapshot else { return nil }

        let fileManager = FileManager.default
        let resourceKeys: Set<URLResourceKey> = [.isDirectoryKey, .isSymbolicLinkKey]
        guard let sourceValues = try? plugin.directoryURL.resourceValues(forKeys: resourceKeys),
              sourceValues.isDirectory == true,
              sourceValues.isSymbolicLink != true else {
            return nil
        }

        let containerURL = fileManager.temporaryDirectory
            .appendingPathComponent("ActionHalo-Trusted-Execution-\(UUID().uuidString)", isDirectory: true)
        let packageURL = containerURL.appendingPathComponent(
            plugin.directoryURL.lastPathComponent,
            isDirectory: true
        )

        do {
            try fileManager.createDirectory(
                at: containerURL,
                withIntermediateDirectories: false,
                attributes: [.posixPermissions: 0o700]
            )
            try fileManager.copyItem(at: plugin.directoryURL, to: packageURL)

            guard let snapshotPlugin = PluginLoader.load(from: packageURL),
                  snapshotPlugin.id == plugin.id,
                  snapshotPlugin.action == plugin.action,
                  snapshotPlugin.requiresExecutionTrust,
                  let fingerprint = snapshotPlugin.executionTrustFingerprint else {
                try? fileManager.removeItem(at: containerURL)
                return nil
            }

            return TrustedExecutionSnapshot(
                plugin: snapshotPlugin,
                containerURL: containerURL,
                fingerprint: fingerprint
            )
        } catch {
            try? fileManager.removeItem(at: containerURL)
            NSLog("[ActionHalo] Failed to create trusted plugin execution snapshot: \(error.localizedDescription)")
            return nil
        }
    }

    @discardableResult
    func confirmExecutionTrustIfNeeded(
        for plugin: Plugin,
        displayDirectoryURL: URL? = nil,
        fingerprint suppliedFingerprint: String? = nil
    ) -> Bool {
        guard plugin.requiresExecutionTrust else { return true }
        guard let fingerprint = suppliedFingerprint ?? plugin.executionTrustFingerprint else {
            return false
        }
        guard !isStoredExecutionTrustValid(
            pluginID: plugin.id,
            fingerprint: fingerprint
        ) else {
            return true
        }

        let prompt: @MainActor @Sendable () -> Bool = {
            let alert = NSAlert()
            alert.messageText = "Trust Plugin Before Running".localized
            alert.informativeText = String(
                format: "Plugin '%@' can perform protected actions on your Mac.\n\nType: %@\nLocation: %@\n\nOnly allow this if you trust the plugin source. You will be asked again if the plugin changes.".localized,
                plugin.name,
                plugin.config.action.type.rawValue,
                (displayDirectoryURL ?? plugin.directoryURL).path
            )
            alert.alertStyle = .warning
            alert.addButton(withTitle: "Trust and Run".localized)
            alert.addButton(withTitle: "Cancel".localized)

            NSApp.activate(ignoringOtherApps: true)
            let trusted = alert.runModal() == .alertFirstButtonReturn
            self.storeExecutionTrust(
                trusted,
                pluginID: plugin.id,
                fingerprint: trusted ? fingerprint : nil
            )
            return trusted && self.isStoredExecutionTrustValid(
                pluginID: plugin.id,
                fingerprint: fingerprint
            )
        }

        if Thread.isMainThread {
            return MainActor.assumeIsolated {
                prompt()
            }
        }

        return DispatchQueue.main.sync(execute: prompt)
    }
    
    private func savePluginState(_ plugin: Plugin) {
        // A temporarily invalid package is absent from `plugins`. Updating one
        // toggle must not erase that package's saved choice.
        var disabledPlugins = Set(UserDefaults.standard.stringArray(forKey: "disabledPlugins") ?? [])
        var userEnabledPlugins = Set(UserDefaults.standard.stringArray(forKey: "userEnabledPlugins") ?? [])
        disabledPlugins.remove(plugin.id)
        userEnabledPlugins.remove(plugin.id)
        if plugin.config.isDefaultDisabled == true {
            if plugin.isEnabled { userEnabledPlugins.insert(plugin.id) }
        } else if !plugin.isEnabled {
            disabledPlugins.insert(plugin.id)
        }
        UserDefaults.standard.set(disabledPlugins.sorted(), forKey: "disabledPlugins")
        UserDefaults.standard.set(userEnabledPlugins.sorted(), forKey: "userEnabledPlugins")
    }
    
    private func restorePluginStates() {
        let disabledPlugins = UserDefaults.standard.stringArray(forKey: "disabledPlugins") ?? []
        // We also need a way to track explicitly enabled plugins to override `isDefaultDisabled`
        let userEnabledPlugins = UserDefaults.standard.stringArray(forKey: "userEnabledPlugins") ?? []
        
        for plugin in plugins {
            if plugin.config.isDefaultDisabled == true {
                // It's disabled by default, only enable if explicitly enabled by user
                plugin.isEnabled = userEnabledPlugins.contains(plugin.id)
            } else {
                // Enabled by default, only disable if explicitly disabled by user
                plugin.isEnabled = !disabledPlugins.contains(plugin.id)
            }
        }
    }

    static func orderedPlugins(_ plugins: [Plugin], savedOrder: [String]) -> [Plugin] {
        guard !savedOrder.isEmpty else {
            return plugins.sorted { $0.order < $1.order }
        }

        var orderMap: [String: Int] = [:]
        for (index, pluginID) in savedOrder.enumerated() where orderMap[pluginID] == nil {
            orderMap[pluginID] = index
        }

        return plugins.sorted { lhs, rhs in
            switch (orderMap[lhs.id], orderMap[rhs.id]) {
            case let (lhsIndex?, rhsIndex?):
                return lhsIndex < rhsIndex
            case (_?, nil):
                return true
            case (nil, _?):
                return false
            case (nil, nil):
                if lhs.order != rhs.order {
                    return lhs.order < rhs.order
                }
                return lhs.id.localizedStandardCompare(rhs.id) == .orderedAscending
            }
        }
    }

    func orderedPluginsForDisplay() -> [Plugin] {
        let savedOrder = UserDefaults.standard.stringArray(forKey: "pluginOrder") ?? []
        return Self.orderedPlugins(plugins, savedOrder: savedOrder)
    }

    private struct AppOverrides {
        var bundleID: String
        var pluginIDs = Set<String>()
    }

    private func perAppDisabledPlugins(matching requestedKey: String? = nil) -> [String: AppOverrides] {
        let saved = UserDefaults.standard.dictionary(forKey: Self.perAppDisabledPluginsKey) as? [String: [String]] ?? [:]
        var groups: [String: AppOverrides] = [:]
        for (bundleID, ids) in saved {
            let key = AppExclusionStore.canonicalBundleID(bundleID)
            guard !key.isEmpty, requestedKey == nil || requestedKey == key else { continue }
            var group = groups[key] ?? AppOverrides(bundleID: bundleID)
            group.bundleID = min(group.bundleID, bundleID)
            group.pluginIDs.formUnion(ids)
            groups[key] = group
        }
        return groups
    }

    func userPluginURL(for identifier: String) -> URL? {
        guard Self.pluginIdentifierValidationMessage(
            identifier,
            allowReservedCoreIdentifier: true
        ) == nil else {
            return nil
        }
        return userPluginURLs(for: identifier).first
    }

    static func builtInPluginURL(
        for identifier: String,
        in directoryURL: URL = PluginManager.shared.builtInPluginsURL
    ) -> URL? {
        pluginPackageDirectories(in: directoryURL).first { packageURL in
            PluginLoader.load(from: packageURL, source: .bundled)?.id == identifier
        }
    }

    func userPluginURLs(for identifier: String) -> [URL] {
        guard Self.pluginIdentifierValidationMessage(
            identifier,
            allowReservedCoreIdentifier: true
        ) == nil else {
            return []
        }

        let fileManager = FileManager.default

        let contents = (try? fileManager.contentsOfDirectory(
            at: userPluginsURL,
            includingPropertiesForKeys: [.isDirectoryKey, .isSymbolicLinkKey],
            options: [.skipsHiddenFiles]
        )) ?? []

        var matches: [URL] = []
        for itemURL in contents where PluginLoader.isSupportedPackageURL(itemURL) {
            guard Self.isPluginDirectory(itemURL, inside: userPluginsURL),
                  let values = try? itemURL.resourceValues(
                    forKeys: [.isDirectoryKey, .isSymbolicLinkKey]
                  ),
                  values.isDirectory == true,
                  values.isSymbolicLink != true else {
                continue
            }
            guard let plugin = PluginLoader.load(from: itemURL) else { continue }
            if plugin.id == identifier {
                matches.append(itemURL)
            }
        }

        return matches.sorted {
            $0.lastPathComponent.localizedStandardCompare($1.lastPathComponent) == .orderedAscending
        }
    }

    @discardableResult
    func removeDuplicateUserPlugins(for identifier: String, keeping preservedURL: URL? = nil) -> Error? {
        guard Self.tryBeginPluginMutation() else { return PluginMutationError.busy }
        defer { Self.endPluginMutation() }
        var firstError: Error?
        for url in userPluginURLs(for: identifier) where !Self.shouldPreservePluginURL(url, preservedURL: preservedURL) {
            guard Self.isPluginDirectory(url, inside: userPluginsURL) else { continue }
            do {
                try FileManager.default.removeItem(at: url)
            } catch {
                firstError = firstError ?? error
            }
        }
        return firstError
    }

    private static func shouldPreservePluginURL(_ url: URL, preservedURL: URL?) -> Bool {
        guard let preservedURL else { return false }
        return sameFileURL(url, preservedURL)
    }
    
    func deletePlugin(_ plugin: Plugin, expectingUserOverride: Bool? = nil) throws {
        // Core defaults cannot be deleted
        if PluginManager.coreDefaultPluginIDs.contains(plugin.id) {
            return
        }
        guard Self.tryBeginPluginMutation() else { throw PluginMutationError.busy }
        defer { Self.endPluginMutation() }
        
        let isBuiltIn = Self.isBuiltInPluginDirectory(plugin.directoryURL, builtInPluginsURL: builtInPluginsURL)
        let actualUserPluginURL = Self.isPluginDirectory(
            plugin.directoryURL,
            inside: userPluginsURL
        ) ? plugin.directoryURL : nil
        let userOverrideURL = actualUserPluginURL ?? userPluginURL(for: plugin.id)
        if let expectingUserOverride, expectingUserOverride != (userOverrideURL != nil) {
            throw PluginMutationError.selectionChanged
        }

        if let userOverrideURL,
           Self.isPluginDirectory(userOverrideURL, inside: userPluginsURL) {
            // The catalog exposes one item per ID. Remove its duplicate user
            // packages too, otherwise deleting it merely reveals another copy.
            // Refresh even after partial failure so the catalog matches disk.
            defer { reloadPlugins() }
            if actualUserPluginURL != nil {
                let current = PluginLoader.load(from: userOverrideURL)
                // A legacy record with an invalid identifier can still remove its own unreadable package.
                if current?.config != plugin.config, current != nil || Self.pluginIdentifierValidationMessage(plugin.id) == nil {
                    throw PluginMutationError.selectionChanged
                }
            }
            if let error = removeDuplicateUserPlugins(for: plugin.id, keeping: userOverrideURL) {
                throw error
            }
            try FileManager.default.removeItem(at: userOverrideURL)
            return
        } else if isBuiltIn {
            // Soft delete the built-in plugin by marking it in UserDefaults
            // This avoids breaking the app's code signature by deleting files inside the .app bundle
            var deletedBuiltIns = UserDefaults.standard.stringArray(forKey: "deletedBuiltInPlugins") ?? []
            if !deletedBuiltIns.contains(plugin.id) {
                deletedBuiltIns.append(plugin.id)
                UserDefaults.standard.set(deletedBuiltIns, forKey: "deletedBuiltInPlugins")
            }
        } else {
            // Refuse to remove arbitrary paths that are not one of our plugin roots.
            throw CocoaError(.fileWriteNoPermission)
        }
        
        reloadPlugins()
    }
    
    // MARK: - Hot Reload (File System Watching)
    
    @MainActor
    @discardableResult
    func startWatchingPluginDirectories() -> Task<Void, Never> {
        try? FileManager.default.createDirectory(
            at: userPluginsURL,
            withIntermediateDirectories: true
        )
        isWatchingPluginDirectories = true
        watchFileSystemObject(at: userPluginsURL)

        return Task { @MainActor [weak self] in
            guard let self else { return }
            await self.refreshUserPluginPackageWatchers()
        }
    }
    
    @MainActor
    func stopWatchingPluginDirectories() {
        isWatchingPluginDirectories = false
        latestWatcherRefreshID &+= 1
        pendingReloadWorkItem?.cancel()
        pendingReloadWorkItem = nil
        pendingWatcherRefreshWorkItem?.cancel()
        pendingWatcherRefreshWorkItem = nil
        for watcher in pathWatchers.values {
            watcher.source.cancel()
        }
        pathWatchers.removeAll()
    }
    
    private static func watchPath(for url: URL) -> String {
        url.standardizedFileURL.path
    }

    @MainActor
    private func scheduleUserPluginPackageWatcherRefresh(after delay: TimeInterval = 0.2) {
        pendingWatcherRefreshWorkItem?.cancel()

        let workItem = DispatchWorkItem { [weak self] in
            guard let self else { return }
            Task { @MainActor in
                await self.refreshUserPluginPackageWatchers()
            }
        }
        pendingWatcherRefreshWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: workItem)
    }

    @MainActor
    private func refreshUserPluginPackageWatchers() async {
        guard isWatchingPluginDirectories else { return }

        latestWatcherRefreshID &+= 1
        let refreshID = latestWatcherRefreshID
        let pluginsURL = userPluginsURL
        let watchableURLs = await Self.discoverWatchablePluginPaths(
            userPluginsURL: pluginsURL
        )

        guard isWatchingPluginDirectories,
              refreshID == latestWatcherRefreshID,
              Self.sameFileURL(pluginsURL, userPluginsURL) else {
            return
        }

        applyUserPluginPackageWatchers(watchableURLs)
    }

    @MainActor
    private func applyUserPluginPackageWatchers(_ watchableURLs: [URL]) {
        let watchablePaths = Set(watchableURLs.map { Self.watchPath(for: $0) })

        let stalePaths = pathWatchers.keys.filter {
            !watchablePaths.contains($0)
        }
        for path in stalePaths {
            pathWatchers[path]?.source.cancel()
            pathWatchers.removeValue(forKey: path)
        }

        for url in watchableURLs {
            watchFileSystemObject(at: url)
        }
    }

    @MainActor
    private func watchFileSystemObject(at url: URL) {
        let watchPath = Self.watchPath(for: url)
        guard pathWatchers[watchPath] == nil else { return }
        
        let fd = open(url.path, O_EVTONLY)
        guard fd >= 0 else {
            NSLog("[ActionHalo] Failed to watch directory: \(url.path)")
            return
        }
        
        let source = DispatchSource.makeFileSystemObjectSource(
            fileDescriptor: fd,
            eventMask: [.write, .delete, .rename],
            queue: .main
        )
        let watcherID = UUID()
        
        source.setEventHandler { [weak self, weak source] in
            let events = source?.data ?? []
            Task { @MainActor in
                guard let self,
                      self.pathWatchers[watchPath]?.id == watcherID else {
                    return
                }
                NSLog("[ActionHalo] Plugin package changed, reloading...")
                if events.contains(.delete) || events.contains(.rename) {
                    self.pathWatchers[watchPath]?.source.cancel()
                    self.pathWatchers.removeValue(forKey: watchPath)
                    // Atomic saves replace the watched inode. Reattach this
                    // single path immediately so another edit cannot land in
                    // the background discovery/reload window.
                    self.watchFileSystemObject(at: url)
                }
                self.scheduleReloadPlugins()
                self.scheduleUserPluginPackageWatcherRefresh()
            }
        }
        
        source.setCancelHandler {
            close(fd)
        }
        
        source.resume()
        pathWatchers[watchPath] = PluginPathWatcher(
            id: watcherID,
            source: source
        )
        
        NSLog("[ActionHalo] Watching plugin path: \(url.path)")
    }
    
    // MARK: - Plugin Execution

    nonisolated static func isExpectedKeyComboTarget(
        expectedProcessIdentifier: pid_t?,
        currentProcessIdentifier: pid_t?,
        expectedFocusedElement: AXUIElement?,
        currentFocusedElement: AXUIElement?
    ) -> Bool {
        AccessibilityManager.isExpectedCopyFallbackProcess(
            expectedProcessIdentifier: expectedProcessIdentifier,
            currentProcessIdentifier: currentProcessIdentifier
        ) && AccessibilityManager.areSameAccessibilityElement(
            expectedFocusedElement,
            currentFocusedElement
        )
    }
    
    /// Execute a plugin action with the given text
    @MainActor
    func executePlugin(
        _ plugin: Plugin,
        with text: String,
        targetProcessIdentifier: pid_t?,
        targetFocusedElement: AXUIElement?
    ) {
        let action = plugin.action
        let resolvedTargetProcessIdentifier =
            targetProcessIdentifier ?? NSWorkspace.shared.frontmostApplication?.processIdentifier
        Self.verboseLog(
            "executePlugin plugin=\(plugin.id) type=\(action.type.rawValue) textLength=\(text.count)"
        )

        switch Self.executionPolicy(for: plugin) {
        case .protected:
            let keyComboTargetID: UUID?
            if case .keyCombo = action, let targetFocusedElement {
                let targetID = UUID()
                pendingKeyComboTargets[targetID] = targetFocusedElement
                keyComboTargetID = targetID
            } else {
                keyComboTargetID = nil
            }
            executeProtectedPlugin(
                plugin,
                with: text,
                targetProcessIdentifier: resolvedTargetProcessIdentifier,
                keyComboTargetID: keyComboTargetID
            )
        case .directKeyCombo:
            guard case .keyCombo(let combo) = action,
                  let resolvedTargetProcessIdentifier,
                  Self.isExpectedKeyComboTarget(
                    expectedProcessIdentifier: resolvedTargetProcessIdentifier,
                    currentProcessIdentifier: NSWorkspace.shared.frontmostApplication?.processIdentifier,
                    expectedFocusedElement: targetFocusedElement,
                    currentFocusedElement: AccessibilityManager.shared.getFocusedElement()
                  ) else {
                NSLog("[ActionHalo] Refusing key combo '%@': the original focused target changed.", plugin.id)
                return
            }
            executeKeyCombo(
                combo,
                targetProcessIdentifier: resolvedTargetProcessIdentifier
            )
        case .standard:
            executeStandardPlugin(
                action,
                text: text,
                targetProcessIdentifier: resolvedTargetProcessIdentifier
            )
        }
    }

    @MainActor
    private func executeStandardPlugin(
        _ action: PluginAction,
        text: String,
        targetProcessIdentifier: pid_t?
    ) {
        switch action {
        case .url(let template):
            executeURLAction(template: template, text: text)
        case .copy:
            ActionExecutor.shared.execute(action: .copy, text: text)
        case .paste:
            guard let targetProcessIdentifier,
                  NSWorkspace.shared.frontmostApplication?.processIdentifier == targetProcessIdentifier else {
                return
            }
            ActionExecutor.shared.simulateKeyCombo(
                key: 0x09,
                modifiers: .maskCommand,
                targetProcessIdentifier: targetProcessIdentifier
            )
        case .revealPath:
            ActionExecutor.revealPathInFinder(text)
        case .nativeCommand(.telegramSearch):
            executeTelegramSearch(text)
        case .shellScript, .appleScript, .keyCombo:
            assertionFailure("Protected and direct key-combo actions must be routed before standard execution.")
        }
    }

    @MainActor
    @discardableResult
    func executeTelegramSearch(
        _ text: String,
        search: TelegramSearch? = nil,
        presentFailure: @escaping @MainActor (TelegramSearchFailure) -> Void = {
            TelegramSearch.presentFailure($0)
        }
    ) -> Task<Void, Never> {
        let search = search ?? .shared
        state.withLock { $0.runningNativeExecutions += 1 }
        return Task { @MainActor in
            let result = await search.search(text)
            // Search has restored any owned clipboard state and disposed of its
            // snapshot. Feedback no longer needs to keep the application alive.
            state.withLock { $0.runningNativeExecutions -= 1 }
            if case .failure(let failure) = result {
                NSLog(
                    "[ActionHalo] Telegram search failed (stage=%@, reason=%@, effect=%@).",
                    String(describing: failure.stage),
                    String(describing: failure.reason),
                    String(describing: failure.effect)
                )
                presentFailure(failure)
            }
        }
    }

    @MainActor
    func executeProtectedPlugin(
        _ plugin: Plugin,
        with text: String,
        targetProcessIdentifier: pid_t?,
        keyComboTargetID: UUID?,
        confirmTrust: (@Sendable (TrustedExecutionSnapshot) -> Bool)? = nil
    ) {
        let displayDirectoryURL = plugin.directoryURL
        let pluginID = plugin.id
        let tracksScript = plugin.action.type == .shellScript || plugin.action.type == .applescript
        // Register before dispatching so a quit cannot slip between the menu
        // action and snapshot creation or its trust prompt.
        if tracksScript {
            state.withLock { $0.runningScriptExecutions += 1 }
        }

        DispatchQueue.global(qos: .userInitiated).async { [self] in
            defer {
                if tracksScript {
                    state.withLock { $0.runningScriptExecutions -= 1 }
                }
            }
            guard let snapshot = self.makeProtectedExecutionSnapshot(for: plugin) else {
                self.discardPendingKeyComboTarget(keyComboTargetID)
                NSLog("[ActionHalo] Refusing to execute plugin '%@': could not create a verified snapshot.", pluginID)
                return
            }

            let trusted = confirmTrust?(snapshot) ?? self.confirmExecutionTrustIfNeeded(
                for: snapshot.plugin,
                displayDirectoryURL: displayDirectoryURL,
                fingerprint: snapshot.fingerprint
            )
            guard trusted, self.isStoredExecutionTrustValid(
                pluginID: snapshot.plugin.id,
                fingerprint: snapshot.fingerprint
            ) else {
                self.removeTrustedExecutionSnapshot(snapshot)
                self.discardPendingKeyComboTarget(keyComboTargetID)
                return
            }

            let action = snapshot.plugin.action
            switch action {
            case .shellScript(let source):
                self.executeShellScript(
                    snapshot.plugin,
                    source: source,
                    text: text,
                    cleanupSnapshot: snapshot
                )
            case .appleScript(let source):
                self.executeAppleScript(
                    snapshot.plugin,
                    source: source,
                    text: text,
                    cleanupSnapshot: snapshot
                )
            case .keyCombo(let combo):
                self.executeTrustedKeyCombo(
                    combo,
                    targetProcessIdentifier: targetProcessIdentifier,
                    keyComboTargetID: keyComboTargetID,
                    cleanupSnapshot: snapshot
                )
            default:
                self.removeTrustedExecutionSnapshot(snapshot)
                self.discardPendingKeyComboTarget(keyComboTargetID)
            }
        }
    }

    private func discardPendingKeyComboTarget(_ targetID: UUID?) {
        guard let targetID else { return }
        Task { @MainActor [weak self] in
            _ = self?.pendingKeyComboTargets.removeValue(forKey: targetID)
        }
    }

    private func executeTrustedKeyCombo(
        _ combo: PluginKeyCombo,
        targetProcessIdentifier: pid_t?,
        keyComboTargetID: UUID?,
        cleanupSnapshot: TrustedExecutionSnapshot
    ) {
        DispatchQueue.main.async {
            guard let keyComboTargetID,
                  let targetFocusedElement = self.pendingKeyComboTargets.removeValue(
                    forKey: keyComboTargetID
                  ),
                  let targetProcessIdentifier,
                  let targetApplication = NSRunningApplication(
                    processIdentifier: targetProcessIdentifier
                  ) else {
                self.removeTrustedExecutionSnapshot(cleanupSnapshot)
                return
            }

            let executeIfStillTargeted: @MainActor @Sendable () -> Void = {
                defer { self.removeTrustedExecutionSnapshot(cleanupSnapshot) }
                guard Self.isExpectedKeyComboTarget(
                    expectedProcessIdentifier: targetProcessIdentifier,
                    currentProcessIdentifier: NSWorkspace.shared.frontmostApplication?.processIdentifier,
                    expectedFocusedElement: targetFocusedElement,
                    currentFocusedElement: AccessibilityManager.shared.getFocusedElement()
                ) else {
                    return
                }
                self.executeKeyCombo(
                    combo,
                    targetProcessIdentifier: targetProcessIdentifier
                )
            }

            let frontmostProcessIdentifier =
                NSWorkspace.shared.frontmostApplication?.processIdentifier
            if frontmostProcessIdentifier == targetProcessIdentifier {
                executeIfStillTargeted()
            } else if frontmostProcessIdentifier == ProcessInfo.processInfo.processIdentifier,
                      targetApplication.activate(options: [.activateIgnoringOtherApps]) {
                DispatchQueue.main.asyncAfter(
                    deadline: .now() + 0.05,
                    execute: executeIfStillTargeted
                )
            } else {
                self.removeTrustedExecutionSnapshot(cleanupSnapshot)
            }
        }
    }
    
    // MARK: - Action Execution
    
    private func executeURLAction(template: String, text: String) {
        var urlTemplate = template
        guard Self.isAllowedPluginURLTemplate(urlTemplate) else {
            NSLog("[ActionHalo] Refusing URL action with unsupported scheme.")
            return
        }

        urlTemplate = Self.renderedURLString(template: urlTemplate, text: text)
        
        guard let url = URL(string: urlTemplate),
              let scheme = url.scheme?.lowercased(),
              Self.allowedPluginURLSchemes.contains(scheme) else {
            return
        }
        NSWorkspace.shared.open(url)
    }

    static func renderedURLString(template: String, text: String) -> String {
        let template = template.trimmingCharacters(in: .whitespacesAndNewlines)
        if template == "{text}" {
            return normalizedDirectURLString(from: text)
        }

        return template.replacingOccurrences(
            of: "{text}",
            with: encodedURLPlaceholderText(text)
        )
    }

    static func encodedURLPlaceholderText(_ text: String) -> String {
        var allowed = CharacterSet.urlQueryAllowed
        allowed.remove(charactersIn: ":#[]@!$&'()*+,;=/?")
        return text.addingPercentEncoding(withAllowedCharacters: allowed) ?? text
    }

    private static func normalizedDirectURLString(from text: String) -> String {
        let urlString = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if let scheme = URL(string: urlString)?.scheme {
            // A bare host and port also parses as a scheme. Preserve that
            // existing shorthand without mistaking a URL in the query for one.
            if (scheme.contains(".") || scheme.lowercased() == "localhost"),
               let components = URLComponents(string: "https://\(urlString)"),
               components.host != nil, components.port != nil {
                return "https://\(urlString)"
            }
            return urlString
        }
        return "https://\(urlString)"
    }

    private static func prepareSnapshotScriptDirectory(
        for scriptURL: URL,
        snapshot: TrustedExecutionSnapshot
    ) throws {
        guard isPluginDirectory(scriptURL, inside: snapshot.plugin.directoryURL),
              isPluginDirectory(snapshot.plugin.directoryURL, inside: snapshot.containerURL) else {
            throw CocoaError(.fileWriteNoPermission)
        }
        try makeSnapshotDirectoryWritable(scriptURL.deletingLastPathComponent())
    }

    private static func makeSnapshotDirectoryWritable(
        _ directory: URL,
        fileManager: FileManager = .default
    ) throws {
        let attributes = try fileManager.attributesOfItem(atPath: directory.path)
        if let permissions = attributes[.posixPermissions] as? Int, permissions & 0o200 == 0 {
            // Only the private disposable copy needs to accept rendered UTF-8.
            try fileManager.setAttributes([.posixPermissions: permissions | 0o200], ofItemAtPath: directory.path)
        }
    }
    
    // Run synchronously on the protected-execution worker so its quit guard
    // remains active through process completion and all deferred cleanup.
    private func executeShellScript(
        _ plugin: Plugin,
        source: PluginScriptActionSource,
        text: String,
        cleanupSnapshot: TrustedExecutionSnapshot
    ) {
        Self.verboseLog("Entering executeShellScript for plugin: \(plugin.id)")
        let scriptContent: String?
        var bundledScriptURL: URL?
        
        switch source {
        case .script(let scriptName):
            switch Self.resolvedPluginScriptSource(
                scriptName,
                pluginDirectoryURL: plugin.directoryURL
            ) {
            case .bundledFile(let scriptURL):
                bundledScriptURL = scriptURL
                var enc: String.Encoding = .utf8
                scriptContent = try? String(contentsOf: scriptURL, usedEncoding: &enc)
                Self.verboseLog("Loaded shell script from file: \(scriptURL.path) (encoding: \(enc))")
            case .inline(let inline):
                scriptContent = inline
                Self.verboseLog("Using legacy inline shell script from the script field")
            case nil:
                NSLog("[ActionHalo] Refusing shell script outside the verified plugin package: \(scriptName)")
                scriptContent = nil
            }
        case .inline(let inline):
            Self.verboseLog("Found inline action config for Shell Script")
            scriptContent = inline
        }
        
        guard let content = scriptContent else {
            Self.verboseLog("shell scriptContent is nil, aborting")
            removeTrustedExecutionSnapshot(cleanupSnapshot)
            return
        }
        
        Self.verboseLog("Shell script content resolved, preparing to run bash")
        // `plugin` belongs to the confirmed disposable execution snapshot.
        // Preserve file scripts' relative location for $0/BASH_SOURCE resources.
        let scriptFile = bundledScriptURL ?? FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString + ".sh")
        let isBundledScript = bundledScriptURL != nil
        
        defer { self.removeTrustedExecutionSnapshot(cleanupSnapshot) }
        // Write selected text to a temp file for reliable Unicode/CJK support
        let textFile = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".txt")
        do {
            try text.write(to: textFile, atomically: true, encoding: .utf8)
        } catch {
            NSLog("[ActionHalo] Failed to prepare selected text for shell script: \(error.localizedDescription)")
            return
        }
        defer { try? FileManager.default.removeItem(at: textFile) }
        do {
            if isBundledScript {
                try Self.prepareSnapshotScriptDirectory(for: scriptFile, snapshot: cleanupSnapshot)
            }
            try content.write(to: scriptFile, atomically: true, encoding: .utf8)
        } catch {
            NSLog("[ActionHalo] Failed to prepare shell script: \(error.localizedDescription)")
            return
        }
        defer { try? FileManager.default.removeItem(at: scriptFile) }

        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/bin/bash")
        // Keep untrusted script content out of argv. Embedded NUL and very
        // large scripts are valid file content but unsafe Process arguments.
        process.arguments = [scriptFile.path]
        process.environment = Self.pluginProcessEnvironment(
            text: text,
            textFilePath: textFile.path
        )
        process.currentDirectoryURL = plugin.directoryURL

        Self.verboseLog("Launching bash process")
        self.runProcessWithTimeout(
            process,
            timeout: 30,
            logPrefix: "Shell script"
        )
    }
    
    private func executeAppleScript(
        _ plugin: Plugin,
        source actionSource: PluginScriptActionSource,
        text: String,
        cleanupSnapshot: TrustedExecutionSnapshot
    ) {
        Self.verboseLog("Entering executeAppleScript for plugin: \(plugin.id)")
        var source: String?
        var bundledScriptURL: URL?
        
        switch actionSource {
        case .script(let scriptName):
            switch Self.resolvedPluginScriptSource(
                scriptName,
                pluginDirectoryURL: plugin.directoryURL
            ) {
            case .bundledFile(let scriptURL):
                bundledScriptURL = scriptURL
                var enc: String.Encoding = .utf8
                let fileSource = try? String(contentsOf: scriptURL, usedEncoding: &enc)
                source = fileSource.map { Self.renderedAppleScriptSource($0, text: text) }
                Self.verboseLog("Loaded script from file: \(scriptURL.path)")
            case .inline(let inline):
                source = Self.renderedAppleScriptSource(inline, text: text)
                Self.verboseLog("Using legacy inline AppleScript from the script field")
            case nil:
                NSLog("[ActionHalo] Refusing AppleScript outside the verified plugin package: \(scriptName)")
                source = nil
            }
        case .inline(let inline):
            Self.verboseLog("Found inline action config")
            source = Self.renderedAppleScriptSource(inline, text: text)
        }
        
        guard let appleScriptSource = source else {
            Self.verboseLog("appleScriptSource is nil, aborting")
            removeTrustedExecutionSnapshot(cleanupSnapshot)
            return
        }
        
        Self.verboseLog("Preparing to execute AppleScript of length: \(appleScriptSource.count)")
        let tempFile = bundledScriptURL ?? FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString + ".applescript")
        let isBundledScript = bundledScriptURL != nil
        
        // Execute via osascript passing a temporary file path
        defer { self.removeTrustedExecutionSnapshot(cleanupSnapshot) }
        let tempDir = FileManager.default.temporaryDirectory
        // Write selected text to a temp file so AppleScript can read it with proper UTF-8 encoding
        // This avoids encoding issues with CJK characters via environment variables
        let textFile = tempDir.appendingPathComponent(UUID().uuidString + ".txt")
        defer {
            try? FileManager.default.removeItem(at: tempFile)
            try? FileManager.default.removeItem(at: textFile)
        }

        do {
            try text.write(to: textFile, atomically: true, encoding: .utf8)

            // Transparently replace the environment lookup with a file-based
            // UTF-8 read so plugins receive Unicode text without extra work.
            let fileReadExpr = Self.appleScriptUTF8FileReadExpression(
                path: textFile.path
            )
            let finalSource = Self.replacingPluginTextEnvironmentReferences(
                in: appleScriptSource,
                with: fileReadExpr
            )

            if isBundledScript {
                try Self.prepareSnapshotScriptDirectory(for: tempFile, snapshot: cleanupSnapshot)
            }
            try finalSource.write(to: tempFile, atomically: true, encoding: .utf8)
            Self.verboseLog("Wrote temp AppleScript file to \(tempFile.path)")
            
            let process = Process()
            process.executableURL = URL(fileURLWithPath: "/usr/bin/osascript")
            process.arguments = [tempFile.path]
            process.environment = Self.pluginProcessEnvironment(
                text: text,
                textFilePath: textFile.path
            )
            process.currentDirectoryURL = plugin.directoryURL

            Self.verboseLog("Launching osascript process")
            self.runProcessWithTimeout(
                process,
                timeout: 30,
                logPrefix: "AppleScript"
            )
        } catch {
            NSLog("[ActionHalo] Failed to execute AppleScript via osascript: \(error.localizedDescription)")
        }
    }

    static func renderedAppleScriptSource(_ source: String, text: String) -> String {
        guard source.contains("{text}") else { return source }

        let literal = appleScriptStringLiteralExpression(for: text)
        let stringContent = appleScriptStringLiteralContent(for: text)
            .replacingOccurrences(of: "\r\n", with: "\n")
            .replacingOccurrences(of: "\r", with: "\n")
            .replacingOccurrences(of: "\n", with: "\\n")
        let token = "{text}"
        var result = ""
        var index = source.startIndex
        var insideString = false
        var escaping = false
        var insideLineComment = false
        var blockCommentDepth = 0

        while index < source.endIndex {
            let remaining = source[index...]
            let character = source[index]

            if insideLineComment {
                result.append(character)
                if character.isNewline {
                    insideLineComment = false
                }
                index = source.index(after: index)
                continue
            }

            if !insideString {
                if remaining.hasPrefix("--") || (blockCommentDepth == 0 && character == "#") {
                    insideLineComment = true
                    continue
                }
                if remaining.hasPrefix("(*") {
                    blockCommentDepth += 1
                    result += "(*"
                    index = source.index(index, offsetBy: 2)
                    continue
                }
                if blockCommentDepth > 0 && remaining.hasPrefix("*)") {
                    blockCommentDepth -= 1
                    result += "*)"
                    index = source.index(index, offsetBy: 2)
                    continue
                }
            }

            if blockCommentDepth == 0 && !escaping && remaining.hasPrefix(token) {
                // Preserve the surrounding expression's precedence, including
                // `character 1 of "{text}"` and `quoted form of "{text}"`.
                result += insideString ? stringContent : "(\(literal))"
                index = source.index(index, offsetBy: token.count)
                continue
            }

            result.append(character)

            if character == "\"" && !escaping {
                insideString.toggle()
            }
            escaping = insideString && character == "\\" && !escaping
            if character != "\\" {
                escaping = false
            }

            index = source.index(after: index)
        }

        return result
    }

    static func appleScriptStringLiteralExpression(for text: String) -> String {
        let normalized = text
            .replacingOccurrences(of: "\r\n", with: "\n")
            .replacingOccurrences(of: "\r", with: "\n")

        return normalized
            .components(separatedBy: "\n")
            .map { "\"\(appleScriptStringLiteralContent(for: $0))\"" }
            .joined(separator: " & linefeed & ")
    }

    static func resolvedPluginScriptSource(
        _ scriptValue: String,
        pluginDirectoryURL: URL,
        fileManager: FileManager = .default
    ) -> PluginScriptSource? {
        let trimmed = scriptValue.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }

        let explicitlyExternalPrefixes = ["/", "~/", "../"]
        guard !explicitlyExternalPrefixes.contains(where: { trimmed.hasPrefix($0) }) else {
            return nil
        }

        let rootURL = pluginDirectoryURL.standardizedFileURL.resolvingSymlinksInPath()
        let candidateURL = pluginDirectoryURL
            .appendingPathComponent(trimmed)
            .standardizedFileURL
        let resolvedCandidateURL = candidateURL.resolvingSymlinksInPath()
        let rootPath = rootURL.path
        let rootPrefix = rootPath.hasSuffix("/") ? rootPath : rootPath + "/"

        guard resolvedCandidateURL.path.hasPrefix(rootPrefix) else { return nil }

        if fileManager.fileExists(atPath: candidateURL.path),
           let values = try? candidateURL.resourceValues(
            forKeys: [.isRegularFileKey, .isSymbolicLinkKey]
           ),
           values.isRegularFile == true,
           values.isSymbolicLink != true {
            return .bundledFile(candidateURL)
        }

        let isSingleToken = trimmed.rangeOfCharacter(from: .whitespacesAndNewlines) == nil
        let looksLikeMissingFile = isSingleToken && (
            trimmed.contains("/") ||
            trimmed.hasSuffix(".sh") ||
            trimmed.hasSuffix(".applescript") ||
            trimmed.hasSuffix(".scpt")
        )
        return looksLikeMissingFile ? nil : .inline(scriptValue)
    }

    static func resolvedPluginScriptContent(
        _ scriptValue: String,
        pluginDirectoryURL: URL,
        maximumFileBytes: Int,
        fileManager: FileManager = .default
    ) -> String? {
        guard maximumFileBytes >= 0, maximumFileBytes < Int.max else { return nil }

        switch resolvedPluginScriptSource(
            scriptValue,
            pluginDirectoryURL: pluginDirectoryURL,
            fileManager: fileManager
        ) {
        case .inline(let source):
            return source.utf8.count <= maximumFileBytes ? source : nil
        case .bundledFile(let scriptURL):
            var pathStatus = stat()
            guard lstat(scriptURL.path, &pathStatus) == 0,
                  pathStatus.st_mode & S_IFMT == S_IFREG,
                  isPluginDirectory(
                    scriptURL.standardizedFileURL.resolvingSymlinksInPath(),
                    inside: pluginDirectoryURL
                  ) else {
                return nil
            }

            guard let handle = try? FileHandle(forReadingFrom: scriptURL) else {
                return nil
            }
            defer { try? handle.close() }

            let descriptor = handle.fileDescriptor
            var fileStatus = stat()
            guard fstat(descriptor, &fileStatus) == 0,
                  fileStatus.st_mode & S_IFMT == S_IFREG,
                  fileStatus.st_dev == pathStatus.st_dev,
                  fileStatus.st_ino == pathStatus.st_ino,
                  fileStatus.st_size >= 0,
                  fileStatus.st_size <= off_t(maximumFileBytes) else {
                return nil
            }

            let data: Data
            do {
                data = try handle.read(
                    upToCount: maximumFileBytes + 1
                ) ?? Data()
            } catch {
                return nil
            }
            guard data.count <= maximumFileBytes else { return nil }
            let encoding: String.Encoding
            if data.starts(with: [0xff, 0xfe, 0x00, 0x00]) || data.starts(with: [0x00, 0x00, 0xfe, 0xff]) {
                encoding = .utf32
            } else if data.starts(with: [0xff, 0xfe]) || data.starts(with: [0xfe, 0xff]) {
                encoding = .utf16
            } else {
                encoding = .utf8
            }
            return String(data: data, encoding: encoding)
        case nil:
            return nil
        }
    }

    private static func appleScriptStringLiteralContent(for text: String) -> String {
        text
            .replacingOccurrences(of: "\\", with: "\\\\")
            .replacingOccurrences(of: "\"", with: "\\\"")
    }
    
    private func executeKeyCombo(
        _ combo: PluginKeyCombo,
        targetProcessIdentifier: pid_t
    ) {
        ActionExecutor.shared.simulateKeyCombo(
            key: combo.keyCode,
            modifiers: combo.modifierFlags,
            targetProcessIdentifier: targetProcessIdentifier
        )
    }
    
    // MARK: - Plugin Installation
    
    /// Install a plugin from a given URL (e.g., when user double-clicks a .actionhaloext file)
    func installPlugin(from sourceURL: URL) -> Bool {
        installPluginDetailed(from: sourceURL).isSuccess
    }

    /// Create an immutable description of the exact package shown in an install
    /// confirmation. Pass its fingerprint back to `installPluginDetailed` after
    /// the user accepts the prompt.
    func makeInstallPreview(
        from sourceURL: URL,
        snapshotCopy: (URL, URL) throws -> Void = {
            try FileManager.default.copyItem(at: $0, to: $1)
        }
    ) -> PluginInstallPreview? {
        let accessGranted = sourceURL.startAccessingSecurityScopedResource()
        defer {
            if accessGranted {
                sourceURL.stopAccessingSecurityScopedResource()
            }
        }

        guard Self.isInstallPackageWithinLimits(sourceURL),
              let sourcePluginBeforeCopy = PluginLoader.load(from: sourceURL),
              Self.pluginIdentifierValidationMessage(sourcePluginBeforeCopy.id) == nil,
              let sourceFingerprintBeforeCopy = sourcePluginBeforeCopy.packageFingerprint else {
            return nil
        }

        let fileManager = FileManager.default
        let snapshotContainerURL = fileManager.temporaryDirectory.appendingPathComponent(
            "actionhalo-install-preview-\(UUID().uuidString)",
            isDirectory: true
        )
        let snapshotPackageURL = snapshotContainerURL.appendingPathComponent(
            "Package.actionhaloext",
            isDirectory: true
        )
        defer {
            try? fileManager.removeItem(at: snapshotContainerURL)
        }

        do {
            try fileManager.createDirectory(
                at: snapshotContainerURL,
                withIntermediateDirectories: false
            )
            try snapshotCopy(sourceURL, snapshotPackageURL)
        } catch {
            NSLog("[ActionHalo] Failed to prepare plugin install snapshot: \(error.localizedDescription)")
            return nil
        }

        guard Self.isInstallPackageWithinLimits(snapshotPackageURL),
              let snapshotPlugin = PluginLoader.load(from: snapshotPackageURL),
              Self.pluginIdentifierValidationMessage(snapshotPlugin.id) == nil,
              let snapshotFingerprint = snapshotPlugin.packageFingerprint,
              Self.isInstallPackageWithinLimits(sourceURL),
              let sourcePluginAfterCopy = PluginLoader.load(from: sourceURL),
              let sourceFingerprintAfterCopy = sourcePluginAfterCopy.packageFingerprint,
              sourceFingerprintBeforeCopy == snapshotFingerprint,
              sourceFingerprintAfterCopy == snapshotFingerprint else {
            NSLog("[ActionHalo] Plugin changed while preparing the install confirmation: \(sourceURL.path)")
            return nil
        }

        return PluginInstallPreview(
            name: snapshotPlugin.config.name,
            description: snapshotPlugin.config.description,
            actionType: snapshotPlugin.config.action.type,
            requiresExecutionTrust: snapshotPlugin.requiresExecutionTrust,
            fingerprint: snapshotFingerprint
        )
    }

    /// Install a plugin and return the reason when validation or copying fails.
    func installPluginDetailed(
        from sourceURL: URL,
        expectedPreviewFingerprint: String? = nil
    ) -> PluginInstallResult {
        guard Self.tryBeginPluginMutation() else { return .failed(.operationInProgress) }
        defer { Self.endPluginMutation() }
        // macOS hands us a security-scoped URL when double-clicked outside our sandbox
        let accessGranted = sourceURL.startAccessingSecurityScopedResource()
        defer {
            if accessGranted {
                sourceURL.stopAccessingSecurityScopedResource()
            }
        }

        let fileManager = FileManager.default

        guard Self.isInstallPackageWithinLimits(sourceURL, fileManager: fileManager) else {
            NSLog("[ActionHalo] Refusing to install unsafe or oversized plugin package: \(sourceURL.path)")
            return .failed(.invalidPackage)
        }
        
        do {
            try fileManager.createDirectory(at: userPluginsURL, withIntermediateDirectories: true)
        } catch {
            NSLog("[ActionHalo] Failed to create plugin directory: \(error.localizedDescription)")
            return .failed(.fileOperationFailed(error.localizedDescription))
        }

        guard let sourcePlugin = PluginLoader.load(from: sourceURL),
              let sourceFingerprint = sourcePlugin.packageFingerprint else {
            NSLog("[ActionHalo] Refusing to install invalid plugin package: \(sourceURL.path)")
            return .failed(.invalidPackage)
        }

        if let expectedPreviewFingerprint,
           expectedPreviewFingerprint != sourceFingerprint {
            NSLog("[ActionHalo] Refusing plugin that changed after install confirmation: \(sourceURL.path)")
            return .failed(.sourceChangedSinceConfirmation)
        }

        if let validationMessage = Self.pluginIdentifierValidationMessage(sourcePlugin.id) {
            NSLog("[ActionHalo] Refusing to install plugin with invalid identifier '\(sourcePlugin.id)': \(validationMessage)")
            return .failed(.invalidIdentifier(validationMessage))
        }

        let canonicalFileName = Self.visibleUserPluginFileName(for: sourcePlugin.id)
        let destinationURL = userPluginsURL.appendingPathComponent(canonicalFileName)
        guard Self.isPluginDirectory(destinationURL, inside: userPluginsURL) else {
            return .failed(.invalidIdentifier(
                "Identifier must use only letters, numbers, dots, and hyphens.".localized
            ))
        }

        if fileManager.fileExists(atPath: destinationURL.path),
           let existingPlugin = PluginLoader.load(from: destinationURL),
           existingPlugin.id != sourcePlugin.id {
            NSLog("[ActionHalo] Refusing to install plugin '\(sourcePlugin.id)' because it would replace plugin '\(existingPlugin.id)'")
            return .failed(.destinationIdentifierConflict(existingIdentifier: existingPlugin.id))
        }

        if Self.sameFileURL(sourceURL, destinationURL) {
            let cleanupError = removeDuplicateUserPlugins(for: sourcePlugin.id, keeping: destinationURL)
            reloadPlugins()
            if let cleanupError { return .failed(.duplicateCleanupFailed(cleanupError.localizedDescription)) }
            return .installed
        }

        let stagingURL = Self.pendingPluginPackageURL(
            in: userPluginsURL,
            prefix: "install"
        )
        let backupURL = Self.pendingPluginPackageURL(
            in: userPluginsURL,
            prefix: "backup"
        )
        var shouldRemoveBackup = false
        
        defer {
            Self.removeDisposablePluginDirectory(stagingURL, fileManager: fileManager)
            if shouldRemoveBackup {
                Self.removeDisposablePluginDirectory(backupURL, fileManager: fileManager)
            }
        }
        
        do {
            try fileManager.copyItem(at: sourceURL, to: stagingURL)
            guard Self.isInstallPackageWithinLimits(stagingURL, fileManager: fileManager),
                  let stagedPlugin = PluginLoader.load(from: stagingURL),
                  stagedPlugin.config == sourcePlugin.config,
                  stagedPlugin.packageFingerprint == sourceFingerprint,
                  expectedPreviewFingerprint == nil ||
                    stagedPlugin.packageFingerprint == expectedPreviewFingerprint else {
                NSLog("[ActionHalo] Refusing staged plugin because validation failed after copy: \(sourceURL.path)")
                return .failed(.stagedValidationFailed)
            }

            do {
                if fileManager.fileExists(atPath: destinationURL.path) {
                    try Self.movePluginPackagePreservingPermissions(at: destinationURL, to: backupURL, fileManager: fileManager)
                }
                try Self.movePluginPackagePreservingPermissions(at: stagingURL, to: destinationURL, fileManager: fileManager)
                shouldRemoveBackup = true
            } catch {
                shouldRemoveBackup = Self.restoreBackedUpPackageIfNeeded(
                    backupURL: backupURL,
                    destinationURL: destinationURL,
                    didMoveDestinationToBackup: fileManager.fileExists(atPath: backupURL.path),
                    fileManager: fileManager,
                    logPrefix: "Plugin install"
                )
                throw error
            }

            let cleanupError = removeDuplicateUserPlugins(for: sourcePlugin.id, keeping: destinationURL)
            reloadPlugins()
            if let cleanupError { return .failed(.duplicateCleanupFailed(cleanupError.localizedDescription)) }
            NSLog("[ActionHalo] Plugin installed: \(sourceURL.lastPathComponent)")
            return .installed
        } catch {
            NSLog("[ActionHalo] Failed to install plugin: \(error.localizedDescription)")
            return .failed(.fileOperationFailed(error.localizedDescription))
        }
    }

    static func isInstallPackageWithinLimits(
        _ packageURL: URL,
        fileManager: FileManager = .default,
        maxFileCount: Int = maximumInstallPackageFileCount,
        maxTotalBytes: Int = maximumInstallPackageBytes
    ) -> Bool {
        packageDirectoriesWithinLimits(
            packageURL,
            fileManager: fileManager,
            maxFileCount: maxFileCount,
            maxTotalBytes: maxTotalBytes
        ) != nil
    }

    private static func packageDirectoriesWithinLimits(
        _ packageURL: URL,
        fileManager: FileManager = .default,
        maxFileCount: Int = maximumInstallPackageFileCount,
        maxTotalBytes: Int = maximumInstallPackageBytes
    ) -> [URL]? {
        guard maxFileCount > 0, maxTotalBytes >= 0 else { return nil }

        let rootKeys: Set<URLResourceKey> = [.isDirectoryKey, .isSymbolicLinkKey]
        guard let rootValues = try? packageURL.resourceValues(forKeys: rootKeys),
              rootValues.isDirectory == true,
              rootValues.isSymbolicLink != true else {
            return nil
        }

        let resourceKeys: [URLResourceKey] = [
            .fileSizeKey,
            .isDirectoryKey,
            .isRegularFileKey,
            .isSymbolicLinkKey,
        ]
        var enumerationFailed = false
        guard let enumerator = fileManager.enumerator(
            at: packageURL,
            includingPropertiesForKeys: resourceKeys,
            options: [],
            errorHandler: { url, error in
                enumerationFailed = true
                NSLog("[ActionHalo] Failed to inspect plugin package at \(url.path): \(error.localizedDescription)")
                return false
            }
        ) else {
            return nil
        }

        let rootPath = packageURL.standardizedFileURL.path
        let rootPrefix = rootPath.hasSuffix("/") ? rootPath : rootPath + "/"
        var directories: [URL] = []
        var entryCount = 0
        var totalBytes = 0

        for case let itemURL as URL in enumerator {
            guard let values = try? itemURL.resourceValues(forKeys: Set(resourceKeys)),
                  values.isSymbolicLink != true else {
                return nil
            }

            let itemPath = itemURL.standardizedFileURL.path
            guard itemPath.hasPrefix(rootPrefix) else { return nil }
            let relativePath = String(itemPath.dropFirst(rootPrefix.count))
            guard !relativePath.isEmpty,
                  relativePath.split(separator: "/").count <= Plugin.maximumPackageTreeDepth,
                  entryCount < maxFileCount else {
                return nil
            }
            entryCount += 1

            if values.isDirectory == true {
                directories.append(itemURL)
                continue
            }
            guard values.isRegularFile == true,
                  let fileSize = values.fileSize,
                  fileSize >= 0,
                  fileSize <= maxTotalBytes - totalBytes else {
                return nil
            }
            totalBytes += fileSize
        }

        return !enumerationFailed && entryCount > 0 ? directories : nil
    }

    static func movePluginPackagePreservingPermissions(
        at sourceURL: URL,
        to destinationURL: URL,
        fileManager: FileManager = .default
    ) throws {
        let attributes = try fileManager.attributesOfItem(atPath: sourceURL.path)
        guard let permissions = attributes[.posixPermissions] as? Int,
              permissions & 0o200 == 0 else {
            try fileManager.moveItem(at: sourceURL, to: destinationURL)
            return
        }

        // Older macOS versions require write access to the moved directory itself.
        try fileManager.setAttributes([.posixPermissions: permissions | 0o200], ofItemAtPath: sourceURL.path)
        var restoreURL = sourceURL
        do {
            try fileManager.moveItem(at: sourceURL, to: destinationURL)
            restoreURL = destinationURL
            try fileManager.setAttributes([.posixPermissions: permissions], ofItemAtPath: restoreURL.path)
        } catch {
            if restoreURL == destinationURL {
                do {
                    try fileManager.moveItem(at: destinationURL, to: sourceURL)
                    restoreURL = sourceURL
                } catch {
                    NSLog("[ActionHalo] Failed to roll back plugin move after restoring permissions failed: \(error.localizedDescription)")
                }
            }
            try? fileManager.setAttributes([.posixPermissions: permissions], ofItemAtPath: restoreURL.path)
            throw error
        }
    }

    static func restoreBackedUpPackageIfNeeded(
        backupURL: URL,
        destinationURL: URL,
        didMoveDestinationToBackup: Bool,
        fileManager: FileManager = .default,
        logPrefix: String
    ) -> Bool {
        guard didMoveDestinationToBackup else { return true }

        guard !fileManager.fileExists(atPath: destinationURL.path) else {
            NSLog("[ActionHalo] \(logPrefix) failed after destination was recreated. Preserving backup at \(backupURL.path).")
            return false
        }

        do {
            try Self.movePluginPackagePreservingPermissions(at: backupURL, to: destinationURL, fileManager: fileManager)
            return true
        } catch {
            NSLog("[ActionHalo] \(logPrefix) could not restore backup at \(backupURL.path): \(error.localizedDescription)")
            return false
        }
    }

    @discardableResult
    static func appendPluginProcessStderrChunk(
        _ chunk: Data,
        to stderrData: inout Data,
        maxBytes: Int = maxPluginProcessStderrBytes
    ) -> Bool {
        guard maxBytes > 0 else { return !chunk.isEmpty }
        let remainingBytes = maxBytes - stderrData.count
        guard remainingBytes > 0 else { return !chunk.isEmpty }

        if chunk.count <= remainingBytes {
            stderrData.append(chunk)
            return false
        }

        stderrData.append(chunk.prefix(remainingBytes))
        return true
    }

    @discardableResult
    func runProcessWithTimeout(
        _ process: Process,
        timeout: TimeInterval,
        logPrefix: String,
        stderrEOFHandler: (@Sendable () -> Void)? = nil
    ) -> Int32? {
        let errorPipe = Pipe()
        let stderrAccumulator = PluginProcessStderrAccumulator()
        let stderrReachedEOF = DispatchSemaphore(value: 0)
        errorPipe.fileHandleForReading.readabilityHandler = { handle in
            let availableData = handle.availableData
            guard !availableData.isEmpty else {
                handle.readabilityHandler = nil
                stderrEOFHandler?()
                stderrReachedEOF.signal()
                return
            }
            stderrAccumulator.append(availableData)
        }

        let rootPID: pid_t
        let stderrReadFileDescriptor =
            errorPipe.fileHandleForReading.fileDescriptor
        let stderrWriteFileDescriptor =
            errorPipe.fileHandleForWriting.fileDescriptor
        do {
            rootPID = try Self.spawnPluginProcess(
                process,
                standardErrorReadFileDescriptor: stderrReadFileDescriptor,
                standardErrorFileDescriptor: stderrWriteFileDescriptor
            )
        } catch {
            errorPipe.fileHandleForReading.readabilityHandler = nil
            try? errorPipe.fileHandleForWriting.close()
            try? errorPipe.fileHandleForReading.close()
            NSLog("[ActionHalo] Failed to launch \(logPrefix): \(error.localizedDescription)")
            return nil
        }
        try? errorPipe.fileHandleForWriting.close()

        let initialWait = Self.waitForChildProcess(
            rootPID,
            timeout: max(0, timeout)
        )
        let rawWaitStatus: Int32?
        switch initialWait {
        case .exited(let status):
            rawWaitStatus = status
            Self.terminateRemainingProcessGroup(rootPID)
        case .timedOut:
            NSLog("[ActionHalo] \(logPrefix) timed out after \(Int(timeout))s, terminating process.")
            Self.signalProcessGroup(rootPID, signal: SIGTERM)
            switch Self.waitForChildProcess(rootPID, timeout: 2) {
            case .exited(let status):
                rawWaitStatus = status
            case .timedOut:
                Self.signalProcessGroup(rootPID, signal: SIGKILL)
                if case .exited(let status) = Self.waitForChildProcess(rootPID, timeout: 2) {
                    rawWaitStatus = status
                } else {
                    rawWaitStatus = nil
                }
            case .unavailable:
                rawWaitStatus = nil
            }
            Self.terminateRemainingProcessGroup(rootPID)
        case .unavailable:
            rawWaitStatus = nil
            Self.signalProcessGroup(rootPID, signal: SIGKILL)
        }

        let terminationStatus = rawWaitStatus.map(Self.terminationStatus(fromWaitStatus:))
        if let terminationStatus, Self.isVerbosePluginLoggingEnabled() {
            Self.verboseLog("\(logPrefix) process finished with exit code: \(terminationStatus)")
        } else if terminationStatus == nil {
            NSLog("[ActionHalo] \(logPrefix) did not exit after termination escalation.")
        }

        // A descendant can deliberately detach and keep stderr open. Never use
        // readDataToEndOfFile here: cleanup must remain bounded even when EOF
        // never arrives.
        _ = stderrReachedEOF.wait(timeout: .now() + 0.2)
        errorPipe.fileHandleForReading.readabilityHandler = nil
        try? errorPipe.fileHandleForReading.close()
        let (errorData, wasStderrTruncated) = stderrAccumulator.snapshot()
        if !errorData.isEmpty,
           var errorStr = String(data: errorData, encoding: .utf8),
           let terminationStatus,
           let message = Self.pluginProcessStderrLogMessage(
            logPrefix: logPrefix,
            stderr: {
                if wasStderrTruncated {
                    errorStr += "\n[ActionHalo] stderr truncated after \(Self.maxPluginProcessStderrBytes) bytes."
                }
                return errorStr
            }(),
            terminationStatus: terminationStatus,
            verboseLoggingEnabled: Self.isVerbosePluginLoggingEnabled()
           ) {
            NSLog("[ActionHalo] %@", message)
        }
        return terminationStatus
    }

    private enum ChildProcessWaitResult {
        case exited(Int32)
        case timedOut
        case unavailable
    }

    private static func spawnPluginProcess(
        _ process: Process,
        standardErrorReadFileDescriptor: Int32,
        standardErrorFileDescriptor: Int32
    ) throws -> pid_t {
        guard let executableURL = process.executableURL else {
            throw CocoaError(.executableNotLoadable)
        }

        var fileActions: posix_spawn_file_actions_t?
        var attributes: posix_spawnattr_t?
        guard posix_spawn_file_actions_init(&fileActions) == 0 else {
            throw CocoaError(.executableNotLoadable)
        }
        defer {
            posix_spawn_file_actions_destroy(&fileActions)
        }
        guard posix_spawnattr_init(&attributes) == 0 else {
            throw CocoaError(.executableNotLoadable)
        }
        defer {
            posix_spawnattr_destroy(&attributes)
        }

        guard posix_spawn_file_actions_addclose(
            &fileActions,
            standardErrorReadFileDescriptor
        ) == 0,
        posix_spawn_file_actions_adddup2(
            &fileActions,
            standardErrorFileDescriptor,
            STDERR_FILENO
        ) == 0,
        posix_spawn_file_actions_addclose(
            &fileActions,
            standardErrorFileDescriptor
        ) == 0 else {
            throw CocoaError(.executableNotLoadable)
        }

        let addNullOutputResult = "/dev/null".withCString {
            posix_spawn_file_actions_addopen(
                &fileActions,
                STDOUT_FILENO,
                $0,
                O_WRONLY,
                0
            )
        }
        guard addNullOutputResult == 0 else {
            throw CocoaError(.executableNotLoadable)
        }

        let spawnFlags = Int16(POSIX_SPAWN_SETPGROUP | POSIX_SPAWN_CLOEXEC_DEFAULT)
        guard posix_spawnattr_setflags(&attributes, spawnFlags) == 0,
              posix_spawnattr_setpgroup(&attributes, 0) == 0 else {
            throw CocoaError(.executableNotLoadable)
        }

        let targetExecutable = executableURL.path
        let targetArguments = process.arguments ?? []
        let spawnExecutable: String
        let spawnArguments: [String]
        if let currentDirectory = process.currentDirectoryURL?.path {
            spawnExecutable = "/bin/sh"
            spawnArguments = [
                "sh",
                "-c",
                "cd \"$1\" || exit 126\nshift\nexec \"$@\"",
                "actionhalo-plugin-runner",
                currentDirectory,
                targetExecutable
            ] + targetArguments
        } else {
            spawnExecutable = targetExecutable
            spawnArguments = [targetExecutable] + targetArguments
        }

        let environment = (process.environment ?? ProcessInfo.processInfo.environment)
            .map { "\($0.key)=\($0.value)" }
            .sorted()
        var childPID: pid_t = 0
        let spawnResult = try withMutableCStringArray(spawnArguments) { arguments in
            try withMutableCStringArray(environment) { environment in
                spawnExecutable.withCString {
                    posix_spawn(
                        &childPID,
                        $0,
                        &fileActions,
                        &attributes,
                        arguments,
                        environment
                    )
                }
            }
        }
        guard spawnResult == 0 else {
            throw NSError(
                domain: NSPOSIXErrorDomain,
                code: Int(spawnResult),
                userInfo: nil
            )
        }
        return childPID
    }

    private static func withMutableCStringArray<Result>(
        _ strings: [String],
        body: (UnsafeMutablePointer<UnsafeMutablePointer<CChar>?>) throws -> Result
    ) throws -> Result {
        guard strings.allSatisfy({ !$0.contains("\0") }) else {
            throw NSError(domain: NSPOSIXErrorDomain, code: Int(EINVAL))
        }
        var pointers: [UnsafeMutablePointer<CChar>?] = strings.map { strdup($0) }
        defer {
            pointers.forEach { free($0) }
        }
        guard pointers.allSatisfy({ $0 != nil }) else {
            throw NSError(domain: NSPOSIXErrorDomain, code: Int(ENOMEM))
        }
        pointers.append(nil)
        return try pointers.withUnsafeMutableBufferPointer {
            try body($0.baseAddress!)
        }
    }

    private static func waitForChildProcess(
        _ pid: pid_t,
        timeout: TimeInterval
    ) -> ChildProcessWaitResult {
        let deadline = ProcessInfo.processInfo.systemUptime + max(0, timeout)
        var waitStatus: Int32 = 0

        while true {
            let waitResult = waitpid(pid, &waitStatus, WNOHANG)
            if waitResult == pid {
                return .exited(waitStatus)
            }
            if waitResult == -1 {
                if errno == EINTR {
                    continue
                }
                return .unavailable
            }
            if ProcessInfo.processInfo.systemUptime >= deadline {
                return .timedOut
            }
            usleep(10_000)
        }
    }

    private static func signalProcessGroup(_ groupID: pid_t, signal: Int32) {
        guard groupID > 1 else { return }
        _ = kill(-groupID, signal)
    }

    private static func processGroupExists(_ groupID: pid_t) -> Bool {
        guard groupID > 1 else { return false }
        if kill(-groupID, 0) == 0 {
            return true
        }
        return errno == EPERM
    }

    private static func terminateRemainingProcessGroup(_ groupID: pid_t) {
        guard processGroupExists(groupID) else { return }
        signalProcessGroup(groupID, signal: SIGTERM)

        let deadline = ProcessInfo.processInfo.systemUptime + 0.2
        while processGroupExists(groupID),
              ProcessInfo.processInfo.systemUptime < deadline {
            usleep(10_000)
        }
        if processGroupExists(groupID) {
            signalProcessGroup(groupID, signal: SIGKILL)
        }
    }

    nonisolated static func terminationStatus(fromWaitStatus waitStatus: Int32) -> Int32 {
        let terminatingSignal = waitStatus & 0x7f
        if terminatingSignal == 0 {
            return (waitStatus >> 8) & 0xff
        }
        return 128 + terminatingSignal
    }
}
