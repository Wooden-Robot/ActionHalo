package com.actionhalo.android

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.view.Gravity
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.app.KeyguardManager
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import java.lang.ref.WeakReference

/** Selection observer. Clipboard reads require a visible window with real input focus. */
class SelectionAccessibilityService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private val settings by lazy { getSharedPreferences(SETTINGS_NAME, MODE_PRIVATE) }
    private val appRules by lazy { AppRulesStore(this) }
    private val rulesPreferences by lazy { getSharedPreferences(AppRulesStore.PREFERENCES, MODE_PRIVATE) }
    private var selectionHelper: View? = null
    private val windowManager by lazy { getSystemService(WindowManager::class.java) }
    private var pending: PendingSelection? = null
    private var overlay: RadialMenuView? = null
    private var overlayRoot: View? = null
    private var overlayWindow: SelectionHaloWindow? = null
    private var selectionToolbarWindowId: Int? = null
    private var claimedSelectionMenuId: Int? = null
    private var overlaySelection: PendingSelection? = null
    private var deferredSelectionAction: HaloAction? = null
    private var selectionObscured = false
    private var holdingCopiedText = false
    private var copiedSelectionEnded = false
    private val copyTimeout = Runnable { dismissCurrentSelection() }
    private val sourceTimeout = Runnable {
        if (deferredSelectionAction != null) Toast.makeText(this, R.string.copy_probe_expired, Toast.LENGTH_SHORT).show()
        clearSelection()
    }
    private var lastSelection: SelectionKey? = null
    private var selectionPrimedOnly = false
    private var scrollDismissedAt: Long? = null
    private var userDismissedAt: Long? = null
    private var listenersRegistered = false
    private var lastCopyEventUptime = 0L
    // Short-lived window IDs and times only: no node contents, app names, or clipboard history.
    private val copyWindowOpenedAt = linkedMapOf<Int, Long>()
    private val clipboardHaloOverlay by lazy {
        ClipboardHaloOverlay(this, canOperate = { source ->
            screenAvailable() && copyMenuEnabled() && appRules.hasMenuConsent(source.packageName) &&
                (source.selectionReadOnTap == null || nativeSelectionEnabled(source.packageName))
        })
    }
    private val telegramCopyAssistant by lazy {
        TelegramCopyAssistant(this, ::availableScreenBounds,
            // Only a real selection event or a shown native entry owns the interaction.
            { menuHost -> screenAvailable() && copyMenuEnabled() && !clipboardHaloOverlay.isShowing &&
                pending?.blocksMenu != true && overlay == null && selectionHelper == null &&
                (lastSelection == null || selectionPrimedOnly || scrollDismissedAt != null && lastSelection?.windowId != menuHost) },
            ::clearSelection, ::openAssistedCopy, ::nativeSelectionEnabled)
    }

    private data class SelectionKey(
        val packageName: String,
        val windowId: Int,
        val nodeId: Int,
        val range: SelectionPolicy.Range,
    )

    private data class PendingSelection(
        val source: AccessibilityNodeInfo,
        val key: SelectionKey,
        val requestedSelection: Boolean = false,
        val requireLiveRange: Boolean = false,
        var scrolledAt: Long? = null,
    ) {
        val blocksMenu: Boolean get() = !requireLiveRange || scrolledAt != null
    }

    private val showPending = Runnable { presentPendingSelection() }
    private val resumeSelection = Runnable {
        val shown = overlay ?: return@Runnable
        val selected = overlaySelection ?: return@Runnable
        if (selectionStillValid(shown.selectedText) &&
            SourceWindowState.read(this, selected.key.windowId) == SourceWindowState.State.PRESENT &&
            (selectionToolbarWindowId == null || HaloSafeArea.selectionToolbarWindowId(this, selected.key.windowId) != null)) {
            overlayWindow?.resumeSelection()
        }
    }
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AUTO_POPUP_KEY || key == CONSENT_KEY) {
            handler.post { clearSelection(); telegramCopyAssistant.clear(); clipboardHaloOverlay.dismiss() }
        } else if (key == null || key == TelegramCopyPolicy.SETTING || key == TelegramCopyPolicy.STANDARD_MENU_SETTING) {
            // Preference listeners run on the main thread; cancel before changing authorization.
            clearSelection()
            copyWindowOpenedAt.clear()
            telegramCopyAssistant.clear()
            clipboardHaloOverlay.dismiss()
            updateMenuAccess()
        } else if (HaloAppearance.isAppearanceKey(key)) {
            handler.post { clearSelection(); telegramCopyAssistant.clear(); clipboardHaloOverlay.dismiss() }
        }
    }
    private val rulesListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        clearSelection()
        telegramCopyAssistant.clear()
        clipboardHaloOverlay.dismiss()
        if (key == null || key == AppRulesStore.WECHAT_MENU_SETTING) updateMenuAccess()
    }
    private fun updateMenuAccess() {
        telegramCopyAssistant.setEnabled(settings.getBoolean(TelegramCopyPolicy.SETTING, false),
            appRules.hasStandardMenuConsent())
    }
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                AccessibilityHealthDiagnostics.recordScreenOff(this@SelectionAccessibilityService)
                AppRulesStore.clearVisitPauses()
                clearSelection()
                copyWindowOpenedAt.clear()
                telegramCopyAssistant.clear()
                clipboardHaloOverlay.dismiss()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connectedService = WeakReference(this)
        AccessibilityHealthDiagnostics.recordConnected(this)
        SelectionDiagnostics.reset()
        TelegramCopyDiagnostics.reset()
        updateMenuAccess()
        if (!listenersRegistered) {
            settings.registerOnSharedPreferenceChangeListener(preferenceListener)
            rulesPreferences.registerOnSharedPreferenceChangeListener(rulesListener)
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(screenOffReceiver, filter)
            }
            listenersRegistered = true
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED || event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            appRules.refreshVisitPauses { SourceWindowState.read(this, it) != SourceWindowState.State.REPLACED }
        }
        if (!screenAvailable()) {
            clearSelection()
            telegramCopyAssistant.clear()
            clipboardHaloOverlay.dismiss()
            return
        }
        if (event.packageName?.toString() != packageName && event.eventType in setOf(
                AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED)) {
            val sourcePackage = event.packageName?.toString()
            when {
                appRules.triggerMode(sourcePackage) == AppRulesStore.TriggerMode.OFF -> SelectionDiagnostics.record(SelectionDiagnostics.Result.APP_DISABLED)
                appRules.appPauseRemainingMillis(sourcePackage) > 0 || appRules.isVisitPaused(sourcePackage) -> SelectionDiagnostics.record(SelectionDiagnostics.Result.APP_PAUSED)
            }
        }
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED)
            telegramCopyAssistant.copiedSelection.onLongPress(event.windowId, event.eventTime)
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) telegramCopyAssistant.onSourceTextChange(event)
        if (copyMenuEnabled()) {
            telegramCopyAssistant.onEvent(event)
            if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) clipboardHaloOverlay.onWindowsChanged()
        }
        if (copyMenuEnabled() && settings.getBoolean(TelegramCopyPolicy.SETTING, false)) {
            when (event.eventType) {
                AccessibilityEvent.TYPE_WINDOWS_CHANGED -> observeCopyWindows(event)
                AccessibilityEvent.TYPE_VIEW_CLICKED -> if (!telegramCopyAssistant.suppressesClick(event.windowId, event.eventTime)) {
                    observeTelegramCopy(event)
                }
                else -> Unit
            }
        }
        val fixedSample = overlay != null && lastSelection?.packageName == packageName
        if ((!settings.getBoolean(CONSENT_KEY, false) && !fixedSample) || appRules.isPaused() || telegramCopyAssistant.isShowing || clipboardHaloOverlay.isShowing) {
            clearSelection()
            return
        }
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED ->
                if (nativeSelectionEnabled(event.packageName?.toString())) observeSelection(event) else clearSelection()
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED ->
                if (nativeSelectionEnabled(event.packageName?.toString())) primeLongPress(event) else clearSelection()
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                if ((event.windowId == lastSelection?.windowId || event.windowId == pending?.key?.windowId) &&
                    !isUnchangedPendingTextNotification(event)) {
                    clearSelection()
                }
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                val candidate = pending
                val tracked = candidate?.key ?: lastSelection ?: return
                if (tracked.windowId != event.windowId) return
                // A chat list can move while its old Copy toolbar remains visible. The editor
                // itself can also scroll just to reveal the selected word, so keep that path.
                val listMoved = (candidate != null || selectionPrimedOnly) && listScrolledPastSelection(event, tracked, candidate)
                if (candidate != null && !listMoved) {
                    candidate.scrolledAt = event.eventTime
                    handler.removeCallbacks(showPending)
                    handler.postDelayed(showPending, SELECTION_DELAY_MS)
                } else {
                    // The first range event can arrive long after the long-click hint and scroll.
                    val suppressRepeat = !selectionPrimedOnly || listMoved
                    clearSelection()
                    if (suppressRepeat) {
                        lastSelection = tracked
                        scrollDismissedAt = event.eventTime
                    }
                }
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> dismissIfWindowChanged()
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                // A returned toolbar can publish its readable children after its window event.
                val selected = overlaySelection
                val sourcePackage = event.packageName?.toString()
                if (overlay != null && selected != null && sourcePackage != null && sourcePackage != packageName &&
                    sourcePackage == selected.key.packageName && nativeSelectionEnabled(sourcePackage)) {
                    if (overlay?.isReviewingSelection == true && event.windowId == selected.key.windowId &&
                        event.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT != 0) {
                        val changed = event.source
                        try {
                            if (changed == selected.source) return clearSelection()
                        } finally { changed?.let(::recycleNode) }
                    }
                    dismissIfWindowChanged()
                }
            }
            else -> Unit
        }
    }

    private fun listScrolledPastSelection(event: AccessibilityEvent, selected: SelectionKey, candidate: PendingSelection?): Boolean {
        val source = event.source ?: return false
        try {
            if (source.windowId != selected.windowId || source.hashCode() == selected.nodeId || !source.isScrollable) return false
            if (candidate == null) return true
            // Android can pan an ancestor back toward the clipped edge of a newly selected field.
            // Preserve the normal range/toolbar checks when the direction is unknown or reveals it.
            if (Build.VERSION.SDK_INT < 28 || candidate.requestedSelection) return false
            val viewport = Rect().also(source::getBoundsInScreen)
            val field = Rect().also(candidate.source::getBoundsInScreen)
            return when {
                event.scrollDeltaY > 0 -> field.bottom < viewport.bottom
                event.scrollDeltaY < -1 -> field.top > viewport.top
                else -> false
            }
        } finally { recycleNode(source) }
    }

    private fun openAssistedCopy(startedUptime: Long, startedWall: Long, finishedWall: Long, action: HaloAction,
        source: AssistedCopySource, menuBounds: Rect?) {
        if (!screenAvailable() || !copyMenuEnabled() || !appRules.hasMenuConsent(source.packageName) ||
            !appRules.allowsButton(source.packageName, true)) return
        clipboardHaloOverlay.show(startedUptime, startedWall, finishedWall, action, source, menuBounds)
    }

    private fun copyMenuEnabled(): Boolean = !appRules.isPaused() &&
        (settings.getBoolean(TelegramCopyPolicy.SETTING, false) || appRules.hasStandardMenuConsent())

    private fun observeCopyWindows(event: AccessibilityEvent) {
        val now = SystemClock.uptimeMillis()
        val appearedAt = if (TelegramCopyPolicy.isRecentEvent(event.eventTime, now)) event.eventTime else now
        val available = windows
        try {
            copyWindowOpenedAt.entries.removeAll { now - it.value > 120_000 }
            for (window in available) {
                if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION && window.id >= 0) {
                    copyWindowOpenedAt.putIfAbsent(window.id, appearedAt)
                }
            }
            while (copyWindowOpenedAt.size > 24) copyWindowOpenedAt.remove(copyWindowOpenedAt.keys.first())
        } finally {
            if (Build.VERSION.SDK_INT < 33) {
                @Suppress("DEPRECATION")
                available.forEach { it.recycle() }
            }
        }
    }

    private fun observeTelegramCopy(event: AccessibilityEvent) {
        val now = SystemClock.uptimeMillis()
        val sourcePackage = event.packageName?.toString()
        val sourceClass = event.className?.toString()
        if (sourcePackage != "org.telegram.messenger" && sourcePackage != "org.telegram.messenger.web") return
        if (!appRules.allowsAutomatic(sourcePackage, true)) return
        TelegramCopyDiagnostics.received()
        if (!TelegramCopyPolicy.supportsSource(sourcePackage, sourceClass)) {
            TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.UNSUPPORTED_CONTROL)
            return
        }
        if (event.isPassword || !TelegramCopyPolicy.isRecentEvent(event.eventTime, now) ||
            event.eventTime <= lastCopyEventUptime) {
            TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.STALE_EVENT)
            return
        }
        val labels = event.text.map { it.toString() }.toMutableList()
        event.contentDescription?.let { labels.add(it.toString()) }
        if (!TelegramCopyPolicy.isCopyClick(sourcePackage, sourceClass, labels,
                android.content.res.Resources.getSystem().getString(android.R.string.copy))) {
            TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.NOT_COPY)
            return
        }
        TelegramCopyDiagnostics.recognized()
        val menuOpenedAt = copyWindowOpenedAt[event.windowId]
        if (menuOpenedAt == null || menuOpenedAt > event.eventTime) {
            TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.MENU_NOT_SEEN)
            return
        }
        lastCopyEventUptime = event.eventTime
        clearSelection()
        SelectionDiagnostics.record(SelectionDiagnostics.Result.COPY_RECEIVED)
        TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.LAUNCH_REQUESTED)
        try {
            // The user has explicitly pressed Copy. The service never reads the clipboard;
            // a visible activity takes focus, verifies freshness, and consumes that text once.
            startActivity(ClipboardHaloActivity.requestIntent(this).apply {
                action = ClipboardHaloActivity.ACTION_TELEGRAM_COPY
                addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                putExtra("com.actionhalo.android.SOURCE_PACKAGE", sourcePackage)
                putExtra(ClipboardHaloActivity.EXTRA_EVENT_UPTIME, event.eventTime)
                putExtra(ClipboardHaloActivity.EXTRA_EVENT_WALL_TIME, System.currentTimeMillis() - (now - event.eventTime))
                putExtra(ClipboardHaloActivity.EXTRA_MENU_OPENED_WALL_TIME, System.currentTimeMillis() - (now - menuOpenedAt))
            })
        } catch (_: ActivityNotFoundException) {
            SelectionDiagnostics.record(SelectionDiagnostics.Result.BLOCKED)
            TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.LAUNCH_BLOCKED)
        } catch (_: SecurityException) {
            SelectionDiagnostics.record(SelectionDiagnostics.Result.BLOCKED)
            TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.LAUNCH_BLOCKED)
        }
    }

    private fun observeSelection(event: AccessibilityEvent, initial: Boolean = false) {
        if (event.packageName?.toString() == packageName) return
        SelectionDiagnostics.received()
        if (event.isPassword) {
            SelectionDiagnostics.trace(SelectionDiagnostics.Trace.SOURCE_PASSWORD)
            SelectionDiagnostics.record(SelectionDiagnostics.Result.FILTERED)
            clearSelection()
            return
        }

        val source = event.source ?: run {
            SelectionDiagnostics.inspectRanges(event.fromIndex, event.toIndex, null, null)
            rejectSelection(SelectionDiagnostics.Result.NO_SOURCE)
            return
        }
        var keepSource = false
        try {
            // The event is a snapshot. A delayed collapse notification can arrive after the
            // control has a newer nonempty selection, so consult the fresh node first.
            if (!source.refresh()) return rejectSelection(SelectionDiagnostics.Result.STALE)
            if (!safeSource(source)) {
                SelectionDiagnostics.record(SelectionDiagnostics.Result.FILTERED)
                clearSelection()
                return
            }
            SelectionDiagnostics.inspectRanges(event.fromIndex, event.toIndex,
                source.textSelectionStart, source.textSelectionEnd)
            val sourcePackage = source.packageName?.toString() ?: return clearSelection()
            val text = source.text ?: return rejectSelection(SelectionDiagnostics.Result.NO_TEXT)
            if (copiedSelectionEnded && source == overlaySelection?.source &&
                source.textSelectionStart == source.textSelectionEnd &&
                overlay?.let { selectionStillValid(it.selectedText) } == true) return
            val range = sourceRange(source, text.length, event.fromIndex, event.toIndex)
            if (telegramCopyAssistant.copiedSelection.observe(source.windowId, source.hashCode(), range,
                    source.textSelectionStart >= 0 && source.textSelectionEnd >= 0, event.eventTime)) return
            if (range == null) return rejectSelection(rangeFailure(source, event.fromIndex, event.toIndex))
            val key = SelectionKey(sourcePackage, source.windowId, source.hashCode(), range)
            // Keep a dismissed selection dismissed until it changes; retain no selected text here.
            val newPressAfterScroll = initial && scrollDismissedAt?.let { event.eventTime > it } == true
            val reselected = initial && key == lastSelection && userDismissedAt?.let { event.eventTime > it } == true &&
                source.windowId == event.windowId && sourcePackage == event.packageName?.toString() &&
                TelegramCopyPolicy.isRecentEvent(event.eventTime, SystemClock.uptimeMillis()) &&
                SelectionPolicy.range(text.length, source.textSelectionStart, source.textSelectionEnd) == range
            if (!selectionPrimedOnly && !newPressAfterScroll && !reselected &&
                (key == lastSelection || key == pending?.key)) return
            scrollDismissedAt = null
            userDismissedAt = null
            selectionPrimedOnly = initial
            val previous = pending?.key ?: lastSelection
            val firstSelection = initial || previous == null || previous.packageName != key.packageName ||
                previous.windowId != key.windowId || previous.nodeId != key.nodeId
            if (firstSelection) selectionToolbarWindowId = null
            val shown = overlay
            val shownSelection = overlaySelection?.key
            if (!firstSelection && shown != null && shownSelection?.packageName == key.packageName &&
                shownSelection.windowId == key.windowId && shownSelection.nodeId == key.nodeId &&
                SourceWindowState.read(this, key.windowId) == SourceWindowState.State.PRESENT) {
                val selectedText = SelectionPolicy.selectedText(text, range)
                    ?: return rejectSelection(SelectionDiagnostics.Result.NO_TEXT)
                cancelPending()
                overlaySelection?.source?.let(::recycleNode)
                @Suppress("DEPRECATION")
                val retained = AccessibilityNodeInfo.obtain(source)
                overlaySelection = PendingSelection(retained, key)
                claimedSelectionMenuId = null
                lastSelection = key
                // Refinement replaces the text, not the window, page or first-touch anchor.
                deferredSelectionAction = null
                selectionObscured = false
                handler.removeCallbacks(sourceTimeout)
                handler.removeCallbacks(copyTimeout)
                holdingCopiedText = false
                copiedSelectionEnded = false
                if (shown.isReviewingSelection) shown.hideInlinePanel()
                shown.beginInteractionSession()
                shown.selectedText = selectedText
                updateSelectionWindow()
                SelectionDiagnostics.record(SelectionDiagnostics.Result.SHOWN)
                return
            }
            cancelPending()
            hideOverlay()
            // Some WeChat controls publish a live selection on long-click and never send
            // a second selection event. A message label or event indices alone do not count.
            val buttonMode = appRules.triggerMode(sourcePackage) == AppRulesStore.TriggerMode.BUTTON
            val wechatRange = initial && !buttonMode && sourcePackage == TelegramCopyPolicy.WECHAT_PACKAGE &&
                event.packageName?.toString() == sourcePackage && event.windowId == source.windowId &&
                SelectionPolicy.range(text.length, source.textSelectionStart, source.textSelectionEnd) == range
            if (initial && !wechatRange && !reselected && !buttonMode) {
                lastSelection = key
                SelectionDiagnostics.record(SelectionDiagnostics.Result.LONG_PRESS_ONLY)
                return
            }
            lastSelection = null
            pending = PendingSelection(source, key, requestedSelection = event.action == AccessibilityNodeInfo.ACTION_SET_SELECTION,
                requireLiveRange = wechatRange || reselected)
            SelectionDiagnostics.record(SelectionDiagnostics.Result.RECEIVED)
            keepSource = true
            // The toolbar may only appear on finger-up. Let a verified menu take over immediately
            // for silent handle changes. A real range event replaces this fallback at normal speed.
            val waitForMenu = wechatRange && appRules.hasMenuConsent(sourcePackage)
            handler.postDelayed(showPending, if (waitForMenu) LONG_PRESS_FALLBACK_MS else SELECTION_DELAY_MS)
        } catch (_: IllegalStateException) {
            rejectSelection(SelectionDiagnostics.Result.STALE)
        } catch (_: SecurityException) {
            SelectionDiagnostics.trace(SelectionDiagnostics.Trace.SOURCE_ACCESS_DENIED)
            rejectSelection(SelectionDiagnostics.Result.FILTERED)
        } finally {
            if (!keepSource) recycleNode(source)
        }
    }

    private fun primeLongPress(event: AccessibilityEvent) = observeSelection(event, initial = true)

    private fun presentPendingSelection(explicit: Boolean = false) {
        if (telegramCopyAssistant.isShowing || clipboardHaloOverlay.isShowing) {
            clearSelection()
            return
        }
        val candidate = pending ?: return
        if (SourceWindowState.read(this, candidate.key.windowId) != SourceWindowState.State.PRESENT) {
            dismissIfWindowChanged()
            return
        }
        pending = null
        val source = candidate.source
        var keepSource = false
        fun retainIfObscured(): Boolean {
            if (SourceWindowState.read(this, candidate.key.windowId) != SourceWindowState.State.OBSCURED) return false
            pending = candidate
            keepSource = true
            dismissIfWindowChanged()
            // The modal may close during the second window query; resume without waiting for another event.
            if (pending === candidate && !selectionObscured) handler.post(showPending)
            return true
        }
        try {
            if (!nativeSelectionEnabled(candidate.key.packageName) || !screenAvailable()) return
            if (!source.refresh() || !safeSource(source)) {
                if (!retainIfObscured()) rejectSelection(SelectionDiagnostics.Result.STALE)
                return
            }
            if (source.windowId != candidate.key.windowId ||
                source.packageName?.toString() != candidate.key.packageName
            ) return rejectSelection(SelectionDiagnostics.Result.STALE)
            if (!sourceWindowVisible(candidate.key.windowId)) {
                if (!retainIfObscured()) rejectSelection(SelectionDiagnostics.Result.WINDOW_CHANGED)
                return
            }
            val text = source.text ?: return rejectSelection(SelectionDiagnostics.Result.NO_TEXT)
            if (candidate.requireLiveRange &&
                SelectionPolicy.range(text.length, source.textSelectionStart, source.textSelectionEnd) != candidate.key.range) {
                return rejectSelection(SelectionDiagnostics.Result.STALE)
            }
            val range = sourceRange(source, text.length, candidate.key.range.start, candidate.key.range.end)
                ?: return rejectSelection(rangeFailure(source, candidate.key.range.start, candidate.key.range.end))
            if (range != candidate.key.range) {
                if (explicit) return rejectSelection(SelectionDiagnostics.Result.STALE)
                // The node can advance before its selection event reaches this service.
                // Keep this refinement and wait for the latest range to settle.
                pending = PendingSelection(source, candidate.key.copy(range = range))
                keepSource = true
                handler.postDelayed(showPending, SELECTION_DELAY_MS)
                return
            }
            candidate.scrolledAt?.let { scrolled ->
                val liveRange = SelectionPolicy.range(text.length, source.textSelectionStart, source.textSelectionEnd)
                if (liveRange != range || !candidate.requestedSelection &&
                    HaloSafeArea.selectionToolbarWindowId(this, candidate.key.windowId) == null) {
                    lastSelection = candidate.key
                    selectionPrimedOnly = false
                    scrollDismissedAt = scrolled
                    return
                }
            }
            // The toolbar may already exist while its window notification is still queued.
            if (candidate.requireLiveRange && telegramCopyAssistant.showMenuForLongPress(candidate.key.windowId)) return
            val selectedText = SelectionPolicy.selectedText(text, range) ?: return rejectSelection(SelectionDiagnostics.Result.NO_TEXT)
            val protectedAreas = selectionAreas(source, range)
            val bounds = Rect().apply { protectedAreas.forEach(::union) }
                .takeUnless { it.isEmpty } ?: Rect().also(source::getBoundsInScreen)
            val actionContext = HaloUi.localizedContext(this)
            val actions = appRules.actionsFor(candidate.key.packageName, ActionStore(actionContext).allActions())
            if (actions.isEmpty()) return rejectSelection(SelectionDiagnostics.Result.NO_ACTIONS)
            if (!explicit && appRules.triggerMode(candidate.key.packageName) == AppRulesStore.TriggerMode.BUTTON) {
                showSelectionHelper(bounds, actionContext)
            } else showOverlay(selectedText, bounds, actions, actionContext, sourcePackage = candidate.key.packageName,
                sourceWindowId = candidate.key.windowId, protectedAreas = protectedAreas)
            if (overlay != null || selectionHelper != null) {
                lastSelection = candidate.key
                selectionPrimedOnly = false
                @Suppress("DEPRECATION")
                val retained = AccessibilityNodeInfo.obtain(source)
                overlaySelection = PendingSelection(retained, candidate.key)
                if (overlay != null) updateSelectionWindow()
            }
        } catch (_: IllegalStateException) {
            rejectSelection(SelectionDiagnostics.Result.STALE)
        } catch (_: SecurityException) {
            SelectionDiagnostics.trace(SelectionDiagnostics.Trace.SOURCE_ACCESS_DENIED)
            rejectSelection(SelectionDiagnostics.Result.FILTERED)
        } finally {
            if (!keepSource) recycleNode(source)
        }
    }

    private fun safeSource(source: AccessibilityNodeInfo): Boolean {
        val reason = when {
            source.packageName?.toString() == packageName -> SelectionDiagnostics.Trace.SOURCE_OWN_APP
            source.isPassword -> SelectionDiagnostics.Trace.SOURCE_PASSWORD
            !source.isVisibleToUser -> SelectionDiagnostics.Trace.SOURCE_HIDDEN
            Build.VERSION.SDK_INT >= 34 && source.isAccessibilityDataSensitive -> SelectionDiagnostics.Trace.SOURCE_SENSITIVE
            else -> null
        }
        reason?.let(SelectionDiagnostics::trace)
        return reason == null
    }

    private fun isUnchangedPendingTextNotification(event: AccessibilityEvent): Boolean {
        if (event.isPassword) return false
        val candidate = pending ?: return false
        // Keep the accepted node's snapshot intact. Chromium can publish a full
        // value notification when focusing an unchanged field after selecting it.
        val previousText = candidate.source.text?.toString() ?: return false
        val source = event.source ?: return false
        return try {
            if (source != candidate.source || !source.refresh() || !safeSource(source) ||
                source.windowId != candidate.key.windowId ||
                source.packageName?.toString() != candidate.key.packageName) return false
            val text = source.text ?: return false
            previousText.contentEquals(text) &&
                SelectionPolicy.range(text.length, source.textSelectionStart, source.textSelectionEnd) == candidate.key.range
        } catch (_: IllegalStateException) {
            false
        } catch (_: SecurityException) {
            false
        } finally {
            recycleNode(source)
        }
    }

    private fun sourceRange(
        source: AccessibilityNodeInfo,
        textLength: Int,
        fallbackStart: Int,
        fallbackEnd: Int,
    ): SelectionPolicy.Range? {
        val start = source.textSelectionStart
        val end = source.textSelectionEnd
        // Some custom views publish ranges only in the event. A reported collapsed selection
        // must never fall back to an earlier, nonempty event.
        return if (start >= 0 && end >= 0) {
            SelectionPolicy.range(textLength, start, end)
        } else {
            SelectionPolicy.range(textLength, fallbackStart, fallbackEnd)
        }
    }

    private fun rangeFailure(source: AccessibilityNodeInfo, fallbackStart: Int, fallbackEnd: Int): SelectionDiagnostics.Result {
        val hasNodeRange = source.textSelectionStart >= 0 && source.textSelectionEnd >= 0
        val start = if (hasNodeRange) source.textSelectionStart else fallbackStart
        val end = if (hasNodeRange) source.textSelectionEnd else fallbackEnd
        return if (start >= 0 && start == end) SelectionDiagnostics.Result.COLLAPSED
            else SelectionDiagnostics.Result.NO_RANGE
    }

    private fun dismissIfWindowChanged() {
        val tracked = pending?.key ?: lastSelection ?: return
        if (overlay?.isReviewingSelection == true && !withSourceWindows { reviewSourceActive(tracked, it) }) {
            clearSelection()
            return
        }
        val state = SourceWindowState.read(this, tracked.windowId)
        if (state != SourceWindowState.State.PRESENT && overlaySelection?.key == tracked &&
            withSourceWindows { SourceWindowState.isForegroundMenu(it, claimedSelectionMenuId, tracked.packageName) }) {
            // Focusing the host's own popup can remove its parent from the interactive window list.
            val action = deferredSelectionAction
            if (action != null) overlay?.let { performSelectionAction(it, action) }
            else {
                selectionObscured = false
                handler.removeCallbacks(sourceTimeout)
            }
            return
        }
        when (state) {
            SourceWindowState.State.PRESENT -> {
                val resumed = selectionObscured
                handler.removeCallbacks(sourceTimeout)
                selectionObscured = false
                HaloSafeArea.selectionToolbarWindowId(this, tracked.windowId)?.let { selectionToolbarWindowId = it }
                updateSelectionWindow()
                if (resumed && pending != null) {
                    handler.removeCallbacks(showPending)
                    handler.post(showPending)
                }
                val action = deferredSelectionAction
                deferredSelectionAction = null
                if (action != null) overlay?.let { performSelectionAction(it, action) }
            }
            SourceWindowState.State.OBSCURED -> if (!selectionObscured) {
                selectionObscured = true
                handler.postDelayed(sourceTimeout, 30_000)
            }
            SourceWindowState.State.REPLACED -> {
                if (pending != null) SelectionDiagnostics.record(SelectionDiagnostics.Result.WINDOW_CHANGED)
                clearSelection()
            }
        }
    }

    private fun updateSelectionWindow() {
        val selected = overlaySelection ?: return
        val window = overlayWindow ?: return
        if (copiedSelectionEnded) return
        handler.removeCallbacks(resumeSelection)
        val toolbar = HaloSafeArea.selectionToolbarWindowId(this, selected.key.windowId)
        val source = selected.source
        try {
            val readable = source.refresh() && safeSource(source)
            fun exactSelection(): Boolean {
                if (!readable || source.windowId != selected.key.windowId ||
                    source.packageName?.toString() != selected.key.packageName) return false
                val current = source.text ?: return false
                return SelectionPolicy.range(current.length, source.textSelectionStart, source.textSelectionEnd) == selected.key.range &&
                    SelectionPolicy.selectedText(current, selected.key.range) == overlay?.selectedText
            }
            if (toolbar != null) {
                // Geometry follows replacement toolbars. Only the first toolbar confirmed for this
                // exact selection can later stand in for a host which disappears from the window list.
                selectionToolbarWindowId = toolbar
                if (claimedSelectionMenuId == null && exactSelection()) claimedSelectionMenuId = toolbar
                window.updateSelectionMenu(true)
            } else if (selectionToolbarWindowId != null) {
                // A chat popup can lose its labels without closing. Preserve visibility only,
                // so a wheel hidden during a handle drag still waits for the menu to return.
                val samePopup = selectionToolbarWindowId == claimedSelectionMenuId && exactSelection() && withSourceWindows {
                    SourceWindowState.isForegroundMenu(it, claimedSelectionMenuId, selected.key.packageName, selected.key.windowId)
                }
                if (!samePopup) window.updateSelectionMenu(false)
            }
            if (readable) window.updateProtectedAreas(selectionAreas(source, selected.key.range))
        } catch (_: IllegalStateException) {
            clearSelection()
            return
        } catch (_: SecurityException) {
            clearSelection()
            return
        }
        // shortcut: Without readable menu metadata, use range settling until a release signal is available.
        if (toolbar != null || selectionToolbarWindowId == null) handler.postDelayed(resumeSelection, SELECTION_DELAY_MS)
    }

    private inline fun <T> withSourceWindows(read: (List<AccessibilityWindowInfo>) -> T): T {
        val available = windows
        return try { read(available) } finally {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) available.forEach { it.recycle() }
        }
    }

    private fun sourceWindowVisible(id: Int): Boolean = withSourceWindows { available -> available.any { it.id == id } }

    private enum class SelectionRead { CURRENT, RANGE_ONLY, MENU_ONLY, NODE_UNREADABLE, UNAVAILABLE, CHANGED }

    private fun selectionStillValid(text: String): Boolean = selectionRead(text) == SelectionRead.CURRENT

    private fun reviewSourceActive(key: SelectionKey, windows: List<AccessibilityWindowInfo>): Boolean =
        windows.any { it.id == key.windowId && it.isFocused } ||
            SourceWindowState.isForegroundMenu(windows, claimedSelectionMenuId, key.packageName, key.windowId)

    private fun selectionRead(text: String, reviewed: Boolean = false): SelectionRead =
        withSourceWindows { selectionRead(text, it, reviewed) }

    private fun selectionRead(text: String, available: List<AccessibilityWindowInfo>, reviewed: Boolean): SelectionRead {
        if (!screenAvailable()) return SelectionRead.CHANGED
        val selection = overlaySelection ?: return if (lastSelection?.packageName == packageName) SelectionRead.CURRENT
            else SelectionRead.CHANGED
        val key = selection.key
        val menuOnly = available.none { it.id == key.windowId }
        if (menuOnly && !SourceWindowState.isForegroundMenu(available, claimedSelectionMenuId, key.packageName))
            return SelectionRead.UNAVAILABLE
        val unreadable = if (menuOnly) SelectionRead.MENU_ONLY else SelectionRead.NODE_UNREADABLE
        val source = selection.source
        return try {
            if (!source.refresh()) return unreadable
            if (source.windowId != key.windowId || source.packageName?.toString() != key.packageName ||
                source.isPassword || (Build.VERSION.SDK_INT >= 34 && source.isAccessibilityDataSensitive)) return SelectionRead.CHANGED
            val start = source.textSelectionStart
            val end = source.textSelectionEnd
            // The original event's indices are not evidence that a reviewed fragment is still selected.
            if (reviewed && (menuOnly || start < 0 || end < 0 || start == end || !reviewSourceActive(key, available)))
                return SelectionRead.CHANGED
            val keptCopy = !menuOnly && copiedSelectionEnded && start == end
            if (!keptCopy && start >= 0 && end >= 0 &&
                (minOf(start, end) != key.range.start || maxOf(start, end) != key.range.end)) return SelectionRead.CHANGED
            if (!safeSource(source)) return unreadable
            val current = source.text
            if (current.isNullOrEmpty()) {
                // Only the original visible node with the exact, still nonempty range can be reviewed.
                if (!menuOnly && !keptCopy && start >= 0 && end >= 0 && start != end &&
                    reviewSourceActive(key, available)) return SelectionRead.RANGE_ONLY
                return unreadable
            }
            // A hidden host needs a freshly reported range, even for controls which normally
            // publish their selection only in the event.
            if (menuOnly && (start < 0 || end < 0)) return unreadable
            val sameRange = sourceRange(source, current.length, key.range.start, key.range.end) == key.range || keptCopy
            if (sameRange && SelectionPolicy.selectedText(current, key.range) == text) SelectionRead.CURRENT
            else SelectionRead.CHANGED
        } catch (_: IllegalStateException) { unreadable } catch (_: SecurityException) { SelectionRead.CHANGED }
    }

    private fun performSelectionAction(view: RadialMenuView, action: HaloAction, reviewed: Boolean = false) {
        if (overlay !== view || !screenAvailable()) return
        if (lastSelection?.packageName != packageName && !nativeSelectionEnabled(overlaySelection?.key?.packageName)) return
        val selection = overlaySelection
        val sourcePackage = selection?.key?.packageName
        val currentActions = appRules.actionsFor(sourcePackage, ActionStore(view.context).allActions())
        if (action !in currentActions) {
            deferredSelectionAction = null
            if (currentActions.isEmpty()) {
                Toast.makeText(view.context, R.string.no_actions, Toast.LENGTH_SHORT).show()
                dismissCurrentSelection()
            } else {
                view.setActions(currentActions)
                view.beginInteractionSession()
                view.showActionError(R.string.actions_changed)
            }
            return
        }
        val read = selectionRead(view.selectedText, reviewed)
        val canReview = read == SelectionRead.RANGE_ONLY && selection != null && view.selectionTextKnown &&
            IncomingText.isUsable(view.selectedText) &&
            SourceWindowState.read(this, selection.key.windowId) == SourceWindowState.State.PRESENT
        if (read != SelectionRead.CURRENT && !(reviewed && canReview)) {
            val menuId = claimedSelectionMenuId
            if (!reviewed && (read == SelectionRead.MENU_ONLY || read == SelectionRead.NODE_UNREADABLE || canReview) &&
                menuId != null && selection != null &&
                telegramCopyAssistant.performFromVerifiedNativeMenu(selection.key.windowId, menuId, selection.key.packageName, action, view,
                    requireNativeMatch = read != SelectionRead.MENU_ONLY)) return
            if (canReview) {
                deferredSelectionAction = null
                SelectionDiagnostics.trace(SelectionDiagnostics.Trace.NATIVE_REVIEW_OFFERED)
                view.showSelectionReview(action, onConfirm = {
                    if (overlaySelection === selection) performSelectionAction(view, action, reviewed = true)
                }, onCancel = ::dismissCurrentSelection)
                return
            }
            if (!reviewed && read != SelectionRead.CHANGED && selection != null && (read == SelectionRead.MENU_ONLY ||
                    SourceWindowState.read(this, selection.key.windowId) == SourceWindowState.State.OBSCURED)) {
                deferredSelectionAction = action
                overlayWindow?.releaseInteractionSurface()
                if (!selectionObscured) {
                    selectionObscured = true
                    handler.postDelayed(sourceTimeout, 30_000)
                }
            } else {
                SelectionDiagnostics.trace(SelectionDiagnostics.Trace.NATIVE_SELECTION_LOST)
                Toast.makeText(view.context, R.string.selection_unavailable_on_tap, Toast.LENGTH_SHORT).show()
                clearSelection()
            }
            return
        }
        deferredSelectionAction = null
        selectionObscured = false
        handler.removeCallbacks(sourceTimeout)
        val hasMenu = selection != null && (selectionToolbarWindowId != null ||
            HaloSafeArea.selectionToolbarWindowId(this, selection.key.windowId) != null)
        val copiedByMenu = !reviewed && hasMenu && action.type == ActionType.COPY &&
            telegramCopyAssistant.copyNativeSelectionFromMenu(selection.key.windowId, selection.key.packageName,
                selection.key.nodeId, selection.key.range)
        if (copiedByMenu || ActionExecutor.execute(view.context, action, view.selectedText, view::showActionError, sourcePackage)) {
            if (!copiedByMenu && selection != null && action.type == ActionType.COPY) {
                telegramCopyAssistant.copiedSelection.remember(selection.key.windowId, claimedSelectionMenuId,
                    selection.key.nodeId, selection.key.range)
            }
            val ended = copiedByMenu || hasMenu && clearSourceSelection(selection, view.selectedText)
            if (HaloAppearance.keepAfterCopy(this, action)) {
                copiedSelectionEnded = copiedSelectionEnded || ended
                view.beginInteractionSession()
                view.showActionFeedback(R.string.action_copied)
                if (!holdingCopiedText) handler.postDelayed(copyTimeout, HaloAppearance.COPY_SESSION_MS)
                holdingCopiedText = true
            } else if (action.type == ActionType.COPY && selection != null) clearSelection() else dismissCurrentSelection()
        } else view.beginInteractionSession()
    }

    private fun clearSourceSelection(selection: PendingSelection, text: String): Boolean {
        if (selection.key.packageName == TelegramCopyPolicy.WECHAT_PACKAGE ||
            selection.source.packageName?.toString() == TelegramCopyPolicy.WECHAT_PACKAGE) return false
        if (!selectionStillValid(text)) return false
        val source = selection.source
        return try {
            val range = SelectionPolicy.range(source.text?.length ?: return false, source.textSelectionStart, source.textSelectionEnd)
            // Omitting both indices asks the original control to clear its selection.
            range == selection.key.range && source.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_SELECTION } &&
                source.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION)
        } catch (_: IllegalStateException) { false } catch (_: SecurityException) { false }
    }

    private fun activeApplicationWindowId(): Int? {
        val available = windows
        return try {
            available.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive }?.id
                ?: available.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }?.id
        } finally {
            if (Build.VERSION.SDK_INT < 33) {
                @Suppress("DEPRECATION")
                available.forEach { it.recycle() }
            }
        }
    }

    private fun showOverlay(text: String, sourceBounds: Rect, actions: List<HaloAction>, actionContext: Context,
        adjustable: Boolean = true, sourcePackage: String? = null, sourceWindowId: Int? = null,
        protectedAreas: List<Rect> = emptyList()) {
        hideOverlay()
        val view = RadialMenuView(actionContext).apply {
            gtaModeEnabled = HaloAppearance.isGtaModeEnabled(this@SelectionAccessibilityService)
            selectedText = text
            setActions(actions)
            onActionSelected = { action -> if (isShown) performSelectionAction(this, action) }
            onDismiss = {
                userDismissedAt = SystemClock.uptimeMillis()
                dismissCurrentSelection()
            }
        }
        SourceAppControls.bind(view, sourcePackage, sourceWindowId, ::dismissCurrentSelection)
        val window = SelectionHaloWindow(actionContext, windowManager, availableScreenBounds(), sourceBounds, view, 0f,
            onOutsideTouch = {
                handler.postDelayed(resumeSelection, SELECTION_DELAY_MS)
            }, keyboardBounds = keyboardBounds(), allowCompactPlacement = TelegramCopyPolicy.isChatApp(sourcePackage))
        window.updateProtectedAreas(protectedAreas)
        val toolbar = sourceWindowId?.let { HaloSafeArea.selectionToolbarWindowId(this, it) }
        if (toolbar != null) selectionToolbarWindowId = toolbar
        if (adjustable && sourceWindowId != null && selectionToolbarWindowId != null) window.updateSelectionMenu(toolbar != null)
        val root = window.root
        if (!adjustable) window.expand()
        try {
            windowManager.addView(root, window.params)
            overlay = view
            overlayRoot = root
            overlayWindow = window
            SelectionDiagnostics.record(SelectionDiagnostics.Result.SHOWN)
        } catch (_: WindowManager.BadTokenException) {
            view.selectedText = ""
            SelectionDiagnostics.record(SelectionDiagnostics.Result.BLOCKED)
        } catch (_: SecurityException) {
            view.selectedText = ""
            SelectionDiagnostics.record(SelectionDiagnostics.Result.BLOCKED)
        }
    }

    private fun showSelectionHelper(sourceBounds: Rect, context: Context) {
        hideOverlay()
        val screen = availableScreenBounds()
        val frame = HaloSafeArea.initialFrame(screen, sourceBounds, dp(160), dp(8),
            HaloAppearance.InitialPosition.AUTO, keyboardBounds())
        val width = frame.width()
        val height = minOf(dp(56), frame.height()).coerceAtLeast(1)
        val button = HaloUi.button(context, context.getString(R.string.selection_open_halo)).apply {
            contentDescription = context.getString(R.string.selection_open_halo)
            setOnClickListener {
                val selected = overlaySelection ?: return@setOnClickListener clearSelection()
                if (!nativeSelectionEnabled(selected.key.packageName)) return@setOnClickListener clearSelection()
                @Suppress("DEPRECATION")
                val retained = AccessibilityNodeInfo.obtain(selected.source)
                val candidate = PendingSelection(retained, selected.key)
                hideOverlay()
                cancelPending()
                pending = candidate
                presentPendingSelection(explicit = true)
            }
        }
        val params = WindowManager.LayoutParams(width, height, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT).apply {
            @Suppress("RtlHardcoded")
            gravity = Gravity.TOP or Gravity.LEFT
            x = frame.left - screen.left
            y = frame.top - screen.top
            title = "ActionHalo selection helper"
            if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        }
        try {
            windowManager.addView(button, params)
            selectionHelper = button
            overlayRoot = button
        } catch (_: WindowManager.BadTokenException) { SelectionDiagnostics.record(SelectionDiagnostics.Result.BLOCKED) }
        catch (_: SecurityException) { SelectionDiagnostics.record(SelectionDiagnostics.Result.BLOCKED) }
    }

    private fun keyboardBounds(): List<Rect> {
        val available = windows
        return try {
            available.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }.map { window -> Rect().also(window::getBoundsInScreen) }
        } finally {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) available.forEach { it.recycle() }
        }
    }

    private fun selectionAreas(source: AccessibilityNodeInfo, range: SelectionPolicy.Range): List<Rect> =
        HaloSafeArea.selectionProtectionBounds(this, source, range) +
            HaloSafeArea.selectionControlBounds(this, source.windowId, selectionToolbarWindowId)

    private fun availableScreenBounds(): Rect {
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = windowManager.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            return Rect(metrics.bounds).apply {
                left += insets.left
                top += insets.top
                right -= insets.right
                bottom -= insets.bottom
            }
        }
        val size = Point()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealSize(size)
        return Rect(0, 0, size.x, size.y)
    }

    private fun automaticModeEnabled(): Boolean =
        settings.getBoolean(CONSENT_KEY, false) && !appRules.isPaused() &&
            (settings.getBoolean(AUTO_POPUP_KEY, false) || appRules.packages().any {
                appRules.triggerMode(it) in setOf(AppRulesStore.TriggerMode.AUTO, AppRulesStore.TriggerMode.BUTTON)
            })

    private fun nativeSelectionEnabled(sourcePackage: String?): Boolean =
        settings.getBoolean(CONSENT_KEY, false) && appRules.allowsButton(sourcePackage, settings.getBoolean(AUTO_POPUP_KEY, false))

    private fun screenAvailable(): Boolean =
        getSystemService(PowerManager::class.java).isInteractive &&
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun dismissCurrentSelection() {
        if (holdingCopiedText) return clearSelection()
        cancelPending()
        hideOverlay()
    }

    private fun cancelPending() {
        handler.removeCallbacks(showPending)
        pending?.source?.let(::recycleNode)
        pending = null
    }

    private fun hideOverlay() {
        holdingCopiedText = false
        copiedSelectionEnded = false
        claimedSelectionMenuId = null
        handler.removeCallbacks(copyTimeout)
        handler.removeCallbacks(sourceTimeout)
        handler.removeCallbacks(resumeSelection)
        selectionObscured = false
        deferredSelectionAction = null
        overlaySelection?.source?.let(::recycleNode)
        overlaySelection = null
        val view = overlay
        val root = overlayRoot ?: selectionHelper ?: view ?: return
        selectionHelper?.setOnClickListener(null)
        selectionHelper = null
        overlay = null
        overlayRoot = null
        overlayWindow = null
        view?.selectedText = ""
        view?.onActionSelected = null
        view?.onDismiss = null
        view?.onInteractionStarted = null
        root.setOnTouchListener(null)
        try {
            windowManager.removeViewImmediate(root)
        } catch (_: IllegalArgumentException) {
            // The system may already have removed the service's overlay window.
        }
    }

    private fun clearSelection() {
        cancelPending()
        hideOverlay()
        lastSelection = null
        selectionToolbarWindowId = null
        selectionPrimedOnly = false
        scrollDismissedAt = null
        userDismissedAt = null
    }

    private fun rejectSelection(result: SelectionDiagnostics.Result) {
        SelectionDiagnostics.record(result)
        clearSelection()
        telegramCopyAssistant.onSelectionUnavailable()
    }

    /** Explicit in-app check uses fixed example text, without reading another app. */
    private fun showTestOverlay(): Boolean {
        if ((!automaticModeEnabled() && !copyMenuEnabled()) || !screenAvailable()) return false
        clearSelection()
        SelectionDiagnostics.reset()
        TelegramCopyDiagnostics.reset()
        val context = HaloUi.localizedContext(this)
        val actions = appRules.actionsFor(null, ActionStore(context).allActions())
        if (actions.isEmpty()) {
            SelectionDiagnostics.record(SelectionDiagnostics.Result.NO_ACTIONS)
            return false
        }
        val bounds = availableScreenBounds()
        val text = context.getString(R.string.sample_text)
        val windowId = activeApplicationWindowId() ?: -1
        showOverlay(text, Rect(bounds.centerX(), bounds.centerY(), bounds.centerX(), bounds.centerY()), actions, context, adjustable = false)
        if (overlay != null) {
            lastSelection = SelectionKey(packageName, windowId, 0, SelectionPolicy.Range(0, text.length))
            SelectionDiagnostics.record(SelectionDiagnostics.Result.TEST_SHOWN)
        }
        return overlay != null
    }

    override fun onInterrupt() {
        clearSelection()
        telegramCopyAssistant.clear()
        clipboardHaloOverlay.dismiss()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        clearSelection()
        telegramCopyAssistant.clear()
        clipboardHaloOverlay.dismiss()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        AccessibilityHealthDiagnostics.recordUnbound(this)
        releaseResources()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        AccessibilityHealthDiagnostics.recordDestroyed(this)
        releaseResources()
        super.onDestroy()
    }

    private fun releaseResources() {
        AppRulesStore.clearVisitPauses()
        if (connectedService?.get() === this) connectedService = null
        clearSelection()
        telegramCopyAssistant.clear()
        clipboardHaloOverlay.dismiss()
        copyWindowOpenedAt.clear()
        handler.removeCallbacksAndMessages(null)
        if (listenersRegistered) {
            settings.unregisterOnSharedPreferenceChangeListener(preferenceListener)
            rulesPreferences.unregisterOnSharedPreferenceChangeListener(rulesListener)
            unregisterReceiver(screenOffReceiver)
            listenersRegistered = false
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    @Suppress("DEPRECATION")
    private fun recycleNode(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < 33) node.recycle()
    }

    companion object {
        private var connectedService: WeakReference<SelectionAccessibilityService>? = null
        internal fun isConnected(): Boolean = connectedService?.get() != null
        internal fun checkOverlay(): Boolean = connectedService?.get()?.showTestOverlay() ?: false
        private const val SETTINGS_NAME = "actionhalo_settings"
        private const val AUTO_POPUP_KEY = "auto_popup_enabled"
        private const val CONSENT_KEY = "accessibility_consent"
        private const val SELECTION_DELAY_MS = 250L
        private const val LONG_PRESS_FALLBACK_MS = 1_000L
    }
}
