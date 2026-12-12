<div align="center">

# ActionHalo 🔥

**A radial menu for selected text on macOS and Android. Click an action, or press, drag and release to execute.**

[**English**](./README.md) • [简体中文](./README_zh.md)

[![macOS 12.0+](https://img.shields.io/badge/macOS-12.0+-000000?style=for-the-badge&logo=apple&logoColor=white)](https://apple.com/macos)
[![Android 8.0+](https://img.shields.io/badge/Android-8.0+-3DDC84?style=for-the-badge&logo=android&logoColor=white)](./android/README.md)
[![Swift 5.9](https://img.shields.io/badge/Swift-5.9-F05138?style=for-the-badge&logo=swift&logoColor=white)](https://developer.apple.com/swift)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg?style=for-the-badge)](https://opensource.org/licenses/MIT)

<img src="./Assets/demo.gif" width="600" alt="ActionHalo Demo 1" style="border-radius: 12px; box-shadow: 0 8px 24px rgba(0,0,0,0.15); margin: 24px 0 12px;"/>

<img src="./Assets/demo2.gif" width="600" alt="ActionHalo Demo 2" style="border-radius: 12px; box-shadow: 0 8px 24px rgba(0,0,0,0.15); margin: 12px 0 24px;"/>

> macOS demos above. ActionHalo draws inspiration from GTA V and PopClip. The macOS edition uses Core Animation and Swift Concurrency; the Android edition uses Kotlin and native Android Views.

</div>

---

## Downloads

| Platform | Requirements | Download |
| --- | --- | --- |
| macOS | macOS 12+, Apple silicon or Intel | [ActionHalo.dmg](https://github.com/Wooden-Robot/ActionHalo/releases/latest/download/ActionHalo.dmg) |
| Android | Android 8.0+ / API 26+, one universal APK | [Android releases](https://github.com/Wooden-Robot/ActionHalo/releases?q=android-v), choose `ActionHalo-X.Y.Z-release.apk` |

The two editions use independent versions: macOS releases use `vX.Y.Z`, and Android releases use `android-vX.Y.Z`. Android release APKs use a dedicated signing key that is retained for future updates. For local builds, see the [Android build and signing guide](./android/README.md#构建与安装).

## Android

- Open the wheel from the system text-selection menu, by sharing text to ActionHalo, or through the **Copied text halo** Quick Settings tile after copying.
- Tap an action or press, slide and release. Choose the standard or GTA appearance, size, background dimming, and 6, 8, 12 or 16 actions per page.
- Copy, search, translate on the web, open links, share or edit text. Add custom HTTP(S) search actions using `{text}` URL templates.
- Configure actions and trigger behavior per app, pause automatic display, and export or import your settings.
- Optional accessibility features can open the wheel automatically for supported selections or Copy menus. Availability depends on what the source app and Android system expose.

### Install and use

1. Download the `release.apk` from an Android release and open it on your phone. If prompted, allow that browser or file manager to install apps.
2. Open ActionHalo and try the text playground on Home. In another supported app, select text and choose **ActionHalo** from the selection menu, sometimes under **More**, or share the text to ActionHalo.
3. To use automatic display, enable the desired option under **Triggers** and grant ActionHalo Accessibility access when prompted. Manual selection, share and Quick Settings entries work without this access.

**Switching from a debug APK:** export your configuration before uninstalling the debug app, then install the release APK and import the backup. The signatures differ, so Android cannot install the first release APK over the debug build. Later release updates must keep the same signing key.

See the [Android guide](./android/README.md) for permissions, updates, compatibility and build instructions. Desktop script plugins and `.actionhaloext` imports are specific to macOS.

---

## ✨ macOS Features

🚀 **Esports-level Response Speed**
Bottom-layer hit testing based on `mouseDown` / `mouseDragged` / `mouseUp`. Bid farewell to missed clicks. In both workflows, the wheel is triggered only after you finish the text selection and release the mouse button. From there, ActionHalo supports two distinct execution styles:

- **Release, then click to execute**: select text, release to open the wheel, then click the action you want.
- **Release, press, drag, then release to execute**: select text, release to open the wheel, immediately press again, drag across to the target slice, then release to fire that action.

The hover state tracks your cursor with near-zero latency, so the second mode feels closer to a GTA V weapon wheel than a traditional context menu.

💫 **Native Blur & 60FPS Animations**
Uses `NSVisualEffectView` and `CAShapeLayer` buffer pool. Page flipping, hovering, and clicking animations are buttery smooth with no frame drops.

🎛️ **Highly Customizable UI**
Adjust the radial menu's **Ring Opacity** and **Max Items limit** (6, 8, 12, or 16 items per page) directly from the Menu Bar. You can also toggle **GTA Mode** for a heavier weapon-wheel style presentation with a darker HUD-like look.

🔌 **Hot-pluggable Plugin System**
Supports custom `.actionhaloext` plugin packages. Features double-click installation, background thread asynchronous loading, and a package management mechanism supporting deletion and disabling.

🧠 **Smart Trigger Context**
Rewritten Accessibility recognition logic at the foundation. Text-selection actions stay focused on the selected content itself, while input-related actions still respect whether the current focus is actually editable.

✂️ **Cleaner Quick Actions**
When ActionHalo detects that you clicked into an editable field and there is no active text selection, it can show a lightweight `Paste / Clear` capsule near the cursor for quick paste access or for clearing the current clipboard contents. When the clipboard is empty, this shortcut does not appear. The built-in `Paste` action can also appear in the radial menu for editable selections.

🚫 **Customizable App Blacklist**
Built-in automatic blacklist management UI. Supports dragging and dropping apps, or browsing via the `+` button to precisely block specific software.

---

## 🚀 macOS Getting Started

### System Requirements

- **macOS 12 Monterey or later**. macOS 11 Big Sur and earlier are not supported.
- Both Apple silicon and Intel Macs are supported by the universal build.

### Installation

1. Download the latest `.dmg` from the [Releases](https://github.com/Wooden-Robot/ActionHalo/releases) page.
2. Open the downloaded file and drag the **ActionHalo** app into your `Applications` folder.
3. Launch ActionHalo. Community builds are ad-hoc signed rather than Apple-notarized, so on first launch macOS may block them. Open **System Settings → Privacy & Security** and choose **Open Anyway** for ActionHalo.
4. Open **System Settings → Privacy & Security → Accessibility** and grant permissions to ActionHalo (required for text selection detection).

### Updates

**Upgrading from 0.3.44 or earlier:** download and install the latest [ActionHalo DMG](https://github.com/Wooden-Robot/ActionHalo/releases/latest/download/ActionHalo.dmg) manually once. Version 0.3.45 switches the update feed to `appcast.xml`; after this release is published, the old `actionhalo-appcast.xml` address is no longer provided. Automatic updates continue after the manual installation.

Use **Check for Updates...** from the menu bar. Choose **Install Update** when a signed update is offered; after the download is verified and ready, Sparkle asks for the standard **Install and Relaunch** confirmation, installs the app atomically, then relaunches the updated version. Automatic checks can still be enabled or disabled from the menu. If a plugin editor has unsaved changes, ActionHalo blocks the quit until you save them or explicitly discard them. Running scripts, Telegram searches and plugin changes also temporarily block quitting or restarting; wait for them to finish, then retry.

ActionHalo community builds do not use a Developer ID. Update authenticity comes from ActionHalo's own Ed25519 public key embedded in the app, which verifies both the dedicated `appcast.xml` feed and the downloaded archive before installation. Because ad-hoc signatures do not provide a stable Apple identity, macOS may ask you to grant Accessibility or Automation access again after an update.

### Moving from OpenFire

- OpenFire cannot automatically update to ActionHalo. New releases no longer include its migration-notice feed; download and install ActionHalo manually using the link below.
- Download the latest [ActionHalo DMG](https://github.com/Wooden-Robot/ActionHalo/releases/latest/download/ActionHalo.dmg), drag `ActionHalo.app` into `Applications`, then launch it. ActionHalo is a separate application with bundle identifier `com.actionhalo.app`, so grant Accessibility again when prompted.
- On first launch, ActionHalo imports and converts compatible settings and plugins once. Existing ActionHalo data wins conflicts, and plugin trust is deliberately not inherited, so review and trust migrated scripts again before enabling them.
- After the migration succeeds, cleanup is offered only when a verified `/Applications/OpenFire.app` or `~/Applications/OpenFire.app` exists. With approval, ActionHalo moves that app to the Trash, removes its matching official login item if present, and resets the old Accessibility record; old settings and plugin data remain available as a backup.

### How Triggering Works

ActionHalo has **two ways to open the wheel**, and they are easy to confuse if described as one flow:

1. **Mouse selection trigger**: select text normally, then release the mouse button. The wheel appears only after the selection is complete and the button is up.
2. **Optional manual hotkey trigger**: if you set an `Open Menu Hotkey` in the menu bar, ActionHalo can open the wheel for the current selection without waiting for the mouse-release flow.

Once the wheel is already visible, there are **two mouse interactions to execute an action**:

1. **Release, then click**: press and release on the same visible slice. Clicking the center or the empty space outside the ring does not run an action.
2. **Release, press, drag, then release**: let the wheel pop up, press down again right away, drag into the target slice, then release to fire it.

While dragging, check the action name in the center before releasing. To cancel, move back to the center and release. Right-clicking, middle-clicking or Control-clicking also closes the wheel. Resting two fingers on the trackpad keeps the wheel open until you start scrolling.

When opened with the manual hotkey, the wheel supports **arrow keys or Tab / Shift+Tab** to move between available actions and page controls, **Enter or Space** to execute, and **Esc** to close. If you change the selection with the keyboard while holding the mouse button, releasing the button won't run the previous action. The wheel exposes action names, availability, and press actions to VoiceOver. Mouse-triggered wheels keep their existing focus behavior.

If you need to debug why the wheel did or did not appear, see the dedicated [Diagnostics Guide](./DIAGNOSTICS.md).

### Trigger Logic Summary

ActionHalo does not simply fire on every mouse drag. The current trigger pipeline is intentionally conservative:

1. A gesture must first look like an actual text-selection drag. Very short movements are treated as normal clicks instead of selection triggers.
2. ActionHalo suppresses obvious non-text scenarios before trying to acquire text:
   - system drag-and-drop gestures that put a file, link, or selected text on the drag pasteboard
   - frontmost file-management or self contexts such as Finder, Dock, Desktop, and ActionHalo itself
   - known screenshot tools
   - window drags, detected by checking whether the frontmost window frame actually moved during the gesture
3. If the gesture survives those filters, ActionHalo tries native Accessibility selection first.
4. If Accessibility does not yield usable selected text quickly enough, ActionHalo falls back to a guarded `Cmd+C` path and waits briefly for a fresh clipboard update.
5. The wheel appears only after ActionHalo has real non-empty selected text from one of those paths.

In practice, this means:

- normal text selection in native editors should usually trigger through Accessibility
- browser and WebView selections may trigger through either Accessibility or the `Cmd+C` fallback, depending on what the host app exposes
- Telegram is allowed to rely more heavily on the `Cmd+C` fallback because its AX hit/focus state is often unreliable at mouse-up time
- dragging files or dragging windows should not trigger the wheel
- editable text inside otherwise blocked contexts, such as Finder rename fields, can still trigger normally

### What `Cmd+C` Fallback Actually Means

`Cmd+C` fallback is ActionHalo's backup acquisition path for apps that do not expose selected text reliably through the Accessibility API.

Instead of guessing the selected text, ActionHalo does the following:

1. Save the current pasteboard snapshot.
2. Wait very briefly so physical modifier keys from the user's gesture do not interfere with the synthetic copy event.
3. Post a synthetic `Cmd+C`.
4. Poll the system pasteboard for a short window and wait for a fresh non-empty text value to appear.
5. If a fresh copied value really arrived, use that text as the selection and restore the previous pasteboard snapshot.

This path exists mainly for apps such as:

- Telegram
- Electron-based apps
- browser or WebView hosts whose Accessibility selection state is incomplete or delayed

It is intentionally guarded and is **not** a blind "always copy on every drag" behavior. ActionHalo still checks context before allowing the fallback result to trigger the wheel. It also restores the previous clipboard only when the synthetic copy actually produced a fresh copied value, which helps avoid unnecessary clipboard churn.

So in short:

- `Accessibility API` is the preferred path
- `Cmd+C` fallback is the compatibility path
- both still require ActionHalo to conclude that the gesture looked like text selection rather than a file drag, window drag, or other non-text interaction

### Menu Bar Controls

ActionHalo lives in the macOS menu bar and exposes the main controls there:

- **Ring Opacity**: `0% (Opaque)` to `100% (Transparent)`
- **GTA Mode**: swaps the wheel into a heavier GTA V-style HUD presentation
- **Max Items in Menu**: `6 / 8 / 12 / 16`
- **Open Menu Hotkey**: manually open the wheel for the current selection. Default: `Shift + Option + D`
- **Auto Trigger Toggle Hotkey**: turn automatic text-selection triggering on or off. The Open Menu Hotkey remains available when automatic triggering is off. Default: `Shift + Option + X`
- **Plugin Management** and **App Blacklist**

Note: when **GTA Mode** is enabled, the wheel is intentionally rendered fully opaque and the opacity menu is disabled.

---

## 🧩 The Plugin Ecosystem

ActionHalo's true power lies in its plugin system. Plugins exist as `.actionhaloext` packages containing a simple `Config.json`.

### Pre-installed Plugins
| 🔌 Plugin | 📝 Description |
| :--- | :--- |
| **Copy / Cut / Delete** | Core editing actions for the selected text itself. |
| **Search / Translate / Dict** | Everyday text actions for web search, translation, and the macOS Dictionary app. |
| **Open Link / Reveal in Finder** | Context-aware built-ins for URLs and file paths. They stay visible and become executable only when the current selection matches. |

These core defaults are part of ActionHalo itself. They can be enabled, disabled, and reordered, but they cannot be edited or deleted; disable any core action you do not want to use. Bundled community plugins and plugins you create or install can be edited from Plugin Management.
Enabled plugins keep their slot in the wheel. If the current selection does not match a plugin's context, the action stays visible but disabled instead of disappearing before pagination.
The built-in `Paste` action can appear in the text-selection wheel when the current focus is editable, and it is also reused by the empty-input `Paste / Clear` popup.

### Community Plugins
Built into the package, they can be enabled, edited, or removed at any time via the "Plugin Management" interface:
- 🔍 [Baidu Search](./Plugins/BaiduSearch.actionhaloext/Config.json) / [Google Search](./Plugins/GoogleSearch.actionhaloext/Config.json): search the selected text on the web.
- 🧑‍💻 [GitHub Search](./Plugins/GitHubSearch.actionhaloext/Config.json): search the selected text on GitHub.
- 📚 [NeoDB Book Search](./Plugins/NeoDBBook.actionhaloext/Config.json) / [Douban Book Search](./Plugins/DoubanBook.actionhaloext/Config.json): look up books directly from the current selection.
- 🎬 [Douban Movie Search](./Plugins/DoubanMovie.actionhaloext/Config.json): search selected movie titles on Douban.
- ✈️ [Search in Telegram](./Plugins/Search%20Telegram.actionhaloext/Config.json): send the selected text into Telegram search.
- 📂 [Reveal in Finder](./Plugins/RevealPath.actionhaloext/Config.json): when the selection is a file path, open its location in Finder.
- 🖥️ [Run Shell](./Plugins/Run%20Shell.actionhaloext/Config.json): a default-disabled script plugin that runs a bundled shell script with the selected text.
- 💻 [Run in iTerm2](./Plugins/Run%20in%20iTerm2.actionhaloext/Config.json): a default-disabled plugin that sends the selected text to iTerm2 as a shell command.

---

## 🛠️ Build Your Own Plugin

ActionHalo comes with a fully-featured **Visual Plugin Editor** built right into the app. You no longer need to write JSON configurations manually!

1. Click the 🔥 ActionHalo icon in the macOS Menu Bar.
2. Select **Plugin Management...**
3. Click the `+` button at the bottom to open the Plugin Editor.
4. Fill in the details and choose an action type.

### Supported Action Types (Action `type`)
- 🌐 `url`: Open the system browser to visit `{text}`
- 🐚 `shell-script`: Run a bundled shell script with the selected text injected via environment variables
- 🍎 `applescript`: Run a bundled AppleScript with the selected text passed in by ActionHalo
- ⌨️ `key-combo`: Record system combo shortcuts directly from the UI
- 📋 `copy`: Copy to clipboard
- 📝 `paste`: Paste into the current input area
- 📂 `reveal-path`: Open the selected file path in Finder

`native-command` is reserved for plugins bundled with ActionHalo and is not part of the public extension interface; external packages using it are rejected during loading. Product-specific features such as Telegram search are registered as command identifiers instead of expanding the public Action `type` list.

#### Safe Regex Filters
Plugin `filter.regex` values run through a linear-time, non-backtracking matcher so an imported plugin cannot freeze the menu with pathological input. The supported subset includes literals, `.`, `^` / `$`, groups and `(?:...)`, alternation, character classes, `*` / `+` / `?` / `{m,n}`, and the `\s`, `\d`, and `\w` families. Lookarounds, backreferences, mode modifiers, lazy quantifiers, and possessive quantifiers are rejected. Patterns are limited to 1 KiB and regex-filtered selections to 4,096 UTF-16 code units; omit `filter.regex` when every selection should match.

#### Script Extensions
For `shell-script` and `applescript`, the standard plugin layout is to point `action.script` at a bundled script file inside the `.actionhaloext` package. ActionHalo also supports inline script text in the same `script` field for short snippets. `ACTIONHALO_TEXT_FILE` is always the canonical UTF-8 input. `ACTIONHALO_TEXT` is also provided when the text is at most 32 KiB and contains no NUL character.

**Recommended package layout**
```text
My Script.actionhaloext/
  Config.json
  script.sh
```

**Example: Shell script file**
```json
"action": {
  "type": "shell-script",
  "script": "script.sh"
}
```

**Example: AppleScript file**
```json
"action": {
  "type": "applescript",
  "script": "script.applescript"
}
```

**Inline alternative for short scripts**
```json
"action": {
  "type": "shell-script",
  "script": "echo \"Selected: $ACTIONHALO_TEXT\" >> ~/Desktop/actionhalo.log"
}
```

---

## 🔨 Building and Verification

The tracked `Makefile` provides build commands for both platforms. Android release builds require the [local signing configuration](./android/README.md#正式签名与发布包) and write `android/app/build/outputs/apk/release/app-release.apk`. The macOS packaging and release gates are described below.

```bash
make all                 # optimized universal binary
make android             # Android debug APK
make android-release     # signed Android APK, unit tests and Lint
make test                # serial test suite
swift test --parallel    # parallel runner regression check
make package             # local verification .app and .dmg
```

`make package` produces an ad-hoc-signed community `.app` and `.dmg` without applying release-version checks. A publishable community build must use the separate `make release` gate from a clean commit carrying the exact `vX.Y.Z` tag. Pass `VERSION=X.Y.Z` explicitly; it must match the tag and both version fields in the source and packaged app `Info.plist`:

```bash
make release VERSION=X.Y.Z SPARKLE_ACCOUNT="ActionHalo"
```

`make release` fails before packaging if the repository, version, tag, application identity, or Sparkle configuration is invalid. It ad-hoc signs Sparkle's nested helpers and the app, verifies the Apple Events entitlement and universal binaries, mounts the final DMG read-only, and verifies the contained app. ActionHalo's installable update feed is written to `.build/appcast.xml` and signed with the independent Ed25519 key stored under the `ActionHalo` Keychain account; its public key is pinned in `Info.plist`. Back up that private key securely, and never use the previous application's key to sign an installable ActionHalo update.

macOS releases contain two assets: `ActionHalo.dmg` and the single update feed `appcast.xml`. After verifying the new feed, generation removes any leftover `.build/actionhalo-appcast.xml` from earlier builds. The feed keeps ActionHalo's independent signing key; never sign it with the old OpenFire key.

Create the matching GitHub Release as a **draft with no assets**, then run `make publish-release-assets VERSION=X.Y.Z SPARKLE_ACCOUNT=ActionHalo`. It rejects drafts that already contain assets, uploads the DMG and `appcast.xml` while the Release remains hidden, checks both remote SHA-256 digests, and only then publishes the Release. This prevents clients from observing a half-published or mixed asset set.

This workflow intentionally does not use Developer ID signing or Apple notarization. Consequently, it cannot remove macOS's first-launch warning or guarantee that TCC permissions survive an update; Ed25519 protects update authenticity but does not create an Apple-trusted application identity.

CI pins Xcode 16.4, runs the tests normally and again with actor data-race checks, exercises the release entitlement and Sparkle update gates against positive and negative fixtures, enforces strict-concurrency diagnostics on the application build, builds the SwiftPM release executable, and smoke-tests an ad-hoc universal app/DMG package. A weekly or manually dispatched job runs the full suite under Thread Sanitizer.

---

## 💻 Tech Stack

- **Language:** Swift 5.9, AppKit, Objective-C Runtime
- **Rendering:** Core Animation (`CAShapeLayer`, `CATextLayer`, `CATransaction`)
- **Event Monitoring:** CGEventTap, macOS Accessibility API (`AXUIElement`, `AXObserver`)
- **Updates:** Sparkle 2 with Ed25519-signed archives and appcasts
- **Concurrency:** GCD (`DispatchQueue.global`) and Swift Concurrency

---

## 📒 Changelog

See [CHANGELOG.md](CHANGELOG.md).

---

## 📄 License

ActionHalo is released under the [MIT License](LICENSE).
