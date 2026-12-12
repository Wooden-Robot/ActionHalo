package com.actionhalo.android

import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import android.service.quicksettings.TileService
import org.json.JSONArray
import org.json.JSONObject

/** Configuration only: source package names and action IDs, never selection or clipboard contents. */
internal class AppRulesStore(private val context: Context) {
    enum class TriggerMode { DEFAULT, AUTO, BUTTON, OFF }
    data class Profile(val trigger: TriggerMode = TriggerMode.DEFAULT, val actions: List<String>? = null)
    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val settings = context.getSharedPreferences(HaloAppearance.SETTINGS_NAME, Context.MODE_PRIVATE)

    fun packages(): List<String> = configuredProfiles().keys.toMutableSet().apply {
        if (wechatMenuEnabled()) add(TelegramCopyPolicy.WECHAT_PACKAGE)
    }.sorted()

    // Consent lives outside the exportable profile JSON. A backup may change a trigger, never grant access.
    fun wechatMenuEnabled(): Boolean = preferences.getBoolean(WECHAT_MENU_SETTING, false)
    fun globalMenuEnabled(): Boolean = settings.getBoolean(TelegramCopyPolicy.STANDARD_MENU_SETTING, false)
    fun hasStandardMenuConsent(): Boolean = globalMenuEnabled() || wechatMenuEnabled()

    fun hasMenuConsent(packageName: String?, wechatMenu: Boolean = wechatMenuEnabled()): Boolean =
        !packageName.isNullOrBlank() && (globalMenuEnabled() ||
            packageName == TelegramCopyPolicy.WECHAT_PACKAGE && wechatMenu ||
            TelegramCopyPolicy.supportsPackage(packageName) && settings.getBoolean(TelegramCopyPolicy.SETTING, false))

    fun disabledPackages(): Set<String> = configuredProfiles().filterValues { it.trigger == TriggerMode.OFF }.keys

    /** Update the blacklist together, keeping each app's independent action order. */
    fun setDisabledPackages(packages: Set<String>) {
        updateDisabledPackages(disable = packages, enable = disabledPackages() - packages)
    }

    fun updateDisabledPackages(disable: Set<String>, enable: Set<String> = emptySet()) {
        require(disable.all(::isValidPackageName) && enable.all(::isValidPackageName))
        if (disable.isEmpty() && enable.isEmpty()) return
        val profiles = profiles()
        val previousCount = profiles.length()
        enable.forEach { pkg ->
            val profile = profiles.optJSONObject(pkg) ?: return@forEach
            if (profile.optString("trigger") == TriggerMode.OFF.name) {
                if (!profile.has("actions") || profile.isNull("actions")) profiles.remove(pkg)
                else profile.put("trigger", TriggerMode.DEFAULT.name)
            }
        }
        disable.forEach { pkg ->
            val profile = profiles.optJSONObject(pkg) ?: JSONObject()
            profiles.put(pkg, profile.put("trigger", TriggerMode.OFF.name))
        }
        saveProfiles(profiles, previousCount)
    }

    fun profile(packageName: String?): Profile = packageName?.let { configuredProfiles()[it] } ?: Profile()

    fun configuredProfiles(): Map<String, Profile> {
        val encoded = encodedProfiles()
        cachedProfiles?.let { (source, profiles) -> if (source == encoded) return profiles }
        val saved = profiles(encoded)
        val decoded = saved.keys().asSequence().associateWith { decodeProfile(saved.optJSONObject(it)) }
        cachedProfiles = encoded to decoded
        return decoded
    }

    private fun decodeProfile(item: JSONObject?): Profile {
        if (item == null) return Profile()
        val triggerName = item.optString("trigger")
        val trigger = TriggerMode.entries.find { it.name == triggerName } ?: TriggerMode.DEFAULT
        val actions = item.optJSONArray("actions")?.let { array ->
            List(array.length()) { array.optString(it) }.filter { it.isNotBlank() }.distinct()
        }
        return Profile(trigger, actions)
    }
    fun triggerMode(packageName: String?): TriggerMode = profile(packageName).trigger

    fun hasActiveTriggers(): Boolean = configuredProfiles().values.any {
        it.trigger == TriggerMode.AUTO || it.trigger == TriggerMode.BUTTON
    }

