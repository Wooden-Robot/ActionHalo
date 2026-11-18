import Cocoa
import Carbon
import Foundation

class ShortcutRecorderField: NSView {
    
    private var isRecording = false
    private let defaultPlaceholder = "Click here to record hotkey".localized
    private var recordedKeyCombo = ""
    
    // For Carbon-based global hotkey registration
    var onKeyComboRecorded: ((UInt32, UInt32) -> Bool)?
    var requiresGlobalHotkeyModifier = false
    
    private var eventMonitor: Any?
    
    private let label: NSTextField = {
        let l = NSTextField(labelWithString: "")
        l.alignment = .center
        l.font = NSFont.monospacedSystemFont(ofSize: 14, weight: .semibold)
        l.textColor = .labelColor
        l.usesSingleLineMode = true
        l.lineBreakMode = .byTruncatingTail
        l.translatesAutoresizingMaskIntoConstraints = false
        return l
    }()
    
    override init(frame frameRect: NSRect) {
        super.init(frame: frameRect)
        setupView()
    }
    
    required init?(coder: NSCoder) {
        super.init(coder: coder)
        setupView()
    }
    
    private func setupView() {
        wantsLayer = true
        layer?.cornerRadius = 6
        layer?.borderWidth = 1
        layer?.borderColor = NSColor.separatorColor.cgColor
        layer?.backgroundColor = NSColor.controlBackgroundColor.cgColor
        
        addSubview(label)
        NSLayoutConstraint.activate([
            label.centerXAnchor.constraint(equalTo: centerXAnchor),
            label.centerYAnchor.constraint(equalTo: centerYAnchor),
            label.leadingAnchor.constraint(greaterThanOrEqualTo: leadingAnchor, constant: 8),
            label.trailingAnchor.constraint(lessThanOrEqualTo: trailingAnchor, constant: -8)
        ])
        
        updateLabelFromState()
    }
    
    // No deinit needed
    
    override var acceptsFirstResponder: Bool {
        return true
    }
    
    override var canBecomeKeyView: Bool {
        return true
    }
    
    override func mouseDown(with event: NSEvent) {
        self.window?.makeFirstResponder(self)
    }
    
    // Set the initial value from saved config and append the hint
    var stringValue: String {
        get { return recordedKeyCombo }
        set {
            if !newValue.isEmpty && !newValue.hasSuffix("(Click to modify)".localized) && !isRecording {
                recordedKeyCombo = newValue
                updateLabelFromState()
            }
        }
    }
    
    // We only want the raw combo string when saving
    var rawComboString: String {
        return recordedKeyCombo
    }
    
    override func becomeFirstResponder() -> Bool {
        isRecording = true
        layer?.backgroundColor = NSColor.selectedControlColor.withAlphaComponent(0.2).cgColor
        layer?.borderColor = NSColor.controlAccentColor.cgColor
        label.stringValue = "Please press key combination...".localized
        label.textColor = .secondaryLabelColor
        return true
    }
    
    override func resignFirstResponder() -> Bool {
        isRecording = false
        layer?.backgroundColor = NSColor.controlBackgroundColor.cgColor
        layer?.borderColor = NSColor.separatorColor.cgColor
        updateLabelFromState()
        return true
    }
    
    private func updateLabelFromState() {
        if recordedKeyCombo.isEmpty {
            label.stringValue = defaultPlaceholder
            label.textColor = .placeholderTextColor
        } else {
            label.stringValue = String(format: "%@ (Click to modify)".localized, recordedKeyCombo)
            label.textColor = .labelColor
        }
    }
    
    override func flagsChanged(with event: NSEvent) {
        guard isRecording else {
            super.flagsChanged(with: event)
            return
        }
        
        let flags = event.modifierFlags
        var mods: [String] = []
        if flags.contains(.control) { mods.append("Control") }
        if flags.contains(.option) { mods.append("Option") }
        if flags.contains(.shift) { mods.append("Shift") }
        if flags.contains(.command) { mods.append("Command") }
        
        if mods.isEmpty {
            label.stringValue = "Please press key combination...".localized
        } else {
            label.stringValue = mods.joined(separator: "+") + "+"
        }
        
        super.flagsChanged(with: event)
    }

    override func performKeyEquivalent(with event: NSEvent) -> Bool {
        guard isRecording, window?.firstResponder === self else {
            return super.performKeyEquivalent(with: event)
        }
        keyDown(with: event)
        return true
    }
    
    override func keyDown(with event: NSEvent) {
        guard isRecording else {
            super.keyDown(with: event)
            return
        }
        
        let keycode = event.keyCode
        
        // Ignore standalone modifier presses completely
        if [54, 55, 56, 58, 59, 60, 61, 62].contains(keycode) {
            return
        }
        
        let flags = event.modifierFlags
        
        // Use the execution map's base key; Shift's "+" or "?" is not a saved key.
        var keyName = PluginKeyCombo.keyName(for: keycode)?.capitalized ?? ""
        if keyName.isEmpty, requiresGlobalHotkeyModifier,
           let chars = event.charactersIgnoringModifiers, !chars.isEmpty, chars.first!.isASCII {
            keyName = chars.uppercased()
        }
        
        if keyName.isEmpty, requiresGlobalHotkeyModifier,
           let chars = event.characters, !chars.isEmpty, chars.first!.isASCII {
            keyName = chars.uppercased()
        }
        
        guard !keyName.isEmpty else { return }
        var modifiers: UInt32 = 0
        if flags.contains(.command) { modifiers |= UInt32(cmdKey) }
        if flags.contains(.shift) { modifiers |= UInt32(shiftKey) }
        if flags.contains(.option) { modifiers |= UInt32(optionKey) }
        if flags.contains(.control) { modifiers |= UInt32(controlKey) }
        record(keyCode: UInt32(keycode), modifiers: modifiers, keyName: keyName)
    }

    func recordRegisteredHotkey(keyCode: UInt32, modifiers: UInt32) -> Bool {
        guard isRecording, window?.firstResponder === self else { return false }
        if let keyName = PluginKeyCombo.keyName(for: UInt16(keyCode))?.capitalized {
            record(keyCode: keyCode, modifiers: modifiers, keyName: keyName)
        } else if requiresGlobalHotkeyModifier {
            record(keyCode: keyCode, modifiers: modifiers, keyName: "Key\(keyCode)")
        }
        return true
    }

    private func record(keyCode: UInt32, modifiers: UInt32, keyName: String) {
        if requiresGlobalHotkeyModifier,
           !HotkeyManager.hasRequiredGlobalHotkeyModifier(modifiers) {
            label.stringValue = "Needs to include ⌘/⌥/⌃ modifiers".localized
            label.textColor = .systemOrange
            return
        }

        var mods: [String] = []
        if modifiers & UInt32(controlKey) != 0 { mods.append("Control") }
        if modifiers & UInt32(optionKey) != 0 { mods.append("Option") }
        if modifiers & UInt32(shiftKey) != 0 { mods.append("Shift") }
        if modifiers & UInt32(cmdKey) != 0 { mods.append("Command") }
        let previousCombo = recordedKeyCombo
        recordedKeyCombo = (mods + [keyName]).joined(separator: "+")
        if onKeyComboRecorded?(keyCode, modifiers) == false {
            recordedKeyCombo = previousCombo
            if isRecording { _ = becomeFirstResponder() }
            return
        }
        updateLabelFromState()
        
        // Unfocus after recording.
        DispatchQueue.main.async { [weak self] in
            guard let self, self.window?.firstResponder === self else { return }
            self.window?.makeFirstResponder(nil)
        }
    }
}

/// Tracks which editor revision has actually reached disk.
///
/// A revision checkpoint lets an asynchronous save finish without clearing a
/// newer edit that the user made while that save was in flight.
struct PluginEditorDirtyState: Equatable, Sendable {
    private(set) var currentRevision: UInt64 = 0
    private(set) var persistedRevision: UInt64 = 0

    var hasUnsavedChanges: Bool {
        currentRevision != persistedRevision
    }

    mutating func recordUserEdit() {
        currentRevision &+= 1
    }

