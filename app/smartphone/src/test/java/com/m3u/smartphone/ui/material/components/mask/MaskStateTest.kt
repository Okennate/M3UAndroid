package com.m3u.smartphone.ui.material.components.mask

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MaskStateTest {
    @Test
    fun `recommended duration never shortens the default`() {
        assertEquals(
            expected = 4L,
            actual = calculateRecommendedMaskDurationSeconds(
                baseDurationSeconds = 4L,
                recommendedDurationMillis = 2_000L,
            ),
        )
    }

    @Test
    fun `recommended duration rounds partial seconds up`() {
        assertEquals(
            expected = 7L,
            actual = calculateRecommendedMaskDurationSeconds(
                baseDurationSeconds = 4L,
                recommendedDurationMillis = 6_001L,
            ),
        )
    }

    @Test
    fun `infinite recommendation disables automatic timeout`() {
        assertEquals(
            expected = Long.MAX_VALUE,
            actual = calculateRecommendedMaskDurationSeconds(
                baseDurationSeconds = 4L,
                recommendedDurationMillis = Long.MAX_VALUE,
            ),
        )
    }

    private fun withState(block: (MaskStateCoroutineImpl) -> Unit) {
        val state = MaskStateCoroutineImpl(
            coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        )
        try {
            block(state)
        } finally {
            state.dispose()
        }
    }

    @Test
    fun `lock keeps the mask visible even when it was never woken`() = withState { state ->
        assertFalse(state.visible)
        state.lock("loading")
        assertTrue(state.locked)
        assertTrue(state.visible)
    }

    @Test
    fun `unlock releases the lock`() = withState { state ->
        state.lock("loading")
        state.unlock("loading")
        assertFalse(state.locked)
        assertFalse(state.visible)
    }

    @Test
    fun `sleep hides the mask even while it is locked`() = withState { state ->
        state.wake()
        state.lock("loading")
        state.sleep()
        assertFalse(state.locked)
        assertFalse(state.visible)
    }

    @Test
    fun `mask stays locked until every key is released`() = withState { state ->
        state.lock("a")
        state.lock("b")
        state.unlock("a")
        assertTrue(state.locked)
        assertTrue(state.visible)
    }
}
