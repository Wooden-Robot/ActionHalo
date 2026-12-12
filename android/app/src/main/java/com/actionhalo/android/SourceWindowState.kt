package com.actionhalo.android

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

internal object SourceWindowState {
    enum class State { PRESENT, OBSCURED, REPLACED }

    private fun hasDifferentForegroundApp(apps: List<AccessibilityWindowInfo>, source: AssistedCopySource): Boolean {
        val top = apps.maxByOrNull { it.layer } ?: return false
        return top.id != source.hostWindowId && top.id != source.menuWindowId ||
            apps.any { it.isFocused && it.id != source.hostWindowId && it.id != source.menuWindowId }
    }

    /** No published application is a possible transition, never authority to read. */
    fun hasDifferentForegroundApp(service: AccessibilityService, source: AssistedCopySource): Boolean {
        val windows = service.windows
        return try { hasDifferentForegroundApp(windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }, source) }
        catch (_: IllegalStateException) { true }
        catch (_: SecurityException) { true }
        finally {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) windows.forEach { it.recycle() }
        }
    }

    /** A manual copy may close its popup, but only the original popup or its original host can authorize the review. */
    fun isForegroundSource(service: AccessibilityService, source: AssistedCopySource, allowUnreadableMenu: Boolean = false): Boolean {
        val pkg = source.packageName ?: return false
        val windows = service.windows
        try {
            val apps = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            if (hasDifferentForegroundApp(apps, source)) return false
            val top = apps.maxByOrNull { it.layer } ?: return false
            if (windows.any { it.layer > top.layer && (it.isFocused || it.isActive) &&
                    (it.type == AccessibilityWindowInfo.TYPE_SYSTEM || it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) }) return false
            // Android may withhold the entire popup or host tree. Its retained ID may keep only the
            // passive prompt visible; reading the clipboard and confirming always require a readable root.
            val root = top.root ?: return allowUnreadableMenu
            return try {
                root.windowId == top.id && root.packageName?.toString() == pkg && !root.isPassword &&
                    (Build.VERSION.SDK_INT < 34 || !root.isAccessibilityDataSensitive)
            } finally {
                @Suppress("DEPRECATION")
                if (Build.VERSION.SDK_INT < 33) root.recycle()
            }
        } catch (_: IllegalStateException) { return false }
        catch (_: SecurityException) { return false }
        finally {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) windows.forEach { it.recycle() }
        }
    }

    /** Only a popup previously associated with this selection may stand in for its hidden host. */
    fun isForegroundMenu(windows: List<AccessibilityWindowInfo>, menuWindowId: Int?, sourcePackage: String,
        hostWindowId: Int? = null): Boolean {
        if (menuWindowId == null || menuWindowId < 0) return false
        return try {
            val menu = windows.firstOrNull { it.id == menuWindowId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION } ?: return false
            if (hostWindowId != null && windows.any { it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    it.isFocused && it.id != hostWindowId && it.id != menuWindowId }) return false
            if (windows.any { it.layer > menu.layer && (it.type == AccessibilityWindowInfo.TYPE_SYSTEM ||
                    it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) &&
                    (it.isActive || it.isFocused) }) return false
            val above = windows.filter { it.layer > menu.layer && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            if (above.isNotEmpty()) {
                // Selection handles can sit above a fully exposed Copy popup in the same focused host.
                if (hostWindowId == null || windows.none { it.id == hostWindowId && it.isFocused }) return false
                val bounds = Rect().also(menu::getBoundsInScreen)
                if (bounds.isEmpty || !isChildOf(menu, hostWindowId)) return false
                if (above.any { other ->
                    val area = Rect().also(other::getBoundsInScreen)
                    other.isActive || other.isFocused || area.isEmpty || Rect.intersects(area, bounds) ||
                        !isChildOf(other, hostWindowId) || !belongsToSource(other, sourcePackage)
                }) return false
            }
            belongsToSource(menu, sourcePackage)
        } catch (_: IllegalStateException) { false } catch (_: SecurityException) { false }
    }

    private fun belongsToSource(window: AccessibilityWindowInfo, pkg: String): Boolean {
        val root = window.root ?: return false
        return try {
            root.windowId == window.id && root.packageName?.toString() == pkg &&
                !root.isPassword && (Build.VERSION.SDK_INT < 34 || !root.isAccessibilityDataSensitive)
        } finally {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) root.recycle()
        }
    }

    private fun isChildOf(window: AccessibilityWindowInfo, hostWindowId: Int): Boolean {
        val parent = window.parent ?: return false
        return try { parent.id == hostWindowId } finally {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) parent.recycle()
        }
    }

    /** After a verified Copy, locate the rebuilt popup without reading any message or control text. */
    fun rebuiltMenuAfterCopy(service: AccessibilityService, source: AssistedCopySource): Int? {
        val previousBounds = source.verifiedMenuBounds ?: return null
        val pkg = source.packageName ?: return null
        if (source.menuWindowId == null || previousBounds.isEmpty) return null
        val windows = service.windows
        try {
            val apps = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            if (apps.isEmpty() || apps.size > 3 || apps.any { it.id == source.hostWindowId }) return null
            val menu = apps.singleOrNull { Rect().also(it::getBoundsInScreen) == previousBounds } ?: return null
            if (windows.any { it.layer > menu.layer && it.type == AccessibilityWindowInfo.TYPE_SYSTEM &&
                    (it.isActive || it.isFocused) }) return null
            val handleSize = HaloUi.dp(service, 96)
            // Some systems omit every parent and anchor. In that case only the original menu
            // footprint and up to two small selection controls from this package may be present.
            val sameSource = apps.all { window ->
                val bounds = Rect().also(window::getBoundsInScreen)
                if (window !== menu && (bounds.width() !in 1..handleSize || bounds.height() !in 1..handleSize)) return@all false
                val parent = window.parent
                val anchor = window.anchor
                val root = window.root
                try {
                    (parent == null || parent.id == source.hostWindowId || parent.id == menu.id) &&
                        (anchor == null || anchor.windowId == source.hostWindowId || anchor.windowId == menu.id) &&
                        root != null && root.windowId == window.id && root.packageName?.toString() == pkg &&
                        root.isVisibleToUser && root.isEnabled && !root.isPassword && !root.isEditable &&
                        (Build.VERSION.SDK_INT < 34 || !root.isAccessibilityDataSensitive)
                } finally {
                    @Suppress("DEPRECATION")
                    if (Build.VERSION.SDK_INT < 33) { root?.recycle(); anchor?.recycle(); parent?.recycle() }
                }
            }
            return menu.id.takeIf { sameSource }
        } catch (_: IllegalStateException) { return null }
        catch (_: SecurityException) { return null }
        finally {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) windows.forEach { it.recycle() }
        }
    }

    fun read(service: AccessibilityService, sourceWindowId: Int, sourceMenuWindowId: Int? = null,
        sourcePackage: String? = null, waitForSourceAppCover: Boolean = false): State {
        val windows = service.windows
        try {
            if (sourceWindowId >= 0 && windows.any { it.id == sourceWindowId }) return State.PRESENT
            if (sourcePackage != null && isForegroundMenu(windows, sourceMenuWindowId, sourcePackage)) return State.PRESENT
            val topApp = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .maxByOrNull { it.layer } ?: return State.OBSCURED
            val manager = service.getSystemService(WindowManager::class.java)
            val available = if (Build.VERSION.SDK_INT >= 30) {
                val metrics = manager.currentWindowMetrics
                val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                Rect(metrics.bounds).apply {
                    left += insets.left
                    top += insets.top
                    right -= insets.right
                    bottom -= insets.bottom
                }
            } else {
                @Suppress("DEPRECATION")
                Rect().also { manager.defaultDisplay.getRectSize(it) }
            }
            val bounds = Rect().also(topApp::getBoundsInScreen)
            // Small modal windows can hide the source from this list; wait without reading or executing until it returns.
            if (available.isEmpty || !bounds.contains(available)) return State.OBSCURED
            // An app's full-screen dialog can temporarily remove both original window IDs from this list.
            if (waitForSourceAppCover && sourcePackage != null && belongsToSource(topApp, sourcePackage)) return State.OBSCURED
            return State.REPLACED
        } catch (_: SecurityException) {
            return State.REPLACED
        } catch (_: IllegalStateException) {
            return State.REPLACED
        } finally {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) windows.forEach { it.recycle() }
        }
    }
}

/** Only the live popup can identify its anchor. Never search the host's message tree. */
internal fun withCurrentMenuAnchor(service: AccessibilityService, hostId: Int, menuId: Int, pkg: String,
    block: (AccessibilityNodeInfo) -> Boolean): Boolean {
    val windows = service.windows
    try {
        if (!SourceWindowState.isForegroundMenu(windows, menuId, pkg, hostId)) return false
        val anchor = windows.firstOrNull { it.id == menuId }?.anchor ?: return false
        try {
            if (!anchor.refresh() || anchor.windowId != hostId || anchor.packageName?.toString() != pkg ||
                !anchor.isVisibleToUser || !anchor.isEnabled || anchor.isPassword ||
                (Build.VERSION.SDK_INT >= 34 && anchor.isAccessibilityDataSensitive)) return false
            return block(anchor)
        } finally {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) anchor.recycle()
        }
    } finally {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT < 33) windows.forEach { it.recycle() }
    }
}
