package com.actionhalo.android

/** Recognize a copy command, never infer selected text from a message's accessibility label. */
internal object TelegramCopyPolicy {
    const val SETTING = "telegram_copy_popup_enabled"
    const val STANDARD_MENU_SETTING = "standard_selection_menu_enabled"
    const val WECHAT_PACKAGE = "com.tencent.mm"
    const val STANDARD_MENU_CONTAINER_ID = "android:id/floating_popup_container"
    const val STANDARD_MENU_ITEM_ID = "android:id/floating_toolbar_menu_item_text"
    const val MAX_EVENT_AGE_MS = 4_000L
    const val MAX_DELAYED_WRITE_MS = 1_000L
    const val MAX_NATIVE_DELAYED_WRITE_MS = 3_000L
    const val MANUAL_COPY_TIMEOUT_MS = 30_000L
    private val packages = setOf("org.telegram.messenger", "org.telegram.messenger.web")
    private val buttonClasses = setOf(
        "android.widget.LinearLayout", "android.widget.FrameLayout", "android.widget.TextView",
        "android.widget.Button", "android.widget.ImageButton",
    )
    // Telegram can use custom language packs. Unknown labels intentionally require the manual tile.
    private val copyLabels = setOf("Copy", "COPY", "复制", "複製", "拷貝")

    fun supportsPackage(packageName: String?): Boolean = packageName in packages

    fun isChatApp(packageName: String?): Boolean = packageName == WECHAT_PACKAGE || supportsPackage(packageName)

    fun supportsSource(packageName: String?, className: String?): Boolean =
        supportsPackage(packageName) && supportsButtonClass(className)

    fun supportsButtonClass(className: String?): Boolean = className in buttonClasses

    fun isCopyLabel(label: String, systemCopyLabel: String): Boolean =
        label.trim() in copyLabels || (systemCopyLabel.isNotBlank() && label.trim() == systemCopyLabel)

    /** Allow only one explicit Copy action with an unambiguous app resource ID. */
    fun customCopyActionId(actions: List<Pair<Int, String?>>, systemCopyLabel: String): Int? {
        val (id, _) = actions.singleOrNull { (_, label) ->
            label != null && isCopyLabel(label, systemCopyLabel)
        } ?: return null
        // 0x7fTTEEEE is the default app package with a nonzero resource type TT.
        // A relabeled system click or long press must never activate the message.
        if (id !in 0x7f010000..0x7fffffff) return null
        return actions.singleOrNull { it.first == id }?.first
    }

    fun isCopyClick(packageName: String?, className: String?, labels: List<String>, systemCopyLabel: String): Boolean {
        fun isCopy(label: String) = isCopyLabel(label, systemCopyLabel)
        return supportsSource(packageName, className) && labels.any(::isCopy) &&
            labels.all { it.isBlank() || isCopy(it) }
    }

    fun isRecentEvent(eventUptime: Long, nowUptime: Long): Boolean =
        eventUptime > 0 && nowUptime - eventUptime in 0..MAX_EVENT_AGE_MS

    /** The clip must postdate this menu window, as well as be close to its Copy click. */
    fun isFreshClip(clipTimestamp: Long, eventWallTime: Long, menuOpenedWallTime: Long): Boolean =
        clipTimestamp > 0 && menuOpenedWallTime > 0 && menuOpenedWallTime <= eventWallTime &&
            clipTimestamp > menuOpenedWallTime && clipTimestamp - eventWallTime in -2_000..250

    private fun validCopyInterval(started: Long, finished: Long): Boolean =
        started > 0 && finished >= started && finished - started <= MAX_EVENT_AGE_MS

    /** A user-requested Copy must write during that action, never before it began. */
    fun isFreshAssistedClip(clipTimestamp: Long, copyStartedWallTime: Long, copyFinishedWallTime: Long): Boolean =
        validCopyInterval(copyStartedWallTime, copyFinishedWallTime) &&
            clipTimestamp in copyStartedWallTime..copyFinishedWallTime

    /** Only writes just after the requested copy qualify as delayed candidates. */
    fun isDelayedCopyCandidate(timestamp: Long, started: Long, finished: Long): Boolean =
        validCopyInterval(started, finished) && timestamp > finished && timestamp - finished <= MAX_DELAYED_WRITE_MS

    /** A manual write must come after the visible prompt and before the user confirms copying. */
    fun isManualCopyCandidate(timestamp: Long, prompted: Long, confirmed: Long): Boolean =
        prompted > 0 && confirmed > prompted && confirmed - prompted <= MANUAL_COPY_TIMEOUT_MS &&
            timestamp > prompted && timestamp <= confirmed

    /** The write must occur during this tap, never before the first observed input. */
    fun isWechatCopyAtTap(timestamp: Long, tap: Long, confirmed: Long): Boolean =
        tap > 0 && confirmed - tap in 0..1_000L && timestamp > 0 && timestamp <= confirmed &&
            timestamp - tap in 0L..250L

    fun matchesNativeSelection(knownSelection: String?, candidate: CharSequence?): Boolean =
        knownSelection != null && knownSelection.contentEquals(candidate)

    /** Longer asynchronous writes only qualify when the independently captured native text matches exactly. */
    fun matchesSlowNativeCopy(knownSelection: String?, candidate: CharSequence?, timestamp: Long, started: Long, finished: Long): Boolean =
        validCopyInterval(started, finished) && timestamp > finished && timestamp - finished <= MAX_NATIVE_DELAYED_WRITE_MS &&
            timestamp - started <= MAX_EVENT_AGE_MS && matchesNativeSelection(knownSelection, candidate)
}
