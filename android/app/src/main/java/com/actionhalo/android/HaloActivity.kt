package com.actionhalo.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast

/** User-invoked text-menu/share target. Never needs accessibility access. */
open class HaloActivity : Activity() {
    companion object { const val EXTRA_DEMO_TEXT = "com.actionhalo.android.DEMO_TEXT" }
    private var copyHeld = false
    private var activeMenu: RadialMenuView? = null
    private val expireCopy = Runnable { if (copyHeld) finish() }
    protected open val sourcePackage: String? get() = callingActivity?.packageName?.takeUnless { it == packageName }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        receiveText()
    }

    protected open fun receiveText() {
        val selected = try {
            when (intent.action) {
                Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
                Intent.ACTION_SEND -> intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
                else -> if (callingActivity?.packageName == packageName || intent.action == null)
                    intent.getCharSequenceExtra(EXTRA_DEMO_TEXT) else null
            }
        } catch (_: RuntimeException) { null }
        showHalo(selected)
    }

    protected fun showHalo(selected: CharSequence?) {
        if (!IncomingText.isUsable(selected)) {
            Toast.makeText(this, if (selected != null && selected.length > IncomingText.MAX_LENGTH)
                R.string.text_too_long else R.string.empty_text, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val text = selected.toString()
        val actions = AppRulesStore(this).actionsFor(sourcePackage, ActionStore(this).allActions())
        if (actions.isEmpty()) {
            Toast.makeText(this, R.string.no_actions, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val gtaMode = HaloAppearance.isGtaModeEnabled(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setDimAmount(HaloAppearance.dimAmount(this))
        val root = FrameLayout(this)
        HaloAppearance.bindBackdrop(root, window.attributes) { window.attributes = it }
        val menu = RadialMenuView(this).apply {
            gtaModeEnabled = gtaMode
            selectedText = text
            setActions(actions)
            onDismiss = { finish() }
            onActionSelected = { action ->
                val currentActions = AppRulesStore(this@HaloActivity).actionsFor(sourcePackage,
                    ActionStore(this@HaloActivity).allActions())
                if (action !in currentActions) {
                    if (currentActions.isEmpty()) {
                        Toast.makeText(this@HaloActivity, R.string.no_actions, Toast.LENGTH_SHORT).show()
                        finish()
                    } else {
                        setActions(currentActions)
                        showActionError(R.string.actions_changed)
                    }
                } else if (ActionExecutor.execute(this@HaloActivity, action, text, ::showActionError, sourcePackage)) {
                    if (HaloAppearance.keepAfterCopy(this@HaloActivity, action)) {
                        if (!copyHeld) window.decorView.postDelayed(expireCopy, HaloAppearance.COPY_SESSION_MS)
                        copyHeld = true
                        beginInteractionSession()
                        showActionFeedback(R.string.action_copied)
                    } else finish()
                } else beginInteractionSession()
            }
        }
        activeMenu = menu
        SourceAppControls.bind(menu, sourcePackage, close = ::finish)
        menu.bindTouchSurface(root)
        val preferredSize = HaloUi.dp(this, HaloAppearance.menuSizeDp(this))
        val size = minOf(preferredSize, resources.displayMetrics.widthPixels - HaloUi.dp(this, 16))
        root.addView(menu, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        HaloSafeArea.bindInitialPlacement(root, menu)
        setContentView(root)
        HaloUi.applyInsets(this, root)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(0) { handleBack() }
        }
        menu.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // A touch-opened panel has no focused child to receive the first hardware key.
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE) activeMenu?.let { return it.dispatchKeyEvent(event) }
        return super.dispatchKeyEvent(event)
    }

    // Android 13+ uses the platform callback in showHalo. Older releases call this method.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Deprecated("Legacy back dispatch for Android 8–12")
    override fun onBackPressed() = handleBack()

    private fun handleBack() {
        if (activeMenu?.hideInlinePanel() != true) finish()
    }

    override fun onStop() {
        super.onStop()
        if (copyHeld) finish()
    }

    override fun onDestroy() {
        window.decorView.removeCallbacks(expireCopy)
        activeMenu?.apply { selectedText = ""; onActionSelected = null; onDismiss = null }
        activeMenu = null
        super.onDestroy()
    }
}
