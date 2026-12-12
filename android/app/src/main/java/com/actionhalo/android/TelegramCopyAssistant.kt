package com.actionhalo.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import com.actionhalo.android.SelectionDiagnostics.Trace
import com.actionhalo.android.SelectionDiagnostics.MenuRejection

/** Shows actions for a real selection menu; copies only when the user chooses an action. */
internal class TelegramCopyAssistant(
    private val service: AccessibilityService,
    private val screenBounds: () -> Rect,
    private val canOperate: (hostWindowId: Int) -> Boolean,
    private val beforeCopy: () -> Unit,
    private val copied: (startedUptime: Long, startedWall: Long, finishedWall: Long, action: HaloAction,
        source: AssistedCopySource, menuBounds: Rect?) -> Unit,
    private val nativeSelectionEnabled: (String) -> Boolean = { false },
) {
    private val appRules = AppRulesStore(service)
    private val handler = Handler(Looper.getMainLooper())
    private val manager = service.getSystemService(WindowManager::class.java)
    private var enabled = false
    private var telegramEnabled = false
    private var standardMenusEnabled = false
    private var view: View? = null
    private var radial: RadialMenuView? = null
    private var haloWindow: SelectionHaloWindow? = null
    private var shownWindow = -1
    private var shownMenuSince = 0L
    private var shownHost = -1
    private var shownPackage: String? = null
    private var shownFrame: Rect? = null
    private var shownCustomMenu = false
    private val chatMenu: Boolean
        get() = shownCustomMenu || telegramEnabled && TelegramCopyPolicy.supportsPackage(shownPackage)
    private var shownCopyControl: AccessibilityNodeInfo? = null
    private var shownCopyLabel: MenuLabel? = null
    private var shownCopyClass: String? = null
    private val shownCopyBounds = Rect()
    private var shownMenuBounds: Rect? = null
    private class ManualCopy(
        val source: AssistedCopySource, val prompt: ManualMenuCopyPrompt,
        val offeredUptime: Long, val continueAfterCopy: (after: Long, tap: Long?, closedAt: Long?) -> Unit,
    ) {
        var foregroundMissingSince = 0L
        var pendingReview: Runnable? = null
        var touchUptime = 0L
    }
    private var manualCopy: ManualCopy? = null
    private var detachedWheelBounds: Rect? = null
    private var pendingAction: HaloAction? = null
    // Commands that explicitly refused this tap must not be invoked again on each menu poll.
    private val declinedSourceCommands = mutableSetOf<Pair<Int, Int>>()
    private var menuClickDeclined = false
    private var waitingPrompt: ManualMenuCopyPrompt? = null
    private val showWaitingPrompt = Runnable {
        val action = pendingAction ?: return@Runnable
        val bounds = shownMenuBounds ?: return@Runnable
        val pkg = shownPackage ?: return@Runnable
        if (manualCopy != null || waitingPrompt != null || !canOperate(shownHost)) return@Runnable
        val source = AssistedCopySource(shownHost, pkg, shownWindow, verifiedMenuBounds = bounds)
        if (!SourceWindowState.isForegroundSource(service, source, allowUnreadableMenu = true)) return@Runnable
        val protected = Rect(bounds)
        selection?.takeIf { it.windowId == shownHost }?.protectedAreas?.forEach { protected.union(it) }
        val started = pendingActionStartedUptime
        waitingPrompt = ManualMenuCopyPrompt.showWaiting(service, screenBounds(), protected) {
            if (waitingPrompt != null && pendingAction === action && pendingActionStartedUptime == started) {
                SelectionDiagnostics.trace(Trace.MENU_WAIT_CANCELLED)
                dismissForSelection()
            }
        }
    }
    private var pendingActionStartedUptime = 0L
    private var pendingActionReadyUptime = 0L
    private var pendingSelection: SelectionRange? = null
    private var pendingFirstRange: SelectionPolicy.Range? = null
    private var waitingForPressedNode = false
    private var rangeAheadOfEvent: SelectionPolicy.Range? = null
    private data class Selection(val windowId: Int, val nodeId: Int, val range: SelectionPolicy.Range, val protectedAreas: List<Rect>)
    private var selection: Selection? = null
    private class MenuSource(val node: AccessibilityNodeInfo, val time: Long, val bounds: Rect,
        val className: String?, val viewId: String?, var range: SelectionPolicy.Range?, var menuId: Int? = null,
        val bubble: MenuSource? = null)
    private var menuSource: MenuSource? = null
    // Once a popup belongs to a press, repeated events from another row cannot reclaim it.
    private var menuBoundToPress = false
    // Menu-only consent permits checking the range, never acting on this node or reading its text.
    private var rangeVerifier: MenuSource? = null
    private val expireLongPress = Runnable { clearMenuSource() }
    private var waitingForSource = false
    private val sourceTimeout = Runnable {
        val actionRequested = pendingAction != null
        dismissForSelection()
        if (actionRequested) {
            TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.REQUEST_EXPIRED)
            Toast.makeText(HaloUi.localizedContext(service), R.string.operation_source_timeout, Toast.LENGTH_SHORT).show()
        }
    }
    private data class SelectionRange(val nodeId: Int, val range: SelectionPolicy.Range?)
    private data class Dismissal(val hostWindowId: Int, var selection: SelectionRange?, val reopenAfter: Long?)
    private val dismissed = mutableMapOf<Int, Dismissal>()
    private val consumed = mutableMapOf<Int, Long>()
    val copiedSelection = CopiedSelection()
    private val touchSlop = ViewConfiguration.get(service).scaledTouchSlop
    private val hostScroll = MenuScrollTracker(touchSlop)
    private val probeRejections = java.util.EnumSet.noneOf(MenuRejection::class.java)
    private var shownMenuMetadataMissing = false
    private var shownCopyStillVisible = false
    private val refresh = Runnable { refreshMenu() }
    private val settledRefresh = Runnable { refreshMenu(settled = true) }
    private val checkManualSource = Runnable { refreshMenu(settled = true) }
    private val retryWaitingSource = object : Runnable {
        override fun run() {
            if (!waitingForSource) return
            refreshMenu(settled = true)
            if (waitingForSource) handler.postDelayed(this, if (pendingAction != null) 500L else 1_000L)
        }
    }
    val isShowing: Boolean get() = radial != null || manualCopy != null

    fun setEnabled(value: Boolean, standardMenus: Boolean = false) {
        if (telegramEnabled != value || standardMenusEnabled != standardMenus) clear()
        telegramEnabled = value
        standardMenusEnabled = standardMenus
        enabled = value || standardMenus
        val info = service.serviceInfo ?: run { clear(); return }
        val flag = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        val flags = if (enabled) info.flags or flag else info.flags and flag.inv()
        if (info.flags != flags) {
            info.flags = flags
            service.serviceInfo = info
        }
        if (enabled) schedule() else clear()
    }

    fun onEvent(event: AccessibilityEvent) {
        if (!enabled || appRules.isPaused()) return
        // Window changes still retire old requests when the user switches to an unapproved app.
        if (event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            !appRules.hasMenuConsent(event.packageName?.toString())) return
        val pressed = menuSource
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            // A chat may leave its popup open when the list scrolls. Ignore the popup's
            // own command strip, and keep the message and wheel together through jitter.
            val host = (view != null || manualCopy != null) && event.windowId == shownHost && event.packageName?.toString() == shownPackage
            val fromPress = pressed?.node?.windowId == event.windowId
            if ((!host && !fromPress) || pressed != null && event.eventTime < pressed.time) return
            if (pendingAction != null || isVerticalHostScroll(event)) {
                if (fromPress) clearMenuSource()
                if (host) dismissForSelection(reopenAfter = event.eventTime)
            }
            return
        }
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED && pressed != null &&
            event.windowId == pressed.node.windowId && event.eventTime >= pressed.time) clearMenuSource()
        if (!appRules.allowsButton(event.packageName?.toString(), true) &&
            event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED && event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> if (pendingAction != null &&
                (event.windowId == shownWindow || detachedWheelBounds != null && event.windowId == shownHost) &&
                event.packageName?.toString() == shownPackage && event.eventTime >= pendingActionStartedUptime) {
                val manual = manualCopy
                if (manual != null && event.windowId == shownWindow && !event.isPassword) {
                    val labels = (event.text + listOfNotNull(event.contentDescription)).filterNot { it.isNullOrBlank() }
                    if (labels.all { TelegramCopyPolicy.isCopyLabel(it.toString(), service.getString(android.R.string.copy)) }) {
                        // The source can remove Copy and its label before delivering its click.
                        consumed[shownWindow] = event.eventTime
                        if (labels.isNotEmpty()) reviewVerifiedCopy(event, manual)
                        return
                    }
                }
                if (manual != null) SelectionDiagnostics.trace(Trace.MANUAL_COPY_CANCELLED)
                dismissForSelection()
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED && event.windowId == shownWindow &&
                    Build.VERSION.SDK_INT >= 28 && event.windowChanges and AccessibilityEvent.WINDOWS_CHANGE_REMOVED != 0)
                    manualCopy?.let { onOriginalMenuClosed(it, event.eventTime) }
                protectCurrentSelection()
                if (radial != null) refreshMenu()
                schedule()
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                if (standardMenusEnabled || (telegramEnabled &&
                        TelegramCopyPolicy.supportsPackage(event.packageName?.toString()))) {
                    observeSelection(event, initial = false)
                    schedule()
                }
            }
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
                if (standardMenusEnabled || (telegramEnabled &&
                        TelegramCopyPolicy.supportsPackage(event.packageName?.toString()))) {
                    if (event.packageName?.toString() != service.packageName) SelectionDiagnostics.trace(Trace.MENU_LONG_PRESS)
                    observeSelection(event, initial = true)
                    schedule()
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ->
                if (standardMenusEnabled || (telegramEnabled &&
                        TelegramCopyPolicy.supportsPackage(event.packageName?.toString()))) {
                    if (radial != null && event.packageName?.toString() == shownPackage) {
                        if (pendingAction != null && detachedWheelBounds != null && event.windowId == shownHost &&
                            event.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION != 0) {
                            // A source command can update its host before Android delivers the corresponding click.
                            pendingActionReadyUptime = SystemClock.uptimeMillis() + MENU_SETTLE_MS
                        }
                        if (event.windowId == shownHost) observeSelection(event, initial = false, rangeEvent = false)
                        protectCurrentSelection()
                        if (radial != null) refreshMenu()
                    }
                    schedule()
                }
            else -> Unit
        }
    }

    private fun isVerticalHostScroll(event: AccessibilityEvent): Boolean {
        if (Build.VERSION.SDK_INT >= 28) {
            val delta = event.scrollDeltaY
            if (delta != -1 && delta != 0) {
                // A single flick requires no cross-process lookup. Only small steps
                // need to be associated with their own scrolling list.
                val source = if (kotlin.math.abs(delta.toLong()) > touchSlop) null else try {
                    event.source
                } catch (_: IllegalStateException) { null } catch (_: SecurityException) { null }
                return try {
                    hostScroll.moved(event.windowId, shownWindow, source?.hashCode(), event.eventTime, delta)
                } finally { source?.let(::recycle) }
            }
            hostScroll.clear()
            if (kotlin.math.abs(event.scrollDeltaX) > touchSlop) return false
        }
        // Older ScrollViews report positions and lists can report only visible item indices.
        return event.maxScrollY > 0 || event.scrollY > 0 || event.fromIndex >= 0 && event.itemCount > 0
    }

    fun onSourceTextChange(event: AccessibilityEvent) {
        val selected = selection?.takeIf { it.windowId == shownHost && event.windowId == shownHost &&
            event.packageName?.toString() == shownPackage && (pendingAction == null || event.eventTime >= pendingActionStartedUptime) }
        val pressed = menuSource?.takeIf { it.node.windowId == event.windowId && event.eventTime >= it.time }
        if (selected == null && pressed == null && !copiedSelection.tracksText(event.windowId, event.eventTime)) return
        val textChanged = if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            event.fromIndex >= 0 && (event.addedCount > 0 || event.removedCount > 0)
        } else event.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT != 0
        val subtree = event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            event.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE != 0
        val rebound = subtree || event.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION != 0
        if (!textChanged && !(pressed != null && rebound)) return
        val source = event.source ?: return
        try {
            // Invalidate by source identity and explicit change metadata, without reading its text.
            if (source.windowId != event.windowId || source.packageName?.toString() != event.packageName?.toString()) return
            val invalidatesPress = pressed != null && (source == pressed.node || source == pressed.bubble?.node ||
                subtree && isWithinSubtree(pressed.node, source))
            if (invalidatesPress) clearMenuSource()
            val node = source.hashCode()
            if (textChanged) {
                copiedSelection.textChanged(source.windowId, node, event.eventTime)
                if (rangeVerifier?.node == source) clearRangeVerifier()
            }
            val cancelsPress = invalidatesPress && pressed?.menuId == shownWindow
            if (!cancelsPress && !(textChanged && selected?.nodeId == node)) return
            cancelPreviousSelectionAction()
        } catch (_: IllegalStateException) { clearMenuSource() }
        catch (_: SecurityException) { clearMenuSource() }
        finally { recycle(source) }
    }

    private fun cancelPreviousSelectionAction() {
        hostScroll.clear()
        pendingFirstRange = null
        waitingForPressedNode = false
        rangeAheadOfEvent = null
        if (manualCopy != null) return hide()
        // A touch-down belongs to the old selection, even before a choice is committed.
        radial?.beginInteractionSession() ?: view?.apply {
            cancelPendingInputEvents()
            isPressed = false
        }
        if (pendingAction != null) {
            pendingAction = null
            pendingSelection = null
            clearWaitingPrompt()
            waitForSource()
            schedule()
        }
    }

    private fun isWithinSubtree(node: AccessibilityNodeInfo, ancestor: AccessibilityNodeInfo, depth: Int = 0): Boolean {
        // An unresolvable deep/virtual hierarchy cannot establish that a recycled row is unchanged.
        if (node == ancestor || depth >= 16) return true
        val parent = node.parent ?: return false
        return try { isWithinSubtree(parent, ancestor, depth + 1) } finally { recycle(parent) }
    }

    private fun observeSelection(event: AccessibilityEvent, initial: Boolean, rangeEvent: Boolean = !initial) {
        if (event.packageName?.toString() == service.packageName) return
        if (initial || event.isPassword) {
            hostScroll.clear()
            clearMenuSource()
            selection = null
            if (event.windowId == shownHost) hide()
        }
        if (event.isPassword) return
        val source = event.source ?: return
        try {
            if (!source.refresh() || source.isPassword ||
                source.packageName?.toString() != event.packageName?.toString() ||
                (Build.VERSION.SDK_INT >= 34 && source.isAccessibilityDataSensitive)) return
            val visible = source.isVisibleToUser
            if (!visible && !initial) return
            val freshLongPress = initial && source.windowId == event.windowId && source.isEnabled &&
                TelegramCopyPolicy.isRecentEvent(event.eventTime, SystemClock.uptimeMillis())
            if (freshLongPress) {
                // A genuinely new press may reuse the same chat popup and range without a cooldown.
                dismissed.values.removeAll { it.hostWindowId == source.windowId &&
                    it.reopenAfter != null && event.eventTime > it.reopenAfter }
            }
            if (!initial && !rangeEvent && (source.windowId != selection?.windowId ||
                    source.hashCode() != selection?.nodeId)) return
            if (!initial && !rangeEvent && (source.textSelectionStart < 0 || source.textSelectionEnd < 0)) return
            val start = if (source.textSelectionStart >= 0) source.textSelectionStart else event.fromIndex
            val end = if (source.textSelectionEnd >= 0) source.textSelectionEnd else event.toIndex
            // Only range metadata is needed here; do not read message or page text.
            val range = if (visible) SelectionPolicy.range(maxOf(start, end), start, end) else null
            val collapsed = !initial && start >= 0 && start == end
            rangeVerifier?.let {
                if (source != it.node || range != it.range) clearRangeVerifier()
            }
            val owner = menuSource
            val firstRange = !initial && rangeEvent && range != null && rangeVerifier == null &&
                owner?.node != source && canBindMenuSelection(event, source, range) &&
                (if (owner == null) !menuBoundToPress else isBubbleText(owner, source))
            val lateRange = rangeEvent && pendingAction != null && selection == null && range != null &&
                canResumePressedSelection(event, source, range)
            if ((freshLongPress && !source.isEditable) || firstRange) {
                val bounds = Rect().also(source::getBoundsInScreen)
                if (!bounds.isEmpty) {
                    @Suppress("DEPRECATION")
                    val retained = MenuSource(AccessibilityNodeInfo.obtain(source), event.eventTime, bounds,
                        source.className?.toString(), source.viewIdResourceName, range, if (firstRange) shownWindow else null,
                        bubble = if (firstRange) owner else null)
                    if (firstRange && shownPackage?.let(nativeSelectionEnabled) != true) rangeVerifier = retained
                    else menuSource = retained
                    if (!firstRange) handler.postAtTime(expireLongPress, event.eventTime + TelegramCopyPolicy.MAX_EVENT_AGE_MS)
                }
            } else if (!initial && (collapsed || range != null)) {
                menuSource?.takeIf { it.node.windowId == event.windowId }?.let { pressed ->
                    if (pressed.node != source || collapsed) {
                        clearMenuSource()
                    } else if (pressed.range == null || pressed.range == range) {
                        pressed.range = range
                    } else {
                        // A handle drag can publish only a generic content change. Update the
                        // retained range only from the live node in the original popup.
                        val sameMenu = pressed.menuId == shownWindow && source.windowId == shownHost &&
                            event.eventTime >= pressed.time && event.windowId == source.windowId &&
                            shownPackage?.let { validSource(source, it) } == true
                        if (sameMenu && source.textSelectionStart >= 0 && source.textSelectionEnd >= 0) {
                            pressed.range = range
                        } else clearMenuSource()
                    }
                }
            }
            // A popup can cover its message before the long-press event arrives. Keep only its identity until visible.
            if (!visible) return
            if (rangeEvent || initial) copiedSelection.observe(source.windowId, source.hashCode(), range,
                source.textSelectionStart >= 0 && source.textSelectionEnd >= 0, event.eventTime)
            if (rangeEvent && dismissed.isNotEmpty() && (range != null || collapsed)) {
                updateDismissals(source.windowId, SelectionRange(source.hashCode(), range))
            }
            if (range == null) {
                // Missing range metadata does not cancel a still-available Copy menu.
                if (collapsed) {
                    SelectionDiagnostics.trace(Trace.MENU_COLLAPSED)
                    selection = null
                    // A physical Copy normally clears the selection before the user confirms it.
                    if (source.windowId == shownHost && manualCopy == null) hide()
                } else SelectionDiagnostics.trace(Trace.MENU_RANGE_UNAVAILABLE)
                return
            }
            val current = Selection(source.windowId, source.hashCode(), range, HaloSafeArea.selectionProtectionBounds(service, source, range))
            val previous = selection
            selection = current
            if (lateRange) {
                // Keep the chosen action only for the first range on the original press.
                // A subsequent handle adjustment cancels it before the final live check.
                pendingFirstRange = range
                rangeAheadOfEvent = null
                pendingActionReadyUptime = SystemClock.uptimeMillis() + MENU_SETTLE_MS
            } else if (current.windowId == shownHost &&
                (previous == null || previous.windowId != current.windowId || previous.nodeId != current.nodeId || previous.range != current.range)) {
                cancelPreviousSelectionAction()
            }
            if (current.windowId == shownHost) haloWindow?.updateProtectedAreas(
                current.protectedAreas + HaloSafeArea.selectionControlBounds(service, shownHost, shownWindow))
        } catch (_: IllegalStateException) { }
        catch (_: SecurityException) { }
        finally { recycle(source) }
    }

    private fun canResumePressedSelection(event: AccessibilityEvent, source: AccessibilityNodeInfo,
        range: SelectionPolicy.Range): Boolean {
        val pressed = menuSource ?: return false
        val pkg = shownPackage ?: return false
        return chatMenu && radial != null && manualCopy == null && pressed.menuId == shownWindow &&
            pressed.range == null && pressed.node == source && event.windowId == shownHost &&
            (rangeAheadOfEvent == null || rangeAheadOfEvent == range) &&
            event.eventTime >= maxOf(pressed.time, shownMenuSince, pendingActionStartedUptime) &&
            TelegramCopyPolicy.isRecentEvent(event.eventTime, SystemClock.uptimeMillis()) &&
            nativeSelectionEnabled(pkg) && validSource(source, pkg) &&
            source.className?.toString() == pressed.className && source.viewIdResourceName == pressed.viewId &&
            Rect().also(source::getBoundsInScreen) == pressed.bounds &&
            source.textSelectionStart >= 0 && source.textSelectionEnd >= 0 &&
            SelectionPolicy.range(maxOf(event.fromIndex, event.toIndex), event.fromIndex, event.toIndex) == range
    }

    // Some chat bubbles receive the long press while their text child publishes the range.
    // Verify the event's immediate parent without searching siblings or reading their text.
    private fun isBubbleText(owner: MenuSource, child: AccessibilityNodeInfo): Boolean {
        val pkg = shownPackage ?: return false
        if (pkg != TelegramCopyPolicy.WECHAT_PACKAGE || !nativeSelectionEnabled(pkg) ||
            owner.bubble != null || owner.menuId != shownWindow || owner.range != null ||
            !validSource(child, pkg) || child.className?.toString() != "android.widget.TextView") return false
        val parent = child.parent ?: return false
        return try {
            val bounds = Rect().also(child::getBoundsInScreen)
            parent == owner.node && parent.refresh() && validSource(parent, pkg) &&
                !parent.isScrollable && !verticalScrollContainer(parent) &&
                parent.className?.toString() == owner.className && parent.viewIdResourceName == owner.viewId &&
                Rect().also(parent::getBoundsInScreen) == owner.bounds && !bounds.isEmpty && owner.bounds.contains(bounds)
        } finally { recycle(parent) }
    }

    private fun refreshedPress() = menuSource?.takeIf { pressed ->
        pressed.menuId == shownWindow && pressed.node.refresh() &&
            (pressed.bubble == null || isBubbleText(pressed.bubble, pressed.node))
    }

    // A new range (or a replacement row) can be visible before Android delivers its event.
    // A returning Copy button alone cannot prove that it still belongs to the same message.
    private fun pendingPressReady(pressed: MenuSource?): Boolean {
        fun cancel(): Boolean {
            SelectionDiagnostics.trace(Trace.MENU_SOURCE_CHANGED)
            cancelPreviousSelectionAction()
            return false
        }
        val pkg = shownPackage ?: return cancel()
        val node = pressed?.node ?: return cancel()
        if (node.windowId != shownHost || node.packageName?.toString() != pkg || !node.isEnabled ||
            node.className?.toString() != pressed.className || node.viewIdResourceName != pressed.viewId ||
            Rect().also(node::getBoundsInScreen) != pressed.bounds || node.isPassword || node.isEditable ||
            Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive) return cancel()
        // Menu-only consent never requires a readable text selection.
        if (!nativeSelectionEnabled(pkg)) {
            if (pendingFirstRange != null || rangeAheadOfEvent != null) return cancel()
            return true
        }
        val start = node.textSelectionStart
        val end = node.textSelectionEnd
        val live = SelectionPolicy.range(maxOf(start, end), start, end)
        if (live == pressed.range && rangeAheadOfEvent == null) return true
        if (live != null && pressed.range == null && rangeAheadOfEvent == null) {
            rangeAheadOfEvent = live
            pendingActionReadyUptime = SystemClock.uptimeMillis() + MENU_SETTLE_MS
            return false
        }
        return cancel()
    }

    // Some apps publish the range only after the popup opens. Only bind a current
    // selection event from that host, never search the page for its message.
    private fun canBindMenuSelection(event: AccessibilityEvent, source: AccessibilityNodeInfo,
        range: SelectionPolicy.Range): Boolean {
        val pkg = shownPackage ?: return false
        if (!chatMenu || radial == null || pendingAction != null || event.eventTime < shownMenuSince ||
            event.windowId != shownHost || !validSource(source, pkg) ||
            !shownCustomMenu && !nativeSelectionEnabled(pkg)) return false
        if (source.textSelectionStart < 0 || source.textSelectionEnd < 0 ||
            SelectionPolicy.range(maxOf(event.fromIndex, event.toIndex), event.fromIndex, event.toIndex) != range) return false
        // An older event may already have observed this newer live range.
        val previous = selection ?: return true
        return previous.windowId == shownHost && previous.nodeId == source.hashCode() && previous.range == range
    }

    private fun updateDismissals(hostWindowId: Int, current: SelectionRange) {
        dismissed.values.removeAll { dismissal ->
            if (dismissal.hostWindowId != hostWindowId) return@removeAll false
            val previous = dismissal.selection
            if (current.range != null && previous != null && current != previous) return@removeAll true
            // A late first event cannot distinguish a new range from the dismissed one.
            if (current.range != null || previous?.nodeId == current.nodeId) dismissal.selection = current
            false
        }
    }

    private fun protectCurrentSelection() {
        if (radial == null || shownHost < 0) return
        haloWindow?.updateProtectedAreas(selection?.takeIf { it.windowId == shownHost }?.protectedAreas.orEmpty() +
            HaloSafeArea.selectionControlBounds(service, shownHost, shownWindow))
    }

    private fun schedule() {
        handler.removeCallbacks(refresh)
        handler.removeCallbacks(settledRefresh)
        handler.postDelayed(refresh, 60)
        // A newly added popup may not have published its child nodes yet.
        handler.postDelayed(settledRefresh, MENU_SETTLE_MS)
    }

    fun onSelectionUnavailable() {
        if (enabled) schedule()
    }

    fun suppressesClick(windowId: Int, eventUptime: Long): Boolean =
        consumed[windowId]?.let { eventUptime - it in 0..TelegramCopyPolicy.MAX_EVENT_AGE_MS } == true

    fun clear() {
        if (view != null) SelectionDiagnostics.trace(Trace.MENU_RESET)
        handler.removeCallbacks(refresh)
        handler.removeCallbacks(settledRefresh)
        hide()
        clearMenuSource()
        selection = null
        dismissed.clear()
        consumed.clear()
        copiedSelection.clear()
    }

    fun showMenuForLongPress(hostWindowId: Int): Boolean {
        if (!standardMenusEnabled || view != null) return false
        refreshMenu(expectedHost = hostWindowId)
        return view != null && shownHost == hostWindowId
    }

    private fun refreshMenu(settled: Boolean = false, expectedHost: Int? = null) {
        if (!enabled || !canOperate(shownHost)) {
            if (view != null) SelectionDiagnostics.trace(Trace.MENU_CHECK_BLOCKED)
            return hide()
        }
        manualCopy?.let { manual ->
            if (SourceWindowState.isForegroundSource(service, manual.source, allowUnreadableMenu = true)) {
                manual.foregroundMissingSince = 0L
                handler.removeCallbacks(checkManualSource)
            } else {
                val now = SystemClock.uptimeMillis()
                if (manual.foregroundMissingSince == 0L) {
                    manual.foregroundMissingSince = now
                    handler.postDelayed(checkManualSource, 1_000L)
                }
                // Closing Copy can briefly leave no application window under Android's clipboard notice.
                if (now - manual.foregroundMissingSince < 1_000L &&
                    !SourceWindowState.hasDifferentForegroundApp(service, manual.source)) return
                SelectionDiagnostics.trace(Trace.MANUAL_COPY_SOURCE_LOST)
                dismissForSelection()
            }
            return
        }
        if (view != null) {
            val host = hostState()
            if (host != SourceWindowState.State.PRESENT && offerManualCopy(requireUnreadableRoot = true)) return
            when (host) {
                SourceWindowState.State.OBSCURED -> {
                    SelectionDiagnostics.trace(Trace.MENU_HOST_OBSCURED)
                    waitForSource()
                    return
                }
                SourceWindowState.State.REPLACED -> {
                    SelectionDiagnostics.trace(Trace.MENU_HOST_REPLACED)
                    // A modal closing can publish the host before republishing its child menu.
                    if (settled) closeUnavailableMenu() else waitForSource()
                    return
                }
                SourceWindowState.State.PRESENT -> Unit
            }
        }
        consumed.entries.removeAll { SystemClock.uptimeMillis() - it.value > TelegramCopyPolicy.MAX_EVENT_AGE_MS }
        val target = findTarget(lookupHiddenLabel = pendingAction != null)
        try {
            if (expectedHost != null && target?.hostWindowId != expectedHost) return
            val waiting = pendingAction
            if (pendingFirstRange != null && waiting != null) {
                if (SystemClock.uptimeMillis() < pendingActionReadyUptime) return
                if (!performFromSource(waiting)) dismissForSelection()
                return
            }
            if (target == null) {
                if (view != null) SelectionDiagnostics.trace(Trace.MENU_MISSING)
                val action = pendingAction
                if (action != null && SystemClock.uptimeMillis() >= pendingActionReadyUptime && performFromSource(action)) return
                if (offerManualCopy(requireUnreadableRoot = !shownMenuMetadataMissing)) return
                // Keep current visibility while the same verified popup temporarily loses its labels.
                val hiddenSiblingsOnly = shownCopyStillVisible && probeRejections.all { it == MenuRejection.HIDDEN }
                if (!shownMenuMetadataMissing || probeRejections.isNotEmpty() && !hiddenSiblingsOnly) {
                    haloWindow?.updateSelectionMenu(false)
                }
                // Window metadata can outlive its readable tree during a modal transition.
                if (view != null && (!settled || radial != null && sourceState() != SourceWindowState.State.REPLACED)) waitForSource() else closeUnavailableMenu()
            } else if (shownHost != target.hostWindowId && !canOperate(target.hostWindowId) || target.windowId in dismissed ||
                copiedSelection.matchesMenu(target.hostWindowId, target.windowId, target.bounds, touchSlop)) hide()
            else {
                val action = pendingAction
                if (action != null && target.windowId == shownWindow) {
                    if (SystemClock.uptimeMillis() >= pendingActionReadyUptime) copyFromMenu(target.windowId, action)
                } else {
                    if (action != null) {
                        pendingAction = null
                        radial?.beginInteractionSession()
                    }
                    finishWaiting()
                    show(target)
                    haloWindow?.updateSelectionMenu(true, settled)
                }
            }
        } finally { target?.let { recycle(it.node) } }
    }

    private fun closeUnavailableMenu() {
        if (pendingAction != null) sourceTimeout.run() else hide()
    }

    private fun hostState() = SourceWindowState.read(service, shownHost, shownWindow, shownPackage,
        waitForSourceAppCover = pendingAction != null && TelegramCopyPolicy.isRecentEvent(pendingActionStartedUptime, SystemClock.uptimeMillis()))

    private fun sourceState(): SourceWindowState.State {
        val host = hostState()
        return if (host == SourceWindowState.State.PRESENT) SourceWindowState.read(service, shownWindow) else host
    }

    private data class Target(val windowId: Int, val hostWindowId: Int, val packageName: String,
        val node: AccessibilityNodeInfo, val bounds: Rect, val customMenu: Boolean, val label: MenuLabel? = null)

    private data class MenuLabel(val value: String, val nativeTextOnly: Boolean)
    private data class MenuButton(val node: AccessibilityNodeInfo, val label: MenuLabel)

    private fun findTarget(hostWindowId: Int = shownHost, menuWindowId: Int = shownWindow,
        sourcePackage: String? = shownPackage, requireForegroundMenu: Boolean = false,
        lookupHiddenLabel: Boolean = false): Target? {
        val windows = service.windows
        val matches = mutableListOf<Target>()
        probeRejections.clear()
        shownMenuMetadataMissing = false
        shownCopyStillVisible = false
        fun absent(reason: Trace): Target? {
            shownMenuMetadataMissing = shownMenuMetadataMissing &&
                (reason == Trace.MENU_NO_COPY || reason == Trace.MENU_UNREADABLE)
            SelectionDiagnostics.menuProbe(reason, probeRejections)
            return null
        }
        try {
            if (dismissed.isNotEmpty()) dismissed.keys.retainAll(windows.map { it.id }.toSet())
            // Initial discovery requires the foreground app. Once shown, follow the
            // verified host and popup across temporary dialogs taking global focus.
            val retained = hostWindowId >= 0 && sourcePackage != null
            val hostHidden = retained && windows.none { it.id == hostWindowId }
            val onlyTrackedMenu = hostHidden || requireForegroundMenu
            var foregroundWindowId = -1
            val foregroundPackage = if (retained) sourcePackage else {
                val apps = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                val foreground = apps.firstOrNull { it.isFocused } ?: apps.firstOrNull { it.isActive }
                    ?: return absent(Trace.MENU_NO_FOREGROUND)
                foregroundWindowId = foreground.id
                val root = foreground.root ?: return absent(Trace.MENU_FOREGROUND_UNREADABLE)
                try { root.packageName?.toString() } finally { recycle(root) }
            } ?: return null
            if (foregroundPackage == service.packageName) return null
            if (onlyTrackedMenu && !SourceWindowState.isForegroundMenu(windows, menuWindowId, foregroundPackage, hostWindowId)) {
                return absent(Trace.MENU_SOURCE_MISMATCH)
            }
            if (!appRules.allowsButton(foregroundPackage, true)) return absent(Trace.MENU_APP_DISABLED)
            val telegramMenu = telegramEnabled && TelegramCopyPolicy.supportsPackage(foregroundPackage)
            if (!appRules.hasMenuConsent(foregroundPackage) || !telegramMenu && !standardMenusEnabled) return null
            var childSeen = false
            var hostSeen = false
            var readable = false
            for (window in windows) {
                if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                // Inspect child menus only, never the main application's text tree.
                // Dragging selection handles may replace the toolbar while retaining its verified host.
                // Android can list only the focused popup. Follow its previously verified window ID.
                if (onlyTrackedMenu && window.id != menuWindowId) continue
                val parent = window.parent
                val hostId = parent?.id ?: if (hostHidden) hostWindowId else continue
                childSeen = true
                val parentRoot = parent?.root
                val sameHost = try {
                    if (hostHidden) {
                        hostId == hostWindowId && (parentRoot == null || parentRoot.packageName?.toString() == foregroundPackage)
                    } else {
                        // Same-package split-screen windows must not borrow each other's selection menus.
                        parentRoot?.packageName?.toString() == foregroundPackage && windows.any { it.id == hostId } &&
                            (retained || window.id == foregroundWindowId || hostId == foregroundWindowId) &&
                            (!retained || hostId == hostWindowId)
                    }
                } finally { parentRoot?.let(::recycle); parent?.let(::recycleWindow) }
                if (!sameHost) continue
                hostSeen = true
                val root = window.root
                if (root == null) {
                    if (window.id == shownWindow) shownMenuMetadataMissing = true
                    continue
                }
                try {
                    if (root.packageName?.toString() != foregroundPackage) continue
                    if (window.id == shownWindow) shownMenuMetadataMissing = true
                    readable = true
                    val menuBounds = Rect().also(window::getBoundsInScreen)
                    var buttons = menuButtons(root, foregroundPackage, window.id,
                        requireStandardContainer = !telegramMenu)
                    var customMenu = false
                    if (buttons.isEmpty() && standardMenusEnabled && !TelegramCopyPolicy.supportsPackage(foregroundPackage)) {
                        val knownControl = shownCopyControl.takeIf { window.id == shownWindow && hostId == shownHost }
                        buttons = menuButtons(root, foregroundPackage, window.id, requireStandardContainer = false)
                        if (buttons.isEmpty() && lookupHiddenLabel && foregroundPackage != TelegramCopyPolicy.WECHAT_PACKAGE &&
                            knownControl != null && shownMenuMetadataMissing &&
                            menuBounds == shownMenuBounds && probeRejections.all { it == MenuRejection.HIDDEN } &&
                            SourceWindowState.isForegroundMenu(windows, window.id, foregroundPackage, hostId)) {
                            buttons = listOfNotNull(indexedCopyButton(root, knownControl, foregroundPackage, window.id))
                        }
                        if (buttons.isNotEmpty() && (knownControl != null && buttons.singleOrNull()?.node == knownControl ||
                                hasCustomSelectionCommands(root, foregroundPackage, window.id))) {
                            customMenu = true
                        } else {
                            buttons.forEach { recycle(it.node) }
                            buttons = emptyList()
                            // A hidden sibling does not hide a still-visible Copy control in the same popup.
                            if (knownControl != null && root.isVisibleToUser && MenuRejection.HIDDEN in probeRejections &&
                                menuBounds == shownMenuBounds) {
                                val copy = Target(window.id, hostId, foregroundPackage, knownControl, menuBounds, true)
                                shownCopyStillVisible = copy.refreshCopyButton() && knownControl.text.isNullOrBlank() &&
                                    knownControl.contentDescription.isNullOrBlank() &&
                                    Rect.intersects(menuBounds, Rect().also(knownControl::getBoundsInScreen))
                            }
                        }
                    }
                    buttons.forEach { matches.add(Target(window.id, hostId, foregroundPackage, it.node, menuBounds, customMenu, it.label)) }
                } finally { recycle(root) }
            }
            if (matches.size == 1) {
                SelectionDiagnostics.menuProbe(Trace.MENU_MATCHED, probeRejections)
                return matches.removeAt(0)
            }
            return absent(when {
                matches.size > 1 -> Trace.MENU_AMBIGUOUS
                !childSeen -> Trace.MENU_NO_CHILD_WINDOW
                !hostSeen -> Trace.MENU_SOURCE_MISMATCH
                !readable -> Trace.MENU_UNREADABLE
                else -> Trace.MENU_NO_COPY
            })
        } catch (_: IllegalStateException) {
            return absent(Trace.MENU_STALE)
        } catch (_: SecurityException) {
            return absent(Trace.MENU_ACCESS_DENIED)
        } finally {
            matches.forEach { recycle(it.node) }
            windows.forEach(::recycleWindow)
        }
    }

    private fun hasCustomSelectionCommands(root: AccessibilityNodeInfo, pkg: String, windowId: Int): Boolean {
        fun hasCommand(labels: Set<String>): Boolean {
            val buttons = menuButtons(root, pkg, windowId, requireStandardContainer = false, commands = labels)
            return try { buttons.isNotEmpty() } finally { buttons.forEach { recycle(it.node) } }
        }
        val resources = android.content.res.Resources.getSystem()
        return hasCommand(setOf(resources.getString(android.R.string.cut), resources.getString(android.R.string.selectAll),
            "Cut", "CUT", "剪切", "剪下", "Select all", "SELECT ALL", "全选", "全選")) ||
            hasCommand(setOf("转发", "轉發", "Forward")) &&
            hasCommand(setOf("收藏", "Favorite", "Favorites", "Favourites"))
    }

    private fun eligibleMenuNode(node: AccessibilityNodeInfo, pkg: String, windowId: Int): Boolean {
        if (node.packageName?.toString() != pkg || node.windowId != windowId || !node.isEnabled) return false
        val rejection = when {
            node.isPassword -> MenuRejection.PASSWORD
            node.isEditable -> MenuRejection.EDITABLE
            !node.isVisibleToUser -> MenuRejection.HIDDEN
            Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive -> MenuRejection.SENSITIVE
            else -> return true
        }
        probeRejections.add(rejection)
        return false
    }

    private fun verticalScrollContainer(node: AccessibilityNodeInfo): Boolean {
        val actions = node.actionList
        val vertical = AccessibilityAction.ACTION_SCROLL_UP in actions || AccessibilityAction.ACTION_SCROLL_DOWN in actions
        val horizontal = AccessibilityAction.ACTION_SCROLL_LEFT in actions || AccessibilityAction.ACTION_SCROLL_RIGHT in actions
        return vertical || (node.isScrollable && !horizontal)
    }

    private fun menuButtons(root: AccessibilityNodeInfo, pkg: String, windowId: Int,
        requireStandardContainer: Boolean, commands: Set<String>? = null): List<MenuButton> {
        val matches = mutableListOf<MenuButton>()
        val customMenu = !requireStandardContainer && !TelegramCopyPolicy.supportsPackage(pkg)
        var visited = 0
        var truncated = false
        val label = android.content.res.Resources.getSystem().getString(android.R.string.copy)
        fun isCommandLabel(value: String): Boolean = commands?.contains(value.trim()) ?: TelegramCopyPolicy.isCopyLabel(value, label)
        // Older framework toolbars omit the container ID but identify their menu-item labels.
        val standardItems = if (requireStandardContainer)
            root.findAccessibilityNodeInfosByViewId(TelegramCopyPolicy.STANDARD_MENU_ITEM_ID) else emptyList()
        val hasStandardItems = try { standardItems.isNotEmpty() } finally { standardItems.forEach(::recycle) }
        fun visit(node: AccessibilityNodeInfo, nearestButton: AccessibilityNodeInfo?, depth: Int,
            insideStandardContainer: Boolean) {
            if (++visited > 80 || depth > 8) { truncated = true; return }
            if (!eligibleMenuNode(node, pkg, windowId)) return
            // Feed rows can expose the same commands as a menu; toolbars may overflow horizontally.
            if (customMenu && verticalScrollContainer(node)) {
                if (windowId == shownWindow) shownMenuMetadataMissing = false
                return
            }
            // Generic content events may leave a known menu's cached child labels empty.
            if (windowId == shownWindow && (node.isClickable || nearestButton != null) &&
                node.text.isNullOrBlank() && node.contentDescription.isNullOrBlank()) {
                if (!node.refresh() || !eligibleMenuNode(node, pkg, windowId)) return
            }
            val inside = insideStandardContainer ||
                node.viewIdResourceName == TelegramCopyPolicy.STANDARD_MENU_CONTAINER_ID
            val allowed = !requireStandardContainer || inside
            if (allowed && node.isClickable && !TelegramCopyPolicy.supportsButtonClass(node.className?.toString())) {
                probeRejections.add(MenuRejection.UNSUPPORTED_CONTROL)
            }
            var labels = if (allowed) listOfNotNull(node.text?.toString(),
                node.contentDescription?.toString()).filter { it.isNotBlank() } else emptyList()
            if (labels.any(::isCommandLabel)) {
                if (!node.refresh() || !eligibleMenuNode(node, pkg, windowId)) return
                labels = listOfNotNull(node.text?.toString(), node.contentDescription?.toString()).filter { it.isNotBlank() }
            }
            val button = if (allowed && node.isClickable && node.actionList.any {
                    it.id == AccessibilityNodeInfo.ACTION_CLICK
                } && TelegramCopyPolicy.supportsButtonClass(node.className?.toString())) node else nearestButton
            if (button != null && labels.isNotEmpty() && labels.all(::isCommandLabel) &&
                (!customMenu || commands != null || copyLabelsAgree(button)) &&
                matches.none { it.node == button }) {
                @Suppress("DEPRECATION")
                matches.add(MenuButton(AccessibilityNodeInfo.obtain(button),
                    MenuLabel(labels.first().trim(), !node.text.isNullOrBlank() && node.contentDescription.isNullOrBlank())))
            }
            for (index in 0 until node.childCount) {
                if (visited >= 80) { truncated = true; break }
                val child = node.getChild(index) ?: continue
                try { visit(child, button, depth + 1, inside) } finally { recycle(child) }
            }
        }
        try { visit(root, null, 0, hasStandardItems) } catch (failure: RuntimeException) {
            matches.forEach { recycle(it.node) }
            throw failure
        }
        if (truncated) {
            probeRejections.add(MenuRejection.TRUNCATED)
            matches.forEach { recycle(it.node) }
            return emptyList()
        }
        return matches
    }

    // Only corroborate a previously identified menu command. Never search message text for a hint.
    private fun commandHints(node: AccessibilityNodeInfo): List<CharSequence> = listOfNotNull(
        node.actionList.singleOrNull { it.id == AccessibilityNodeInfo.ACTION_CLICK }?.label,
        if (Build.VERSION.SDK_INT >= 28) node.tooltipText else null,
        if (Build.VERSION.SDK_INT >= 36) node.supplementalDescription else null,
    ).filterNot { it.isBlank() }

    private fun copyLabelsAgree(node: AccessibilityNodeInfo): Boolean {
        val systemCopy = service.getString(android.R.string.copy)
        return (listOfNotNull(node.text, node.contentDescription) + commandHints(node)).all {
            it.isBlank() || TelegramCopyPolicy.isCopyLabel(it.toString(), systemCopy)
        }
    }

    private fun indexedCopyButton(root: AccessibilityNodeInfo, original: AccessibilityNodeInfo, pkg: String, windowId: Int): MenuButton? {
        val verified = shownCopyLabel ?: return null
        val label = verified.value
        val hits = root.findAccessibilityNodeInfosByText(label)
        var local = emptyList<AccessibilityNodeInfo>()
        var liveLabel: AccessibilityNodeInfo? = null
        try {
            if (!original.refresh() || !eligibleMenuNode(original, pkg, windowId)) return null
            if (original.className?.toString() != shownCopyClass || shownCopyBounds.isEmpty ||
                Rect().also(original::getBoundsInScreen) != shownCopyBounds) return null
            if (!original.isClickable || original.actionList.none { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                return null
            if (!copyLabelsAgree(original)) return null
            // A popup can omit its items from the index while the original button still
            // exposes its own TextView. Require the same button in that child's live ancestry.
            if (hits.isEmpty() && verified.nativeTextOnly && original.text.isNullOrBlank() &&
                original.contentDescription.isNullOrBlank()) {
                local = original.findAccessibilityNodeInfosByText(label)
            }
            val matches = hits.ifEmpty { local }
            if (matches.isEmpty() && original.text.isNullOrBlank() &&
                original.contentDescription.isNullOrBlank() && commandHints(original).isEmpty()) {
                // Some providers omit the entire button from the popup tree and both indexes.
                // Its single label must still be live and explicitly identify Copy.
                if (original.childCount != 1) return null
                liveLabel = original.getChild(0) ?: return null
            }
            val hit = if (matches.isEmpty()) liveLabel ?: original else matches.singleOrNull() ?: return null
            fun originalButtonInMenu(node: AccessibilityNodeInfo, depth: Int, foundButton: Boolean): Boolean {
                if (depth > 8 || !eligibleMenuNode(node, pkg, windowId) || verticalScrollContainer(node)) return false
                if (!foundButton) {
                    if (!copyLabelsAgree(node) || node.isClickable && node != original) return false
                }
                if (node == original && (!node.isClickable || node.actionList.none { it.id == AccessibilityNodeInfo.ACTION_CLICK })) return false
                val found = foundButton || node == original
                if (node == root) return found
                val parent = node.parent ?: return false
                return try { originalButtonInMenu(parent, depth + 1, found) } finally { recycle(parent) }
            }
            if (!hit.refresh() || !originalButtonInMenu(hit, 0, false)) return null
            if (hit != original && !Rect.intersects(shownCopyBounds, Rect().also(hit::getBoundsInScreen)))
                return null
            if (hit.text.isNullOrBlank() && hit.contentDescription.isNullOrBlank()) {
                // A stale tooltip must not override native substring evidence such as “复制链接”.
                if (matches.isNotEmpty() && verified.nativeTextOnly) {
                    if (!hasExactNativeLabelLength(hit, label)) return null
                } else if (hit == original && commandHints(hit).isNotEmpty()) {
                    SelectionDiagnostics.trace(Trace.MENU_COPY_HINT)
                } else return null
            }
            if (hits.isEmpty() && hit != original) SelectionDiagnostics.trace(Trace.MENU_COPY_CHILD)
            @Suppress("DEPRECATION")
            return MenuButton(AccessibilityNodeInfo.obtain(original), verified)
        } finally {
            liveLabel?.let(::recycle)
            local.forEach(::recycle)
            hits.forEach(::recycle)
        }
    }

    private fun hasExactNativeLabelLength(node: AccessibilityNodeInfo, label: String): Boolean {
        if (node.className != "android.widget.TextView" && node.className != "android.widget.Button") return false
        val key = AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY
        if (key !in node.availableExtraData) return false
        val args = Bundle().apply { putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, 1) }
        fun refreshCharacter(index: Int): Boolean {
            args.putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, index)
            node.extras.remove(key)
            return node.refreshWithExtraData(key, args)
        }
        // Android's index also matches “复制链接”. TextView reports a slot even for a clipped
        // character, and omits the key for a start index beyond the end of the label.
        if (!refreshCharacter(label.lastIndex)) return false
        @Suppress("DEPRECATION")
        val last = node.extras.getParcelableArray(key)?.singleOrNull() as? RectF ?: return false
        return !last.isEmpty && RectF.intersects(RectF(shownCopyBounds), last) &&
            refreshCharacter(label.length) && !node.extras.containsKey(key)
    }

    private fun show(target: Target, explicit: Boolean = false) {
        val buttonMode = appRules.triggerMode(target.packageName) == AppRulesStore.TriggerMode.BUTTON
        val screen = screenBounds()
        val bounds = Rect(screen).apply { inset(dp(8), dp(8)) }
        val source = Rect(target.bounds).apply { inset(-dp(32), -dp(64)) }
        val protectedAreas = selection?.takeIf { it.windowId == target.hostWindowId }?.protectedAreas.orEmpty() +
            HaloSafeArea.selectionControlBounds(service, target.hostWindowId, target.windowId)
        val openHalo = explicit || radial != null || appRules.allowsAutomatic(target.packageName, true)
        if (!openHalo && !buttonMode) {
            return hide()
        }
        if (view != null && shownHost == target.hostWindowId && shownPackage == target.packageName &&
            (openHalo || shownWindow == target.windowId) &&
            shownFrame == bounds && shownCustomMenu == target.customMenu && (radial != null) == openHalo) {
            // Selection handles can replace the native toolbar without starting a new wheel.
            trackShownMenu(target)
            haloWindow?.updateProtectedAreas(protectedAreas)
            restoreDetachedWheel()
            return
        }
        hide(keepPress = explicit && target.windowId == shownWindow && target.hostWindowId == shownHost &&
            target.packageName == shownPackage)
        val context = HaloUi.localizedContext(service)
        val actions = appRules.actionsFor(target.packageName, ActionStore(context).allActions())
        if (actions.isEmpty()) {
            SelectionDiagnostics.trace(Trace.MENU_NO_ACTIONS)
            return
        }
        val root: View
        val params: WindowManager.LayoutParams
        var menu: RadialMenuView? = null
        var selectionWindow: SelectionHaloWindow? = null
        if (openHalo) {
            menu = RadialMenuView(context).apply {
                gtaModeEnabled = HaloAppearance.isGtaModeEnabled(service)
                // The original application still owns its exact selection. No clipboard read here.
                selectedText = ""
                selectionTextKnown = false
                setActions(actions)
                onActionSelected = { action -> if (radial === this && isShown) copyFromMenu(shownWindow, action) }
                onDismiss = { if (radial === this) {
                    SelectionDiagnostics.trace(Trace.HALO_USER_CLOSED)
                    dismissForSelection(reopenAfter = SystemClock.uptimeMillis())
                } }
            }
            val actionMenu = menu
            SourceAppControls.bind(actionMenu, target.packageName, target.hostWindowId) { actionMenu.onDismiss?.invoke() }
            val window = SelectionHaloWindow(context, manager, screen, source, menu, onOutsideTouch = {
                if (radial === actionMenu && detachedWheelBounds == null) {
                    if (pendingAction != null && sourceState() == SourceWindowState.State.PRESENT) dismissForSelection()
                    else schedule()
                }
            }, keyboardBounds = keyboardBounds(), keepActionTapsBounded = target.customMenu,
                allowCompactPlacement = target.customMenu || TelegramCopyPolicy.isChatApp(target.packageName))
            window.updateProtectedAreas(protectedAreas)
            selectionWindow = window
            if (explicit && !target.customMenu) window.expand()
            root = window.root
            params = window.params
            params.title = if (TelegramCopyPolicy.supportsPackage(target.packageName))
                "ActionHalo Telegram actions" else "ActionHalo selection menu actions"
        } else {
            root = HaloUi.button(context, context.getString(R.string.selection_open_halo)).apply {
                setOnClickListener {
                    if (view !== this || !isShown) return@setOnClickListener
                    if (!enabled || !canOperate(target.hostWindowId)) return@setOnClickListener hide()
                    val fresh = findTarget()
                    try {
                        if (fresh != null && fresh.windowId == target.windowId &&
                            fresh.hostWindowId == target.hostWindowId && fresh.packageName == target.packageName) {
                            show(fresh, explicit = true)
                        } else {
                            hide()
                            if (fresh != null) schedule()
                            else Toast.makeText(context, R.string.selection_unavailable_on_tap, Toast.LENGTH_SHORT).show()
                        }
                    } finally { fresh?.let { recycle(it.node) } }
                }
            }
            val helperFrame = HaloSafeArea.initialFrame(screen, source, dp(160), dp(8),
                HaloAppearance.InitialPosition.AUTO, keyboardBounds())
            val width = helperFrame.width()
            val label = root as android.widget.TextView
            val height = minOf(maxOf(dp(52), label.lineHeight + label.paddingTop + label.paddingBottom), helperFrame.height()).coerceAtLeast(1)
            params = WindowManager.LayoutParams(width, height, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT).apply {
                @Suppress("RtlHardcoded")
                gravity = Gravity.TOP or Gravity.LEFT
                x = helperFrame.left - screen.left
                y = helperFrame.top - screen.top
                title = "ActionHalo selection helper"
                if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            }
        }
        try {
            manager.addView(root, params)
            SelectionDiagnostics.trace(Trace.HALO_ATTACHED)
            view = root
            radial = menu
            haloWindow = selectionWindow
            trackShownMenu(target)
            shownHost = target.hostWindowId
            shownPackage = target.packageName
            shownCustomMenu = target.customMenu
            shownFrame = bounds
            TelegramCopyDiagnostics.record(if (menu != null) TelegramCopyDiagnostics.Stage.DIRECT_HALO_SHOWN
                else TelegramCopyDiagnostics.Stage.INITIAL_MENU_SHOWN)
        } catch (_: WindowManager.BadTokenException) {
            TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.LAUNCH_BLOCKED)
        } catch (_: SecurityException) {
            TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.LAUNCH_BLOCKED)
        }
    }

    private fun trackShownMenu(target: Target) {
        if (shownWindow != target.windowId) menuBoundToPress = false
        if (shownWindow != target.windowId) clearRangeVerifier()
        if (shownWindow != target.windowId) shownMenuSince = SystemClock.uptimeMillis()
        // A replacement popup can reuse the wheel, but never the press on the previous message.
        if (shownWindow >= 0 && shownWindow != target.windowId) radial?.beginInteractionSession()
        menuSource?.let { pressed ->
            if (pressed.node.windowId != target.hostWindowId || pressed.node.packageName?.toString() != target.packageName ||
                pressed.menuId != null && pressed.menuId != target.windowId ||
                pressed.menuId == null && !TelegramCopyPolicy.isRecentEvent(pressed.time, SystemClock.uptimeMillis())) {
                clearMenuSource()
            } else {
                if (pressed.menuId == null) menuBoundToPress = true
                pressed.menuId = target.windowId
                handler.removeCallbacks(expireLongPress)
            }
        }
        shownWindow = target.windowId
        shownMenuBounds = target.bounds
        val control = target.node.takeIf { target.customMenu || target.packageName == TelegramCopyPolicy.WECHAT_PACKAGE }
        shownCopyLabel = target.label
        shownCopyClass = control?.className?.toString()
        control?.getBoundsInScreen(shownCopyBounds)
        if (shownCopyControl == control) return
        shownCopyControl?.let(::recycle)
        @Suppress("DEPRECATION")
        shownCopyControl = control?.let { AccessibilityNodeInfo.obtain(it) }
    }

    /** A native selection can use its own verified Copy button when menu compatibility is enabled. */
    fun copyNativeSelectionFromMenu(hostWindowId: Int, sourcePackage: String, nodeId: Int, range: SelectionPolicy.Range): Boolean {
        if (!enabled || view != null || sourcePackage == TelegramCopyPolicy.WECHAT_PACKAGE) return false
        val target = findTarget() ?: return false
        return try {
            if (target.hostWindowId != hostWindowId || target.packageName != sourcePackage ||
                !target.refreshCopyButton()) return false
            val started = SystemClock.uptimeMillis()
            target.clickCopy().also { clicked ->
                if (clicked) {
                    consumed[target.windowId] = started
                    copiedSelection.remember(hostWindowId, target.windowId, nodeId, range, target.bounds)
                }
            }
        } catch (_: IllegalStateException) { false }
        catch (_: SecurityException) { false }
        finally { recycle(target.node) }
    }

    /** The source node is unavailable, but its previously identified menu can still copy the live selection. */
    fun performFromVerifiedNativeMenu(hostWindowId: Int, menuWindowId: Int, sourcePackage: String,
        action: HaloAction, wheel: RadialMenuView, requireNativeMatch: Boolean): Boolean {
        if (!enabled || view != null || menuWindowId < 0) return false
        val target = findTarget(hostWindowId, menuWindowId, sourcePackage, requireForegroundMenu = true) ?: return false
        return try {
            if (target.windowId != menuWindowId || target.hostWindowId != hostWindowId ||
                target.packageName != sourcePackage || !target.refreshCopyButton() ||
                action !in appRules.actionsFor(sourcePackage, ActionStore(wheel.context).allActions())) return false
            val knownSelection = wheel.selectedText.takeIf { wheel.selectionTextKnown && IncomingText.isUsable(it) }
            if (requireNativeMatch && knownSelection == null) return false
            if (sourcePackage == TelegramCopyPolicy.WECHAT_PACKAGE) {
                val bounds = wheelBounds(wheel) ?: return false
                // Transfer the native wheel to the same passive prompt as a menu-only selection.
                beforeCopy()
                trackShownMenu(target)
                shownPackage = sourcePackage
                shownHost = hostWindowId
                shownCustomMenu = target.customMenu
                beginWechatCopy(action, bounds, knownSelection)
                return true
            }
            dispatchMenuAction(target, action, wheelBounds(wheel), knownSelection, requireNativeMatch)
        } catch (_: IllegalStateException) { false }
        catch (_: SecurityException) { false }
        finally { recycle(target.node) }
    }

    private fun Target.refreshCopyButton(): Boolean =
        node.refresh() && node.windowId == windowId && node.packageName?.toString() == packageName &&
            TelegramCopyPolicy.supportsButtonClass(node.className?.toString()) &&
            node.isVisibleToUser && node.isEnabled && !node.isPassword && !node.isEditable &&
            (Build.VERSION.SDK_INT < 34 || !node.isAccessibilityDataSensitive) &&
            node.isClickable && node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK } &&
            (!customMenu || copyLabelsAgree(node))

    private fun Target.clickCopy(): Boolean {
        if (packageName == TelegramCopyPolicy.WECHAT_PACKAGE ||
            node.packageName?.toString() == TelegramCopyPolicy.WECHAT_PACKAGE) return false
        if (!node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return false
        if (!customMenu) return true
        // A popup that stays open after Copy may offer Dismiss on its menu container.
        fun dismissContainer(container: AccessibilityNodeInfo?, depth: Int) {
            if (container == null) return
            try {
                if (!container.refresh() || container.windowId != windowId || container.packageName?.toString() != packageName ||
                    !container.isEnabled || !container.isVisibleToUser || container.isEditable || container.isPassword ||
                    (Build.VERSION.SDK_INT >= 34 && container.isAccessibilityDataSensitive)) return
                if (AccessibilityAction.ACTION_DISMISS in container.actionList) {
                    container.performAction(AccessibilityNodeInfo.ACTION_DISMISS)
                } else if (depth < 8) dismissContainer(container.parent, depth + 1)
            } finally { recycle(container) }
        }
        try {
            if (node.refresh()) dismissContainer(node.parent, 1)
        } catch (_: IllegalStateException) { /* Copy may have already removed the popup. */ }
        catch (_: SecurityException) { /* The source may no longer be accessible. */ }
        return true
    }

    private fun copyFromMenu(expectedWindow: Int, action: HaloAction) {
        if (!enabled || !canOperate(shownHost) || expectedWindow != shownWindow) return hide()
        if (shownPackage == TelegramCopyPolicy.WECHAT_PACKAGE) {
            if (manualCopy != null) return
            SelectionDiagnostics.beginWechatAction()
            val pkg = TelegramCopyPolicy.WECHAT_PACKAGE
            if (!appRules.hasMenuConsent(pkg) || !appRules.allowsButton(pkg, true) ||
                action !in appRules.actionsFor(pkg, ActionStore(HaloUi.localizedContext(service)).allActions()))
                return dismissForSelection()
            // Read only the live, authorized selection. Never invoke a WeChat command.
            if (performFromSource(action)) return
            val bounds = wheelBounds() ?: return hide()
            return beginWechatCopy(action, bounds)
        }
        if (pendingAction == null) {
            declinedSourceCommands.clear()
            menuClickDeclined = false
        }
        when (sourceState()) {
            SourceWindowState.State.OBSCURED -> return deferAction(action)
            SourceWindowState.State.REPLACED -> return deferAction(action)
            SourceWindowState.State.PRESENT -> Unit
        }
        val target = findTarget(requireForegroundMenu = pendingAction != null || chatMenu, lookupHiddenLabel = true)
        try {
            if (target == null) {
                if (!performFromSource(action)) deferAction(action, uncoverMenu = true)
                return
            }
            if (action !in appRules.actionsFor(target.packageName, ActionStore(HaloUi.localizedContext(service)).allActions())) {
                dismissForSelection()
                TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.REQUEST_EXPIRED)
                return
            }
            if (target.windowId != expectedWindow || target.hostWindowId != shownHost ||
                target.packageName != shownPackage) return dismissForSelection()
            val samePopup = chatMenu && target.customMenu == shownCustomMenu
            if (chatMenu && !samePopup) return dismissForSelection()
            if (samePopup && target.bounds != shownMenuBounds && !verifiedMenuShift(target)) {
                SelectionDiagnostics.trace(Trace.MENU_SOURCE_CHANGED)
                hide()
                show(target, explicit = true)
                radial?.showActionError(R.string.selection_menu_moved)
                return
            }
            // Prefer the exact authorized fragment over a button that might copy a whole message.
            // An explicit Copy still uses the application's own command whenever possible.
            if (samePopup && (action.type != ActionType.COPY || menuClickDeclined)) {
                val declined = declinedSourceCommands.size
                if (performFromSource(action, target.bounds)) return
                if (menuClickDeclined) {
                    offerManualCopy(requireUnreadableRoot = false)
                    return
                }
                // A rejected provider action can rebuild the popup. Reacquire its label,
                // ancestry and foreground window before trying the menu command.
                if (declinedSourceCommands.size != declined) return deferAction(action, uncoverMenu = true)
            }
            if (!target.refreshCopyButton()) {
                if (samePopup) {
                    if (!performFromSource(action) && !offerManualCopy(requireUnreadableRoot = false))
                        deferAction(action, uncoverMenu = true)
                    return
                }
                if (sourceState() != SourceWindowState.State.PRESENT) return deferAction(action)
                copyFailed()
                return
            }
            if (waitingForPressedNode && !pendingPressReady(refreshedPress())) return
            if (dispatchMenuAction(target, action, wheelBounds())) return
            if (!samePopup) return copyFailed()
            menuClickDeclined = true
            SelectionDiagnostics.trace(Trace.MENU_CLICK_DECLINED)
            // Some controls expose a usable message action only after refusing ACTION_CLICK.
            if (!performFromSource(action)) deferAction(action, uncoverMenu = true)
        } catch (_: IllegalStateException) { copyFailed() }
        catch (_: SecurityException) { copyFailed() }
        finally { target?.let { recycle(it.node) } }
    }

    private fun verifiedMenuShift(target: Target): Boolean {
        val original = shownMenuBounds ?: return false
        if (!target.customMenu || target.node != shownCopyControl || target.label != shownCopyLabel ||
            target.node.className?.toString() != shownCopyClass || target.bounds.width() != original.width() ||
            target.bounds.height() != original.height()) return false
        val dx = target.bounds.left - original.left
        val dy = target.bounds.top - original.top
        if (kotlin.math.hypot(dx.toDouble(), dy.toDouble()) > touchSlop ||
            Rect(shownCopyBounds).apply { offset(dx, dy) } != Rect().also(target.node::getBoundsInScreen)) return false
        // Compare against the original popup, even across repeated retries. A sequence of
        // small shifts must not carry a pending action over to another message.
        val selected = selection?.takeIf { it.windowId == shownHost } ?: return false
        if (pendingAction != null && pendingSelection != SelectionRange(selected.nodeId, selected.range)) return false
        val retained = menuSource ?: rangeVerifier ?: return false
        val node = retained.node
        if (retained.menuId != shownWindow || retained.range != selected.range || node.hashCode() != selected.nodeId ||
            !node.refresh() || !validSource(node, target.packageName) ||
            node.className?.toString() != retained.className || node.viewIdResourceName != retained.viewId ||
            Rect().also(node::getBoundsInScreen) != retained.bounds) return false
        val start = node.textSelectionStart
        val end = node.textSelectionEnd
        return SelectionPolicy.range(maxOf(start, end), start, end) == selected.range
    }

    private fun clearRangeVerifier() {
        rangeVerifier?.node?.let(::recycle)
        rangeVerifier = null
    }

    private fun clearMenuSource() {
        clearRangeVerifier()
        handler.removeCallbacks(expireLongPress)
        menuSource?.bubble?.node?.let(::recycle)
        menuSource?.node?.let(::recycle)
        menuSource = null
    }

    private fun performFromSource(action: HaloAction, popup: Rect? = shownMenuBounds): Boolean = try {
        popup != null && performFromCurrentSource(action, popup)
    } catch (_: IllegalStateException) { false }
    catch (_: SecurityException) { false }

    private fun performFromCurrentSource(action: HaloAction, popup: Rect): Boolean {
        val pkg = shownPackage ?: return false
        if (!shownMenuMetadataMissing || probeRejections.any { it != MenuRejection.HIDDEN }) return false
        val windows = service.windows
        val foreground = try {
            SourceWindowState.isForegroundMenu(windows, shownWindow, pkg, shownHost) &&
                windows.firstOrNull { it.id == shownWindow }?.let { Rect().also(it::getBoundsInScreen) == popup } == true
        } finally { windows.forEach(::recycleWindow) }
        if (!foreground) return false
        if (action !in appRules.actionsFor(pkg, ActionStore(HaloUi.localizedContext(service)).allActions())) {
            dismissForSelection()
            TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.REQUEST_EXPIRED)
            return true
        }
        val current = refreshedPress()
        if (menuSource?.bubble != null && current == null) {
            SelectionDiagnostics.trace(Trace.MENU_SOURCE_CHANGED)
            dismissForSelection()
            return true
        }
        if (waitingForPressedNode && !pendingPressReady(current)) return true
        val pressed = current?.takeIf { it.node.isVisibleToUser }
        if (pendingFirstRange != null && pressed?.range != pendingFirstRange) return false
        if (pressed != null) {
            val node = pressed.node
            val start = node.textSelectionStart
            val end = node.textSelectionEnd
            if (!validSource(node, pkg) || node.className?.toString() != pressed.className ||
                node.viewIdResourceName != pressed.viewId || Rect().also(node::getBoundsInScreen) != pressed.bounds ||
                pressed.range != null && pressed.range != SelectionPolicy.range(maxOf(start, end), start, end)) {
                SelectionDiagnostics.trace(Trace.MENU_SOURCE_CHANGED)
                dismissForSelection()
                return true
            }
            if (performLiveSelection(node, action)) return true
            // The child can supply only the live fragment, never a new Copy command.
            if (pendingFirstRange != null || pressed.bubble != null) return false
        }
        // A container can advertise Copy while its dropdown anchor exposes the precise
        // range. Resolve that range before requesting any clipboard write.
        val message = pressed?.node
        val handled = withCurrentMenuAnchor(service, shownHost, shownWindow, pkg) { anchor ->
            if (!validSource(anchor, pkg) || anchor == message ||
                selection?.let { it.windowId == shownHost && it.nodeId != anchor.hashCode() } == true) {
                return@withCurrentMenuAnchor false
            }
            performLiveSelection(anchor, action) ||
                (message != null && copyUsingSourceNode(message, action, pkg, popup)) ||
                copyUsingSourceNode(anchor, action, pkg, popup)
        }
        return handled || message != null && copyUsingSourceNode(message, action, pkg, popup)
    }

    private fun validSource(node: AccessibilityNodeInfo, pkg: String): Boolean =
        node.windowId == shownHost && node.packageName?.toString() == pkg && node.isVisibleToUser &&
            node.isEnabled && !node.isPassword && !node.isEditable &&
            (Build.VERSION.SDK_INT < 34 || !node.isAccessibilityDataSensitive)

    private fun copyUsingSourceNode(node: AccessibilityNodeInfo, action: HaloAction, pkg: String, popup: Rect): Boolean {
        if (pkg == TelegramCopyPolicy.WECHAT_PACKAGE || node.packageName?.toString() == TelegramCopyPolicy.WECHAT_PACKAGE)
            return false
        if (!validSource(node, pkg) ||
            node.textSelectionStart >= 0 && node.textSelectionStart == node.textSelectionEnd) return false
        val actions = node.actionList
        val systemCopy = service.getString(android.R.string.copy)
        val standard = actions.singleOrNull { it.id == AccessibilityNodeInfo.ACTION_COPY }
        val copyId = if (standard != null) {
            val label = standard.label?.toString()
            if (!label.isNullOrBlank() && !TelegramCopyPolicy.isCopyLabel(label, systemCopy)) return false
            standard.id
        } else TelegramCopyPolicy.customCopyActionId(actions.map { it.id to it.label?.toString() }, systemCopy)
            ?: return false
        val command = node.hashCode() to copyId
        if (command in declinedSourceCommands) return false
        val source = AssistedCopySource(shownHost, pkg, shownWindow, verifiedMenuBounds = popup)
        val handled = dispatchCopy(source, popup, action, wheelBounds()) {
            SelectionDiagnostics.trace(if (copyId == AccessibilityNodeInfo.ACTION_COPY)
                Trace.MENU_SOURCE_COPY else Trace.MENU_CUSTOM_COPY)
            node.performAction(copyId)
        }
        if (!handled) {
            declinedSourceCommands.add(command)
            SelectionDiagnostics.trace(Trace.MENU_SOURCE_DECLINED)
        }
        return handled
    }

    private fun dispatchMenuAction(target: Target, action: HaloAction, menuBounds: Rect?, knownSelection: String? = null,
        requireNativeMatch: Boolean = false): Boolean {
        val source = AssistedCopySource(target.hostWindowId, target.packageName, target.windowId, knownSelection,
            target.bounds.takeIf { knownSelection != null || target.customMenu }, requireNativeMatch = requireNativeMatch)
        return dispatchCopy(source, target.bounds, action, menuBounds) { target.clickCopy() }
    }

    private fun dispatchCopy(source: AssistedCopySource, popupBounds: Rect, action: HaloAction, menuBounds: Rect?,
        performCopy: () -> Boolean): Boolean {
        if (source.packageName == TelegramCopyPolicy.WECHAT_PACKAGE) return false
        val menuId = checkNotNull(source.menuWindowId)
        try {
            val startedUptime = SystemClock.uptimeMillis()
            val startedWall = System.currentTimeMillis()
            // Keep the verified selection until one command accepts this tap. Do not retry
            // an accepted command, including when its clipboard write is delayed.
            if (!performCopy()) return false
            val finishedWall = System.currentTimeMillis()
            consumed[menuId] = startedUptime
            hide()
            beforeCopy()
            TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.DIRECT_ACTION_TAPPED)
            val selected = selection?.takeIf { it.windowId == source.hostWindowId }
            copiedSelection.remember(source.hostWindowId, menuId, selected?.nodeId, selected?.range, popupBounds)
            // Plain Copy is already complete in the source app; only further actions need a snapshot.
            if (action.type == ActionType.COPY && !HaloAppearance.keepAfterCopy(service, action)) {
                TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.ACTION_DISPATCHED)
            } else {
                copied(startedUptime, startedWall, finishedWall, action, source, menuBounds)
            }
        } catch (_: IllegalStateException) { copyFailed() }
        catch (_: SecurityException) { copyFailed() }
        return true
    }

    private fun performLiveSelection(node: AccessibilityNodeInfo, action: HaloAction): Boolean {
        val pkg = shownPackage ?: return false
        if (!nativeSelectionEnabled(pkg)) return false
        val start = node.textSelectionStart
        val end = node.textSelectionEnd
        val range = SelectionPolicy.range(maxOf(start, end), start, end) ?: return false
        val text = SelectionPolicy.selectedText(node.text, range) ?: return false
        val source = AssistedCopySource(shownHost, pkg, shownWindow, selectionReadOnTap = text)
        val bounds = wheelBounds()
        val started = SystemClock.uptimeMillis()
        val wall = System.currentTimeMillis()
        consumed[shownWindow] = started
        copiedSelection.remember(shownHost, shownWindow, node.hashCode(), range, shownMenuBounds)
        hide()
        beforeCopy()
        SelectionDiagnostics.trace(Trace.MENU_SOURCE_SELECTION_READ)
        copied(started, wall, wall, action, source, bounds)
        return true
    }

    private fun wheelBounds(wheel: RadialMenuView? = radial): Rect? = detachedWheelBounds ?: wheel?.let { menu ->
        val origin = IntArray(2).also(menu::getLocationOnScreen)
        Rect(origin[0], origin[1], origin[0] + menu.width, origin[1] + menu.height)
    }

    private fun restoreDetachedWheel() {
        if (pendingAction != null || detachedWheelBounds == null) return
        val window = haloWindow ?: return
        detachedWheelBounds = null
        try {
            manager.addView(window.root, window.params)
        } catch (_: WindowManager.BadTokenException) { copyFailed() }
        catch (_: SecurityException) { copyFailed() }
    }

    private fun deferAction(action: HaloAction, uncoverMenu: Boolean = chatMenu) {
        val firstAttempt = pendingAction == null
        if (firstAttempt) {
            waitingForPressedNode = chatMenu && menuSource?.menuId == shownWindow
            pendingSelection = selection?.takeIf { it.windowId == shownHost }?.let { SelectionRange(it.nodeId, it.range) }
            pendingActionStartedUptime = SystemClock.uptimeMillis()
            pendingActionReadyUptime = 0L
            if (waitingForSource) {
                // An explicit choice starts its own deadline even if the menu was already unreadable.
                handler.removeCallbacks(sourceTimeout)
                handler.postAtTime(sourceTimeout, pendingActionStartedUptime + SOURCE_TIMEOUT_MS)
            }
        }
        pendingAction = action
        val window = haloWindow
        val bounds = if (firstAttempt && uncoverMenu && window?.root?.isAttachedToWindow == true) wheelBounds() else null
        if (firstAttempt) handler.postAtTime(showWaitingPrompt, pendingActionStartedUptime + WAITING_PROMPT_DELAY_MS)
        window?.releaseInteractionSurface()
        waitForSource()
        if (bounds != null && window != null) {
            // Keep the popup uncovered through every retry. A fresh selection can show the wheel again.
            detachedWheelBounds = bounds
            try { manager.removeViewImmediate(window.root) } catch (_: IllegalArgumentException) { return copyFailed() }
            SelectionDiagnostics.trace(Trace.MENU_UNCOVERED)
            schedule()
        } else if (sourceState() == SourceWindowState.State.REPLACED) schedule()
    }

    private fun beginWechatCopy(action: HaloAction, bounds: Rect, expected: String? = null) {
        val pkg = TelegramCopyPolicy.WECHAT_PACKAGE
        val windows = service.windows
        try {
            val menu = windows.firstOrNull { it.id == shownWindow } ?: return dismissForSelection()
            if (!SourceWindowState.isForegroundMenu(windows, shownWindow, pkg, shownHost))
                return dismissForSelection()
            shownMenuBounds = Rect().also(menu::getBoundsInScreen)
        } finally { windows.forEach(::recycleWindow) }
        finishWaiting()
        pendingAction = action
        pendingActionStartedUptime = SystemClock.uptimeMillis()
        detachedWheelBounds = bounds
        haloWindow?.let { window ->
            window.releaseInteractionSurface()
            if (window.root.isAttachedToWindow) {
                try { manager.removeViewImmediate(window.root) } catch (_: IllegalArgumentException) { return hide() }
                SelectionDiagnostics.trace(Trace.MENU_UNCOVERED)
            }
        }
        handler.postAtTime(sourceTimeout, pendingActionStartedUptime + SOURCE_TIMEOUT_MS)
        if (!offerManualCopy(requireUnreadableRoot = false, expected = expected)) dismissForSelection()
    }

    // Some menus dismiss synchronously inside the click handler, losing TYPE_VIEW_CLICKED.
    // Require a new touch while the prompt was visible, removal of that exact popup,
    // the original host still in front and a fresh plain-text write within the same tap.
    private fun onOriginalMenuClosed(manual: ManualCopy, closed: Long) {
        if (manual.source.packageName != TelegramCopyPolicy.WECHAT_PACKAGE || manual.pendingReview != null) return
        SelectionDiagnostics.trace(Trace.MANUAL_MENU_CLOSED)
        val down = manual.touchUptime
        if (down < manual.offeredUptime || closed - down !in 0..500L ||
            !TelegramCopyPolicy.isRecentEvent(closed, SystemClock.uptimeMillis())) return
        val tap = System.currentTimeMillis() - (SystemClock.uptimeMillis() - down)
        val continuation = Runnable {
            if (manualCopy !== manual || manual.touchUptime != down ||
                SourceWindowState.read(service, shownWindow) == SourceWindowState.State.PRESENT ||
                !SourceWindowState.isForegroundSource(service, manual.source)) return@Runnable
            // A write that arrived after dismissal, during the settling delay, is unrelated.
            manual.continueAfterCopy(tap - 1, tap, tap + (closed - down))
        }
        manual.pendingReview = continuation
        handler.postDelayed(continuation, COPY_CLICK_SETTLE_MS)
    }

    private fun reviewVerifiedCopy(event: AccessibilityEvent, manual: ManualCopy) {
        SelectionDiagnostics.trace(Trace.MANUAL_COPY_CLICK)
        val now = SystemClock.uptimeMillis()
        if (event.eventTime < manual.offeredUptime || !TelegramCopyPolicy.isRecentEvent(event.eventTime, now) ||
            manual.pendingReview != null) return
        val original = shownCopyControl ?: return
        val pkg = shownPackage ?: return
        val tapWall = System.currentTimeMillis() - (now - event.eventTime)
        val wechat = pkg == TelegramCopyPolicy.WECHAT_PACKAGE
        val clicked = event.source
        try {
            if (clicked != null && clicked != original) return
            if (clicked != null && clicked.refresh()) {
                if (!eligibleMenuNode(clicked, pkg, shownWindow) ||
                    !clicked.isClickable || clicked.className?.toString() != shownCopyClass ||
                    shownCopyBounds.isEmpty || Rect().also(clicked::getBoundsInScreen) != shownCopyBounds ||
                    !copyLabelsAgree(clicked)) return
            } else {
                // Dismissal may invalidate the source before its labelled click arrives.
                // Dismissal alone never authorizes a read. Require this prompt's original
                // popup, package and command class, and the original host back in front.
                if (!wechat || event.className?.toString() != shownCopyClass ||
                    SourceWindowState.read(service, shownWindow) == SourceWindowState.State.PRESENT ||
                    !SourceWindowState.isForegroundSource(service, manual.source)) return
            }
        } finally { clicked?.let(::recycle) }
        SelectionDiagnostics.trace(Trace.MANUAL_COPY_VERIFIED)
        val down = manual.touchUptime
        // When the platform only reports a click, earlier writes still require review.
        val touchedAt = if (wechat && down in manual.offeredUptime..event.eventTime)
            tapWall - (event.eventTime - down) else null
        val after = maxOf(tapWall - COPY_EVENT_SKEW_MS, (touchedAt ?: 0L) - 1)
        val review = Runnable {
            if (manualCopy === manual && manual.touchUptime == down)
                manual.continueAfterCopy(after, touchedAt ?: tapWall.takeIf { wechat }, null)
        }
        manual.pendingReview = review
        handler.postDelayed(review, COPY_CLICK_SETTLE_MS)
    }

    private fun recordManualFallback(pkg: String) {
        if (pkg == TelegramCopyPolicy.WECHAT_PACKAGE)
            SelectionDiagnostics.recordWechatFallback()
        SelectionDiagnostics.trace(Trace.MANUAL_COPY_OFFERED)
        val readOff = pkg == TelegramCopyPolicy.WECHAT_PACKAGE && !service
            .getSharedPreferences(HaloAppearance.SETTINGS_NAME, Context.MODE_PRIVATE)
            .getBoolean("accessibility_consent", false)
        TelegramCopyDiagnostics.record(if (readOff) TelegramCopyDiagnostics.Stage.WECHAT_READ_OFF
            else TelegramCopyDiagnostics.Stage.MANUAL_REQUIRED)
    }

    private fun offerManualCopy(requireUnreadableRoot: Boolean, expected: String? = null): Boolean {
        val action = pendingAction ?: return false
        val wheel = detachedWheelBounds ?: return false
        val menu = shownMenuBounds ?: return false
        val pkg = shownPackage ?: return false
        if (probeRejections.any { it != MenuRejection.HIDDEN }) return false
        val age = SystemClock.uptimeMillis() - pendingActionStartedUptime
        if (age >= SOURCE_TIMEOUT_MS) return false
        val wechat = pkg == TelegramCopyPolicy.WECHAT_PACKAGE
        val source = AssistedCopySource(shownHost, pkg, shownWindow, knownSelection = expected, verifiedMenuBounds = menu,
            manualDeadlineUptime = pendingActionStartedUptime + SOURCE_TIMEOUT_MS)
        if (!SourceWindowState.isForegroundSource(service, source, allowUnreadableMenu = true)) return false
        // An unpublished root may also hide the host. Only the original foreground popup may wait here.
        if (requireUnreadableRoot && (SourceWindowState.read(service, shownWindow) != SourceWindowState.State.PRESENT ||
                SourceWindowState.isForegroundSource(service, source))) return false
        if (!wechat && age < MANUAL_OFFER_DELAY_MS) return true
        if (action.type == ActionType.COPY && !HaloAppearance.keepAfterCopy(service, action)) {
            // The source finishes plain Copy itself. No clipboard read or review is needed.
            recordManualFallback(pkg)
            dismissForSelection()
            val context = HaloUi.localizedContext(service)
            Toast.makeText(context, R.string.manual_copy_only, Toast.LENGTH_SHORT).show()
            return true
        }
        val offeredWall = System.currentTimeMillis()
        val offeredUptime = SystemClock.uptimeMillis()
        fun continueAfterCopy(after: Long, tapWall: Long?, closedAt: Long?) {
            if (manualCopy?.source === source) {
                val confirmed = SystemClock.uptimeMillis()
                val confirmedWall = minOf(System.currentTimeMillis(), closedAt ?: Long.MAX_VALUE)
                if (confirmed - pendingActionStartedUptime >= SOURCE_TIMEOUT_MS || !enabled || !canOperate(shownHost) ||
                    SourceWindowState.hasDifferentForegroundApp(service, source) ||
                    action !in appRules.actionsFor(pkg, ActionStore(HaloUi.localizedContext(service)).allActions())) {
                    SelectionDiagnostics.trace(Trace.MANUAL_COPY_SOURCE_LOST)
                    dismissForSelection()
                } else {
                    val selected = selection?.takeIf { it.windowId == shownHost }
                    consumed[shownWindow] = confirmed
                    copiedSelection.remember(shownHost, shownWindow, selected?.nodeId, selected?.range, menu)
                    dismissForSelection()
                    beforeCopy()
                    SelectionDiagnostics.trace(Trace.MANUAL_COPY_CONFIRMED)
                    copied(confirmed, maxOf(offeredWall, after), confirmedWall, action,
                        source.copy(wechatCopyTapWall = tapWall), wheel)
                }
            }
        }
        val onTouch: ((Long) -> Unit)? = if (!wechat) null else { down ->
            manualCopy?.takeIf { it.source === source && down >= it.offeredUptime }?.let {
                SelectionDiagnostics.trace(Trace.MANUAL_COPY_TOUCH)
                it.touchUptime = down
            }
        }
        val prompt = ManualMenuCopyPrompt.show(service, screenBounds(), menu, action, onTouch, onContinue = {
            continueAfterCopy(offeredWall, null, null)
        }, onCancel = {
            if (manualCopy?.source === source) {
                SelectionDiagnostics.trace(Trace.MANUAL_COPY_CANCELLED)
                dismissForSelection()
            }
        }) ?: run {
            // A compact screen may fit the progress row but not the confirmation sheet.
            sourceTimeout.run()
            return true
        }
        manualCopy = ManualCopy(source, prompt, offeredUptime, ::continueAfterCopy)
        clearWaitingPrompt()
        recordManualFallback(pkg)
        return true
    }

    private fun copyFailed() {
        hide()
        TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.COPY_ACTION_FAILED)
        Toast.makeText(service, R.string.telegram_copy_assist_failed, Toast.LENGTH_SHORT).show()
    }

    private fun waitForSource() {
        if (!waitingForSource) {
            waitingForSource = true
            // Some chat menus restore their accessibility labels without sending another event.
            handler.postDelayed(retryWaitingSource, 500)
            handler.postDelayed(sourceTimeout, SOURCE_TIMEOUT_MS)
        }
    }

    private fun clearWaitingPrompt() {
        handler.removeCallbacks(showWaitingPrompt)
        waitingPrompt?.dismiss()
        waitingPrompt = null
    }

    private fun finishWaiting() {
        pendingSelection = null
        pendingFirstRange = null
        waitingForPressedNode = false
        rangeAheadOfEvent = null
        clearWaitingPrompt()
        declinedSourceCommands.clear()
        menuClickDeclined = false
        handler.removeCallbacks(retryWaitingSource)
        handler.removeCallbacks(sourceTimeout)
        waitingForSource = false
    }

    private fun dismissForSelection(reopenAfter: Long? = null) {
        val range = selection?.takeIf { it.windowId == shownHost }?.let { SelectionRange(it.nodeId, it.range) }
        dismissed[shownWindow] = Dismissal(shownHost, range, reopenAfter)
        hide()
    }

    private fun hide(keepPress: Boolean = false) {
        hostScroll.clear()
        clearRangeVerifier()
        val prompt = manualCopy?.prompt
        manualCopy?.pendingReview?.let(handler::removeCallbacks)
        manualCopy = null
        prompt?.dismiss()
        handler.removeCallbacks(checkManualSource)
        detachedWheelBounds = null
        finishWaiting()
        pendingAction = null
        val old = view
        if (old == null && shownWindow < 0) return
        if (!keepPress && menuSource?.menuId != null) clearMenuSource()
        SelectionDiagnostics.trace(Trace.HALO_DETACHED)
        old?.setOnTouchListener(null)
        view = null
        radial?.apply {
            selectedText = ""
            onActionSelected = null
            onDismiss = null
            onInteractionStarted = null
        }
        radial = null
        haloWindow = null
        shownWindow = -1
        shownMenuBounds = null
        shownCopyControl?.let(::recycle)
        shownCopyControl = null
        shownCopyLabel = null
        shownHost = -1
        shownPackage = null
        shownFrame = null
        if (old != null && (old.isAttachedToWindow || old.parent != null)) {
            try { manager.removeViewImmediate(old) } catch (_: IllegalArgumentException) { }
        }
    }

    private fun keyboardBounds(): List<Rect> {
        val windows = service.windows
        return try {
            windows.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }.map { Rect().also(it::getBoundsInScreen) }
        } finally { windows.forEach(::recycleWindow) }
    }

    private fun dp(value: Int): Int = HaloUi.dp(service, value)
    private companion object {
        const val MENU_SETTLE_MS = 260L
        const val WAITING_PROMPT_DELAY_MS = 400L
        const val MANUAL_OFFER_DELAY_MS = 2_500L
        const val COPY_EVENT_SKEW_MS = 200L
        const val COPY_CLICK_SETTLE_MS = 120L
        const val SOURCE_TIMEOUT_MS = 30_000L
    }
    @Suppress("DEPRECATION")
    private fun recycle(node: AccessibilityNodeInfo) { if (Build.VERSION.SDK_INT < 33) node.recycle() }
    @Suppress("DEPRECATION")
    private fun recycleWindow(window: AccessibilityWindowInfo) { if (Build.VERSION.SDK_INT < 33) window.recycle() }
}
