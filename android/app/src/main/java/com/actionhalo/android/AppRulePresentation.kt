package com.actionhalo.android

import android.content.Context

/** Explains the same configuration used by AppRulesStore.actionsFor without changing runtime rules. */
internal class AppRulePresentation(private val context: Context) {
    data class Hidden(val action: HaloAction, val reason: Int)
    data class Result(val trigger: Int, val available: List<HaloAction>, val hidden: List<Hidden>)

    private val rules = AppRulesStore(context)
    private val settings = context.getSharedPreferences(HaloAppearance.SETTINGS_NAME, Context.MODE_PRIVATE)

    fun opensByDefault(packageName: String, wechatMenu: Boolean = rules.wechatMenuEnabled()): Boolean =
        (settings.getBoolean("accessibility_consent", false) && settings.getBoolean("auto_popup_enabled", false)) ||
            rules.hasMenuConsent(packageName, wechatMenu)

    fun triggerFor(packageName: String, profile: AppRulesStore.Profile,
        appPaused: Boolean = rules.isVisitPaused(packageName) || rules.appPauseRemainingMillis(packageName) > 0,
        wechatMenu: Boolean = rules.wechatMenuEnabled()): Int {
        val consent = settings.getBoolean("accessibility_consent", false)
        val canTrigger = consent || rules.hasMenuConsent(packageName, wechatMenu)
        return when {
            profile.trigger == AppRulesStore.TriggerMode.OFF -> R.string.app_rules_effective_off
            rules.isPaused() -> R.string.app_rules_effective_paused
            appPaused -> R.string.source_app_paused
            profile.trigger == AppRulesStore.TriggerMode.DEFAULT && opensByDefault(packageName, wechatMenu) -> R.string.app_rules_effective_auto
            profile.trigger == AppRulesStore.TriggerMode.AUTO && canTrigger -> R.string.app_rules_effective_auto
            profile.trigger == AppRulesStore.TriggerMode.BUTTON && canTrigger -> R.string.app_rules_effective_button
            !consent -> R.string.app_rules_effective_consent
            else -> R.string.app_rules_effective_manual
        }
    }

    fun describe(packageName: String, profile: AppRulesStore.Profile = rules.profile(packageName),
        wechatMenu: Boolean = rules.wechatMenuEnabled()): Result {
        val actions = ActionStore(context)
        val catalog = actions.allActions()
        val scopes = actions.appScopes(catalog.map { it.id })
        val selected = profile.actions?.let { ids ->
            val byId = catalog.associateBy { it.id }
            ids.mapNotNull(byId::get)
        } ?: actions.enabledActions(catalog)
        val available = selected.filter { scopes.getValue(it.id).allows(packageName) }
        val availableIds = available.map { it.id }.toSet()
        val hidden = catalog.filterNot { it.id in availableIds }.map { action ->
            Hidden(action, when {
                !scopes.getValue(action.id).allows(packageName) -> R.string.app_rules_hidden_scope
                profile.actions != null -> R.string.app_rules_hidden_custom
                else -> R.string.app_rules_hidden_global
            })
        }
        return Result(triggerFor(packageName, profile, wechatMenu = wechatMenu), available, hidden)
    }
}