    fun setProfile(packageName: String, profile: Profile, wechatMenu: Boolean? = null) {
        require(isValidPackageName(packageName))
        require(wechatMenu == null || packageName == TelegramCopyPolicy.WECHAT_PACKAGE)
        val profiles = profiles()
        val previousCount = profiles.length()
        if (profile == Profile()) profiles.remove(packageName)
        else profiles.put(packageName, JSONObject().apply {
            put("trigger", profile.trigger.name)
            profile.actions?.let { put("actions", JSONArray(it.distinct())) }
        })
        saveProfiles(profiles, previousCount, wechatMenu)
    }
    fun remove(packageName: String) {
        setProfile(packageName, Profile(), wechatMenu = false.takeIf { packageName == TelegramCopyPolicy.WECHAT_PACKAGE })
    }

    private fun saveProfiles(profiles: JSONObject, previousCount: Int, wechatMenu: Boolean? = null) {
        // Older versions allowed oversized configurations; keep them editable without growing them.
        require(profiles.length() <= maxOf(MAX_PROFILES, previousCount))
        val editor = preferences.edit().putString(PROFILES, profiles.toString())
        if (wechatMenu != null) editor.putBoolean(WECHAT_MENU_SETTING, wechatMenu)
        editor.apply()
    }

    fun actionsFor(packageName: String?, allActions: List<HaloAction>): List<HaloAction> {
        val store = ActionStore(context)
        val ids = profile(packageName).actions ?: store.enabledActions(allActions).map { it.id }
        val catalog = allActions.associateBy { it.id }
        val scopes = store.appScopes(ids)
        return ids.mapNotNull(catalog::get).filter { scopes.getValue(it.id).allows(packageName) }
    }
    fun allowsAutomatic(packageName: String?, globalEnabled: Boolean): Boolean =
        !isPaused() && !isVisitPaused(packageName) && appPauseRemainingMillis(packageName) == 0L && when (triggerMode(packageName)) {
            TriggerMode.DEFAULT -> globalEnabled
            TriggerMode.AUTO -> true
            TriggerMode.BUTTON, TriggerMode.OFF -> false
        }
    fun allowsButton(packageName: String?, globalEnabled: Boolean): Boolean =
        !isPaused() && !isVisitPaused(packageName) && appPauseRemainingMillis(packageName) == 0L && when (triggerMode(packageName)) {
            TriggerMode.OFF -> false
            TriggerMode.DEFAULT -> globalEnabled
            TriggerMode.AUTO, TriggerMode.BUTTON -> true
        }

    /** Temporary per-app pauses are runtime state; configuration export deliberately excludes them. */
    fun pauseAppFor(packageName: String, durationMillis: Long) {
        require(isValidPackageName(packageName) && durationMillis in 1..MAX_PAUSE)
        val saved = appPauses()
        saved.keys().asSequence().toList().filter { remainingPause(saved.optJSONObject(it)) == 0L }.forEach(saved::remove)
        require(saved.length() < 200 || saved.has(packageName))
        val now = SystemClock.elapsedRealtime()
        saved.put(packageName, JSONObject().put("wall", System.currentTimeMillis() + durationMillis)
            .put("elapsed", now + durationMillis).put("started", now))
        preferences.edit().putString(APP_PAUSES, saved.toString()).apply()
    }

    fun appPauseRemainingMillis(packageName: String?): Long =
        remainingPause(packageName?.let { appPauses().optJSONObject(it) })

    private fun remainingPause(value: JSONObject?): Long {
        if (value == null) return 0L
        val now = SystemClock.elapsedRealtime()
        val wall = value.optLong("wall") - System.currentTimeMillis()
        val elapsed = value.optLong("elapsed") - now
        return (if (now < value.optLong("started")) wall else minOf(wall, elapsed)).coerceIn(0L, MAX_PAUSE)
    }

    fun pausedPackages(): Set<String> {
        val saved = appPauses()
        return saved.keys().asSequence().filter { remainingPause(saved.optJSONObject(it)) > 0L }.toSet() + visitPauses.keys
    }

    /** Visit pauses end with their source window and have no timer. */
    fun nextPauseExpiryMillis(packageName: String?): Long? {
        val saved = appPauses()
        val packages = if (packageName == null) saved.keys().asSequence() else sequenceOf(packageName)
        val appExpiry = packages.map { remainingPause(saved.optJSONObject(it)) }.filter { it > 0L }.minOrNull()
        return listOfNotNull(pauseRemainingMillis().takeIf { it > 0L }, appExpiry).minOrNull()
    }

    fun pauseAppVisit(packageName: String, sourceWindowId: Int) {
        require(isValidPackageName(packageName) && sourceWindowId >= 0)
        visitPauses[packageName] = sourceWindowId
    }

    fun isVisitPaused(packageName: String?): Boolean = packageName in visitPauses

