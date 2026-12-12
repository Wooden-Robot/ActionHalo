package com.actionhalo.android

import android.graphics.Rect
import android.os.SystemClock
import kotlin.math.abs

/** Remembers the source of one completed copy without retaining its text. */
internal class CopiedSelection {
    private data class Copy(
        val host: Int,
        var menu: Int?,
        var node: Int?,
        var range: SelectionPolicy.Range?,
        val menuBounds: Rect?,
        val copiedAt: Long,
        var observedAt: Long = copiedAt,
        var collapsed: Boolean = false,
    )

    private var copy: Copy? = null

    fun clear() { copy = null }

    fun tracksText(host: Int, eventTime: Long): Boolean =
        copy?.let { it.node != null && it.host == host && eventTime >= it.copiedAt } == true

    fun textChanged(host: Int, node: Int, eventTime: Long) {
        if (tracksText(host, eventTime) && copy?.node == node) clear()
    }

    fun remember(host: Int, menu: Int?, node: Int?, range: SelectionPolicy.Range?, menuBounds: Rect? = null) {
        copy = Copy(host, menu, node, range, menuBounds?.let(::Rect), SystemClock.uptimeMillis())
    }

    fun matchesMenu(host: Int, menu: Int, bounds: Rect, touchSlop: Int): Boolean {
        val previous = copy?.takeIf { it.host == host } ?: return false
        // Menu-only sources can recreate their popup without sending another range. A new
        // message at another position must still work before this short settling period ends.
        val original = previous.menuBounds
        val moved = original != null && (abs(original.centerX() - bounds.centerX()) > touchSlop ||
            abs(original.centerY() - bounds.centerY()) > touchSlop)
        if (moved || previous.menu != menu && SystemClock.uptimeMillis() - previous.observedAt > TelegramCopyPolicy.MAX_EVENT_AGE_MS) {
            clear()
            return false
        }
        previous.menu = menu
        return true
    }

    fun onLongPress(host: Int, eventTime: Long) {
        if (copy?.let { it.host == host && eventTime >= it.copiedAt } == true) clear()
    }

    fun observe(host: Int, node: Int, range: SelectionPolicy.Range?, liveRange: Boolean, eventTime: Long): Boolean {
        val previous = copy?.takeIf { it.host == host } ?: return false
        if (eventTime < previous.copiedAt) return true
        if (range == null) {
            if (liveRange && previous.node == node) previous.collapsed = true
            return false
        }
        val same = if (previous.node == null) eventTime - previous.copiedAt <= TelegramCopyPolicy.MAX_EVENT_AGE_MS
            else previous.node == node && previous.range == range && !(previous.collapsed && liveRange)
        if (!same) {
            clear()
            return false
        }
        previous.node = node
        previous.range = range
        previous.observedAt = eventTime
        return true
    }
}
