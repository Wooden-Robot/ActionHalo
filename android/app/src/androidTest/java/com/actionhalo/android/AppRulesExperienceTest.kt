package com.actionhalo.android

import android.app.AlertDialog
import android.content.Context
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Parcel
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.platform.view.inspector.WindowInspectorCompat
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppRulesExperienceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val names = listOf("halo_actions", HaloAppearance.SETTINGS_NAME, AppRulesStore.PREFERENCES, ActionDestinations.PREFERENCES)
    private lateinit var previous: Map<String, Map<String, *>>
    private val first = "com.example.firstdraft"
    private val second = "com.example.seconddraft"

    @Before fun isolate() {
        previous = names.associateWith { prefs(it).all.toMap() }
        names.forEach { assertTrue(prefs(it).edit().clear().commit()) }
    }
    @After fun restore() {
        previous.forEach { (name, values) -> prefs(name).edit().clear().apply {
            values.forEach { (key, value) -> when (value) {
                is String -> putString(key, value)
                is Boolean -> putBoolean(key, value)
                is Long -> putLong(key, value)
                is Int -> putInt(key, value)
                is Float -> putFloat(key, value)
                is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
            } }
            assertTrue(commit())
        } }
    }

    @Test fun descriptionsUseTheRuntimeActionOrderAndExplainScopeAndGlobalExclusions() {
        val actions = ActionStore(context)
        actions.setAllEnabled(false)
        listOf("copy", "google").forEach { actions.setEnabled(it, true) }
        actions.setAppScope("google", ActionStore.AppScope(ActionStore.AppScopeMode.EXCEPT, listOf(first)))
        val rules = AppRulesStore(context)
        val result = AppRulePresentation(context).describe(first)
        assertEquals(rules.actionsFor(first, actions.allActions()).map { it.id }, result.available.map { it.id })
        assertEquals(R.string.app_rules_hidden_scope, result.hidden.single { it.action.id == "google" }.reason)
        assertEquals(R.string.app_rules_hidden_global, result.hidden.single { it.action.id == "share" }.reason)
        val custom = AppRulesStore.Profile(AppRulesStore.TriggerMode.OFF, listOf("share", "copy", "google"))
        rules.setProfile(first, custom)
        val off = AppRulePresentation(context).describe(first)
        assertEquals(R.string.app_rules_effective_off, off.trigger)
        assertEquals(listOf("share", "copy"), off.available.map { it.id })
        assertEquals(R.string.app_rules_hidden_custom, off.hidden.single { it.action.id == "translate" }.reason)
        rules.pauseFor(AppRulesStore.TEN_MINUTES)
        assertEquals(R.string.app_rules_effective_off, AppRulePresentation(context).describe(first).trigger)
        assertEquals(R.string.app_rules_effective_paused, AppRulePresentation(context).describe(second).trigger)
    }

    private fun openWechatShortcut(activity: MainActivity): AlertDialog {
        val shortcuts = descendants(activity.window.decorView).filterIsInstance<Button>()
            .filter { it.isShown && it.tag == "wechat_selection_settings" }
        assertEquals("Show a direct WeChat settings shortcut, even without a matching launcher app", 1, shortcuts.size)
        val shortcut = shortcuts.single()
        assertEquals(activity.getString(R.string.wechat_selection_settings), shortcut.text.toString())
        assertTrue(shortcut.performClick())
        val editor = AppSettingsDrafts.dialogs(activity).single()
        assertTrue(descendants(editor.window!!.decorView).filterIsInstance<TextView>()
            .any { it.text.toString() == TelegramCopyPolicy.WECHAT_PACKAGE })
        return editor
    }

    @Test fun wechatShortcutOnHomeOpensTheRuleWithoutAnInstalledApp() {
        ActivityScenario.launch<MainActivity>(MainActivity.pageIntent(context, MainActivity.Page.HOME)).use { scenario ->
            lateinit var editor: AlertDialog
            scenario.onActivity { activity -> editor = openWechatShortcut(activity) }
            instrumentation.settleInput()
            scenario.onActivity {
                assertNotNull(wechatMenuButton(editor))
                descendants(editor.window!!.decorView).filterIsInstance<Spinner>().single()
                    .setSelection(AppRulesStore.TriggerMode.BUTTON.ordinal)
            }
            instrumentation.settleInput()
            scenario.recreate()
            instrumentation.settleInput()
            scenario.onActivity { activity ->
                editor = AppSettingsDrafts.dialogs(activity).single()
                assertEquals(AppRulesStore.TriggerMode.BUTTON.ordinal,
                    descendants(editor.window!!.decorView).filterIsInstance<Spinner>().single().selectedItemPosition)
                assertNotNull(wechatMenuButton(editor))
                editor.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            }
            instrumentation.settleInput()
            assertTrue(AppRulesStore(context).packages().isEmpty())
            assertFalse(AppRulesStore(context).hasStandardMenuConsent())
        }
    }

    @Test fun wechatShortcutOnTriggersExplainsGlobalDisabledAndScopedStates() {
        val pkg = TelegramCopyPolicy.WECHAT_PACKAGE
        val settings = prefs(HaloAppearance.SETTINGS_NAME)
        val rules = AppRulesStore(context)
        settings.edit().putBoolean(TelegramCopyPolicy.STANDARD_MENU_SETTING, true).apply()
        ActivityScenario.launch<MainActivity>(MainActivity.pageIntent(context, MainActivity.Page.TRIGGERS)).use { scenario ->
            fun checkState(textId: Int) {
                lateinit var editor: AlertDialog
                scenario.onActivity { activity -> editor = openWechatShortcut(activity) }
                instrumentation.settleInput()
                scenario.onActivity { activity ->
                    val views = descendants(editor.window!!.decorView).filterIsInstance<TextView>()
                    val hint = views.single { it.isShown && it.tag == "wechat_menu_status" }
                    assertTrue(hint.text.isNotBlank())
                    assertEquals(activity.getString(textId), hint.text.toString())
                    assertNull(wechatMenuButton(editor))
                    editor.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
                }
                instrumentation.settleInput()
            }
            checkState(R.string.app_rules_wechat_menu_global)
            assertTrue(rules.globalMenuEnabled())
            assertFalse(rules.wechatMenuEnabled())
            settings.edit().putBoolean(TelegramCopyPolicy.STANDARD_MENU_SETTING, false).apply()
            rules.setProfile(pkg, AppRulesStore.Profile(AppRulesStore.TriggerMode.OFF))
            checkState(R.string.app_rules_wechat_menu_disabled)
            assertEquals(AppRulesStore.TriggerMode.OFF, rules.triggerMode(pkg))
            rules.setProfile(pkg, AppRulesStore.Profile(), wechatMenu = true)
            checkState(R.string.app_rules_wechat_menu_active)
            assertTrue(rules.wechatMenuEnabled())
            assertFalse(rules.globalMenuEnabled())
            settings.edit().putBoolean(TelegramCopyPolicy.STANDARD_MENU_SETTING, true).apply()
            checkState(R.string.app_rules_wechat_menu_both)
            assertTrue(rules.wechatMenuEnabled())
            assertTrue(rules.globalMenuEnabled())
        }
    }

    @Test fun wechatMenuReportShowsEffectiveAccessAndRespectsDisabledAndPausedRules() {
        val pkg = TelegramCopyPolicy.WECHAT_PACKAGE
        val settings = prefs(HaloAppearance.SETTINGS_NAME)
        val rules = AppRulesStore(context)
        fun checkStatus(effective: Boolean, message: Int) {
            val lines = TelegramCopyDiagnostics.report(context).lines()
            assertTrue("wechat_selection_menu_enabled=${rules.wechatMenuEnabled()}" in lines)
            assertTrue("wechat_selection_menu_effective=$effective" in lines)
            assertTrue(context.getString(message) in lines)
        }
        settings.edit().putBoolean(TelegramCopyPolicy.SETTING, true).apply()
        checkStatus(false, R.string.wechat_menu_report_off)
        settings.edit().putBoolean(TelegramCopyPolicy.STANDARD_MENU_SETTING, true).apply()
        checkStatus(true, R.string.wechat_menu_report_global)
        rules.setProfile(pkg, AppRulesStore.Profile(AppRulesStore.TriggerMode.OFF))
        checkStatus(false, R.string.wechat_menu_report_disabled)
        rules.setProfile(pkg, AppRulesStore.Profile(AppRulesStore.TriggerMode.BUTTON), wechatMenu = true)
        checkStatus(true, R.string.wechat_menu_report_global)
        settings.edit().putBoolean(TelegramCopyPolicy.STANDARD_MENU_SETTING, false).apply()
        checkStatus(true, R.string.wechat_menu_report_scoped)
        rules.pauseAppFor(pkg, AppRulesStore.TEN_MINUTES)
        checkStatus(false, R.string.wechat_menu_report_paused)
        rules.resumeApp(pkg)
        checkStatus(true, R.string.wechat_menu_report_scoped)
    }

    @Test fun wechatMenuConsentKeepsTheTriggerDraftAndRequiresAnExplicitChoice() {
        val pkg = TelegramCopyPolicy.WECHAT_PACKAGE
        val rules = AppRulesStore(context)
        val original = AppRulesStore.Profile(AppRulesStore.TriggerMode.BUTTON, listOf("copy"))
        rules.setProfile(pkg, original)
        val settings = prefs(HaloAppearance.SETTINGS_NAME)
        ActivityScenario.launch<MainActivity>(MainActivity.pageIntent(context, MainActivity.Page.HOME)).use { scenario ->
            lateinit var editor: AlertDialog
            scenario.onActivity { activity ->
                editor = openProfile(activity, pkg)
                descendants(editor.window!!.decorView).filterIsInstance<Spinner>().single()
                    .setSelection(AppRulesStore.TriggerMode.AUTO.ordinal)
            }
            instrumentation.settleInput()
            fun chooseConsent(buttonId: Int) {
                scenario.onActivity { assertTrue(wechatMenuButton(editor)!!.performClick()) }
                instrumentation.settleInput()
                assertFalse(rules.hasStandardMenuConsent())
                scenario.onActivity { activity ->
                    val consent = WindowInspectorCompat.getGlobalWindowViews().last { window ->
                        window.isAttachedToWindow && window.findViewById<TextView>(android.R.id.message)
                            ?.text?.toString() == activity.getString(R.string.app_rules_wechat_menu_consent)
                    }
                    requireNotNull(consent.findViewById<Button>(buttonId)).performClick()
                }
                instrumentation.settleInput()
            }
            val monitor = instrumentation.addMonitor(IntentFilter(Settings.ACTION_ACCESSIBILITY_SETTINGS), null, true)
            try {
                chooseConsent(android.R.id.button2)
                assertFalse(rules.hasStandardMenuConsent())
                assertEquals(0, monitor.hits)
                chooseConsent(android.R.id.button1)
                assertEquals("Consent in a draft must not open system settings", 0, monitor.hits)
            } finally {
                instrumentation.removeMonitor(monitor)
            }
            assertFalse(rules.hasStandardMenuConsent())
            assertFalse(settings.getBoolean("auto_popup_enabled", false))
            assertFalse(settings.getBoolean("accessibility_consent", false))
            assertFalse(settings.getBoolean(TelegramCopyPolicy.SETTING, false))
            scenario.onActivity { activity ->
                assertTrue(editor.isShowing)
                assertNull(wechatMenuButton(editor))
                val views = descendants(editor.window!!.decorView)
                assertEquals(AppRulesStore.TriggerMode.AUTO.ordinal, views.filterIsInstance<Spinner>().single().selectedItemPosition)
                assertTrue(views.filterIsInstance<TextView>().any { it.text == activity.getString(R.string.app_rules_effective_auto) })
                editor.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            }
            instrumentation.settleInput()
            assertFalse(rules.hasStandardMenuConsent())
            assertEquals(original, rules.profile(pkg))
        }
    }

    @Test fun wechatMenuSaveAndRevokeKeepTheGlobalSwitchUnchanged() {
        val pkg = TelegramCopyPolicy.WECHAT_PACKAGE
        val rules = AppRulesStore(context)
        ActivityScenario.launch<MainActivity>(MainActivity.pageIntent(context, MainActivity.Page.HOME)).use { scenario ->
            // The explicit page intent has no action. Install the blocking filter only after launch.
            val monitor = instrumentation.addMonitor(IntentFilter(Settings.ACTION_ACCESSIBILITY_SETTINGS), null, true)
            try {
                lateinit var editor: AlertDialog
                scenario.onActivity { activity -> editor = openWechatShortcut(activity) }
                instrumentation.settleInput()
                scenario.onActivity { assertTrue(wechatMenuButton(editor)!!.performClick()) }
                instrumentation.settleInput()
                scenario.onActivity { activity ->
                    val dialog = WindowInspectorCompat.getGlobalWindowViews().last {
                        it.isAttachedToWindow && it.findViewById<TextView>(android.R.id.message)?.text?.toString() ==
                            activity.getString(R.string.app_rules_wechat_menu_consent)
                    }
                    requireNotNull(dialog.findViewById<Button>(android.R.id.button1)).performClick()
                }
                instrumentation.settleInput()
                scenario.recreate()
                assertFalse(rules.wechatMenuEnabled())
                assertEquals(0, monitor.hits)
                scenario.onActivity { activity ->
                    editor = AppSettingsDrafts.dialogs(activity).last()
                    assertTrue(descendants(editor.window!!.decorView).filterIsInstance<TextView>().any {
                        it.tag == "wechat_menu_status" && it.text == activity.getString(R.string.app_rules_wechat_menu_pending_enable)
                    })
                    editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                }
                instrumentation.settleInput()
                assertTrue(rules.wechatMenuEnabled())
                assertFalse(rules.globalMenuEnabled())
                assertTrue(rules.packages().contains(pkg))
                assertEquals(R.string.app_rules_effective_auto, AppRulePresentation(context).describe(pkg).trigger)
                assertFalse(rules.hasMenuConsent(first))
                scenario.onActivity { activity -> editor = openWechatShortcut(activity) }
                instrumentation.settleInput()
                scenario.onActivity { activity ->
                    descendants(editor.window!!.decorView).filterIsInstance<Button>().single {
                        it.isShown && it.text == activity.getString(R.string.app_rules_wechat_menu_disable)
                    }.performClick()
                    assertTrue(rules.wechatMenuEnabled())
                    assertTrue(descendants(editor.window!!.decorView).filterIsInstance<TextView>().any {
                        it.tag == "wechat_menu_status" && it.text == activity.getString(R.string.app_rules_wechat_menu_pending_disable)
                    })
                    editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                }
                assertFalse(rules.hasStandardMenuConsent())
                assertFalse(rules.packages().contains(pkg))
            } finally { instrumentation.removeMonitor(monitor) }
        }
    }

    @Test fun wechatMenuIsScopedAndExcludedFromBackups() {
        val pkg = TelegramCopyPolicy.WECHAT_PACKAGE
        val rules = AppRulesStore(context)
        val profile = AppRulesStore.Profile(AppRulesStore.TriggerMode.AUTO)
        rules.setProfile(pkg, profile, wechatMenu = true)
        assertTrue(rules.hasMenuConsent(pkg))
        for (other in listOf(null, "", first, "$pkg.clone", "org.telegram.messenger")) {
            assertFalse(rules.hasMenuConsent(other))
        }
        val backup = ConfigurationBackup(context)
        val exported = backup.export()
        assertFalse(exported.contains(AppRulesStore.WECHAT_MENU_SETTING))
        rules.remove(pkg)
        backup.restore(JSONObject(exported))
        assertEquals(profile, rules.profile(pkg))
        assertFalse(rules.hasMenuConsent(pkg))
        val forged = JSONObject(exported)
        forged.getJSONObject("appRules").getJSONObject(pkg).put(AppRulesStore.WECHAT_MENU_SETTING, true)
        try {
            backup.restore(forged)
            fail("Imported rules cannot grant permission")
        } catch (_: IllegalArgumentException) { }
        assertFalse(rules.hasStandardMenuConsent())
        rules.setProfile(pkg, profile, wechatMenu = true)
        backup.restore(JSONObject(exported))
        assertTrue(rules.wechatMenuEnabled())
        prefs(HaloAppearance.SETTINGS_NAME).edit().putBoolean(TelegramCopyPolicy.STANDARD_MENU_SETTING, true).apply()
        rules.remove(pkg)
        assertFalse(rules.wechatMenuEnabled())
        assertTrue(rules.hasMenuConsent(first))
        assertTrue(rules.globalMenuEnabled())
    }

    @Test fun wechatMenuSetupIsHiddenForOtherAppsAndDisabledRules() {
        ActivityScenario.launch<MainActivity>(MainActivity.pageIntent(context, MainActivity.Page.HOME)).use { scenario ->
            lateinit var editor: AlertDialog
            scenario.onActivity { activity -> editor = openProfile(activity, first) }
            instrumentation.settleInput()
            scenario.onActivity { activity ->
                assertNull(wechatMenuButton(editor))
                editor.dismiss()
                editor = openProfile(activity, TelegramCopyPolicy.WECHAT_PACKAGE)
            }
            instrumentation.settleInput()
            scenario.onActivity {
                assertNotNull(wechatMenuButton(editor))
                descendants(editor.window!!.decorView).filterIsInstance<Spinner>().single()
                    .setSelection(AppRulesStore.TriggerMode.OFF.ordinal)
            }
            instrumentation.settleInput()
            scenario.onActivity { assertNull(wechatMenuButton(editor)) }
            assertFalse(prefs(HaloAppearance.SETTINGS_NAME).getBoolean(TelegramCopyPolicy.STANDARD_MENU_SETTING, false))
        }
    }

    private fun openProfile(activity: MainActivity, pkg: String): AlertDialog {
        AppRulesSettings(activity).restoreProfile(Bundle().apply {
            putString("package", pkg)
            putBoolean("useSavedActions", true)
        })
        return AppSettingsDrafts.dialogs(activity).last()
    }

    private fun wechatMenuButton(editor: AlertDialog) =
        descendants(editor.window!!.decorView).filterIsInstance<Button>().singleOrNull {
            it.isShown && it.text == editor.context.getString(R.string.app_rules_wechat_menu_enable)
        }

    @Test fun homeAndRuleListSummarizeOnlyExplicitTriggerOverrides() {
        val rules = AppRulesStore(context)
        rules.setProfile(first, AppRulesStore.Profile(actions = listOf("copy")))
        rules.pauseAppFor(second, AppRulesStore.TEN_MINUTES)
        ActivityScenario.launch<MainActivity>(MainActivity.pageIntent(context, MainActivity.Page.HOME)).use { scenario ->
            fun rulesButton(activity: MainActivity): Button {
                val title = activity.getString(R.string.app_rules_hub_title)
                return descendants(activity.window.decorView).filterIsInstance<Button>().single { it.text.startsWith(title) }
            }
            fun expectedSummary(activity: MainActivity) = listOf(
                activity.getString(R.string.app_rules_count_auto, 2),
                activity.getString(R.string.app_rules_count_button, 1),
                activity.getString(R.string.app_rules_count_off, 3)
            ).joinToString(" · ")
            scenario.onActivity { activity ->
                assertEquals("Action order and pauses are not trigger overrides",
                    activity.getString(R.string.app_rules_hub_title), rulesButton(activity).text.toString())
            }
            rules.setProfile(second, AppRulesStore.Profile(AppRulesStore.TriggerMode.BUTTON))
            repeat(2) { rules.setProfile("com.example.auto$it", AppRulesStore.Profile(AppRulesStore.TriggerMode.AUTO)) }
            rules.updateDisabledPackages(disable = (1..3).map { "com.example.off$it" }.toSet())
            scenario.recreate()
            scenario.onActivity { activity ->
                val button = rulesButton(activity)
                assertEquals("Show configured counts even while paused", activity.getString(R.string.home_app_rules_summary,
                    activity.getString(R.string.app_rules_hub_title), expectedSummary(activity)), button.text.toString())
                button.performClick()
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                val summary = expectedSummary(activity)
                val hub = AppSettingsDrafts.dialogs(activity).last()
                assertTrue("Home and the rules list should report the same counts",
                    descendants(hub.window!!.decorView).filterIsInstance<TextView>().any { it.isShown && it.text.toString() == summary })
            }
        }
    }

    @Test fun triggerSettingsKeepPauseStatusInSyncWithControlsAndExternalChanges() {
        val rules = AppRulesStore(context)
        ActivityScenario.launch<MainActivity>(MainActivity.pageIntent(context, MainActivity.Page.TRIGGERS)).use { scenario ->
            fun countLabels(text: String): Int {
                var count = 0
                scenario.onActivity { activity ->
                    count = descendants(activity.window.decorView).filterIsInstance<TextView>()
                        .count { it.text.toString() == text }
                }
                return count
            }
            scenario.onActivity { activity ->
                descendants(activity.window.decorView).filterIsInstance<Button>()
                    .single { it.text.toString() == activity.getString(R.string.pause_ten_minutes) }.performClick()
            }
            assertEquals(2, countLabels(context.getString(R.string.pause_remaining, 10)))
            rules.resume()
            instrumentation.waitForIdleSync()
            assertEquals(1, countLabels(context.getString(R.string.pause_ready)))
            assertEquals(0, countLabels(context.getString(R.string.pause_remaining, 10)))

            rules.pauseFor(60_500)
            val oneMinute = context.getString(R.string.pause_remaining, 1)
            val deadline = SystemClock.uptimeMillis() + 3_000
            while (countLabels(oneMinute) != 2 && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(30)
            assertEquals(2, countLabels(oneMinute))
        }
    }

    @Test fun homeOffersOneResumeActionAndTracksExpiryWithoutLeavingThePage() {
        val rules = AppRulesStore(context)
        ActivityScenario.launch<MainActivity>(MainActivity.pageIntent(context, MainActivity.Page.HOME)).use { scenario ->
            fun buttons(activity: MainActivity, text: Int) = descendants(activity.window.decorView)
                .filterIsInstance<Button>().filter { it.isShown && it.text.toString() == activity.getString(text) }
            scenario.onActivity { activity ->
                buttons(activity, R.string.pause_ten_minutes).single().performClick()
                assertTrue(buttons(activity, R.string.pause_ten_minutes).isEmpty())
                buttons(activity, R.string.pause_resume).single().performClick()
                assertFalse(rules.isPaused())
                assertTrue(buttons(activity, R.string.pause_resume).isEmpty())
            }
            rules.pauseFor(1_000)
            instrumentation.waitForIdleSync()
            lateinit var resume: Button
            scenario.onActivity { activity ->
                resume = buttons(activity, R.string.pause_resume).single()
            }
            awaitUi {
                var restored = false
                scenario.onActivity { activity ->
                    restored = buttons(activity, R.string.pause_resume).isEmpty() &&
                        buttons(activity, R.string.pause_ten_minutes).size == 1
                }
                restored
            }
            scenario.onActivity { activity ->
                assertFalse("An old Resume target must retire when the pause ends", resume.isShown)
                assertEquals(1, buttons(activity, R.string.home_enable).size)
                resume.performClick()
                assertFalse(rules.isPaused())
            }
        }
    }

    @Test fun appPauseExpiryUpdatesTheFilteredHubAndTheOpenDraft() {
        val rules = AppRulesStore(context)
        rules.setProfile(first, AppRulesStore.Profile(AppRulesStore.TriggerMode.AUTO))
        prefs(HaloAppearance.SETTINGS_NAME).edit().putBoolean("accessibility_consent", true).commit()
        ActivityScenario.launch<MainActivity>(MainActivity.pageIntent(context, MainActivity.Page.HOME)).use { scenario ->
            lateinit var hub: AlertDialog
            scenario.onActivity { activity ->
                hub = AppRulesSettings(activity).showProfiles()
                edit(hub, "app_rules_search").setText("com.example.")
                switch(hub, "app_rules_only_configured").isChecked = true
            }
            instrumentation.settleInput()
            scenario.onActivity {
                rules.pauseAppFor(second, 1_000)
                assertTrue(descendants(hub.window!!.decorView).any { it.tag == second })
            }
            awaitUi {
                var removed = false
                scenario.onActivity { removed = descendants(hub.window!!.decorView).none { it.tag == second } }
                removed
            }
            scenario.onActivity {
                assertEquals("com.example.", edit(hub, "app_rules_search").text.toString())
                assertTrue(switch(hub, "app_rules_only_configured").isChecked)
                descendants(hub.window!!.decorView).single { it.tag == first }.performClick()
            }
            instrumentation.settleInput()
            fun profileLabels(activity: MainActivity) = descendants(AppSettingsDrafts.dialogs(activity).last().window!!.decorView)
                .filterIsInstance<TextView>().filter { it.isShown }.map { it.text.toString() }
            scenario.onActivity { activity ->
                val profile = AppSettingsDrafts.dialogs(activity).last()
                descendants(profile.window!!.decorView).filterIsInstance<Spinner>().single()
                    .setSelection(AppRulesStore.TriggerMode.BUTTON.ordinal)
                rules.pauseAppFor(first, 1_000)
                assertTrue(profileLabels(activity).contains(activity.getString(R.string.source_resume_app)))
            }
            awaitUi {
                var restored = false
                scenario.onActivity { activity ->
                    val labels = profileLabels(activity)
                    restored = activity.getString(R.string.source_resume_app) !in labels &&
                        activity.getString(R.string.app_rules_effective_button) in labels
                }
                restored
            }
            assertEquals(AppRulesStore.TriggerMode.AUTO, rules.triggerMode(first))
        }
    }

    private fun awaitUi(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 4_000
        while (!condition() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(30)
        assertTrue("The open settings should reflect the expired pause", condition())
    }

    @Test fun disabledAppsDraftAndFilterSurviveRecreationWithoutSavingUntilConfirmed() {
        val rules = AppRulesStore(context)
        rules.setProfile(first, AppRulesStore.Profile(AppRulesStore.TriggerMode.OFF))
        rules.setProfile(second, AppRulesStore.Profile(AppRulesStore.TriggerMode.BUTTON))
        ActivityScenario.launch<MainActivity>(MainActivity.pageIntent(context, MainActivity.Page.HOME)).use { scenario ->
            scenario.onActivity { activity ->
                val dialog = DisabledAppsSettings(activity).show()
                edit(dialog, "disabled_apps_search").setText(second)
                check(dialog, second).isChecked = true
                switch(dialog, "disabled_apps_only_selected").isChecked = true
            }
            assertEquals(setOf(first), rules.disabledPackages())
            scenario.recreate()
            scenario.onActivity { activity ->
                val dialog = AppSettingsDrafts.dialogs(activity).last()
                assertEquals(second, edit(dialog, "disabled_apps_search").text.toString())
                assertTrue(switch(dialog, "disabled_apps_only_selected").isChecked)
                assertTrue(check(dialog, second).isChecked)
                assertEquals(setOf(first), rules.disabledPackages())
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            }
            assertEquals(setOf(first, second), rules.disabledPackages())
        }
    }

    @Test fun aLongAppFilterSurvivesRotationWithoutFillingTheSavedState() {
        var acceptedQuery = ""
        ActivityScenario.launch<MainActivity>(MainActivity.pageIntent(context, MainActivity.Page.HOME)).use { scenario ->
            scenario.onActivity { activity ->
                val field = edit(DisabledAppsSettings(activity).show(), "disabled_apps_search")
                field.setText("example.".repeat(10_000))
                acceptedQuery = field.text.toString()
                val state = Bundle()
                instrumentation.callActivityOnSaveInstanceState(activity, state)
                val parcel = Parcel.obtain()
                try {
                    parcel.writeBundle(state)
                    assertTrue("The settings draft used ${parcel.dataSize()} bytes of saved state",
                        parcel.dataSize() < 64 * 1024)
                } finally { parcel.recycle() }
            }
            scenario.recreate()
            scenario.onActivity { activity ->
                assertEquals(acceptedQuery, edit(AppSettingsDrafts.dialogs(activity).last(), "disabled_apps_search").text.toString())
            }
        }
    }

    @Test fun scopeDraftRestoresItsModeAndSelectionAndCancelKeepsOriginalScope() {
        val actions = ActionStore(context)
        val original = ActionStore.AppScope(ActionStore.AppScopeMode.EXCEPT, listOf(first, second))
        actions.setAppScope("google", original)
        ActivityScenario.launch<MainActivity>(MainActivity.pageIntent(context, MainActivity.Page.ACTIONS)).use { scenario ->
            scenario.onActivity { activity ->
                val dialog = ActionAppScopeSettings(activity).show(actions.allActions().single { it.id == "google" })
                descendants(dialog.window!!.decorView).filterIsInstance<RadioButton>().single { it.tag == "ONLY" }.performClick()
                check(dialog, second).isChecked = false
                switch(dialog, "app_scope_only_selected").isChecked = true
            }
            scenario.recreate()
            scenario.onActivity { activity ->
                val dialog = AppSettingsDrafts.dialogs(activity).last()
                assertTrue(descendants(dialog.window!!.decorView).filterIsInstance<RadioButton>().single { it.tag == "ONLY" }.isChecked)
                assertTrue(check(dialog, first).isChecked)
                assertFalse(descendants(dialog.window!!.decorView).any { it.tag == second })
                assertEquals(original, actions.appScope("google"))
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            }
            assertEquals(original, actions.appScope("google"))
        }
    }

    @Test fun resettingAnAppRuleIsADraftUntilSavedAndCanBeCancelledAfterRotation() {
        val rules = AppRulesStore(context)
        val original = AppRulesStore.Profile(AppRulesStore.TriggerMode.OFF, listOf("google", "copy"))
        rules.setProfile(first, original)
        ActivityScenario.launch<MainActivity>(MainActivity.pageIntent(context, MainActivity.Page.HOME)).use { scenario ->
            fun openAndReset() {
                scenario.onActivity { activity ->
                    val hub = AppRulesSettings(activity).showProfiles()
                    edit(hub, "app_rules_search").setText(first)
                }
                instrumentation.settleInput()
                scenario.onActivity { activity ->
                    val hub = AppSettingsDrafts.dialogs(activity).last()
                    descendants(hub.window!!.decorView).single { it.tag == first }.performClick()
                }
                instrumentation.settleInput()
                scenario.onActivity { activity ->
                    AppSettingsDrafts.dialogs(activity).last().getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
                }
                instrumentation.settleInput()
                assertEquals("Reset must not discard the app's actions or trigger until saved", original, rules.profile(first))
            }
            openAndReset()
            scenario.recreate()
            instrumentation.settleInput()
            scenario.onActivity { activity ->
                val editor = AppSettingsDrafts.dialogs(activity).last()
                val views = descendants(editor.window!!.decorView)
                assertEquals(AppRulesStore.TriggerMode.DEFAULT.ordinal, views.filterIsInstance<Spinner>().single().selectedItemPosition)
                assertTrue(views.filterIsInstance<Button>().any { it.text == activity.getString(R.string.app_rules_actions_global) })
                editor.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            }
            instrumentation.settleInput()
            assertEquals(original, rules.profile(first))
            scenario.onActivity { activity -> AppSettingsDrafts.dialogs(activity).last().dismiss() }
            openAndReset()
            scenario.onActivity { activity ->
                AppSettingsDrafts.dialogs(activity).last().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            }
            assertEquals(AppRulesStore.Profile(), rules.profile(first))
        }
    }

    @Test fun ruleHubSearchAndUnsavedTriggerModeSurviveRecreation() {
        val rules = AppRulesStore(context)
        rules.setProfile(first, AppRulesStore.Profile(AppRulesStore.TriggerMode.BUTTON, listOf("copy")))
        ActivityScenario.launch<MainActivity>(MainActivity.pageIntent(context, MainActivity.Page.HOME)).use { scenario ->
            scenario.onActivity { activity ->
                val hub = AppRulesSettings(activity).showProfiles()
                edit(hub, "app_rules_search").setText(first)
                switch(hub, "app_rules_only_configured").isChecked = true
            }
            scenario.recreate()
            scenario.onActivity { activity ->
                val hub = AppSettingsDrafts.dialogs(activity).last()
                assertEquals(first, edit(hub, "app_rules_search").text.toString())
                assertTrue(switch(hub, "app_rules_only_configured").isChecked)
                descendants(hub.window!!.decorView).single { it.tag == first }.performClick()
                val profile = AppSettingsDrafts.dialogs(activity).last()
                descendants(profile.window!!.decorView).filterIsInstance<Spinner>().single().setSelection(AppRulesStore.TriggerMode.OFF.ordinal)
                rules.setProfile(first, AppRulesStore.Profile(AppRulesStore.TriggerMode.BUTTON, listOf("google")))
            }
            scenario.recreate()
            scenario.onActivity { activity ->
                val profile = AppSettingsDrafts.dialogs(activity).last()
                assertEquals(AppRulesStore.TriggerMode.OFF.ordinal,
                    descendants(profile.window!!.decorView).filterIsInstance<Spinner>().single().selectedItemPosition)
                assertEquals(AppRulesStore.TriggerMode.BUTTON, rules.triggerMode(first))
                rules.setProfile(first, AppRulesStore.Profile(AppRulesStore.TriggerMode.BUTTON, listOf("translate", "copy")))
                profile.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            }
            instrumentation.waitForIdleSync()
            assertEquals(AppRulesStore.TriggerMode.OFF, rules.triggerMode(first))
            assertEquals(listOf("translate", "copy"), rules.profile(first).actions)
        }
    }

    @Test fun returningToTheRuleListShowsOnlyTheRemainingConfiguredAppsInItsFilter() {
        val rules = AppRulesStore(context)
        rules.setProfile(first, AppRulesStore.Profile(AppRulesStore.TriggerMode.BUTTON))
        ActivityScenario.launch<MainActivity>(MainActivity.pageIntent(context, MainActivity.Page.HOME)).use { scenario ->
            lateinit var hub: AlertDialog
            scenario.onActivity { activity ->
                hub = AppRulesSettings(activity).showProfiles()
                edit(hub, "app_rules_search").setText("com.example.")
            }
            instrumentation.settleInput()
            scenario.onActivity {
                descendants(hub.window!!.decorView).single { it.tag == first }.performClick()
            }
            instrumentation.settleInput()
            scenario.onActivity { activity ->
                val editor = AppSettingsDrafts.dialogs(activity).last()
                rules.setProfile(second, AppRulesStore.Profile(AppRulesStore.TriggerMode.OFF))
                descendants(editor.window!!.decorView).filterIsInstance<Spinner>().single()
                    .setSelection(AppRulesStore.TriggerMode.DEFAULT.ordinal)
                editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                assertFalse("The saved profile must have been removed", first in rules.packages())
            }
            val deadline = SystemClock.uptimeMillis() + 3_000
            var focused = false
            do {
                instrumentation.settleInput()
                scenario.onActivity { focused = hub.window!!.decorView.hasWindowFocus() }
            } while (!focused && SystemClock.uptimeMillis() < deadline)
            assertTrue("The rule list must regain input focus", focused)
            scenario.onActivity {
                assertTrue("Closing a profile must return to its filtered list", hub.isShowing)
                assertEquals("com.example.", edit(hub, "app_rules_search").text.toString())
                val rows = descendants(hub.window!!.decorView)
                assertFalse("An absent app with its last rule removed must leave the results", rows.any { it.tag == first })
                assertTrue("An app configured while the editor was open must appear", rows.any { it.tag == second })
            }
        }
    }

    private fun edit(dialog: AlertDialog, tag: String) = descendants(dialog.window!!.decorView).filterIsInstance<EditText>().single { it.tag == tag }
    private fun check(dialog: AlertDialog, tag: String) = descendants(dialog.window!!.decorView).filterIsInstance<CheckBox>().single { it.tag == tag }
    private fun switch(dialog: AlertDialog, tag: String) = descendants(dialog.window!!.decorView).filterIsInstance<Switch>().single { it.tag == tag }
    private fun prefs(name: String): SharedPreferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) addAll(descendants(view.getChildAt(index)))
    }
}
