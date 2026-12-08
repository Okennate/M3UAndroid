package com.m3u.smartphone.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource

/**
 * Decides when the search bar / bottom navigation should hide or reveal while a list scrolls.
 *
 * Every toggle is expensive: the search bar animates its height (re-measuring the whole content
 * area each frame), the bottom bar slides, and the glass backdrop capture of the content is
 * switched on or off. So instead of flipping on any 1px direction change, the bars
 *  - hide only after [hideDistance] of continuous downward scrolling, and
 *  - reveal only after [showDistance] of continuous upward scrolling.
 * Reversing direction restarts the count, so small jitters never toggle anything.
 */
internal class HideOnScrollTracker(
    private val hideDistance: Float,
    private val showDistance: Float,
) {
    // negative = scrolling down (content moving up), positive = scrolling up
    private var travelled = 0f

    fun reset() {
        travelled = 0f
    }

    /** Returns the new visibility when it should change, or null to keep the current one. */
    fun onScrolled(deltaY: Float, visible: Boolean): Boolean? {
        if (deltaY == 0f) return null
        if ((deltaY > 0f) != (travelled > 0f)) travelled = 0f
        travelled += deltaY
        return when {
            visible && travelled <= -hideDistance -> false.also { travelled = 0f }
            !visible && travelled >= showDistance -> true.also { travelled = 0f }
            else -> null
        }
    }
}

internal class HideOnScrollConnection(
    private val tracker: HideOnScrollTracker,
    private val isEnabled: () -> Boolean,
    private val isVisible: () -> Boolean,
    private val setVisible: (Boolean) -> Unit,
) : NestedScrollConnection {
    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (!isEnabled()) {
            tracker.reset()
            return Offset.Zero
        }
        tracker.onScrolled(available.y, isVisible())?.let(setVisible)
        return Offset.Zero
    }

    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset {
        // The list had nothing left to scroll upwards: it is at the top, so always bring the
        // bars back, even if the user has not scrolled up far enough to reveal them.
        if (isEnabled() && available.y > 0f && !isVisible()) {
            tracker.reset()
            setVisible(true)
        }
        return Offset.Zero
    }
}
