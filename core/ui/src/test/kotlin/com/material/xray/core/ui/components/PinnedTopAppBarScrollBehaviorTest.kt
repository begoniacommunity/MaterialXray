package com.material.xray.core.ui.components

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TopAppBarState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalMaterial3Api::class)
class PinnedTopAppBarScrollBehaviorTest {

    @Test
    fun `pull to refresh positive consumed drag at top does not overlap top bar`() {
        val state = TopAppBarState(
            initialHeightOffsetLimit = -120f,
            initialHeightOffset = 0f,
            initialContentOffset = 0f,
        )
        val connection = clampedPinnedNestedScrollConnection(state)

        // Simulates pullToRefresh consuming a downward drag at the top of a list.
        connection.onPostScroll(
            consumed = Offset(0f, 180f),
            available = Offset.Zero,
            source = NestedScrollSource.UserInput,
        )

        assertEquals(0f, state.contentOffset, 0f)
        assertEquals(0f, state.overlappedFraction, 0f)

        // Real scrolling down immediately tints the bar without having to pay off a positive offset.
        connection.onPostScroll(
            consumed = Offset(0f, -120f),
            available = Offset.Zero,
            source = NestedScrollSource.UserInput,
        )

        assertEquals(-120f, state.contentOffset, 0f)
        assertEquals(1f, state.overlappedFraction, 0f)
    }

    @Test
    fun `scrolling back past zero clamps to zero and overscroll at top clears drift`() = runTest {
        val state = TopAppBarState(
            initialHeightOffsetLimit = -120f,
            initialHeightOffset = 0f,
            initialContentOffset = -100f,
        )
        val connection = clampedPinnedNestedScrollConnection(state)

        // Overshoot past 0 due to floating-point drift or height change.
        connection.onPostScroll(
            consumed = Offset(0f, 102.5f),
            available = Offset.Zero,
            source = NestedScrollSource.UserInput,
        )

        assertEquals(0f, state.contentOffset, 0f)
        assertEquals(0f, state.overlappedFraction, 0f)

        // Small residual negative drift clears on unconsumed downward overscroll at the top.
        state.contentOffset = -0.25f
        connection.onPostScroll(
            consumed = Offset.Zero,
            available = Offset(0f, 12f),
            source = NestedScrollSource.UserInput,
        )
        assertEquals(0f, state.contentOffset, 0f)

        // Upward-to-top fling clears residual offset too.
        state.contentOffset = -40f
        connection.onPostFling(consumed = Velocity.Zero, available = Velocity(0f, 300f))
        assertEquals(0f, state.contentOffset, 0f)
    }

    @Test
    fun `ignores post scroll when canScroll is false`() {
        val state = TopAppBarState(
            initialHeightOffsetLimit = -120f,
            initialHeightOffset = 0f,
            initialContentOffset = 0f,
        )
        val connection = clampedPinnedNestedScrollConnection(state, canScroll = { false })

        connection.onPostScroll(
            consumed = Offset(0f, -200f),
            available = Offset.Zero,
            source = NestedScrollSource.UserInput,
        )

        assertEquals(0f, state.contentOffset, 0f)
        assertEquals(0f, state.overlappedFraction, 0f)
    }
}
