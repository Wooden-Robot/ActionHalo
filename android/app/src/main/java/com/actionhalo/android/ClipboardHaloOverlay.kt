package com.actionhalo.android

import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback

// The same metadata key can be set by apps on Android versions before API 33.
@android.annotation.SuppressLint("InlinedApi")
internal fun ClipDescription.isSensitiveClip(): Boolean =
    extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true

/** The original host and, when available, the menu and exact native selection for this copy. */
internal data class AssistedCopySource(val hostWindowId: Int, val packageName: String? = null,
    val menuWindowId: Int? = null, val knownSelection: String? = null, val verifiedMenuBounds: Rect? = null,
    val manualDeadlineUptime: Long? = null, val requireNativeMatch: Boolean = false,
    val selectionReadOnTap: String? = null, val wechatCopyTapWall: Long? = null) {
    val manualCopy: Boolean get() = manualDeadlineUptime != null
}

/** A visible, focused window for one user-selected action; never reads while in the background. */
internal class ClipboardHaloOverlay(
    private val service: AccessibilityService,
    private val canOperate: (AssistedCopySource) -> Boolean,
    private val executeAction: ((Context, HaloAction, String) -> Boolean)? = null,
    private val readClipboard: (Context) -> ClipData? = { it.getSystemService(ClipboardManager::class.java).primaryClip },
    private val readClipDescription: (Context) -> ClipDescription? = { it.getSystemService(ClipboardManager::class.java).primaryClipDescription },
    private val postAction: (View, Runnable) -> Unit = { view, action -> view.postOnAnimation(action) },
) {
    private val manager = service.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var current: Session? = null

    val isShowing: Boolean get() = current != null
    val sourceWindowId: Int? get() = current?.source?.hostWindowId

    fun show(startedUptime: Long, startedWall: Long, finishedWall: Long, action: HaloAction,
        source: AssistedCopySource, menuBounds: Rect? = null) {
        dismiss()
        if (!canOperate(source) || source.hostWindowId < 0) return
        if (!TelegramCopyPolicy.isRecentEvent(startedUptime, SystemClock.uptimeMillis())) {
            TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.REQUEST_EXPIRED)
            Toast.makeText(HaloUi.localizedContext(service), R.string.operation_source_timeout, Toast.LENGTH_LONG).show()
            return
        }
        if (source.manualDeadlineUptime != null && (SystemClock.uptimeMillis() >= source.manualDeadlineUptime ||
                SourceWindowState.hasDifferentForegroundApp(service, source))) return
        val session = Session(startedUptime, startedWall, finishedWall, action, source, menuBounds?.let(::Rect))
        current = session
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_DIM_BEHIND or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.CENTER
            dimAmount = HaloAppearance.dimAmount(service)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            title = "ActionHalo selected text action"
            if (Build.VERSION.SDK_INT >= 30) {
                setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            }
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            }
        }
        HaloAppearance.bindBackdrop(session, params) { manager.updateViewLayout(session, it) }
        TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.OVERLAY_REQUESTED)
        try {
            manager.addView(session, params)
            session.requestFocus()
            session.scheduleHint()
            handler.postAtTime(session.timeout, session.expiresAt)
            if (source.manualCopy) handler.postAtTime(session.checkManualSource, session.manualSourceDeadline)
        } catch (_: WindowManager.BadTokenException) {
            reject(session, TelegramCopyDiagnostics.Stage.LAUNCH_BLOCKED, R.string.copy_probe_blocked)
        } catch (_: SecurityException) {
            reject(session, TelegramCopyDiagnostics.Stage.LAUNCH_BLOCKED, R.string.copy_probe_blocked)
        }
    }

    private inner class Session(
        val startedUptime: Long, val startedWall: Long, val finishedWall: Long, var action: HaloAction, val source: AssistedCopySource,
        val menuBounds: Rect?,
    ) : FrameLayout(HaloUi.localizedContext(service)) {
        var copiedText: String? = source.selectionReadOnTap
        val requestedAction = action
        private var originalRequestPending = true
        var rebuiltMenuWindowId: Int? = null
            private set
        var verifiedRebuiltClip = false
        var reviewingDelayedCopy = false
        var confirmedDelayedCopy = false
        var readAttempts = 0
        var focusGeneration = 0
        var readGeneration = -1
        var submitting = false
        var choosingAction = false
        private var sourceWaiting = false
        var recoveryMenu: RadialMenuView? = null
        val expiresAt = source.manualDeadlineUptime ?: (SystemClock.uptimeMillis() + 30_000)
        val manualSourceDeadline = minOf(expiresAt, startedUptime + 1_000L)
        val checkManualSource = Runnable { if (current === this) onWindowsChanged() }
        val copySettlesAt = SystemClock.uptimeMillis() + TelegramCopyPolicy.MAX_DELAYED_WRITE_MS
        val nativeCopySettlesAt = minOf(startedUptime + TelegramCopyPolicy.MAX_EVENT_AGE_MS,
            SystemClock.uptimeMillis() + TelegramCopyPolicy.MAX_NATIVE_DELAYED_WRITE_MS)
        var copyReadScheduled = false
            private set
        private var metadataDelay = 80L
        private val readAfterCopy = Runnable {
            copyReadScheduled = false
            readOnce(this)
        }

        // Recheck only metadata during this Copy's write window. Each callback goes through
        // readOnce again to verify focus, the source and the current request.
        fun awaitCopyWrite(): Boolean {
            val now = SystemClock.uptimeMillis()
            val deadline = when {
                now < copySettlesAt -> copySettlesAt
                source.knownSelection != null && now < nativeCopySettlesAt -> nativeCopySettlesAt
                else -> return false
            }
            showReading()
            copyReadScheduled = true
            this@ClipboardHaloOverlay.handler.postAtTime(readAfterCopy, minOf(deadline, now + metadataDelay))
            metadataDelay = minOf(metadataDelay * 2, 240L)
            return true
        }

        fun cancelCopyCheck() {
            if (!copyReadScheduled) return
            this@ClipboardHaloOverlay.handler.removeCallbacks(readAfterCopy)
            copyReadScheduled = false
        }

        private var operationMessage = R.string.operation_reading_selection
        private val operationLabel: String
            get() = if (operationMessage == R.string.operation_retry_read)
                context.getString(R.string.operation_retry_read, action.title) else context.getString(operationMessage)
        private var operationPanel: LinearLayout? = null
        private var waitingLabel: TextView? = null
        private var readAgain: View? = null
        private var hintPending = false
        private var backCallback: OnBackInvokedCallback? = null
        val timeout = Runnable {
            if (current === this) reject(this, TelegramCopyDiagnostics.Stage.REQUEST_EXPIRED, R.string.copy_probe_expired)
        }
        val focusHint = Runnable {
            hintPending = false
            if (current === this && !submitting && !choosingAction) {
                if (!hasWindowFocus()) operationMessage = R.string.operation_waiting_focus
                showWaitingPanel()
            }
        }

        init {
            isFocusableInTouchMode = true
            contentDescription = operationLabel
            setOnClickListener { dismiss() }
        }

        private fun showMenu(): RadialMenuView {
            recoveryMenu?.let { it.visibility = View.VISIBLE; return it }
            contentDescription = null
            setOnClickListener(null)
            val menu = RadialMenuView(context).apply {
                gtaModeEnabled = HaloAppearance.isGtaModeEnabled(context)
                selectedText = copiedText.orEmpty()
                selectionTextKnown = copiedText != null
                setActions(AppRulesStore(context).actionsFor(source.packageName, ActionStore(context).allActions()))
                onDismiss = { dismiss() }
                onActionSelected = { chosen ->
                    // Another explicit choice may retry a denied read; a successful snapshot is reused.
                    if (current === this@Session && !submitting) {
                        action = chosen
                        choosingAction = false
                        readAttempts = 0
                        readGeneration = -1
                        requestFocus()
                        if (copiedText != null) executeOnce(this@Session) else readOnce(this@Session)
                    }
                }
            }
            SourceAppControls.bind(menu, source.packageName, source.hostWindowId) { dismiss() }
            recoveryMenu = menu
            val size = HaloUi.dp(context, HaloAppearance.menuSizeDp(context))
            addView(menu, LayoutParams(size, size, Gravity.CENTER))
            menu.bindTouchSurface(this)
            HaloSafeArea.bindInitialPlacement(this, menu, menuBounds)
            return menu
        }

        fun showWaiting(stage: TelegramCopyDiagnostics.Stage) {
            cancelCopyCheck()
            sourceWaiting = true
            TelegramCopyDiagnostics.record(stage)
            val retry = stage == TelegramCopyDiagnostics.Stage.CLIP_UNAVAILABLE && hasWindowFocus()
            operationMessage = if (retry) R.string.operation_retry_read else R.string.operation_waiting_focus
            updateWaitingPanel()
            if (retry) showWaitingPanel() else scheduleHint()
        }

        private fun attachPanel(panel: LinearLayout, preview: Boolean) {
            recoveryMenu?.visibility = View.GONE
            operationPanel = panel
            contentDescription = null
            panel.isClickable = true
            panel.background = HaloUi.shape(context, HaloUi.surface)
            val margin = HaloUi.dp(context, 16)
            val maxSize = HaloUi.dp(context, 400)
            val metrics = resources.displayMetrics
            val availableWidth = width.takeIf { it > 0 } ?: metrics.widthPixels
            val availableHeight = height.takeIf { it > 0 } ?: metrics.heightPixels
            val panelWidth = minOf(maxSize, (availableWidth - margin * 2).coerceAtLeast(1))
            val panelHeight = if (preview) minOf(maxSize, (availableHeight - margin * 2).coerceAtLeast(1)) else LayoutParams.WRAP_CONTENT
            addView(panel, LayoutParams(panelWidth, panelHeight, Gravity.CENTER))
        }

        private fun showWaitingPanel() {
            if (operationPanel != null) return
            val panel = HaloUi.column(context, 12)
            val label = HaloUi.label(context, operationLabel).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            waitingLabel = label
            panel.addView(label)
            val retry = HaloUi.button(context, context.getString(R.string.clipboard_read_retry)).apply {
                setOnClickListener {
                    if (current !== this@Session || !hasWindowFocus()) return@setOnClickListener
                    readAttempts = 0
                    readGeneration = -1
                    readOnce(this@Session)
                }
            }
            readAgain = retry
            panel.addView(retry)
            panel.addView(HaloUi.button(context, context.getString(R.string.cancel)).apply { setOnClickListener { dismiss() } })
            attachPanel(panel, preview = false)
            updateWaitingPanel()
        }

        private fun updateWaitingPanel() {
            val value = operationLabel
            waitingLabel?.let { if (it.text != value) it.text = value }
            readAgain?.visibility = if (operationMessage == R.string.operation_retry_read) View.VISIBLE else View.GONE
        }

        fun keepCopyMenu() {
            submitting = false
            choosingAction = true
            originalRequestPending = false
            rebuiltMenuWindowId = null
            verifiedRebuiltClip = false
            confirmedDelayedCopy = false
            hideHint()
            showMenu().apply {
                selectedText = copiedText.orEmpty()
                selectionTextKnown = true
                beginInteractionSession()
                showActionFeedback(R.string.action_copied)
            }
        }

        fun showActionFailure(message: Int) {
            submitting = false
            choosingAction = true
            hideHint()
            showMenu().apply {
                selectedText = copiedText.orEmpty()
                selectionTextKnown = copiedText != null
                beginInteractionSession()
                showOperationStatus(null)
                showActionError(message)
            }
        }

        fun confirmDelayedCopy(text: String) {
            choosingAction = true
            reviewingDelayedCopy = true
            hideHint()
            TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.CONFIRM_COPIED_TEXT)
            val panel = HaloUi.column(context, 12)
            panel.addView(HaloUi.label(context, context.getString(R.string.confirm_copied_text), bold = true))
            panel.addView(ScrollView(context).apply { addView(HaloUi.label(context, text)) },
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
            panel.addView(HaloUi.button(context, action.title, primary = true).apply {
                setOnClickListener {
                    if (current !== this@Session || !hasWindowFocus()) return@setOnClickListener
                    if (sourceState() != SourceWindowState.State.PRESENT) {
                        onWindowsChanged()
                        return@setOnClickListener
                    }
                    hideHint()
                    reviewingDelayedCopy = false
                    confirmedDelayedCopy = true
                    // A reviewed menu-only candidate is plain text within this Copy's delayed-write interval.
                    verifiedRebuiltClip = source.knownSelection == null
                    copiedText = text
                    choosingAction = false
                    executeOnce(this@Session)
                }
            })
            panel.addView(HaloUi.button(context, context.getString(R.string.cancel)).apply { setOnClickListener { dismiss() } })
            attachPanel(panel, preview = true)
        }

        fun scheduleHint() {
            if (hintPending || operationPanel != null) return
            hintPending = true
            this@ClipboardHaloOverlay.handler.postDelayed(focusHint, 1_500)
        }

        fun hideHint() {
            sourceWaiting = false
            this@ClipboardHaloOverlay.handler.removeCallbacks(focusHint)
            hintPending = false
            operationPanel?.let(::removeView)
            operationPanel = null
            waitingLabel = null
            readAgain = null
            recoveryMenu?.showOperationStatus(null)
        }

        fun showReading() {
            operationMessage = R.string.operation_reading_selection
            updateWaitingPanel()
        }

        fun resumeChoice() {
            if (choosingAction && sourceWaiting && hasWindowFocus() &&
                sourceState() == SourceWindowState.State.PRESENT) {
                sourceWaiting = false
                recoveryMenu?.showOperationStatus(null)
            }
        }

        fun sourceState(): SourceWindowState.State {
            if (source.manualCopy) {
                if (SourceWindowState.isForegroundSource(service, source)) return SourceWindowState.State.PRESENT
                if (!reviewingDelayedCopy && !confirmedDelayedCopy && SystemClock.uptimeMillis() < manualSourceDeadline &&
                    !SourceWindowState.hasDifferentForegroundApp(service, source)) return SourceWindowState.State.OBSCURED
                return SourceWindowState.State.REPLACED
            }
            val state = SourceWindowState.read(service, source.hostWindowId, source.menuWindowId, source.packageName)
            if (state != SourceWindowState.State.OBSCURED || !hasWindowFocus() ||
                choosingAction && (!reviewingDelayedCopy || source.knownSelection != null) ||
                !canUseRebuiltMenu()) return state
            val id = SourceWindowState.rebuiltMenuAfterCopy(service, source) ?: return state
            if (rebuiltMenuWindowId != null && rebuiltMenuWindowId != id) return state
            // The original button was already clicked. Pin the rebuilt popup while this candidate is reviewed.
            rebuiltMenuWindowId = id
            return SourceWindowState.State.PRESENT
        }

        fun canUseRebuiltMenu(): Boolean {
            if (!originalRequestPending || action != requestedAction || source.verifiedMenuBounds == null) return false
            // Only an already vetted candidate can outlive the copy interval for the user's confirmation.
            if (rebuiltMenuWindowId != null && source.knownSelection == null &&
                (reviewingDelayedCopy || confirmedDelayedCopy)) return true
            return TelegramCopyPolicy.isRecentEvent(startedUptime, SystemClock.uptimeMillis())
        }

        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (hasWindowFocus) {
                focusGeneration++
                if (choosingAction) resumeChoice() else post { readOnce(this) }
            } else if (current === this && !submitting && !choosingAction) {
                showWaiting(TelegramCopyDiagnostics.Stage.OVERLAY_WAITING_FOCUS)
            }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (Build.VERSION.SDK_INT >= 33) {
                val callback = OnBackInvokedCallback { handleBack() }
                findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(0, callback)
                backCallback = callback
            }
        }

        override fun onDetachedFromWindow() {
            cancelCopyCheck()
            if (Build.VERSION.SDK_INT >= 33) {
                backCallback?.let { findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(it) }
                backCallback = null
            }
            super.onDetachedFromWindow()
        }

        private fun handleBack() {
            if (recoveryMenu?.hideInlinePanel() != true) dismiss()
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) handleBack()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        override fun performClick(): Boolean = super.performClick()
    }

    private fun readOnce(session: Session) {
        if (current !== session || session.submitting || session.choosingAction || !session.isAttachedToWindow || !session.hasWindowFocus()) return
        if (!canOperate(session.source) || SystemClock.uptimeMillis() > session.expiresAt) {
            reject(session, TelegramCopyDiagnostics.Stage.REQUEST_EXPIRED, R.string.copy_probe_expired)
            return
        }
        if (session.sourceState() != SourceWindowState.State.PRESENT) { onWindowsChanged(); return }
        if (session.rebuiltMenuWindowId != null && !session.canUseRebuiltMenu()) {
            reject(session, TelegramCopyDiagnostics.Stage.REQUEST_EXPIRED, R.string.copy_probe_expired)
            return
        }
        if (session.copiedText != null) {
            session.hideHint()
            postAction(session, Runnable { executeOnce(session) })
            return
        }
        if (session.readGeneration == session.focusGeneration || session.readAttempts >= 2) {
            // Focus loss hides Retry. Restore the user's choice without spending another read.
            session.showWaiting(TelegramCopyDiagnostics.Stage.CLIP_UNAVAILABLE)
            return
        }
        val manual = session.source.manualCopy
        var checkedTimestamp: Long? = null
        if (manual || session.source.menuWindowId != null) {
            if (session.copyReadScheduled) return
            val description = try { readClipDescription(service) }
                catch (_: SecurityException) { null }
            if (manual && !isManualCandidate(session, description)) {
                reject(session, TelegramCopyDiagnostics.Stage.CLIP_NOT_FRESH, R.string.manual_copy_unavailable)
                return
            }
            if (!manual && (description == null || description.timestamp < session.startedWall)) {
                if (session.awaitCopyWrite()) return
                // Never request a known stale item's text. If only metadata was unavailable,
                // retain the single focused read and its normal retry and timestamp checks.
                if (description != null) {
                    reject(session, TelegramCopyDiagnostics.Stage.CLIP_NOT_FRESH, R.string.clipboard_not_fresh)
                    return
                }
            }
            if (rejectSensitive(session, description)) return
            checkedTimestamp = description?.timestamp
        }
        session.showReading()
        session.readGeneration = session.focusGeneration
        session.readAttempts++
        TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.OVERLAY_FOCUSED)
        val clip = try { readClipboard(service) }
            catch (_: SecurityException) { null }
        if (clip == null) {
            if (manual) {
                reject(session, TelegramCopyDiagnostics.Stage.CLIP_UNAVAILABLE, R.string.manual_copy_unavailable)
                return
            }
            // A competing window may win focus between the callback and the system read.
            // Wait for a real focus transition or an explicit retry, never poll the clipboard.
            session.showWaiting(TelegramCopyDiagnostics.Stage.CLIP_UNAVAILABLE)
            return
        }
        // The clipboard may change after the metadata check. Never extract a sensitive item,
        // even to reopen the wheel after Copy: rewriting it would also strip its sensitive flag.
        if (rejectSensitive(session, clip.description)) return
        if (manual) {
            // Only a fresh write associated with the user's WeChat menu tap can skip review.
            val item = if (clip.itemCount == 1) clip.getItemAt(0) else null
            val text = item?.takeIf { it.uri == null && it.intent == null }?.text
            if (!isManualCandidate(session, clip.description) || !IncomingText.isUsable(text) ||
                checkedTimestamp != clip.description.timestamp ||
                session.source.knownSelection?.let { !it.contentEquals(text) } == true) {
                reject(session, TelegramCopyDiagnostics.Stage.CLIP_NOT_FRESH, R.string.manual_copy_unavailable)
            } else if (session.hasWindowFocus() && session.sourceState() == SourceWindowState.State.PRESENT) {
                val tap = session.source.wechatCopyTapWall
                if (tap != null && session.source.packageName == TelegramCopyPolicy.WECHAT_PACKAGE &&
                    TelegramCopyPolicy.isWechatCopyAtTap(clip.description.timestamp, tap, session.finishedWall)) {
                    session.copiedText = text.toString()
                    session.hideHint()
                    postAction(session, Runnable { executeOnce(session) })
                } else session.confirmDelayedCopy(text.toString())
            } else reject(session, TelegramCopyDiagnostics.Stage.SOURCE_CLOSED, R.string.copy_source_closed)
            return
        }
        val timestamp = clip.description.timestamp
        val immediate = TelegramCopyPolicy.isFreshAssistedClip(timestamp, session.startedWall, session.finishedWall)
        if (!immediate && session.source.menuWindowId == null) {
            reject(session, TelegramCopyDiagnostics.Stage.CLIP_NOT_FRESH, R.string.clipboard_not_fresh)
            return
        }
        val item = if (clip.itemCount == 1) clip.getItemAt(0) else null
        val text = item?.takeIf { immediate || it.uri == null && it.intent == null }?.text
        val delayed = TelegramCopyPolicy.isDelayedCopyCandidate(timestamp, session.startedWall, session.finishedWall)
        val matchesNative = if (immediate || delayed) TelegramCopyPolicy.matchesNativeSelection(session.source.knownSelection, text)
            else clip.description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) &&
                TelegramCopyPolicy.matchesSlowNativeCopy(session.source.knownSelection, text, timestamp, session.startedWall, session.finishedWall)
        if (!immediate && !delayed && !matchesNative) {
            reject(session, TelegramCopyDiagnostics.Stage.CLIP_NOT_FRESH, R.string.clipboard_not_fresh)
            return
        }
        if (!IncomingText.isUsable(text)) {
            reject(session, TelegramCopyDiagnostics.Stage.NO_TEXT,
                if (text != null && text.length > IncomingText.MAX_LENGTH) R.string.text_too_long else R.string.clipboard_no_text)
            return
        }
        val plain = item?.uri == null && item?.intent == null
        if (session.source.requireNativeMatch &&
            (!matchesNative || !plain || !clip.description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN))) {
            reject(session, TelegramCopyDiagnostics.Stage.CLIP_NOT_FRESH, R.string.clipboard_not_fresh)
            return
        }
        session.verifiedRebuiltClip = plain && (matchesNative || session.source.knownSelection == null && immediate)
        if (session.rebuiltMenuWindowId != null && (!plain || session.source.knownSelection != null && !matchesNative)) {
            reject(session, TelegramCopyDiagnostics.Stage.CLIP_NOT_FRESH, R.string.clipboard_not_fresh)
            return
        }
        if (!immediate && !matchesNative) {
            // The source did not independently confirm this late write. Let the user review it.
            session.confirmDelayedCopy(text.toString())
            return
        }
        session.copiedText = text.toString()
        session.recoveryMenu?.apply {
            selectedText = text.toString()
            selectionTextKnown = true
        }
        session.hideHint()
        postAction(session, Runnable { executeOnce(session) })
    }

    private fun rejectSensitive(session: Session, description: ClipDescription?): Boolean {
        if (description?.isSensitiveClip() != true) return false
        reject(session, TelegramCopyDiagnostics.Stage.CLIP_SENSITIVE, R.string.clipboard_sensitive)
        return true
    }

    private fun isManualCandidate(session: Session, description: ClipDescription?): Boolean =
        description != null && description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) &&
            TelegramCopyPolicy.isManualCopyCandidate(description.timestamp, session.startedWall, session.finishedWall)

    private fun executeOnce(session: Session) {
        if (current !== session || session.submitting || !session.hasWindowFocus()) return
        val text = session.copiedText ?: return
        if (!AppRulesStore(session.context).actionsFor(session.source.packageName, ActionStore(session.context).allActions())
                .contains(session.action) || !canOperate(session.source) ||
            SystemClock.uptimeMillis() > session.expiresAt) {
            reject(session, TelegramCopyDiagnostics.Stage.REQUEST_EXPIRED, R.string.copy_probe_expired)
            return
        }
        if (session.sourceState() != SourceWindowState.State.PRESENT) { onWindowsChanged(); return }
        if (session.rebuiltMenuWindowId != null && (!session.canUseRebuiltMenu() || !session.verifiedRebuiltClip ||
                session.source.knownSelection != null && !TelegramCopyPolicy.matchesNativeSelection(session.source.knownSelection, text))) {
            reject(session, TelegramCopyDiagnostics.Stage.CLIP_NOT_FRESH, R.string.clipboard_not_fresh)
            return
        }
        session.submitting = true
        TelegramCopyDiagnostics.record(TelegramCopyDiagnostics.Stage.ACTION_REQUESTED)
        var error = R.string.action_no_app
        val success = executeAction?.invoke(session.context, session.action, text)
            ?: ActionExecutor.execute(session.context, session.action, text, { error = it }, session.source.packageName)
        TelegramCopyDiagnostics.record(if (success) TelegramCopyDiagnostics.Stage.ACTION_DISPATCHED
            else TelegramCopyDiagnostics.Stage.ACTION_FAILED)
        if (current === session) {
            if (success && HaloAppearance.keepAfterCopy(session.context, session.action)) session.keepCopyMenu()
            else if (success) dismiss() else session.showActionFailure(error)
        }
    }

    /** Dialogs and small app windows may take focus while the original host remains visible. */
    fun onWindowsChanged() {
        val session = current ?: return
        when (session.sourceState()) {
            SourceWindowState.State.PRESENT -> if (session.hasWindowFocus()) {
                if (session.choosingAction) session.resumeChoice() else session.post { readOnce(session) }
            }
            SourceWindowState.State.REPLACED -> reject(session, TelegramCopyDiagnostics.Stage.SOURCE_CLOSED, R.string.copy_source_closed)
            SourceWindowState.State.OBSCURED -> if (session.reviewingDelayedCopy) {
                reject(session, TelegramCopyDiagnostics.Stage.SOURCE_CLOSED, R.string.copy_source_closed)
            } else session.showWaiting(TelegramCopyDiagnostics.Stage.OVERLAY_WAITING_FOCUS)
        }
    }

    private fun reject(session: Session, stage: TelegramCopyDiagnostics.Stage, message: Int) {
        if (current !== session) return
        TelegramCopyDiagnostics.record(stage)
        Toast.makeText(HaloUi.localizedContext(service), message, Toast.LENGTH_LONG).show()
        dismiss()
    }

    fun dismiss() {
        val old = current ?: return
        current = null
        handler.removeCallbacks(old.timeout)
        old.cancelCopyCheck()
        handler.removeCallbacks(old.checkManualSource)
        old.hideHint()
        old.copiedText = null
        old.recoveryMenu?.apply {
            selectedText = ""
            onActionSelected = null
            onDismiss = null
        }
        old.recoveryMenu = null
        old.setOnClickListener(null)
        old.setOnTouchListener(null)
        try { manager.removeViewImmediate(old) } catch (_: IllegalArgumentException) { }
    }
}