    mutating func recordPersistenceSuccess(through revision: UInt64) {
        persistedRevision = revision
    }

    mutating func discardAllChanges() {
        persistedRevision = currentRevision
    }
}

enum PluginDeletionPrompt: Equatable {
    case restoreDefault
    case hideBuiltIn
    case delete

    init(
        plugin: Plugin,
        builtInPluginsURL: URL = PluginManager.shared.builtInPluginsURL
    ) {
        let manager = PluginManager.shared
        let hasUserOverride = PluginManager.isPluginDirectory(
            plugin.directoryURL,
            inside: manager.userPluginsURL
        ) || manager.userPluginURL(for: plugin.id) != nil
        if hasUserOverride {
            let hiddenBuiltIns = UserDefaults.standard.stringArray(forKey: "deletedBuiltInPlugins") ?? []
            let restoresDefault = !hiddenBuiltIns.contains(plugin.id) &&
                PluginManager.builtInPluginURL(for: plugin.id, in: builtInPluginsURL) != nil
            self = restoresDefault ? .restoreDefault : .delete
        } else {
            self = PluginManager.isBuiltInPluginDirectory(
                plugin.directoryURL,
                builtInPluginsURL: builtInPluginsURL
            ) ? .hideBuiltIn : .delete
        }
    }

    var buttonTitle: String {
        self == .restoreDefault ? "Restore Default".localized : "Delete".localized
    }

    var confirmationTitle: String {
        self == .restoreDefault ? "Restore Default".localized : "Confirm Delete".localized
    }

    var title: String {
        switch self {
        case .restoreDefault: return "Restore Default?".localized
        case .hideBuiltIn: return "Delete Built-in Plugin?".localized
        case .delete: return "Delete Plugin?".localized
        }
    }

    var message: String {
        switch self {
        case .restoreDefault:
            return "Are you sure you want to delete your modifications to this plugin? It will be restored to the built-in default state.".localized
        case .hideBuiltIn:
            return "Are you sure you want to delete this built-in plugin? It will still exist but will be hidden from the list.".localized
        case .delete:
            return "Are you sure you want to completely delete this plugin? This action is irreversible.".localized
        }
    }
}

/// A visual editor window for creating and modifying ActionHalo plugins
final class PluginEditorWindow: NSWindow, NSWindowDelegate, NSTextFieldDelegate, NSTextViewDelegate {
    nonisolated static let maximumEditableScriptBytes = 1 * 1024 * 1024

    enum PluginPackageWriteError: LocalizedError, Sendable {
        case unsafeTemplate
        case invalidConfiguration
        case unsafeDestination
        case sourceChanged

        var errorDescription: String? {
            switch self {
            case .unsafeTemplate:
                return "The existing plugin package is unsafe or exceeds package limits.".localized
            case .invalidConfiguration:
                return "The saved plugin configuration failed final validation.".localized
            case .unsafeDestination:
                return "The plugin destination is outside the managed plugin directory.".localized
            case .sourceChanged:
                return "The plugin changed or was moved. Your draft is still open. Reopen the plugin to edit its current version.".localized
            }
        }
    }

    private struct EditorSource: Equatable, Sendable {
        let config: PluginConfig
        let script: String?
        let hasCustomIcon: Bool

        static func read(_ plugin: Plugin) -> Self {
            let action = plugin.config.action
            let script = (action.type == .shellScript || action.type == .applescript)
                ? PluginEditorWindow.editableScriptContent(for: action, pluginDirectoryURL: plugin.directoryURL) : nil
            return Self(config: plugin.config, script: script, hasCustomIcon: FileManager.default.fileExists(
                atPath: plugin.directoryURL.appendingPathComponent("icon.png").path))
        }

        func validate(at url: URL) throws {
            let source: PluginPackageSource = PluginManager.isBuiltInPluginDirectory(url) ? .bundled : .external
            guard let current = PluginLoader.load(from: url, source: source), Self.read(current) == self else {
                throw PluginPackageWriteError.sourceChanged
            }
        }
    }

    private var editingPlugin: Plugin?
    private var editingSource: EditorSource?
    
    // UI Elements
    private let nameField = NSTextField()
    private let enNameField = NSTextField()
    private let descField = NSTextField()
    private let enDescField = NSTextField()
    private let identifierField = NSTextField()
    private let iconPopUp = NSPopUpButton()
    private let typePopUp = NSPopUpButton()
    private let contentTextView = NSTextView(frame: .zero)
    private let contentViewScroll = NSScrollView()
    private let shortcutField = ShortcutRecorderField()
    private let infoLabel = NSTextField(labelWithString: "")
    private let riskLabel = NSTextField(labelWithString: "")
    private let statusLabel = NSTextField(labelWithString: "")
    private let saveButton = NSButton()
    private var deleteButton: NSButton?
    private var riskLabelHeightConstraint: NSLayoutConstraint?
    private var statusLabelHeightConstraint: NSLayoutConstraint?
    private var contentViewMinHeightConstraint: NSLayoutConstraint?

    private static let customIconItemTag = 1
    private var customIconURL: URL?
    private var editingPluginTrustStatus: Bool?
    private var trustStatusGeneration: UInt64 = 0
    private var dirtyState = PluginEditorDirtyState()
    private(set) var isPersisting = false

    var hasUnsavedChanges: Bool {
        dirtyState.hasUnsavedChanges
    }

    /// Initializes the editor. If `plugin` is nil, it starts in "New Plugin" mode.
    init(plugin: Plugin? = nil) {
        self.editingPlugin = plugin
        self.editingSource = plugin.map(EditorSource.read)
        
        let width: CGFloat = 400
        let height: CGFloat = 620
        
        super.init(
            contentRect: NSRect(x: 0, y: 0, width: width, height: height),
            styleMask: [.titled, .closable, .miniaturizable],
            backing: .buffered,
            defer: false
        )
        
        self.title = plugin == nil ? "New Plugin".localized : "Edit Plugin".localized
        self.center()
        self.isReleasedWhenClosed = false
        self.delegate = self
        
        setupUI()
        populate(with: plugin)
        discardUnsavedChanges()
        refreshEditingPluginTrustStatus()
    }

    private func refreshEditingPluginTrustStatus() {
        trustStatusGeneration &+= 1
        let generation = trustStatusGeneration
        guard let plugin = editingPlugin, plugin.requiresExecutionTrust else {
            editingPluginTrustStatus = nil
            return
        }

        editingPluginTrustStatus = nil
        let applyTrustStatus: @MainActor @Sendable (Bool) -> Void = { [weak self] isTrusted in
            guard let self, self.trustStatusGeneration == generation else { return }
            self.editingPluginTrustStatus = isTrusted
            self.refreshTypePresentation()
        }
        DispatchQueue.global(qos: .userInitiated).async {
            let isTrusted = PluginManager.shared.isExecutionTrusted(for: plugin)
            Task { @MainActor in
                applyTrustStatus(isTrusted)
            }
        }
    }

    private func editingTrustStatusText() -> String? {
        guard let plugin = editingPlugin, plugin.requiresExecutionTrust else { return nil }
        let status: String
        if let editingPluginTrustStatus {
            status = editingPluginTrustStatus ? "Trusted".localized : "Not Trusted".localized
        } else {
            status = "Checking plugin trust status".localized
        }

        return String(
            format: "Trust status: %@\nSource: %@".localized,
            status,
            plugin.directoryURL.path
        )
    }
    
