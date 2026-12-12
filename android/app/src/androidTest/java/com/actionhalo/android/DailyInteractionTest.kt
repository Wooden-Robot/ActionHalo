package com.actionhalo.android

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Rect
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DailyInteractionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val target get() = instrumentation.targetContext
    private val names = listOf("halo_actions", HaloAppearance.SETTINGS_NAME, "app_rules", "action_destinations")
    private val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("daily_test_$name", mode)
    }
    private val pkg = "com.example.reader"
    @Before fun before() = clear()
    @After fun after() = clear()
    private fun clear() { AppRulesStore.clearVisitPauses(); names.forEach { assertTrue(context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()) } }

    @Test fun temporaryAppPauseKeepsActionRulesAndManualActionsAndExpiresWithoutChangingTheGlobalPause() {
        val rules = AppRulesStore(context)
        val store = ActionStore(context)
        val profile = AppRulesStore.Profile(AppRulesStore.TriggerMode.AUTO, listOf("google", "copy"))
        rules.setProfile(pkg, profile)
        val actions = rules.actionsFor(pkg, store.allActions())
        rules.pauseAppFor(pkg, AppRulesStore.TEN_MINUTES)
        assertFalse(rules.allowsAutomatic(pkg, true))
        assertFalse(rules.allowsButton(pkg, true))
        assertTrue(rules.allowsAutomatic("com.example.other", true))
        assertFalse(rules.isPaused())
        assertEquals(profile, rules.profile(pkg))
        assertEquals(actions, rules.actionsFor(pkg, store.allActions()))
        val prefs = context.getSharedPreferences("app_rules", Context.MODE_PRIVATE)
        val temporary = JSONObject(prefs.getString("temporary_app_pauses", "{}")!!)
        temporary.getJSONObject(pkg).put("wall", System.currentTimeMillis() - 1)
        prefs.edit().putString("temporary_app_pauses", temporary.toString()).commit()
        assertEquals(0L, rules.appPauseRemainingMillis(pkg))
        assertTrue(rules.allowsAutomatic(pkg, false))
        rules.pauseAppFor(pkg, AppRulesStore.TEN_MINUTES)
        rules.resumeApp(pkg)
        assertTrue(rules.pausedPackages().isEmpty())
        assertEquals(profile, rules.profile(pkg))
    }

    @Test fun visitPauseEndsWhenTheVerifiedSourceLeavesAndDoesNotPersistInConfiguration() {
        val rules = AppRulesStore(context)
        rules.pauseAppVisit(pkg, 123)
        assertFalse(rules.allowsAutomatic(pkg, true))
        assertFalse(rules.allowsButton(pkg, true))
        assertTrue(rules.actionsFor(pkg, ActionStore(context).allActions()).isNotEmpty())
        assertTrue(rules.pausedPackages().contains(pkg))
        rules.refreshVisitPauses { id -> id == 123 }
        assertTrue(rules.isVisitPaused(pkg))
        assertFalse(ConfigurationBackup(context).export().contains(pkg))
        rules.refreshVisitPauses { false }
        assertFalse(rules.isVisitPaused(pkg))
        assertTrue(rules.allowsAutomatic(pkg, true))
        rules.pauseAppVisit(pkg, 456)
        rules.resumeApp(pkg)
        assertTrue(rules.pausedPackages().isEmpty())
    }

    @Test fun sourceOptionsAreTappedWithoutSelectingAnActionAndPreserveTheSourceProfile() = instrumentation.runOnMainSync {
        val rules = AppRulesStore(context)
        val profile = AppRulesStore.Profile(AppRulesStore.TriggerMode.AUTO, listOf("copy", "google"))
        rules.setProfile(pkg, profile)
        var closed = 0
        var executed = 0
        fun menu() = RadialMenuView(context).apply {
            setActions(ActionStore(context).actions())
            onActionSelected = { executed++ }
            SourceAppControls.bind(this, pkg) { closed++ }
            val size = HaloUi.dp(context, 320)
            measure(View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY))
            layout(0, 0, size, size)
        }
        val first = menu()
        val options = descendants(first).filterIsInstance<Button>().single { it.contentDescription == context.getString(R.string.source_app_options) }
        val now = android.os.SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, now + action, action, (options.left + options.right) / 2f, (options.top + options.bottom) / 2f, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            first.dispatchTouchEvent(event); event.recycle()
        }
        assertTrue(descendants(first).any { it is ScrollView })
        assertFalse("Manual entries cannot enable an automatic trigger",
            descendants(first).any { it.tag == "source_switch_trigger" })
        assertEquals(0, executed)
        descendants(first).single { it.tag == "source_pause_app" }.performClick()
        assertEquals(1, closed)
        assertTrue(rules.appPauseRemainingMillis(pkg) > 0)
        assertEquals(profile, rules.profile(pkg))
        val second = menu()
        second.onSourceAppOptions!!.invoke()
        descendants(second).single { it.tag == "source_disable_app" }.performClick()
        assertEquals("Opening the confirmation must not disable the app", profile, rules.profile(pkg))
        descendants(second).single { it.tag == "source_cancel_disable" }.performClick()
        assertEquals(profile, rules.profile(pkg))
        assertEquals(1, closed)
        descendants(second).single { it.tag == "source_disable_app" }.performClick()
        descendants(second).single { it.tag == "source_confirm_disable" }.performClick()
        assertEquals(AppRulesStore.TriggerMode.OFF, rules.triggerMode(pkg))
        assertEquals(profile.actions, rules.profile(pkg).actions)
        assertEquals(2, closed)
    }

    @Test fun quickTriggerChangeKeepsNewActionOrderAndRespectsADisabledApp() = instrumentation.runOnMainSync {
        val rules = AppRulesStore(context)
        val menu = RadialMenuView(context)
        menu.setActions(ActionStore(context).actions())
        SourceAppControls.bind(menu, pkg, 12) { menu.hideInlinePanel() }
        fun openModeChoice(): View {
            menu.onSourceAppOptions!!.invoke()
            return descendants(menu).single { it.tag == "source_switch_trigger" }
        }
        val change = openModeChoice()
        val actions = listOf("google", "copy")
        rules.setProfile(pkg, AppRulesStore.Profile(actions = actions))
        change.performClick()
        assertEquals(AppRulesStore.Profile(AppRulesStore.TriggerMode.BUTTON, actions), rules.profile(pkg))
        val stale = openModeChoice()
        rules.updateDisabledPackages(disable = setOf(pkg))
        stale.performClick()
        assertEquals(AppRulesStore.Profile(AppRulesStore.TriggerMode.OFF, actions), rules.profile(pkg))
    }

    @Test fun repeatingATapAtTheCenterOfDisableCannotConfirmIt() = instrumentation.runOnMainSync {
        for (sizeDp in listOf(400, 320, 240)) for (source in listOf(null, 12)) {
            val menu = RadialMenuView(context)
            SourceAppControls.bind(menu, pkg, source) { menu.hideInlinePanel() }
            menu.onSourceAppOptions!!.invoke()
            fun bounds(tag: String): android.graphics.Rect {
                val size = HaloUi.dp(context, sizeDp)
                val spec = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
                menu.measure(spec, spec)
                menu.layout(0, 0, size, size)
                val button = descendants(menu).single { it.tag == tag }
                if (tag == "source_disable_app") {
                    val scroll = descendants(menu).filterIsInstance<ScrollView>().single()
                    scroll.scrollTo(0, (button.bottom - scroll.height).coerceAtLeast(0))
                }
                return android.graphics.Rect(0, 0, button.width, button.height).also {
                    menu.offsetDescendantRectToMyCoords(button, it)
                }
            }
            val entry = bounds("source_disable_app")
            assertTrue(entry.centerY() in 0 until menu.height)
            descendants(menu).single { it.tag == "source_disable_app" }.performClick()
            val confirm = bounds("source_confirm_disable")
            assertTrue(minOf(confirm.width(), confirm.height()) >= HaloUi.dp(context, 48))
            assertFalse("Repeat tap on $entry must miss $confirm at ${sizeDp}dp (source=$source)",
                confirm.contains(entry.centerX(), entry.centerY()))
        }
    }

    @Test fun buttonRoundTripDoesNotOverrideTheGlobalSwitch() = instrumentation.runOnMainSync {
        val settings = context.getSharedPreferences(HaloAppearance.SETTINGS_NAME, Context.MODE_PRIVATE)
        settings.edit().putBoolean("auto_popup_enabled", true).putBoolean("accessibility_consent", true).apply()
        val rules = AppRulesStore(context)
        val profile = AppRulesStore.Profile(actions = listOf("google", "copy"))
        rules.setProfile(pkg, profile)
        val menu = RadialMenuView(context)
        SourceAppControls.bind(menu, pkg, 12) { menu.hideInlinePanel() }
        fun switchMode() {
            menu.onSourceAppOptions!!.invoke()
            descendants(menu).single { it.tag == "source_switch_trigger" }.performClick()
        }
        switchMode()
        assertEquals(AppRulesStore.TriggerMode.BUTTON, rules.triggerMode(pkg))
        switchMode()
        assertTrue(rules.allowsAutomatic(pkg, true))
        settings.edit().putBoolean("auto_popup_enabled", false).apply()
        assertFalse("After switching back, turning off the default must stop popups", rules.allowsAutomatic(pkg, false))
        assertEquals(profile, rules.profile(pkg))
    }

    @Test fun enablingAnExceptionNeedsAnExplicitChoiceAndRespectsMenuDefaults() = instrumentation.runOnMainSync {
        val settings = context.getSharedPreferences(HaloAppearance.SETTINGS_NAME, Context.MODE_PRIVATE)
        settings.edit().putBoolean("accessibility_consent", true).apply()
        val rules = AppRulesStore(context)
        val button = AppRulesStore.Profile(AppRulesStore.TriggerMode.BUTTON, listOf("copy"))
        rules.setProfile(pkg, button)
        val menu = RadialMenuView(context)
        SourceAppControls.bind(menu, pkg, 12) { menu.hideInlinePanel() }
        fun option(label: Int): Button {
            menu.onSourceAppOptions!!.invoke()
            return descendants(menu).filterIsInstance<Button>().single { it.tag == "source_switch_trigger" }
                .also { assertEquals(context.getString(label), it.text.toString()) }
        }
        val stale = option(R.string.source_use_wheel)
        settings.edit().putBoolean(TelegramCopyPolicy.STANDARD_MENU_SETTING, true).apply()
        stale.performClick()
        assertEquals("A stale panel must not enable an exception", button, rules.profile(pkg))
        option(R.string.source_follow_global).performClick()
        assertEquals(button.copy(trigger = AppRulesStore.TriggerMode.DEFAULT), rules.profile(pkg))
        option(R.string.source_use_button).performClick()
        settings.edit().putBoolean(TelegramCopyPolicy.STANDARD_MENU_SETTING, false).apply()
        option(R.string.source_use_wheel).performClick()
        assertEquals(button.copy(trigger = AppRulesStore.TriggerMode.AUTO), rules.profile(pkg))
    }

    @Test fun manualQuickSettingsDoNotOfferToPauseADisabledApp() = instrumentation.runOnMainSync {
        val rules = AppRulesStore(context)
        rules.updateDisabledPackages(disable = setOf(pkg))
        val menu = RadialMenuView(context)
        SourceAppControls.bind(menu, pkg) { menu.hideInlinePanel() }
        menu.onSourceAppOptions!!.invoke()
        val tags = descendants(menu).mapNotNull { it.tag }
        assertFalse("A disabled app cannot be paused again", "source_pause_app" in tags)
        assertFalse("Do not offer to disable an already disabled app", "source_disable_app" in tags)
        assertTrue("source_back" in tags)
        assertTrue("source_close_selection" in tags)
        assertEquals(AppRulesStore.TriggerMode.OFF, rules.triggerMode(pkg))
    }

    @Test fun openingTheWheelManuallyCanEndOnlyTheSourceAppPause() = instrumentation.runOnMainSync {
        val rules = AppRulesStore(context)
        val other = "com.example.other"
        val profile = AppRulesStore.Profile(AppRulesStore.TriggerMode.BUTTON, listOf("copy"))
        rules.setProfile(pkg, profile)
        rules.pauseAppFor(pkg, AppRulesStore.TEN_MINUTES)
        rules.pauseAppFor(other, AppRulesStore.TEN_MINUTES)
        val menu = RadialMenuView(context)
        SourceAppControls.bind(menu, pkg) { menu.hideInlinePanel() }
        menu.onSourceAppOptions!!.invoke()
        assertFalse(descendants(menu).any { it.tag == "source_pause_app" })
        descendants(menu).single { it.tag == "source_resume_app" }.performClick()
        assertEquals(0L, rules.appPauseRemainingMillis(pkg))
        assertTrue(rules.appPauseRemainingMillis(other) > 0)
        assertEquals(profile, rules.profile(pkg))
        rules.pauseFor(AppRulesStore.TEN_MINUTES)
        menu.onSourceAppOptions!!.invoke()
        assertFalse(descendants(menu).any { it.tag in listOf("source_resume_app", "source_pause_app") })
        assertTrue(rules.isPaused())
    }

    @Test fun quickSettingsFitAfterAnEdgePressAndReturnToTheChosenPosition() {
        val incoming = Intent(target, HaloActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "Keep my selection")
        ActivityScenario.launch<HaloActivity>(incoming).use { scenario ->
            lateinit var menu: RadialMenuView
            fun bounds(view: View): Rect {
                val origin = IntArray(2).also(view::getLocationOnScreen)
                return Rect(origin[0], origin[1], origin[0] + view.width, origin[1] + view.height)
            }
            scenario.onActivity { activity ->
                menu = descendants(activity.window.decorView).filterIsInstance<RadialMenuView>().single()
                menu.setActions(listOf(HaloAction("copy", "Copy", "", ActionType.COPY)))
                SourceAppControls.bind(menu, pkg, 12) { activity.finish() }
            }
            instrumentation.settleInput()
            lateinit var anchored: Rect
            val screen = Rect()
            scenario.onActivity {
                menu.getWindowVisibleDisplayFrame(screen)
                val origin = bounds(menu)
                val now = android.os.SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL)) {
                    val event = MotionEvent.obtain(now, now, action, screen.left - origin.left + 1f,
                        screen.bottom - origin.top - 1f, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                    try { menu.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                anchored = bounds(menu)
                assertNotEquals("An outside press must move the wheel", origin, anchored)
                descendants(menu).single { it.contentDescription == menu.context.getString(R.string.source_app_options) }.performClick()
            }
            instrumentation.settleInput()
            scenario.onActivity {
                val panel = descendants(menu).filterIsInstance<ScrollView>().single()
                assertTrue("Quick settings ${bounds(panel)} must fit inside $screen", screen.contains(bounds(panel)))
                descendants(panel).single { it.tag == "source_back" }.performClick()
            }
            instrumentation.settleInput()
            scenario.onActivity {
                assertEquals(anchored, bounds(menu))
                assertEquals("Keep my selection", menu.selectedText)
            }
        }
    }

    @Test fun backAndEscapeFromQuickSettingsReturnToTheSameWheel() {
        val incoming = Intent(target, HaloActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "Selection retained on back")
        ActivityScenario.launch<HaloActivity>(incoming).use { scenario ->
            lateinit var menu: RadialMenuView
            scenario.onActivity { activity ->
                menu = descendants(activity.window.decorView).filterIsInstance<RadialMenuView>().single()
                SourceAppControls.bind(menu, pkg) { activity.finish() }
            }
            for (key in listOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE)) {
                scenario.onActivity {
                    menu.onSourceAppOptions!!.invoke()
                    assertTrue(descendants(menu).any { it is ScrollView })
                }
                instrumentation.waitForIdleSync()
                instrumentation.sendKeyDownUpSync(key)
                // On recent Android versions, the back dispatcher can run after input goes idle.
                val deadline = android.os.SystemClock.uptimeMillis() + 2_000
                var showing = true
                while (showing && android.os.SystemClock.uptimeMillis() < deadline) {
                    instrumentation.waitForIdleSync()
                    scenario.onActivity { showing = descendants(menu).any { it is ScrollView } }
                    if (showing) android.os.SystemClock.sleep(30)
                }
                scenario.onActivity { activity ->
                    assertFalse(activity.isFinishing)
                    assertFalse("${KeyEvent.keyCodeToString(key)} must close just the panel", showing)
                    assertEquals("Selection retained on back", menu.selectedText)
                }
            }
        }
    }

    @Test fun sourceOptionsKeepKeyboardFocusInsideThePanelAndRestoreOnlyKeyboardFocus() {
        val incoming = Intent(target, HaloActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "Keyboard selection fixture")
        var originalTouchMode = true
        var executed = 0
        lateinit var menu: RadialMenuView
        lateinit var options: Button
        lateinit var panel: ScrollView
        val actions = listOf(HaloAction("keyboard-copy", "Keyboard copy", "", ActionType.COPY),
            HaloAction("keyboard-link", "Keyboard link", "", ActionType.OPEN_URL))
        fun tap(view: View) {
            val point = IntArray(2)
            instrumentation.runOnMainSync {
                view.getLocationOnScreen(point)
                point[0] += view.width / 2
                point[1] += view.height / 2
            }
            val down = android.os.SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action,
                    point[0].toFloat(), point[1].toFloat(), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
            }
            instrumentation.waitForIdleSync()
        }
        try {
            ActivityScenario.launch<HaloActivity>(incoming).use { scenario ->
                scenario.onActivity { activity ->
                    menu = descendants(activity.window.decorView).filterIsInstance<RadialMenuView>().single()
                    originalTouchMode = menu.isInTouchMode
                    menu.setActions(actions)
                    menu.onActionSelected = { executed++ }
                    SourceAppControls.bind(menu, pkg) { }
                    options = descendants(menu).filterIsInstance<Button>().single {
                        it.contentDescription == activity.getString(R.string.source_app_options)
                    }
                    assertTrue(options.requestFocusFromTouch())
                    options.performClick()
                    panel = descendants(menu).filterIsInstance<ScrollView>().single()
                }
                instrumentation.waitForIdleSync()
                repeat(6) {
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
                    scenario.onActivity {
                        assertTrue("Tab must stay inside the visible source options", menu.findFocus() in descendants(panel))
                        assertFalse("Covered buttons must not remain keyboard targets",
                            menu.getFocusables(View.FOCUS_FORWARD).any { it.parent === menu && it !== panel })
                    }
                }
                scenario.onActivity {
                    menu.setActions(actions)
                    val behind = (0 until menu.childCount).map(menu::getChildAt).filterIsInstance<Button>()
                    assertTrue("Wheel controls must not show through the panel", behind.none { it.isShown })
                    assertTrue("Rebuilding actions must keep their focus inside the panel", behind.none { it.isFocusable })
                    assertTrue("Rebuilt actions must remain hidden from TalkBack", behind.all {
                        it.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    })
                    behind.single { it.contentDescription == "Keyboard copy" }.performClick()
                    assertEquals("A stale covered action must not execute", 0, executed)
                    assertTrue(descendants(panel).single { it.tag == "source_back" }.requestFocus())
                }
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
                scenario.onActivity {
                    assertFalse(descendants(menu).any { it is ScrollView })
                    assertTrue(options.isShown)
                    assertSame("Keyboard dismissal must return to the options trigger", options, menu.findFocus())
                    val link = descendants(menu).filterIsInstance<Button>().single { it.contentDescription == "Keyboard link" }
                    assertFalse("Returning from the panel must not focus an unavailable action", link.isFocusable)
                }
                tap(options)
                lateinit var back: View
                scenario.onActivity {
                    assertTrue("The window must enter touch mode before testing touch dismissal", menu.isInTouchMode)
                    assertFalse(options.isFocusableInTouchMode)
                    back = descendants(menu).single { it.tag == "source_back" }
                }
                tap(back)
                scenario.onActivity {
                    assertFalse(descendants(menu).any { it is ScrollView })
                    assertFalse("Touch dismissal must not force keyboard focus onto the trigger", options.isFocused)
                }
            }
        } finally { instrumentation.setInTouchMode(originalTouchMode) }
    }

    @Test fun copyingCanKeepTheManualWheelForAnotherActionAndClosingClearsTheSnapshot() {
        val settings = target.getSharedPreferences(HaloAppearance.SETTINGS_NAME, Context.MODE_PRIVATE)
        val previous = settings.all[HaloAppearance.KEEP_AFTER_COPY_KEY]
        settings.edit().putBoolean(HaloAppearance.KEEP_AFTER_COPY_KEY, true).commit()
        lateinit var retained: RadialMenuView
        try {
            val incoming = Intent(target, HaloActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, "Fixture snapshot 你好 🌍")
            ActivityScenario.launch<HaloActivity>(incoming).use { scenario ->
                scenario.onActivity { activity ->
                    val menu = descendants(activity.window.decorView).filterIsInstance<RadialMenuView>().single()
                    retained = menu
                    menu.showActionError(R.string.action_no_app)
                    val copy = ActionStore(activity).allActions().single { it.id == "copy" }
                    menu.onActionSelected!!.invoke(copy)
                    assertFalse(activity.isFinishing)
                    assertEquals("Fixture snapshot 你好 🌍", menu.selectedText)
                    menu.showOperationStatus(null)
                    assertFalse("Success must not redisplay the previous failure", descendants(menu).filterIsInstance<android.widget.TextView>()
                        .any { it.text.toString().contains(activity.getString(R.string.action_no_app)) })
                    menu.onActionSelected!!.invoke(copy)
                    assertFalse(activity.isFinishing)
                    menu.onDismiss!!.invoke()
                    assertTrue(activity.isFinishing)
                }
            }
            assertEquals("Closing must clear the retained selection", "", retained.selectedText)
        } finally {
            settings.edit().apply { if (previous is Boolean) putBoolean(HaloAppearance.KEEP_AFTER_COPY_KEY, previous) else remove(HaloAppearance.KEEP_AFTER_COPY_KEY) }.commit()
        }
    }

    @Test fun configurationBackupKeepsTheCopyPreferenceButExcludesTemporaryAppPauses() {
        val settings = context.getSharedPreferences(HaloAppearance.SETTINGS_NAME, Context.MODE_PRIVATE)
        settings.edit().putBoolean(HaloAppearance.KEEP_AFTER_COPY_KEY, true).commit()
        AppRulesStore(context).pauseAppFor(pkg, AppRulesStore.TEN_MINUTES)
        val engine = ConfigurationBackup(context)
        val backup = JSONObject(engine.export())
        assertTrue(backup.getJSONObject("appearance").getBoolean(HaloAppearance.KEEP_AFTER_COPY_KEY))
        assertFalse(backup.toString().contains("temporary_app_pauses"))
        settings.edit().putBoolean(HaloAppearance.KEEP_AFTER_COPY_KEY, false).commit()
        engine.restore(backup)
        assertTrue(HaloAppearance.keepAfterCopy(context, ActionStore(context).allActions().single { it.id == "copy" }))
        assertFalse(HaloAppearance.keepAfterCopy(context, ActionStore(context).allActions().single { it.id == "google" }))
        backup.getJSONObject("appearance").put(HaloAppearance.KEEP_AFTER_COPY_KEY, "true")
        try { engine.restore(backup); fail("Invalid preference type") } catch (_: IllegalArgumentException) { }
        assertTrue(settings.getBoolean(HaloAppearance.KEEP_AFTER_COPY_KEY, false))
    }

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
