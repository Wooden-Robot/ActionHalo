package com.actionhalo.android

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.view.ContextThemeWrapper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RadialUxTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = ContextThemeWrapper(instrumentation.targetContext, android.R.style.Theme_Material_Light_NoActionBar)

    @Test fun unknownTextAllowsExplicitLinkResolutionButKnownNonLinksStayDisabled() = instrumentation.runOnMainSync {
        val link = HaloAction("link", "Link fixture", "", ActionType.OPEN_URL)
        val menu = RadialMenuView(context).apply { setActions(listOf(link)) }
        val button = actions(menu).single()
        assertFalse(button.isEnabled)
        menu.selectionTextKnown = false
        assertTrue(button.isEnabled)
        menu.selectedText = "Plain text"
        menu.selectionTextKnown = true
        assertFalse(button.isEnabled)
        menu.selectedText = "https://example.com/"
        assertTrue(button.isEnabled)
    }

    @Test fun tappingTheCenterLabelOrBrushingInFromBlankSpaceNeverExecutesAnAction() = instrumentation.runOnMainSync {
        val action = HaloAction("copy", "Copy fixture", "", ActionType.COPY)
        for (gta in listOf(false, true)) {
            val menu = RadialMenuView(context).apply { gtaModeEnabled = gta; setActions(listOf(action)) }
            measure(menu, 320)
            var executed = 0
            var dismissed = 0
            menu.onActionSelected = { executed++ }
            menu.onDismiss = { dismissed++ }
            val cx = menu.width / 2f
            val cy = menu.height / 2f
            val dp = menu.resources.displayMetrics.density
            val label = cx + 25 * dp
            touch(menu, MotionEvent.ACTION_DOWN, label, cy)
            touch(menu, MotionEvent.ACTION_UP, label, cy)
            assertEquals("The center label closes even when tapped away from its midpoint", 1, dismissed)
            assertEquals(0, executed)

            val edge = menu.width - 60 * dp
            touch(menu, MotionEvent.ACTION_DOWN, edge + dp, cy)
            touch(menu, MotionEvent.ACTION_MOVE, edge - dp, cy)
            touch(menu, MotionEvent.ACTION_UP, edge - dp, cy)
            assertEquals("Touch jitter must not turn a press on blank space into a selection", 0, executed)
            touch(menu, MotionEvent.ACTION_DOWN, cx, cy)
            touch(menu, MotionEvent.ACTION_MOVE, label, cy)
            touch(menu, MotionEvent.ACTION_UP, label, cy)
            assertEquals("An intentional directional drag still works at the same point", 1, executed)
        }
    }

    @Test fun newSelectionShowsItsActionImmediatelyAfterFeedbackOrFailure() = instrumentation.runOnMainSync {
        val choices = listOf(HaloAction("copy", "Copy fixture", "", ActionType.COPY),
            HaloAction("next", "Next fixture", "", ActionType.COPY))
        for (gta in listOf(false, true)) for (size in listOf(180, 320)) {
            val menu = RadialMenuView(context).apply { gtaModeEnabled = gta; setActions(choices) }
            measure(menu, size)
            val action = actions(menu).last()
            val x = (action.left + action.right) / 2f
            val y = (action.top + action.bottom) / 2f
            val executed = mutableListOf<String>()
            menu.onActionSelected = { executed += it.id }
            for (message in listOf(R.string.action_copied, R.string.action_no_app)) {
                if (message == R.string.action_copied) {
                    menu.beginInteractionSession()
                    menu.showActionFeedback(message)
                } else {
                    // The executor reports the error before its host re-enables interaction.
                    menu.showActionError(message)
                    menu.beginInteractionSession()
                }
                val center = buttons(menu).single { it.text.contains(context.getString(message)) }
                touch(menu, MotionEvent.ACTION_DOWN, center.x + center.width / 2, center.y + center.height / 2)
                touch(menu, MotionEvent.ACTION_MOVE, x, y)
                assertTrue("The user must see their next choice before releasing", center.text.contains(choices.last().title))
                assertFalse(center.contentDescription.contains(context.getString(message)))
                touch(menu, MotionEvent.ACTION_UP, x, y)
            }
            assertEquals(listOf("next", "next"), executed)
        }
    }

    @Test fun endingANewerOperationDoesNotRestoreAnOldError() = instrumentation.runOnMainSync {
        val menu = RadialMenuView(context).apply {
            setActions(listOf(HaloAction("copy", "Copy fixture", "", ActionType.COPY)))
        }
        measure(menu, 320)
        menu.showActionError(R.string.action_no_app)
        val error = context.getString(R.string.action_no_app)
        val center = buttons(menu).single { it.text.contains(error) }
        val waiting = context.getString(R.string.operation_reading_selection)
        menu.showOperationStatus(waiting)
        assertEquals(waiting, center.text.toString())
        menu.showOperationStatus(null)
        assertFalse(center.text.contains(error))
        assertFalse(center.contentDescription.contains(error))
    }

    @Test fun operationStatusAllowsSelectionAndPagingButCommittedActionsNeverRepeat() = instrumentation.runOnMainSync {
        val many = (1..18).map { HaloAction("status-$it", "Fixture $it", "", ActionType.COPY) }
        val menu = RadialMenuView(context).apply { setActions(many) }
        measure(menu, 320)
        var executed = 0
        var dismissed = 0
        menu.onActionSelected = { executed++ }
        menu.onDismiss = { dismissed++ }
        val status = context.getString(R.string.operation_reading_selection)
        menu.showOperationStatus(status)
        assertTrue(buttons(menu).any { it.text.toString() == status })
        val next = buttons(menu).single { it.contentDescription == context.getString(R.string.radial_next_page) }
        assertTrue("A waiting message must not prevent choosing a later-page action", next.isEnabled)
        val firstPageAction = actions(menu).first().contentDescription
        next.performClick()
        measure(menu, 320)
        assertNotEquals(firstPageAction, actions(menu).first().contentDescription)
        val action = actions(menu).first()
        val x = (action.left + action.right) / 2f
        val y = (action.top + action.bottom) / 2f
        touch(menu, MotionEvent.ACTION_DOWN, x, y)
        assertTrue("The operation status stays visible while choosing an action", buttons(menu).any { it.text.toString() == status })
        touch(menu, MotionEvent.ACTION_UP, x, y)
        assertEquals(1, executed)
        action.performClick()
        assertEquals("A submitted action must not run again while waiting", 1, executed)
        touch(menu, MotionEvent.ACTION_DOWN, menu.width / 2f, menu.height / 2f)
        touch(menu, MotionEvent.ACTION_UP, menu.width / 2f, menu.height / 2f)
        assertEquals(1, dismissed)
        menu.beginInteractionSession()
        actions(menu).first().performClick()
        assertEquals(2, executed)
    }

    @Test fun pendingActionKeepsItsPreviewUntilCancelledOrReadyToRetry() = instrumentation.runOnMainSync {
        val choices = (1..18).map { HaloAction("action-$it", "Fixture $it", "", ActionType.COPY) }
        for (gta in listOf(true, false)) for (size in listOf(320, 180)) {
            val menu = RadialMenuView(context).apply { gtaModeEnabled = gta; setActions(choices) }
            measure(menu, size)
            val executed = mutableListOf<String>()
            menu.onActionSelected = { executed += it.id }
            var dismissed = 0
            menu.onDismiss = { dismissed++ }
            val next = buttons(menu).single { it.contentDescription == context.getString(R.string.radial_next_page) }
            val (first, second) = actions(menu)
            first.performClick()
            val center = buttons(menu).single { it.text.contains(choices.first().title) }
            val x = second.x + second.width / 2f
            val y = second.y + second.height / 2f
            touch(menu, MotionEvent.ACTION_DOWN, x, y)
            assertTrue("Another press must not appear to submit a different action", center.text.contains(choices.first().title))
            touch(menu, MotionEvent.ACTION_UP, x, y)
            hover(menu, second)
            assertTrue(center.text.contains(choices.first().title))
            assertFalse(first.isClickable)
            assertFalse(second.isEnabled)
            assertFalse("Paging must be unavailable while the submitted action is pending", next.isEnabled)
            assertEquals(listOf(choices.first().id), executed)
            touch(menu, MotionEvent.ACTION_DOWN, center.x + center.width / 2, center.y + center.height / 2)
            touch(menu, MotionEvent.ACTION_UP, center.x + center.width / 2, center.y + center.height / 2)
            assertEquals(1, dismissed)
            menu.beginInteractionSession()
            assertTrue(next.isEnabled)
            assertTrue(first.isClickable)
            assertTrue(second.isEnabled)
            touch(menu, MotionEvent.ACTION_DOWN, x, y)
            assertTrue(center.text.contains(choices[1].title))
            hover(menu, first)
            assertTrue("Hover must not take over a held touch", center.text.contains(choices[1].title))
            hover(menu, first, MotionEvent.ACTION_HOVER_EXIT)
            assertTrue("Hover exit must not clear a held touch", center.text.contains(choices[1].title))
            touch(menu, MotionEvent.ACTION_UP, x, y)
            assertEquals(listOf(choices[0].id, choices[1].id), executed)
        }
    }

    @Test fun keyboardFocusAfterMouseHoverPreviewsTheActionEnterExecutes() {
        val choices = listOf(HaloAction("copy", "Copy fixture", "", ActionType.COPY),
            HaloAction("share", "Share fixture", "", ActionType.SHARE))
        val executed = mutableListOf<String>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var menu: RadialMenuView
            var wasTouchMode = false
            var dismissed = 0
            scenario.onActivity { activity ->
                menu = RadialMenuView(activity).apply {
                    setActions(choices)
                    onActionSelected = { executed += it.id }
                    onDismiss = { dismissed++ }
                }
                activity.setContentView(menu)
                wasTouchMode = menu.isInTouchMode
            }
            instrumentation.settleInput()
            try {
                lateinit var center: Button
                scenario.onActivity {
                    val (first, second) = actions(menu)
                    assertTrue(first.requestFocusFromTouch())
                    hover(menu, first)
                    center = buttons(menu).single { it.text.contains(choices[0].title) }
                    assertTrue(second.requestFocus())
                    assertTrue("Keyboard focus should replace the last pointer preview", center.text.contains(choices[1].title))
                    assertTrue(center.text.contains(menu.context.getString(R.string.radial_enter, "02")))
                    assertTrue(center.requestFocus())
                    hover(menu, first)
                    assertTrue(center.text.contains(choices[0].title))
                }
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
                scenario.onActivity {
                    assertEquals("Enter on the close button must never execute the hovered action", 1, dismissed)
                    assertTrue(executed.isEmpty())
                    val (first, second) = actions(menu)
                    assertTrue(second.requestFocus())
                    hover(menu, first)
                    assertTrue(center.text.contains(choices[0].title))
                }
                instrumentation.sendKeySync(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                try {
                    scenario.onActivity {
                        assertTrue("Enter must preview the focused action before release", center.text.contains(choices[1].title))
                        assertTrue(center.text.contains(menu.context.getString(R.string.radial_enter, "02")))
                        hover(menu, actions(menu).first())
                        assertTrue("Hover must not take over a held Enter key", center.text.contains(choices[1].title))
                        assertTrue(executed.isEmpty())
                    }
                } finally {
                    instrumentation.sendKeySync(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                }
                scenario.onActivity { assertEquals(listOf(choices[1].id), executed) }
            } finally { instrumentation.setInTouchMode(wasTouchMode) }
        }
    }

    @Test fun narrowGtaMenusKeepIconsLegibleWithLargeFonts() = instrumentation.runOnMainSync {
        val copy = HaloAction("copy", "Copy fixture", "", ActionType.COPY)
        for (scale in listOf(2f, 1f)) {
            val config = Configuration(context.resources.configuration).apply { fontScale = scale }
            val themed = ContextThemeWrapper(context.createConfigurationContext(config), android.R.style.Theme_Material_Light_NoActionBar)
            val menu = RadialMenuView(themed).apply { setActions(listOf(copy)) }
            for (size in listOf(240, 260, 280)) {
                measure(menu, size)
                val height = copyInkRows(actions(menu).single()).count() / menu.resources.displayMetrics.density
                assertTrue("The copy icon is only ${height}dp tall at ${size}dp, font scale $scale", height >= 12f)
            }
        }
    }

    @Test fun tappingTheVisibleEdgeOfAnOrdinaryIconExecutesItInANarrowMenu() = instrumentation.runOnMainSync {
        val copy = HaloAction("copy", "Copy fixture", "", ActionType.COPY)
        val menu = RadialMenuView(context).apply { gtaModeEnabled = false; setActions(listOf(copy)) }
        measure(menu, 240)
        val button = actions(menu).single()
        val ink = copyInkRows(button)
        assertFalse(ink.isEmpty())
        val x = button.left + button.width / 2 + 0.5f
        val y = button.top + ink.first + 0.5f
        val events = mutableListOf<String>()
        menu.onActionSelected = { events += it.id }
        menu.onDismiss = { events += "dismiss" }
        touch(menu, MotionEvent.ACTION_DOWN, x, y)
        touch(menu, MotionEvent.ACTION_UP, x, y)
        assertEquals("Tapping the visible upper stroke must execute the action", listOf(copy.id), events)
    }

    @Test fun compactLayoutPreservesOrderOffersReachablePagingAndDoesNotChangeTheSavedPageSize() = instrumentation.runOnMainSync {
        val settings = context.getSharedPreferences(HaloAppearance.SETTINGS_NAME, Context.MODE_PRIVATE)
        val previous = settings.all[HaloAppearance.ACTIONS_PER_PAGE_KEY]
        try {
            HaloAppearance.setActionsPerPage(context, 16)
            val many = (1..18).map { HaloAction("compact-$it", "Fixture $it", "", ActionType.COPY) }
            for (size in listOf(180, 220, 240, 280, 299)) {
                val menu = RadialMenuView(context).apply { setActions(many) }
                SourceAppControls.bind(menu, "com.example.compact") { }
                measure(menu, size)
                val count = if (size < 208) 2 else 4
                assertEquals(many.take(count).map { it.title }, actions(menu).map { it.contentDescription.toString() })
                val pager = buttons(menu).single { it.contentDescription == context.getString(R.string.radial_next_page) }
                val options = buttons(menu).single { it.contentDescription == context.getString(R.string.source_app_options) }
                val optionsBounds = Rect(options.left, options.top, options.right, options.bottom)
                assertTrue(Rect(0, 0, menu.width, menu.height).contains(optionsBounds))
                assertTrue(pager.isEnabled)
                actions(menu).forEach { button ->
                    assertTrue(button.left >= 0 && button.top >= 0 && button.right <= menu.width && button.bottom <= pager.top)
                    assertFalse(Rect.intersects(optionsBounds, Rect(button.left, button.top, button.right, button.bottom)))
                    assertTrue("Small windows still need a usable icon target", button.height >= 40 * menu.resources.displayMetrics.density)
                }
                pager.performClick()
                measure(menu, size)
                assertEquals(many.drop(count).take(count).map { it.title }, actions(menu).map { it.contentDescription.toString() })
                assertEquals(16, HaloAppearance.actionsPerPage(context))
                val executed = mutableListOf<String>()
                menu.onActionSelected = { executed += it.id }
                val selected = actions(menu).last()
                val x = (selected.left + selected.right) / 2f
                val y = (selected.top + selected.bottom) / 2f
                touch(menu, MotionEvent.ACTION_DOWN, x, y)
                touch(menu, MotionEvent.ACTION_UP, x, y)
                assertEquals(listOf(many[count * 2 - 1].id), executed)
                val bitmap = Bitmap.createBitmap(menu.width, menu.height, Bitmap.Config.ARGB_8888)
                try { menu.draw(Canvas(bitmap)) } finally { bitmap.recycle() }
            }
            for (gta in listOf(true, false)) {
                val resizing = RadialMenuView(context).apply { gtaModeEnabled = gta; setActions(many) }
                measure(resizing, 180)
                assertEquals(2, actions(resizing).size)
                for (size in listOf(300, 304, 320)) {
                    measure(resizing, size)
                    assertEquals("Keep the full wheel at ${size}dp, GTA=$gta", 16, actions(resizing).size)
                    assertTrue(buttons(resizing).any { it.text.contains("ActionHalo") })
                }
            }
            assertEquals(16, HaloAppearance.actionsPerPage(context))
        } finally {
            val editor = settings.edit()
            if (previous is Int) editor.putInt(HaloAppearance.ACTIONS_PER_PAGE_KEY, previous) else editor.remove(HaloAppearance.ACTIONS_PER_PAGE_KEY)
            editor.commit()
        }
    }

    @Test fun safeAnchorKeepsTheEntireWheelAndFooterInsideEveryScreenCorner() {
        val screen = Rect(10, 30, 410, 730)
        val content = RectF(90f, 220f, 310f, 500f)
        for (x in listOf(-500f, 500f)) for (y in listOf(-900f, 900f)) {
            val (dx, dy) = HaloSafeArea.fittedShift(screen, content, x, y, 4f)
            val fitted = RectF(content).apply { offset(dx, dy) }
            assertTrue(fitted.left >= 14f && fitted.right <= 406f && fitted.top >= 34f && fitted.bottom <= 726f)
        }
        assertEquals(12f to 9f, HaloSafeArea.fittedShift(screen, content, 12f, 9f, 4f))
    }

    @Test fun characterProtectionKeepsRealGlyphsAndIgnoresOnlyExactNodePlaceholders() {
        val source = Rect(63, 286, 1021, 1076)
        val beforeLigature = RectF(359f, 299f, 399f, 380f)
        val afterLigature = RectF(399f, 299f, 433f, 380f)
        assertEquals("A missing ligature character must not protect the textarea's empty space",
            Rect(359, 299, 433, 380), HaloSafeArea.characterLocationBounds(source,
                listOf(beforeLigature, RectF(source), afterLigature)))
        for (coarse in listOf(listOf(RectF(source)), listOf(RectF(source), RectF(source)))) {
            assertEquals("Coarse-only character data must retain the conservative source bounds",
                source, HaloSafeArea.characterLocationBounds(source, coarse))
        }
        assertEquals("A legitimate large glyph is not a full-node placeholder",
            Rect(70, 299, 1000, 1000), HaloSafeArea.characterLocationBounds(source,
                listOf(beforeLigature, RectF(70f, 300f, 1000f, 1000f))))
        assertEquals("Overflow must be classified before clipping it to the source",
            source, HaloSafeArea.characterLocationBounds(source,
                listOf(beforeLigature, RectF(50f, 270f, 1040f, 1100f))))
        assertEquals("Multiple real lines may legitimately union to the entire source bounds",
            source, HaloSafeArea.characterLocationBounds(source,
                listOf(RectF(63f, 286f, 200f, 380f), RectF(900f, 1000f, 1021f, 1076f))))
    }

    @Test fun distinctDefaultSymbolsHaveTransparentCornersAndMatchingPickerNames() = instrumentation.runOnMainSync {
        val catalog = ActionStore(context).allActions()
        assertNotEquals(ActionIcons.resource(catalog.single { it.id == "google" }), ActionIcons.resource(catalog.single { it.id == "translate" }))
        assertNotEquals(ActionIcons.resource(catalog.single { it.id == "baidu" }), ActionIcons.resource(catalog.single { it.id == "douban" }))
        assertEquals(ActionIcons.options.size, context.resources.getStringArray(R.array.action_icon_names).size)
        for (key in ActionIcons.options.keys) {
            val drawable = requireNotNull(context.getDrawable(ActionIcons.options.getValue(key)))
            val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            try {
                drawable.setBounds(0, 0, 96, 96)
                drawable.draw(Canvas(bitmap))
                assertEquals(0, Color.alpha(bitmap.getPixel(0, 0)))
                assertEquals(0, Color.alpha(bitmap.getPixel(95, 95)))
                var ink = false
                for (y in 0 until 96) for (x in 0 until 96) if (Color.alpha(bitmap.getPixel(x, y)) > 0) ink = true
                assertTrue("$key must contain a visible transparent symbol", ink)
            } finally { bitmap.recycle() }
        }
    }

    // Sample the top and bottom strokes through the rendered copy symbol's center column.
    private fun copyInkRows(button: Button): IntRange {
        val bitmap = Bitmap.createBitmap(button.width, button.height, Bitmap.Config.ARGB_8888)
        try {
            button.draw(Canvas(bitmap))
            val rows = (0 until button.height).filter { Color.alpha(bitmap.getPixel(button.width / 2, it)) >= 128 }
            return if (rows.isEmpty()) IntRange.EMPTY else rows.first()..rows.last()
        } finally { bitmap.recycle() }
    }

    private fun measure(menu: RadialMenuView, sizeDp: Int) {
        val size = (sizeDp * menu.resources.displayMetrics.density).toInt()
        val spec = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
        menu.measure(spec, spec)
        menu.layout(0, 0, size, size)
    }

    private fun buttons(menu: RadialMenuView) = (0 until menu.childCount).map(menu::getChildAt).filterIsInstance<Button>()
    private fun actions(menu: RadialMenuView) = buttons(menu).filter { it.contentDescription?.toString()?.contains("fixture", true) == true }
    private fun hover(menu: RadialMenuView, button: Button, action: Int = MotionEvent.ACTION_HOVER_MOVE) {
        val event = MotionEvent.obtain(0, 1, action,
            button.x + button.width / 2f, button.y + button.height / 2f, 0)
        event.source = InputDevice.SOURCE_MOUSE
        try { menu.dispatchGenericMotionEvent(event) } finally { event.recycle() }
    }
    private fun touch(menu: RadialMenuView, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(0, 1, action, x, y, 0)
        try { menu.dispatchTouchEvent(event) } finally { event.recycle() }
    }
}
