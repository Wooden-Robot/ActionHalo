package com.actionhalo.android

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout

/** Compact prompts that leave the original menu visible and touchable. */
internal class ManualMenuCopyPrompt private constructor(private val manager: WindowManager, private val panel: View) {
    fun dismiss() {
        try { manager.removeViewImmediate(panel) } catch (_: IllegalArgumentException) { }
    }

    companion object {
        fun showWaiting(service: AccessibilityService, screen: Rect, menuBounds: Rect,
            onCancel: () -> Unit): ManualMenuCopyPrompt? {
            val context = HaloUi.localizedContext(service)
            val panel = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = HaloUi.shape(context, HaloUi.surface)
                val inset = HaloUi.dp(context, 4)
                setPaddingRelative(HaloUi.dp(context, 16), inset, inset, inset)
                addView(HaloUi.label(context, context.getString(R.string.operation_getting_selection), 15f).apply {
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(HaloUi.button(context, context.getString(R.string.cancel)).apply {
                    setOnClickListener { onCancel() }
                    // Cancel before a restored menu can finish the request during a held press.
                    setOnTouchListener { button, event ->
                        if (event.actionMasked == MotionEvent.ACTION_DOWN) button.performClick()
                        true
                    }
                })
            }
            return attach(service, screen, menuBounds, panel, "ActionHalo waiting for selection")
        }

        fun show(service: AccessibilityService, screen: Rect, menuBounds: Rect, action: HaloAction,
            onWechatTouch: ((Long) -> Unit)?,
            onContinue: () -> Unit, onCancel: () -> Unit): ManualMenuCopyPrompt? {
            val context = HaloUi.localizedContext(service)
            val wechat = onWechatTouch != null
            val panel = HaloUi.column(context, 12).apply {
                background = HaloUi.shape(context, HaloUi.surface)
                if (onWechatTouch != null) observeOutsideTouch(this, onWechatTouch)
                val instruction = if (wechat) R.string.wechat_copy_instruction else R.string.manual_copy_instruction
                addView(HaloUi.label(context, context.getString(instruction, action.title)).apply {
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                })
                addView(LinearLayout(context).apply {
                    addView(HaloUi.button(context, context.getString(R.string.manual_copy_done), primary = !wechat).apply {
                        setOnClickListener { onContinue() }
                    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    addView(HaloUi.button(context, context.getString(R.string.cancel)).apply {
                        setOnClickListener { onCancel() }
                        if (wechat) setOnTouchListener { button, event ->
                            if (event.actionMasked == MotionEvent.ACTION_DOWN) button.performClick()
                            true
                        }
                    })
                })
            }
            return attach(service, screen, menuBounds, panel, "ActionHalo manual copy", watchOutside = wechat)
        }

        // ACTION_OUTSIDE only reports the time of an external touch. There is no click on
        // this panel to perform. The original menu and the accessible buttons own their taps.
        @android.annotation.SuppressLint("ClickableViewAccessibility")
        private fun observeOutsideTouch(panel: View, onTouch: (Long) -> Unit) {
            panel.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) onTouch(event.eventTime)
                false
            }
        }

        @android.annotation.SuppressLint("RtlHardcoded")
        private fun attach(service: AccessibilityService, screen: Rect, menuBounds: Rect, panel: View,
            windowTitle: String, watchOutside: Boolean = false): ManualMenuCopyPrompt? {
            val context = panel.context
            val margin = HaloUi.dp(context, 8)
            val safe = Rect(screen).apply { inset(margin, margin) }
            if (safe.isEmpty || menuBounds.isEmpty) return null
            // Prefer below the menu, then above it. Side placement also covers landscape menus.
            val regions = listOf(
                Rect(safe.left, maxOf(safe.top, menuBounds.bottom + margin), safe.right, safe.bottom),
                Rect(safe.left, safe.top, safe.right, minOf(safe.bottom, menuBounds.top - margin)),
                Rect(maxOf(safe.left, menuBounds.right + margin), safe.top, safe.right, safe.bottom),
                Rect(safe.left, safe.top, minOf(safe.right, menuBounds.left - margin), safe.bottom),
            )
            for (region in regions) {
                val width = minOf(HaloUi.dp(context, 320), region.width())
                if (width < HaloUi.dp(context, 200) || region.height() <= 0) continue
                panel.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                val height = panel.measuredHeight
                if (height > region.height()) continue
                val left = (menuBounds.centerX() - width / 2).coerceIn(region.left, region.right - width)
                val top = menuBounds.centerY().coerceIn(region.top, region.bottom - height)
                val params = WindowManager.LayoutParams(width, height, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT).apply {
                    gravity = Gravity.TOP or Gravity.LEFT
                    x = left - screen.left
                    y = top - screen.top
                    title = windowTitle
                    if (watchOutside) flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                    if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
                }
                val manager = service.getSystemService(WindowManager::class.java)
                return try { manager.addView(panel, params); ManualMenuCopyPrompt(manager, panel) }
                catch (_: WindowManager.BadTokenException) { null }
                catch (_: SecurityException) { null }
            }
            return null
        }
    }
}