    private func setupUI() {
        let cv = NSView()
        self.contentView = cv
        
        // Form layout constants
        let labelWidth: CGFloat = 80
        let spacing: CGFloat = 10
        
        // Helper to create labels
        func makeLabel(_ text: String) -> NSTextField {
            let label = NSTextField(labelWithString: text)
            label.alignment = .right
            label.translatesAutoresizingMaskIntoConstraints = false
            cv.addSubview(label)
            NSLayoutConstraint.activate([
                label.widthAnchor.constraint(equalToConstant: labelWidth)
            ])
            return label
        }
        
        // Name
        let nameLabel = makeLabel("Name:".localized)
        nameField.translatesAutoresizingMaskIntoConstraints = false
        nameField.placeholderString = "e.g.: Google Search".localized
        nameField.delegate = self
        cv.addSubview(nameField)
        
        // EN Name
        let enNameLabel = makeLabel("Eng Name:".localized)
        enNameField.translatesAutoresizingMaskIntoConstraints = false
        enNameField.placeholderString = "Optional English Name".localized
        enNameField.delegate = self
        cv.addSubview(enNameField)
        
        // Description
        let descLabel = makeLabel("Description:".localized)
        descField.translatesAutoresizingMaskIntoConstraints = false
        descField.placeholderString = "Optional description".localized
        descField.delegate = self
        cv.addSubview(descField)
        
        // EN Description
        let enDescLabel = makeLabel("Eng Desc:".localized)
        enDescField.translatesAutoresizingMaskIntoConstraints = false
        enDescField.placeholderString = "Optional English description".localized
        enDescField.delegate = self
        cv.addSubview(enDescField)
        
        // Identifier
        let idLabel = makeLabel("Identifier:".localized)
        identifierField.translatesAutoresizingMaskIntoConstraints = false
        identifierField.placeholderString = "e.g.: z-lib".localized
        identifierField.delegate = self
        if editingPlugin != nil {
            identifierField.isEnabled = false // Cannot change ID of existing plugin easily
        }
        cv.addSubview(identifierField)
        
        // Icon
        let iconLabel = makeLabel("Icon:".localized)
        iconPopUp.translatesAutoresizingMaskIntoConstraints = false
        iconPopUp.target = self
        iconPopUp.action = #selector(iconChanged)
        cv.addSubview(iconPopUp)
        
        let customIconButton = NSButton(title: "Custom...".localized, target: self, action: #selector(chooseCustomIcon))
        customIconButton.translatesAutoresizingMaskIntoConstraints = false
        customIconButton.bezelStyle = .rounded
        cv.addSubview(customIconButton)
        
        let commonSFSymbols = [
            "link", "magnifyingglass", "translate", "doc.on.clipboard", "scissors",
            "character.book.closed", "sparkles", "hammer", "pencil", "folder",
            "paperplane", "star.fill", "play.fill", "terminal", "chevron.right.circle",
            "safari", "globe", "message", "envelope", "book", "bookmark",
            "lightbulb", "gearshape", "wrench.and.screwdriver", "macwindow", "keyboard",
            "bolt.fill", "doc.text.magnifyingglass", "text.quote", "doc.on.clipboard.fill"
        ].sorted()
        
        let menu = NSMenu()
        for symbol in commonSFSymbols {
            let item = NSMenuItem(title: symbol, action: nil, keyEquivalent: "")
            if let img = NSImage(systemSymbolName: symbol, accessibilityDescription: nil) {
                item.image = img.withSymbolConfiguration(.init(pointSize: 14, weight: .regular))
            }
            menu.addItem(item)
        }
        iconPopUp.menu = menu
        
        // Action Type
        let typeLabel = makeLabel("Type:".localized)
        typePopUp.translatesAutoresizingMaskIntoConstraints = false
        typePopUp.addItems(withTitles: [
            "Open URL".localized,
            "Execute Shell Script".localized,
            "Execute AppleScript".localized,
            "Simulate Key Combo".localized,
            "Native Action: Copy".localized,
            "Native Action: Paste".localized,
            "Native Action: Reveal in Finder".localized
        ])
        typePopUp.target = self
        typePopUp.action = #selector(typeChanged)
        cv.addSubview(typePopUp)
        
        // Action Content
        let contentLabel = makeLabel("Action Content:".localized)
        infoLabel.translatesAutoresizingMaskIntoConstraints = false
        infoLabel.font = NSFont.systemFont(ofSize: 10)
        infoLabel.textColor = .secondaryLabelColor
        infoLabel.alignment = .left
        infoLabel.lineBreakMode = .byWordWrapping
        cv.addSubview(infoLabel)

        riskLabel.translatesAutoresizingMaskIntoConstraints = false
        riskLabel.font = NSFont.systemFont(ofSize: 10, weight: .semibold)
        riskLabel.textColor = .systemOrange
        riskLabel.alignment = .left
        riskLabel.lineBreakMode = .byWordWrapping
        riskLabel.isHidden = true
        cv.addSubview(riskLabel)
        riskLabelHeightConstraint = riskLabel.heightAnchor.constraint(equalToConstant: 0)
        riskLabelHeightConstraint?.isActive = true

        statusLabel.translatesAutoresizingMaskIntoConstraints = false
        statusLabel.font = NSFont.systemFont(ofSize: 10)
        statusLabel.textColor = .tertiaryLabelColor
        statusLabel.alignment = .left
        statusLabel.lineBreakMode = .byTruncatingMiddle
        statusLabel.isHidden = true
        cv.addSubview(statusLabel)
        statusLabelHeightConstraint = statusLabel.heightAnchor.constraint(equalToConstant: 0)
        statusLabelHeightConstraint?.isActive = true
        
        contentViewScroll.translatesAutoresizingMaskIntoConstraints = false
        contentViewScroll.hasVerticalScroller = true
        contentViewScroll.borderType = .bezelBorder
        contentViewMinHeightConstraint = contentViewScroll.heightAnchor.constraint(greaterThanOrEqualToConstant: 220)
        contentViewMinHeightConstraint?.isActive = true
        
        contentTextView.autoresizingMask = .width
        contentTextView.isVerticallyResizable = true
        contentTextView.isHorizontallyResizable = false
        contentTextView.textContainer?.containerSize = NSSize(width: 0, height: CGFloat.greatestFiniteMagnitude)
        contentTextView.textContainer?.widthTracksTextView = true
        contentTextView.font = NSFont.monospacedSystemFont(ofSize: 12, weight: .regular)
        contentTextView.allowsUndo = true
        contentTextView.isRichText = false
        contentTextView.delegate = self
        contentViewScroll.documentView = contentTextView
        cv.addSubview(contentViewScroll)
        
        shortcutField.translatesAutoresizingMaskIntoConstraints = false
        shortcutField.isHidden = true
        shortcutField.onKeyComboRecorded = { [weak self] _, _ in
            self?.recordUserEdit()
            self?.updateSaveAvailability()
            return true
        }
        cv.addSubview(shortcutField)
        
        // Buttons
        saveButton.title = "Save".localized
        saveButton.target = self
        saveButton.action = #selector(saveClicked)
        saveButton.translatesAutoresizingMaskIntoConstraints = false
        saveButton.bezelStyle = .rounded
        saveButton.keyEquivalent = "\r"
        cv.addSubview(saveButton)
        
        let cancelBtn = NSButton(title: "Cancel".localized, target: self, action: #selector(cancelClicked))
        cancelBtn.translatesAutoresizingMaskIntoConstraints = false
        cancelBtn.bezelStyle = .rounded
        cv.addSubview(cancelBtn)
        
        if let p = editingPlugin {
            let prompt = PluginDeletionPrompt(plugin: p)
            let btn = NSButton(title: prompt.buttonTitle, target: self, action: #selector(deleteClicked))
            btn.translatesAutoresizingMaskIntoConstraints = false
            btn.bezelStyle = .rounded
            btn.contentTintColor = .systemRed
            cv.addSubview(btn)
            deleteButton = btn
        }
        
        // Layout Constraints
        NSLayoutConstraint.activate([
            // Name Row
            nameLabel.topAnchor.constraint(equalTo: cv.topAnchor, constant: 20),
            nameLabel.leadingAnchor.constraint(equalTo: cv.leadingAnchor, constant: 20),
            nameField.firstBaselineAnchor.constraint(equalTo: nameLabel.firstBaselineAnchor),
            nameField.leadingAnchor.constraint(equalTo: nameLabel.trailingAnchor, constant: spacing),
            nameField.trailingAnchor.constraint(equalTo: cv.trailingAnchor, constant: -20),
            
            // EN Name Row
            enNameLabel.topAnchor.constraint(equalTo: nameField.bottomAnchor, constant: 16),
            enNameLabel.leadingAnchor.constraint(equalTo: cv.leadingAnchor, constant: 20),
            enNameField.firstBaselineAnchor.constraint(equalTo: enNameLabel.firstBaselineAnchor),
            enNameField.leadingAnchor.constraint(equalTo: enNameLabel.trailingAnchor, constant: spacing),
            enNameField.trailingAnchor.constraint(equalTo: cv.trailingAnchor, constant: -20),
            
            // Description Row
            descLabel.topAnchor.constraint(equalTo: enNameField.bottomAnchor, constant: 16),
            descLabel.leadingAnchor.constraint(equalTo: cv.leadingAnchor, constant: 20),
            descField.firstBaselineAnchor.constraint(equalTo: descLabel.firstBaselineAnchor),
            descField.leadingAnchor.constraint(equalTo: descLabel.trailingAnchor, constant: spacing),
            descField.trailingAnchor.constraint(equalTo: cv.trailingAnchor, constant: -20),
            
            // EN Description Row
            enDescLabel.topAnchor.constraint(equalTo: descField.bottomAnchor, constant: 16),
            enDescLabel.leadingAnchor.constraint(equalTo: cv.leadingAnchor, constant: 20),
            enDescField.firstBaselineAnchor.constraint(equalTo: enDescLabel.firstBaselineAnchor),
            enDescField.leadingAnchor.constraint(equalTo: enDescLabel.trailingAnchor, constant: spacing),
            enDescField.trailingAnchor.constraint(equalTo: cv.trailingAnchor, constant: -20),
            
            // ID Row
            idLabel.topAnchor.constraint(equalTo: enDescField.bottomAnchor, constant: 16),
            idLabel.leadingAnchor.constraint(equalTo: cv.leadingAnchor, constant: 20),
            identifierField.firstBaselineAnchor.constraint(equalTo: idLabel.firstBaselineAnchor),
            identifierField.leadingAnchor.constraint(equalTo: idLabel.trailingAnchor, constant: spacing),
            identifierField.trailingAnchor.constraint(equalTo: cv.trailingAnchor, constant: -20),
            
            // Icon Row
            iconLabel.topAnchor.constraint(equalTo: identifierField.bottomAnchor, constant: 16),
            iconLabel.leadingAnchor.constraint(equalTo: cv.leadingAnchor, constant: 20),
            iconPopUp.centerYAnchor.constraint(equalTo: iconLabel.centerYAnchor),
            iconPopUp.leadingAnchor.constraint(equalTo: iconLabel.trailingAnchor, constant: spacing),
            iconPopUp.trailingAnchor.constraint(equalTo: customIconButton.leadingAnchor, constant: -spacing),
            customIconButton.centerYAnchor.constraint(equalTo: iconLabel.centerYAnchor),
            customIconButton.trailingAnchor.constraint(equalTo: cv.trailingAnchor, constant: -20),
            customIconButton.widthAnchor.constraint(equalToConstant: 80),
            
            // Type Row
            typeLabel.topAnchor.constraint(equalTo: iconPopUp.bottomAnchor, constant: 16),
            typeLabel.leadingAnchor.constraint(equalTo: cv.leadingAnchor, constant: 20),
            typePopUp.centerYAnchor.constraint(equalTo: typeLabel.centerYAnchor),
            typePopUp.leadingAnchor.constraint(equalTo: typeLabel.trailingAnchor, constant: spacing),
            typePopUp.trailingAnchor.constraint(equalTo: cv.trailingAnchor, constant: -20),
            
            // Content Row
            contentLabel.topAnchor.constraint(equalTo: typePopUp.bottomAnchor, constant: 24),
            contentLabel.leadingAnchor.constraint(equalTo: cv.leadingAnchor, constant: 20),
            
            infoLabel.topAnchor.constraint(equalTo: contentLabel.bottomAnchor, constant: 4),
            infoLabel.leadingAnchor.constraint(equalTo: contentViewScroll.leadingAnchor),
            infoLabel.trailingAnchor.constraint(equalTo: contentViewScroll.trailingAnchor),

            riskLabel.topAnchor.constraint(equalTo: infoLabel.bottomAnchor, constant: 4),
            riskLabel.leadingAnchor.constraint(equalTo: contentViewScroll.leadingAnchor),
            riskLabel.trailingAnchor.constraint(equalTo: contentViewScroll.trailingAnchor),

            statusLabel.topAnchor.constraint(equalTo: riskLabel.bottomAnchor, constant: 4),
            statusLabel.leadingAnchor.constraint(equalTo: contentViewScroll.leadingAnchor),
            statusLabel.trailingAnchor.constraint(equalTo: contentViewScroll.trailingAnchor),
            
            contentViewScroll.topAnchor.constraint(equalTo: statusLabel.bottomAnchor, constant: 8),
            contentViewScroll.leadingAnchor.constraint(equalTo: contentLabel.trailingAnchor, constant: spacing),
            contentViewScroll.trailingAnchor.constraint(equalTo: cv.trailingAnchor, constant: -20),
            
            shortcutField.topAnchor.constraint(equalTo: contentViewScroll.topAnchor),
            shortcutField.leadingAnchor.constraint(equalTo: contentViewScroll.leadingAnchor),
            shortcutField.trailingAnchor.constraint(equalTo: contentViewScroll.trailingAnchor),
            shortcutField.bottomAnchor.constraint(equalTo: contentViewScroll.bottomAnchor),
            
            // Buttons Row
            saveButton.topAnchor.constraint(equalTo: contentViewScroll.bottomAnchor, constant: 20),
            saveButton.trailingAnchor.constraint(equalTo: cv.trailingAnchor, constant: -20),
            saveButton.bottomAnchor.constraint(equalTo: cv.bottomAnchor, constant: -20),
            saveButton.widthAnchor.constraint(greaterThanOrEqualToConstant: 80),
            
            cancelBtn.centerYAnchor.constraint(equalTo: saveButton.centerYAnchor),
            cancelBtn.trailingAnchor.constraint(equalTo: saveButton.leadingAnchor, constant: -10),
            cancelBtn.widthAnchor.constraint(equalTo: saveButton.widthAnchor)
        ])
        
        if let deleteBtn = deleteButton {
            NSLayoutConstraint.activate([
                deleteBtn.centerYAnchor.constraint(equalTo: saveButton.centerYAnchor),
                deleteBtn.leadingAnchor.constraint(equalTo: cv.leadingAnchor, constant: 20),
                deleteBtn.widthAnchor.constraint(greaterThanOrEqualToConstant: 80)
            ])
        }
        
        refreshTypePresentation() // Init labels
    }
    
    private func populate(with plugin: Plugin?) {
        guard let p = plugin else { return }
        typePopUp.isEnabled = true
        nameField.stringValue = p.config.name
        enNameField.stringValue = p.config.localizedNames?["en"] ?? ""
        descField.stringValue = p.config.description ?? ""
        enDescField.stringValue = p.config.localizedDescriptions?["en"] ?? ""
        identifierField.stringValue = p.id
        let iconName = p.iconName
        let customIconPath = p.directoryURL.appendingPathComponent("icon.png")
        if editingSource?.hasCustomIcon == true {
            selectCustomIcon(at: customIconPath)
        } else {
            if iconPopUp.itemTitles.contains(iconName) {
                iconPopUp.selectItem(withTitle: iconName)
            } else {
                let item = NSMenuItem(title: iconName, action: nil, keyEquivalent: "")
                if let img = NSImage(systemSymbolName: iconName, accessibilityDescription: nil) {
                    item.image = img.withSymbolConfiguration(.init(pointSize: 14, weight: .regular))
                }
                iconPopUp.menu?.insertItem(item, at: 0)
                iconPopUp.selectItem(at: 0)
            }
        }
        
        switch p.config.action.type {
        case .url:
            typePopUp.selectItem(at: 0)
            contentTextView.string = p.config.action.url ?? ""
        case .shellScript, .applescript:
            typePopUp.selectItem(at: p.config.action.type == .shellScript ? 1 : 2)
            contentTextView.string = editingSource?.script ?? ""
        case .keyCombo:
            typePopUp.selectItem(at: 3)
            let key = p.config.action.key ?? ""
            let mods = p.config.action.modifiers?.joined(separator: "+") ?? ""
            shortcutField.stringValue = mods.isEmpty ? key : "\(mods)+\(key)"
        case .copy:
            typePopUp.selectItem(at: 4)
            contentTextView.string = ""
        case .paste:
            typePopUp.selectItem(at: 5)
            contentTextView.string = ""
        case .revealPath:
            typePopUp.selectItem(at: 6)
            contentTextView.string = ""
        case .nativeCommand, .legacyTelegramSearch:
            if typePopUp.numberOfItems == 7 {
                typePopUp.addItem(withTitle: "Internal Command: Telegram Search".localized)
            }
            typePopUp.selectItem(at: 7)
            typePopUp.isEnabled = false
            contentTextView.string = ""
        }
        refreshTypePresentation()
        updateSaveAvailability()
    }

    nonisolated static func editableScriptContent(
        for action: PluginActionConfig,
        pluginDirectoryURL: URL,
        maximumFileBytes: Int = maximumEditableScriptBytes
    ) -> String? {
        if let scriptValue = action.script,
           let content = PluginManager.resolvedPluginScriptContent(
               scriptValue,
               pluginDirectoryURL: pluginDirectoryURL,
               maximumFileBytes: maximumFileBytes
           ) {
            return content
        }
        guard let inline = action.inline,
              inline.utf8.count <= maximumFileBytes else {
            return nil
        }
        return inline
    }
    
    @objc private func typeChanged() {
        recordUserEdit()
        refreshTypePresentation()
    }

    func refreshTypePresentation() {
        let index = typePopUp.indexOfSelectedItem
        contentViewScroll.isHidden = false
        shortcutField.isHidden = true
        riskLabel.isHidden = true
        riskLabel.stringValue = ""
        riskLabelHeightConstraint?.constant = 0
        statusLabel.isHidden = true
        statusLabel.stringValue = ""
        statusLabelHeightConstraint?.constant = 0

        let scriptRiskMessage = editingPlugin?.requiresExecutionTrust == true
            ? "Scripts can run commands on your Mac. Only keep this plugin if you trust its source. Saving changes will require trust again on next run.".localized
            : "Scripts can run commands on your Mac. Only create or install them if you trust their source.".localized
        let scriptStatus = editingTrustStatusText()
        let keyComboRiskMessage = editingPlugin?.requiresExecutionTrust == true
            ? "Key combos can control the current app. Only keep this plugin if you trust its source. Saving changes will require trust again on next run.".localized
            : "Key combos can control the current app. Only create or install them if you trust their source.".localized
        
        switch index {
        case 0: // URL
            infoLabel.stringValue = "Enter a complete URL\nUse {text} as a placeholder for selected text".localized
            contentViewMinHeightConstraint?.constant = 220
            contentTextView.isEditable = true
        case 1: // Shell
            infoLabel.stringValue = "Write Shell script\nSelected text is available via $ACTIONHALO_TEXT".localized
            riskLabel.stringValue = scriptRiskMessage
            riskLabel.isHidden = false
            riskLabelHeightConstraint?.constant = 34
            if let scriptStatus {
                statusLabel.stringValue = scriptStatus
                statusLabel.isHidden = false
                statusLabelHeightConstraint?.constant = 28
            }
            contentViewMinHeightConstraint?.constant = 250
            contentTextView.isEditable = true
        case 2: // AppleScript
            infoLabel.stringValue = "Write AppleScript code snippet\nSelected text is available via system attribute \"ACTIONHALO_TEXT\"".localized
            riskLabel.stringValue = scriptRiskMessage
            riskLabel.isHidden = false
            riskLabelHeightConstraint?.constant = 34
            if let scriptStatus {
                statusLabel.stringValue = scriptStatus
                statusLabel.isHidden = false
                statusLabelHeightConstraint?.constant = 28
            }
            contentViewMinHeightConstraint?.constant = 250
            contentTextView.isEditable = true
        case 3: // Key combo
            infoLabel.stringValue = "Record key combo\n(Click the box on the right and press keyboard)".localized
            riskLabel.stringValue = keyComboRiskMessage
            riskLabel.isHidden = false
            riskLabelHeightConstraint?.constant = 34
            if let scriptStatus, editingPlugin?.requiresExecutionTrust == true {
                statusLabel.stringValue = scriptStatus
                statusLabel.isHidden = false
                statusLabelHeightConstraint?.constant = 28
            }
            contentViewMinHeightConstraint?.constant = 44
            contentViewScroll.isHidden = true
            shortcutField.isHidden = false
        case 4: // Copy
            infoLabel.stringValue = "Native Action: Copy\nWrites the original text directly to the clipboard\n(No content configuration needed)".localized
            contentViewMinHeightConstraint?.constant = 44
            contentTextView.isEditable = false
            contentViewScroll.isHidden = true
        case 5: // Paste
            infoLabel.stringValue = "Native Action: Paste\nTriggers the system Cmd+V paste operation\n(No content configuration needed)".localized
            contentViewMinHeightConstraint?.constant = 44
            contentTextView.isEditable = false
            contentViewScroll.isHidden = true
        case 6: // Reveal in Finder
            infoLabel.stringValue = "Native Action: Reveal in Finder\nOpens the selected file path in Finder\n(Supports /, ~, and file:// paths)".localized
            contentViewMinHeightConstraint?.constant = 44
            contentTextView.isEditable = false
            contentViewScroll.isHidden = true
        case 7: // Telegram Search
            infoLabel.stringValue = "Internal Command: Telegram Search\nOnly the bundled ActionHalo plugin can use this command".localized
            contentViewMinHeightConstraint?.constant = 44
            contentTextView.isEditable = false
            contentViewScroll.isHidden = true
        default:
            break
        }

        updateSaveAvailability()
    }
    
    @objc private func cancelClicked() {
        performClose(nil)
    }

    func windowShouldClose(_ sender: NSWindow) -> Bool {
        confirmClose {
            let alert = NSAlert()
            alert.alertStyle = .warning
            alert.messageText = "Unsaved Plugin Changes".localized
            alert.informativeText = "Discard your unsaved changes to this plugin?".localized
            alert.addButton(withTitle: "Cancel".localized)
            let discardButton = alert.addButton(withTitle: "Discard Changes".localized)
            discardButton.hasDestructiveAction = true
            return alert.runModal() == .alertSecondButtonReturn
        }
    }

    func confirmClose(discardChanges: () -> Bool) -> Bool {
        guard !isPersisting else { return false }
        guard hasUnsavedChanges else { return true }
        guard discardChanges() else { return false }
        discardUnsavedChanges()
        return true
    }

    func controlTextDidChange(_ obj: Notification) {
        recordUserEdit()
        updateSaveAvailability()
    }

    func textDidChange(_ notification: Notification) {
        recordUserEdit()
        updateSaveAvailability()
    }

    @objc private func iconChanged() {
        recordUserEdit()
    }

    private func recordUserEdit() {
        dirtyState.recordUserEdit()
        isDocumentEdited = dirtyState.hasUnsavedChanges
    }

    func discardUnsavedChanges() {
        dirtyState.discardAllChanges()
        isDocumentEdited = false
    }

    static func validationMessage(
        name: String,
        identifier id: String,
        typeIndex: Int,
        content: String,
        isEditingExistingPlugin: Bool,
        existingPluginIDs: [String],
        originalIdentifier: String? = nil
    ) -> String? {
        let name = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let id = id.trimmingCharacters(in: .whitespacesAndNewlines)
        let content = content.trimmingCharacters(in: .whitespacesAndNewlines)
        let originalIdentifier = originalIdentifier?.trimmingCharacters(in: .whitespacesAndNewlines)

        if name.isEmpty || id.isEmpty {
            return "Name and Identifier cannot be empty.".localized
        }

        if isEditingExistingPlugin {
            let effectiveOriginalIdentifier = originalIdentifier ?? id
            if PluginManager.isReservedCorePluginIdentifier(effectiveOriginalIdentifier) {
                return "Core plugins cannot be edited. Disable them instead if you do not want to use them.".localized
            }

            if let originalIdentifier, id != originalIdentifier {
                return "Identifier cannot be changed after the plugin is created.".localized
            }
        }

        if let identifierMessage = PluginManager.pluginIdentifierValidationMessage(
            id,
            allowReservedCoreIdentifier: isEditingExistingPlugin,
            allowLegacyBoundaryCharacters: isEditingExistingPlugin
        ) {
            return identifierMessage
        }

        let duplicatePluginExists = existingPluginIDs.contains { existingID in
            existingID == id && existingID != originalIdentifier
        }
        if duplicatePluginExists {
            return "A plugin with this identifier already exists".localized
        }

        switch typeIndex {
        case 0 where content.isEmpty:
            return "URL cannot be empty".localized
        case 0:
            guard PluginManager.isAllowedPluginURLTemplate(content) else {
                return "URL must use http, https, mailto, or dict.".localized
            }
            return nil
        case 1 where content.isEmpty:
            return "Script cannot be empty".localized
        case 2 where content.isEmpty:
            return "Code cannot be empty".localized
        case 3 where content.isEmpty:
            return "Key combo cannot be empty".localized
        default:
            return nil
        }
    }

    private func currentValidationMessage() -> String? {
        if editingPlugin?.action.isNativeCommand == true {
            return "Internal command plugins cannot be edited. Disable them instead if you do not want to use them.".localized
        }

        let name = nameField.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
        let id = identifierField.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
        let typeIndex = typePopUp.indexOfSelectedItem
        let content = typeIndex == 3
            ? shortcutField.rawComboString.trimmingCharacters(in: .whitespacesAndNewlines)
            : contentTextView.string.trimmingCharacters(in: .whitespacesAndNewlines)

        return Self.validationMessage(
            name: name,
            identifier: id,
            typeIndex: typeIndex,
            content: content,
            isEditingExistingPlugin: editingPlugin != nil,
            existingPluginIDs: PluginManager.shared.plugins.map(\.id),
            originalIdentifier: editingPlugin?.id
        )
    }

    private func updateSaveAvailability() {
        let validationMessage = currentValidationMessage()
        saveButton.isEnabled = !isPersisting && validationMessage == nil
        deleteButton?.isEnabled = !isPersisting
        saveButton.toolTip = validationMessage

        let baseStatus = {
            let index = typePopUp.indexOfSelectedItem
            guard let plugin = editingPlugin, plugin.requiresExecutionTrust else { return "" }
            guard index == 1 || index == 2 || (index == 3 && plugin.requiresExecutionTrust) else { return "" }
            return editingTrustStatusText() ?? ""
        }()

        let combinedStatus = [validationMessage, baseStatus]
            .compactMap { value -> String? in
                guard let value, !value.isEmpty else { return nil }
                return value
            }
            .joined(separator: "\n")

        statusLabel.stringValue = combinedStatus
        statusLabel.isHidden = combinedStatus.isEmpty
        statusLabelHeightConstraint?.constant = combinedStatus.isEmpty ? 0 : (combinedStatus.contains("\n") ? 32 : 16)
        statusLabel.textColor = validationMessage == nil ? .tertiaryLabelColor : .systemOrange
    }
    
    @objc private func saveClicked() {
        guard !isPersisting else { return }

        let name = nameField.stringValue.trimmingCharacters(in: .whitespaces)
        let enName = enNameField.stringValue.trimmingCharacters(in: .whitespaces)
        let desc = descField.stringValue.trimmingCharacters(in: .whitespaces)
        let enDesc = enDescField.stringValue.trimmingCharacters(in: .whitespaces)
        let id = identifierField.stringValue.trimmingCharacters(in: .whitespaces)
        let icon = iconPopUp.titleOfSelectedItem ?? "bolt.fill"
        
        let typeIndex = typePopUp.indexOfSelectedItem
        let content: String
        if typeIndex == 3 {
            content = shortcutField.rawComboString.trimmingCharacters(in: .whitespacesAndNewlines)
        } else {
            content = contentTextView.string.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        
        guard !name.isEmpty, !id.isEmpty else {
            let alert = NSAlert()
            alert.messageText = "Save Failed".localized
            alert.informativeText = "Name and Identifier cannot be empty.".localized
            alert.runModal()
            return
        }

        if let validationMessage = currentValidationMessage() {
            return showError(validationMessage)
        }
        
        let isCustomIcon = iconPopUp.selectedItem?.tag == Self.customIconItemTag
        let iconToSave = isCustomIcon ? (editingPlugin?.iconName ?? "bolt.fill") : (icon.isEmpty ? "bolt.fill" : icon)
        
        let existingConfigDict = Self.existingConfigDictionary(
            from: editingPlugin?.directoryURL
        )
        let scriptFileName = Self.scriptFileName(
            for: typeIndex,
            existingConfig: existingConfigDict,
            directoryURL: editingPlugin?.directoryURL
        )
        var actionUpdates: [String: Any] = [:]
        
        switch typeIndex {
        case 0: // URL
            if content.isEmpty { return showError("URL cannot be empty".localized) }
            actionUpdates["type"] = "url"
            actionUpdates["url"] = content
        case 1: // Shell script
            if content.isEmpty { return showError("Script cannot be empty".localized) }
            actionUpdates["type"] = "shell-script"
            actionUpdates["script"] = scriptFileName
        case 2: // AppleScript
            if content.isEmpty { return showError("Code cannot be empty".localized) }
            actionUpdates["type"] = "applescript"
            actionUpdates["script"] = scriptFileName
        case 3: // Key Combo
            if content.isEmpty { return showError("Key combo cannot be empty".localized) }
            actionUpdates = Self.keyComboActionUpdates(from: content)
        case 4: // Copy
            actionUpdates["type"] = "copy"
        case 5: // Paste
            actionUpdates["type"] = "paste"
        case 6: // Reveal in Finder
            actionUpdates["type"] = "reveal-path"
        case 7: // Telegram Search
            actionUpdates["type"] = "telegram-search"
        default:
            return showError("Unsupported plugin type for saving".localized)
        }
        let configDict = Self.mergedConfigDictionary(
            preserving: existingConfigDict,
            name: name,
            englishName: enName,
            description: desc,
            englishDescription: enDesc,
            identifier: id,
            icon: iconToSave,
            actionUpdates: actionUpdates
        )
        
        // Create Plugin Bundle
        let pluginsURL = PluginManager.shared.userPluginsURL
        let bundleURL: URL
        if let p = editingPlugin, PluginManager.isPluginDirectory(p.directoryURL, inside: pluginsURL) {
            bundleURL = p.directoryURL
        } else {
            bundleURL = pluginsURL.appendingPathComponent(PluginManager.visibleUserPluginFileName(for: id))
        }
        let editingPluginWasNil = (editingPlugin == nil)
        let templateURL = editingPlugin?.directoryURL
        let expectedSource = editingSource
        let customIconSourceURL = customIconURL
        let configData: Data
        do {
            // Serialize the heterogeneous editor model before crossing the
            // actor boundary. Worker queues receive only Sendable value types.
            configData = try JSONSerialization.data(
                withJSONObject: configDict,
                options: [.prettyPrinted, .sortedKeys]
            )
        } catch {
            showError(String(format: "Failed to write plugin: %@".localized, error.localizedDescription))
            return
        }

        let persistenceRevision = dirtyState.currentRevision
        let identifierWasEnabled = identifierField.isEnabled
        isPersisting = true
        identifierField.isEnabled = false
        updateSaveAvailability()

        let finishSave: @MainActor @Sendable (Plugin?, String?) -> Void = { [weak self] written, errorMessage in
            guard let self else { return }
            self.isPersisting = false
            if let written {
                self.editingPlugin = written
                self.editingSource = EditorSource(config: written.config, script: scriptFileName == nil ? nil : content,
                                                  hasCustomIcon: isCustomIcon)
                self.identifierField.isEnabled = false
                if editingPluginWasNil { self.title = "Edit Plugin".localized }
            }
            if let errorMessage {
                if written == nil { self.identifierField.isEnabled = identifierWasEnabled }
                self.updateSaveAvailability()
                self.showError(String(format: "Failed to write plugin: %@".localized, errorMessage))
            } else {
                PluginManager.shared.reloadPlugins()
                self.dirtyState.recordPersistenceSuccess(through: persistenceRevision)
                self.isDocumentEdited = self.dirtyState.hasUnsavedChanges

                if self.dirtyState.hasUnsavedChanges {
                    self.refreshEditingPluginTrustStatus()
                    self.updateSaveAvailability()
                } else {
                    self.close()
                }
            }
        }

        DispatchQueue.global(qos: .userInitiated).async {
            do {
                guard PluginManager.tryBeginPluginMutation() else {
                    throw PluginManager.PluginMutationError.busy
                }
                defer { PluginManager.endPluginMutation() }
                if let templateURL, let expectedSource {
                    try expectedSource.validate(at: templateURL)
                    if !PluginManager.sameFileURL(templateURL, bundleURL),
                       PluginManager.shared.userPluginURL(for: id) != nil ||
                       (UserDefaults.standard.stringArray(forKey: "deletedBuiltInPlugins") ?? []).contains(id) {
                        throw PluginPackageWriteError.sourceChanged
                    }
                } else if FileManager.default.fileExists(atPath: bundleURL.path) || PluginManager.shared.userPluginURL(for: id) != nil {
                    Task { @MainActor in
                        finishSave(nil, "A plugin with this identifier already exists".localized)
                    }
                    return
                }

                let written = try Self.writePluginPackageAtomically(
                    bundleURL: bundleURL,
                    templateURL: templateURL,
                    configData: configData,
                    scriptFileName: scriptFileName,
                    scriptContent: scriptFileName == nil ? nil : content,
                    customIconSourceURL: customIconSourceURL,
                    shouldKeepCustomIcon: isCustomIcon
                )

                let cleanupError = PluginManager.shared.removeDuplicateUserPlugins(for: id, keeping: bundleURL)
                let cleanupMessage = cleanupError.map {
                    PluginManager.PluginInstallFailure.duplicateCleanupFailed($0.localizedDescription)
                        .localizedMessage(sourcePath: bundleURL.path)
                }
                if cleanupError != nil { PluginManager.shared.reloadPlugins() }
                Task { @MainActor in
                    finishSave(written, cleanupMessage)
                }
            } catch {
                let message = error.localizedDescription
                Task { @MainActor in
                    finishSave(nil, message)
                }
            }
        }
    }

    nonisolated static func scriptFileName(
        for typeIndex: Int,
        existingConfig: [String: Any] = [:],
        directoryURL: URL? = nil
    ) -> String? {
        let actionType: PluginActionType
        let fileExtension: String
        switch typeIndex {
        case 1:
            actionType = .shellScript
            fileExtension = "sh"
        case 2:
            actionType = .applescript
            fileExtension = "applescript"
        default:
            return nil
        }

        if let directoryURL,
           let action = existingConfig["action"] as? [String: Any],
           action["type"] as? String == actionType.rawValue,
           let reference = action["script"] as? String,
           case .bundledFile = PluginManager.resolvedPluginScriptSource(
               reference,
               pluginDirectoryURL: directoryURL
           ) {
            return reference.trimmingCharacters(in: .whitespacesAndNewlines)
        }

        var name = "script.\(fileExtension)"
        var suffix = 2
        while let directoryURL,
              FileManager.default.fileExists(atPath: directoryURL.appendingPathComponent(name).path) {
            name = "script-\(suffix).\(fileExtension)"
            suffix += 1
        }
        return name
    }

    static func keyComboActionUpdates(from content: String) -> [String: Any] {
        let parts = content.components(separatedBy: "+")
        return [
            "type": "key-combo",
            "key": parts.last?.lowercased() ?? "",
            "modifiers": parts.dropLast().map { $0.capitalized }
        ]
    }

    static func existingConfigDictionary(from packageURL: URL?) -> [String: Any] {
        guard let packageURL else { return [:] }
        let configURL = packageURL.appendingPathComponent("Config.json")
        guard let values = try? configURL.resourceValues(
            forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey]
        ),
        values.isRegularFile == true,
        values.isSymbolicLink != true,
        let size = values.fileSize,
        size <= PluginLoader.maximumConfigBytes,
        let data = try? Data(contentsOf: configURL, options: .mappedIfSafe),
        let dictionary = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return [:]
        }
        return dictionary
    }

    static func mergedConfigDictionary(
        preserving existing: [String: Any],
        name: String,
        englishName: String,
        description: String,
        englishDescription: String,
        identifier: String,
        icon: String,
        actionUpdates: [String: Any]
    ) -> [String: Any] {
        var result = existing
        var action = result["action"] as? [String: Any] ?? [:]
        for knownActionKey in ["type", "url", "script", "inline", "key", "modifiers", "command"] {
            action.removeValue(forKey: knownActionKey)
        }
        for (key, value) in actionUpdates {
            action[key] = value
        }

        var localizedNames = result["localizedNames"] as? [String: String] ?? [:]
        if englishName.isEmpty {
            localizedNames.removeValue(forKey: "en")
        } else {
            localizedNames["en"] = englishName
        }

        var localizedDescriptions =
            result["localizedDescriptions"] as? [String: String] ?? [:]
        if englishDescription.isEmpty {
            localizedDescriptions.removeValue(forKey: "en")
        } else {
            localizedDescriptions["en"] = englishDescription
        }

        result["name"] = name
        result["identifier"] = identifier
        result["icon"] = icon
        result["action"] = action

        if description.isEmpty {
            result.removeValue(forKey: "description")
        } else {
            result["description"] = description
        }
        if localizedNames.isEmpty {
            result.removeValue(forKey: "localizedNames")
        } else {
            result["localizedNames"] = localizedNames
        }
        if localizedDescriptions.isEmpty {
            result.removeValue(forKey: "localizedDescriptions")
        } else {
            result["localizedDescriptions"] = localizedDescriptions
        }

        return result
    }

    @discardableResult nonisolated static func writePluginPackageAtomically(
        bundleURL: URL,
        templateURL: URL?,
        configData: Data,
        scriptFileName: String?,
        scriptContent: String?,
        customIconSourceURL: URL?,
        shouldKeepCustomIcon: Bool,
        fileManager: FileManager = .default
    ) throws -> Plugin {
        guard PluginManager.tryBeginPluginMutation() else {
            throw PluginManager.PluginMutationError.busy
        }
        defer { PluginManager.endPluginMutation() }
        let parentURL = bundleURL.deletingLastPathComponent()
        try fileManager.createDirectory(at: parentURL, withIntermediateDirectories: true)
        guard PluginManager.isPluginDirectory(bundleURL, inside: parentURL) else {
            throw PluginPackageWriteError.unsafeDestination
        }
        if fileManager.fileExists(atPath: bundleURL.path) {
            guard let destinationValues = try? bundleURL.resourceValues(
                forKeys: [.isDirectoryKey, .isSymbolicLinkKey]
            ),
            destinationValues.isDirectory == true,
            destinationValues.isSymbolicLink != true else {
                throw PluginPackageWriteError.unsafeDestination
            }
        }
        if let templateURL, fileManager.fileExists(atPath: templateURL.path),
           !PluginManager.isInstallPackageWithinLimits(templateURL, fileManager: fileManager) {
            throw PluginPackageWriteError.unsafeTemplate
        }
        guard configData.count <= PluginLoader.maximumConfigBytes,
              let expectedConfig = try? JSONDecoder().decode(
                PluginConfig.self,
                from: configData
              ) else {
            throw PluginPackageWriteError.invalidConfiguration
        }

        PluginManager.recoverInterruptedPluginOperations(
            in: parentURL,
            fileManager: fileManager
        )

        let stagingURL = PluginManager.pendingPluginPackageURL(
            in: parentURL,
            prefix: "save"
        )
        let backupURL = PluginManager.pendingPluginPackageURL(
            in: parentURL,
            prefix: "backup"
        )
        var shouldRemoveBackup = false

        defer {
            PluginManager.removeDisposablePluginDirectory(stagingURL, fileManager: fileManager)
            if shouldRemoveBackup {
                PluginManager.removeDisposablePluginDirectory(backupURL, fileManager: fileManager)
            }
        }

        if let templateURL {
            guard fileManager.fileExists(atPath: templateURL.path) else { throw PluginPackageWriteError.sourceChanged }
            try fileManager.copyItem(at: templateURL, to: stagingURL)
        } else {
            try fileManager.createDirectory(at: stagingURL, withIntermediateDirectories: true)
        }

        if let scriptFileName, let scriptContent {
            let scriptURL = stagingURL.appendingPathComponent(scriptFileName)
            guard PluginManager.isPluginDirectory(scriptURL, inside: stagingURL),
                  expectedConfig.action.script == scriptFileName,
                  !PluginManager.sameFileURL(scriptURL, stagingURL.appendingPathComponent("Config.json")) else {
                throw PluginPackageWriteError.invalidConfiguration
            }
            if fileManager.fileExists(atPath: scriptURL.path) {
                guard let originalData = try? Data(contentsOf: stagingURL.appendingPathComponent("Config.json")),
                      let originalConfig = try? JSONDecoder().decode(PluginConfig.self, from: originalData),
                      originalConfig.action.type == expectedConfig.action.type,
                      let originalReference = originalConfig.action.script,
                      case .bundledFile(let originalScriptURL) = PluginManager.resolvedPluginScriptSource(
                          originalReference,
                          pluginDirectoryURL: stagingURL
                      ),
                      PluginManager.sameFileURL(scriptURL, originalScriptURL) else {
                    throw PluginPackageWriteError.invalidConfiguration
                }
            }
            try withWritableStagingDirectory(scriptURL.deletingLastPathComponent(), fileManager: fileManager) {
                try scriptContent.write(to: scriptURL, atomically: true, encoding: .utf8)
            }
        }

        try withWritableStagingDirectory(stagingURL, fileManager: fileManager) {
            try configData.write(to: stagingURL.appendingPathComponent("Config.json"), options: .atomic)

            let iconDestURL = stagingURL.appendingPathComponent("icon.png")
            if shouldKeepCustomIcon {
                if let customIconSourceURL {
                    if fileManager.fileExists(atPath: iconDestURL.path) {
                        try fileManager.removeItem(at: iconDestURL)
                    }
                    try fileManager.copyItem(at: customIconSourceURL, to: iconDestURL)
                }
            } else if fileManager.fileExists(atPath: iconDestURL.path) {
                try fileManager.removeItem(at: iconDestURL)
            }
        }

        guard PluginManager.isInstallPackageWithinLimits(
            stagingURL,
            fileManager: fileManager
        ),
        let stagedPlugin = PluginLoader.load(from: stagingURL),
        stagedPlugin.config == expectedConfig else {
            throw PluginPackageWriteError.invalidConfiguration
        }

        do {
            let replacingSource = templateURL.map { PluginManager.sameFileURL($0, bundleURL) } ?? false
            guard fileManager.fileExists(atPath: bundleURL.path) == replacingSource else {
                throw PluginPackageWriteError.sourceChanged
            }
            if replacingSource {
                try PluginManager.movePluginPackagePreservingPermissions(at: bundleURL, to: backupURL, fileManager: fileManager)
            }
            try PluginManager.movePluginPackagePreservingPermissions(at: stagingURL, to: bundleURL, fileManager: fileManager)
            shouldRemoveBackup = true
        } catch {
            shouldRemoveBackup = PluginManager.restoreBackedUpPackageIfNeeded(
                backupURL: backupURL,
                destinationURL: bundleURL,
                didMoveDestinationToBackup: fileManager.fileExists(atPath: backupURL.path),
                fileManager: fileManager,
                logPrefix: "Plugin save"
            )
            throw error
        }
        return Plugin(config: stagedPlugin.config, action: stagedPlugin.action, directoryURL: bundleURL)
    }

    nonisolated private static func withWritableStagingDirectory(
        _ directoryURL: URL,
        fileManager: FileManager,
        write: () throws -> Void
    ) throws {
        let attributes = try fileManager.attributesOfItem(atPath: directoryURL.path)
        guard let permissions = attributes[.posixPermissions] as? Int,
              permissions & 0o200 == 0 else {
            try write()
            return
        }
        try fileManager.setAttributes([.posixPermissions: permissions | 0o200], ofItemAtPath: directoryURL.path)
        do {
            try write()
        } catch {
            try? fileManager.setAttributes([.posixPermissions: permissions], ofItemAtPath: directoryURL.path)
            throw error
        }
        try fileManager.setAttributes([.posixPermissions: permissions], ofItemAtPath: directoryURL.path)
    }
    
    @objc private func deleteClicked() {
        guard !isPersisting, let p = editingPlugin else { return }
        
        // If it's a core default plugin, it can never be deleted
        if PluginManager.coreDefaultPluginIDs.contains(p.id) {
            let alert = NSAlert()
            alert.messageText = "Core Plugin Cannot Be Deleted".localized
            alert.informativeText = "This is a core system plugin and cannot be completely deleted. If you don't want to use it, please click the circle on the left to disable it.".localized
            alert.alertStyle = .informational
            alert.runModal()
            return
        }
        
        let prompt = PluginDeletionPrompt(plugin: p)
        let alert = NSAlert()
        alert.messageText = prompt.title
        alert.informativeText = prompt.message
        alert.addButton(withTitle: prompt.confirmationTitle)
        alert.addButton(withTitle: "Cancel".localized)
        
        if alert.runModal() == .alertFirstButtonReturn {
            deletePluginAfterConfirmation(p, prompt: prompt)
        }
    }

    func deletePluginAfterConfirmation(_ plugin: Plugin, prompt: PluginDeletionPrompt? = nil) {
        guard !isPersisting else { return }
        let expectedSource = editingSource
        let expectingUserOverride = (prompt ?? PluginDeletionPrompt(plugin: plugin)) != .hideBuiltIn
        isPersisting = true
        updateSaveAvailability()

        let finishDelete: @MainActor @Sendable (String?) -> Void = { [weak self] errorMessage in
            guard let self else { return }
            self.isPersisting = false
            if let errorMessage {
                self.updateSaveAvailability()
                self.showError(String(format: "Delete Failed: %@".localized, errorMessage))
            } else {
                self.discardUnsavedChanges()
                self.close()
            }
        }
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                guard PluginManager.tryBeginPluginMutation() else { throw PluginManager.PluginMutationError.busy }
                defer { PluginManager.endPluginMutation() }
                try expectedSource?.validate(at: plugin.directoryURL)
                try PluginManager.shared.deletePlugin(plugin, expectingUserOverride: expectingUserOverride)
                Task { @MainActor in
                    finishDelete(nil)
                }
            } catch {
                let message = error.localizedDescription
                Task { @MainActor in
                    finishDelete(message)
                }
            }
        }
    }
    
    @objc private func chooseCustomIcon() {
        let panel = NSOpenPanel()
        panel.canChooseFiles = true
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = false
        panel.allowedContentTypes = [.image]
        panel.prompt = "Choose Icon".localized
        
        if panel.runModal() == .OK, let url = panel.url {
            selectCustomIcon(at: url)
            recordUserEdit()
        }
    }

    func selectCustomIcon(at url: URL) {
        customIconURL = url
        if let existing = iconPopUp.itemArray.first(where: { $0.tag == Self.customIconItemTag }) {
            iconPopUp.menu?.removeItem(existing)
        }

        let item = NSMenuItem(title: "Custom Image".localized, action: nil, keyEquivalent: "")
        item.tag = Self.customIconItemTag
        if let image = NSImage(contentsOf: url) {
            image.size = NSSize(width: 14, height: 14)
            item.image = image
        }
        iconPopUp.menu?.insertItem(item, at: 0)
        iconPopUp.selectItem(at: 0)
    }

    private func showError(_ msg: String) {
        let alert = NSAlert()
        alert.messageText = "Error".localized
        alert.informativeText = msg
        alert.alertStyle = .critical
        alert.runModal()
    }
}
