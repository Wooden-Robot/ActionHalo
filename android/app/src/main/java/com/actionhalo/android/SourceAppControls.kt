package com.actionhalo.android

import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.actionhalo.android.AppRulesStore.TriggerMode

/** Explicit controls for the verified source app, inside the existing wheel window. */
internal object SourceAppControls {
    fun bind(menu: RadialMenuView, packageName: String?, sourceWindowId: Int? = null, close: () -> Unit) {
        val pkg = packageName?.takeIf { it != menu.context.packageName && AppRulesStore.isValidPackageName(it) } ?: return
        menu.onSourceAppOptions = { show(menu, pkg, sourceWindowId, close) }
    }

    private fun show(menu: RadialMenuView, pkg: String, sourceWindowId: Int?, close: () -> Unit) {
        val context = menu.context
        val rules = AppRulesStore(context)
        val trigger = rules.triggerMode(pkg)
        val name = try {
            context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) { pkg }
        val column = HaloUi.column(context, 8).apply { background = HaloUi.shape(context, HaloUi.surface) }
        val panel = ScrollView(context).apply { addView(column) }
        column.addView(TextView(context).also { AppChoiceLabels(context).bind(it, pkg, name) })

        fun note(label: Int) {
            column.addView(HaloUi.label(context, context.getString(label), 15f).apply {
                val inset = HaloUi.dp(context, 12)
                setPadding(inset, inset, inset, inset)
            })
        }
        fun button(label: Int, tagValue: String, primary: Boolean = false, action: () -> Unit) =
            HaloUi.button(context, context.getString(label), primary).apply {
                minHeight = HaloUi.dp(context, 48)
                tag = tagValue
                setOnClickListener {
                    if (panel.parent !== menu || parent == null) return@setOnClickListener
                    try { action() }
                    catch (_: IllegalArgumentException) { Toast.makeText(context, R.string.disabled_apps_invalid, Toast.LENGTH_SHORT).show() }
                }
            }
        fun choice(label: Int, tagValue: String, primary: Boolean = false, action: () -> Unit) {
            column.addView(button(label, tagValue, primary, action))
        }
        fun finishWithFeedback(message: Int) {
            Toast.makeText(context, context.getString(message, name), Toast.LENGTH_SHORT).show()
            close()
        }
        fun confirmDisable() {
            // Keep the source visible and put keyboard focus on the safe choice.
            column.removeViews(1, column.childCount - 1)
            note(R.string.source_disable_explain)
            val cancel = button(android.R.string.cancel, "source_cancel_disable", primary = true) {
                menu.onSourceAppOptions?.invoke()
            }
            val confirm = button(R.string.source_confirm_disable, "source_confirm_disable") {
                if (rules.triggerMode(pkg) != trigger) return@button finishWithFeedback(R.string.source_rule_changed)
                rules.updateDisabledPackages(disable = setOf(pkg))
                finishWithFeedback(R.string.source_disabled)
            }
            // A second tap at the original button's center must land between the two choices.
            column.addView(LinearLayout(context).apply {
                addView(cancel, LinearLayout.LayoutParams(0, -1, 1f))
                addView(confirm, LinearLayout.LayoutParams(0, -1, 1f).apply {
                    marginStart = HaloUi.dp(context, 16)
                })
            })
            panel.scrollTo(0, 0)
            if (!panel.isInTouchMode) cancel.requestFocus()
        }

        val manual = sourceWindowId == null || sourceWindowId < 0
        val globalPause = rules.isPaused()
        val appPause = rules.isVisitPaused(pkg) || rules.appPauseRemainingMillis(pkg) > 0L
        when {
            trigger == TriggerMode.OFF -> note(R.string.app_rules_effective_off)
            globalPause -> note(R.string.app_rules_effective_paused)
            appPause -> choice(R.string.source_resume_app, "source_resume_app", primary = true) {
                if (rules.triggerMode(pkg) != trigger || rules.isPaused()) return@choice finishWithFeedback(R.string.source_rule_changed)
                rules.resumeApp(pkg)
                finishWithFeedback(R.string.source_app_resumed)
            }
            sourceWindowId != null && sourceWindowId >= 0 -> {
                // Restoring normal behavior must not silently opt this app out of the global switch.
                fun nextChoice() = when {
                    trigger != TriggerMode.BUTTON ->
                        Triple(TriggerMode.BUTTON, R.string.source_use_button, R.string.source_button_enabled)
                    AppRulePresentation(context).opensByDefault(pkg) ->
                        Triple(TriggerMode.DEFAULT, R.string.source_follow_global, R.string.source_global_restored)
                    else -> Triple(TriggerMode.AUTO, R.string.source_use_wheel, R.string.source_wheel_enabled)
                }
                val (mode, label, feedback) = nextChoice()
                choice(label, "source_switch_trigger", primary = true) {
                    val current = rules.profile(pkg)
                    if (current.trigger != trigger || !rules.allowsButton(pkg, true) || nextChoice().first != mode) {
                        return@choice finishWithFeedback(R.string.source_rule_changed)
                    }
                    rules.setProfile(pkg, current.copy(trigger = mode))
                    finishWithFeedback(feedback)
                }
                choice(R.string.source_pause_visit, "source_pause_visit") {
                    if (!rules.allowsButton(pkg, true)) return@choice finishWithFeedback(R.string.source_rule_changed)
                    rules.pauseAppVisit(pkg, sourceWindowId)
                    finishWithFeedback(R.string.source_visit_paused)
                }
            }
        }
        if (manual) choice(R.string.source_close_selection, "source_close_selection", action = close)
        if (trigger != TriggerMode.OFF) {
            if (!globalPause && !appPause) choice(R.string.source_pause_app, "source_pause_app") {
                if (!rules.allowsButton(pkg, true)) return@choice finishWithFeedback(R.string.source_rule_changed)
                rules.pauseAppFor(pkg, AppRulesStore.TEN_MINUTES)
                finishWithFeedback(R.string.source_timed_pause)
            }
            choice(R.string.source_disable_app, "source_disable_app", action = ::confirmDisable)
        }
        choice(R.string.source_back, "source_back") { menu.hideInlinePanel() }
        menu.showInlinePanel(panel)
    }
}
