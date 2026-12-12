package com.actionhalo.android

import android.content.Context
import android.content.pm.PackageManager

/** Process-local counters and fixed categories only. Never retains labels, clips or chat text. */
internal object TelegramCopyDiagnostics {
    enum class Stage(val message: Int) {
        WAITING(R.string.copy_probe_waiting),
        INITIAL_MENU_SHOWN(R.string.selection_menu_helper_shown),
        HELPER_SHOWN(R.string.copy_probe_helper_shown),
        HELPER_TAPPED(R.string.copy_probe_helper_tapped),
        DIRECT_HALO_SHOWN(R.string.copy_direct_shown),
        DIRECT_ACTION_TAPPED(R.string.copy_direct_tapped),
        WECHAT_READ_OFF(R.string.wechat_read_off_title),
        MANUAL_REQUIRED(R.string.manual_copy_required),
        OVERLAY_REQUESTED(R.string.copy_overlay_requested),
        OVERLAY_FOCUSED(R.string.copy_probe_focused),
        SOURCE_CLOSED(R.string.copy_source_closed),
        OVERLAY_WAITING_FOCUS(R.string.copy_overlay_waiting),
        CLIP_UNAVAILABLE(R.string.copy_clip_unavailable),
        CONFIRM_COPIED_TEXT(R.string.confirm_copied_text),
        ACTION_REQUESTED(R.string.copy_action_requested),
        ACTION_DISPATCHED(R.string.copy_action_completed),
        ACTION_FAILED(R.string.copy_action_failed),
        COPY_ACTION_FAILED(R.string.telegram_copy_assist_failed),
        UNSUPPORTED_CONTROL(R.string.copy_probe_control),
        NOT_COPY(R.string.copy_probe_label),
        STALE_EVENT(R.string.copy_probe_stale),
        MENU_NOT_SEEN(R.string.copy_probe_window),
        LAUNCH_REQUESTED(R.string.copy_probe_launch),
        LAUNCH_BLOCKED(R.string.copy_probe_blocked),
        FOCUSED(R.string.copy_probe_focused),
        REQUEST_EXPIRED(R.string.copy_probe_expired),
        CLIP_NOT_FRESH(R.string.diagnostic_copy_unconfirmed),
        CLIP_SENSITIVE(R.string.clipboard_sensitive),
        NO_TEXT(R.string.clipboard_no_text),
        NO_ACTIONS(R.string.no_actions),
        SHOWN(R.string.diagnostic_copy_shown),
    }

    var updatedAt: Long = 0L
        private set
    var clicks = 0
        private set
    var copyClicks = 0
        private set
    var stage = Stage.WAITING
        private set
    private val stages = ArrayDeque<Stage>()

    fun received() { clicks++ }
    fun recognized() { copyClicks++ }
    fun record(value: Stage) {
        stage = value
        updatedAt = System.nanoTime()
        if (stages.lastOrNull() != value) {
            stages.addLast(value)
            while (stages.size > 8) stages.removeFirst()
        }
    }
    fun reset() {
        updatedAt = 0L
        clicks = 0
        copyClicks = 0
        stage = Stage.WAITING
        stages.clear()
    }

    private enum class WechatMenu(val effective: Boolean, val message: Int) {
        GLOBAL(true, R.string.wechat_menu_report_global),
        SCOPED(true, R.string.wechat_menu_report_scoped),
        OFF(false, R.string.wechat_menu_report_off),
        DISABLED(false, R.string.wechat_menu_report_disabled),
        PAUSED(false, R.string.wechat_menu_report_paused),
    }

    // Match the menu assistant's consent and trigger checks. Service availability is reported separately.
    private fun wechatMenu(rules: AppRulesStore): WechatMenu {
        val pkg = TelegramCopyPolicy.WECHAT_PACKAGE
        return when {
            rules.triggerMode(pkg) == AppRulesStore.TriggerMode.OFF -> WechatMenu.DISABLED
            !rules.hasMenuConsent(pkg) -> WechatMenu.OFF
            !rules.allowsButton(pkg, true) -> WechatMenu.PAUSED
            rules.globalMenuEnabled() -> WechatMenu.GLOBAL
            else -> WechatMenu.SCOPED
        }
    }

    fun summary(context: Context): String = buildString {
        append(context.getString(R.string.copy_probe_summary, clicks, copyClicks, context.getString(stage.message)))
        val menu = wechatMenu(AppRulesStore(context))
        if (menu != WechatMenu.OFF) append("\n").append(context.getString(menu.message))
    }

    fun report(context: Context): String = buildString {
        val settings = context.getSharedPreferences("actionhalo_settings", Context.MODE_PRIVATE)
        for (key in listOf("auto_popup_enabled", "accessibility_consent", TelegramCopyPolicy.SETTING,
                TelegramCopyPolicy.STANDARD_MENU_SETTING)) {
            appendLine("$key=${settings.getBoolean(key, false)}")
        }
        val rules = AppRulesStore(context)
        val menu = wechatMenu(rules)
        appendLine("${AppRulesStore.WECHAT_MENU_SETTING}=${rules.wechatMenuEnabled()}")
        appendLine("wechat_selection_menu_effective=${menu.effective}")
        appendLine(context.getString(menu.message))
        appendLine("telegram_clicks=$clicks")
        appendLine("telegram_copy_clicks=$copyClicks")
        appendLine("telegram_copy_stage=${stage.name}")
        appendLine("telegram_recent_stages=" + stages.joinToString(">") { it.name })
        appendLine("selection_events=${SelectionDiagnostics.selectionEvents}")
        appendLine("selection_result=${SelectionDiagnostics.result.name}")
        appendLine("selection_event_ranges=${SelectionDiagnostics.nonemptyEventRanges}")
        appendLine("selection_node_ranges=${SelectionDiagnostics.nonemptyNodeRanges}")
        append(SelectionDiagnostics.triggerReport())
        appendLine("copy_stages_scope=telegram_and_authorized_selection_menus")
        appendLine("standard_menu_policy=same_package_child_window_and_framework_toolbar_or_verified_context_commands")
        for (packageName in listOf("org.telegram.messenger", "org.telegram.messenger.web")) {
            val version = try {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(packageName, 0).versionName
                    ?.filterNot { it.isISOControl() }?.take(80) ?: "unknown"
            } catch (_: PackageManager.NameNotFoundException) {
                "not_installed"
            } catch (_: RuntimeException) {
                "unknown"
            }
            appendLine("$packageName=$version")
        }
    }
}
