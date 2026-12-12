package com.actionhalo.android

/** Track one scrolling list without retaining its accessibility node or its text. */
internal class MenuScrollTracker(private val touchSlop: Int) {
    private class Motion(val host: Int, val menu: Int, val source: Int?, var time: Long) {
        var y = 0L
        var top = 0L
        var bottom = 0L
    }

    private var motion: Motion? = null

    fun clear() { motion = null }

    fun moved(host: Int, menu: Int, source: Int?, time: Long, deltaY: Int): Boolean {
        val current = motion?.takeIf {
            it.host == host && it.menu == menu && it.source == source && time - it.time in 0..MAX_GAP_MS
        } ?: Motion(host, menu, source, time).also { motion = it }
        current.time = time
        // Measure displacement between extremes. Repeated +/- jitter must not add up to a scroll.
        current.y += deltaY
        current.top = minOf(current.top, current.y)
        current.bottom = maxOf(current.bottom, current.y)
        if (current.bottom - current.top <= touchSlop) return false
        clear()
        return true
    }

    private companion object {
        const val MAX_GAP_MS = 250L
    }
}