    fun refreshVisitPauses(sourceStillPresent: (Int) -> Boolean) {
        visitPauses.entries.removeAll { !sourceStillPresent(it.value) }
    }

    fun resumeApp(packageName: String) {
        visitPauses.remove(packageName)
        val saved = appPauses().apply { remove(packageName) }
        preferences.edit().putString(APP_PAUSES, saved.toString()).apply()
    }

    private fun appPauses(): JSONObject = try { JSONObject(preferences.getString(APP_PAUSES, "{}") ?: "{}") }
        catch (_: Exception) { JSONObject() }

    fun pauseRemainingMillis(): Long {
        val wall = preferences.getLong(PAUSE_WALL, 0L) - System.currentTimeMillis()
        val started = preferences.getLong(PAUSE_STARTED, 0L)
        val now = SystemClock.elapsedRealtime()
        val elapsed = preferences.getLong(PAUSE_ELAPSED, 0L) - now
        // A reboot resets elapsedRealtime; use the bounded wall deadline only in that case.
        return if (now < started) wall.coerceIn(0L, MAX_PAUSE) else minOf(wall, elapsed).coerceIn(0L, MAX_PAUSE)
    }
    fun isPaused(): Boolean = pauseRemainingMillis() > 0L
    fun pauseFor(durationMillis: Long) {
        require(durationMillis in 1..MAX_PAUSE)
        val now = SystemClock.elapsedRealtime()
        preferences.edit().putLong(PAUSE_WALL, System.currentTimeMillis() + durationMillis)
            .putLong(PAUSE_ELAPSED, now + durationMillis).putLong(PAUSE_STARTED, now).apply()
        refreshTile()
    }
    fun resume() {
        preferences.edit().remove(PAUSE_WALL).remove(PAUSE_ELAPSED).remove(PAUSE_STARTED).apply()
        refreshTile()
    }
    private fun refreshTile() {
        try { TileService.requestListeningState(context, ComponentName(context, PauseTileService::class.java)) }
        catch (_: RuntimeException) { /* The tile refreshes from persisted state when opened. */ }
    }
    private fun encodedProfiles(): String? = try { preferences.getString(PROFILES, null) }
        catch (_: ClassCastException) { null }
    private fun profiles(encoded: String? = encodedProfiles()): JSONObject = try { JSONObject(encoded ?: "{}") }
        catch (_: Exception) { JSONObject() }

    companion object {
        @Volatile private var cachedProfiles: Pair<String?, Map<String, Profile>>? = null
        private val visitPauses = mutableMapOf<String, Int>()
        fun clearVisitPauses() { visitPauses.clear() }
        const val PREFERENCES = "app_rules"
        const val PROFILES = "profiles"
        const val WECHAT_MENU_SETTING = "wechat_selection_menu_enabled"
        const val MAX_PROFILES = 200
        const val TEN_MINUTES = 600_000L
        const val ONE_HOUR = 3_600_000L
        private const val MAX_PAUSE = ONE_HOUR
        const val APP_PAUSES = "temporary_app_pauses"
        const val PAUSE_WALL = "pause_until_wall"
        private const val PAUSE_ELAPSED = "pause_until_elapsed"
        private const val PAUSE_STARTED = "pause_started_elapsed"
        private val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
        fun isValidPackageName(value: String): Boolean = value.length in 3..255 && value.matches(PACKAGE_NAME)
        fun normalizeProfiles(encoded: String, knownActionIds: Set<String>): String {
            try {
                val source = JSONObject(encoded)
                require(source.length() <= MAX_PROFILES)
                val normalized = JSONObject()
                source.keys().forEach { pkg ->
                    require(isValidPackageName(pkg))
                    val profile = source.getJSONObject(pkg)
                    require(profile.keys().asSequence().all { it in setOf("trigger", "actions") })
                    val rawMode = if (profile.has("trigger")) profile.get("trigger") else "DEFAULT"
                    require(rawMode is String)
                    val mode = TriggerMode.valueOf(rawMode)
                    val actions = if (!profile.has("actions") || profile.isNull("actions")) null else {
                        val items = profile.getJSONArray("actions")
                        require(items.length() <= knownActionIds.size)
                        List(items.length()) { index ->
                            val id = items.get(index)
                            require(id is String && id in knownActionIds)
                            id
                        }.also { require(it.distinct().size == it.size) }
                    }
                    normalized.put(pkg, JSONObject().apply {
                        put("trigger", mode.name)
                        actions?.let { put("actions", JSONArray(it)) }
                    })
                }
                return normalized.toString()
            } catch (failure: Exception) {
                throw IllegalArgumentException("Invalid app rules", failure)
            }
        }
    }
}
