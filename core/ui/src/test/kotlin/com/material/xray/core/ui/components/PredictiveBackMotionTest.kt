package com.material.xray.core.ui.components

import androidx.activity.BackEventCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PredictiveBackMotionTest {

    @Test
    fun `zero progress returns identity transform even with vertical finger delta`() {
        val transform = computePredictiveBackTransform(
            progress = 0f,
            swipeEdge = BackEventCompat.EDGE_LEFT,
            widthPx = 900f,
            heightPx = 800f,
            touchDeltaYPx = 200f,
            maxShiftPx = 108f,
            minVerticalDragRangePx = 600f,
            maxVerticalDragRangePx = 1200f,
        )

        assertEquals(1f, transform.scale, 0f)
        assertEquals(0f, transform.translationX, 0f)
        assertEquals(0f, transform.translationY, 0f)
    }

    @Test
    fun `horizontal swipe pulls away from swiped edge and stays inside layout bounds`() {
        val widthPx = 900f
        val heightPx = 800f
        val maxShiftPx = 108f

        val fromLeft = computePredictiveBackTransform(
            progress = 1f,
            swipeEdge = BackEventCompat.EDGE_LEFT,
            widthPx = widthPx,
            heightPx = heightPx,
            touchDeltaYPx = 0f,
            maxShiftPx = maxShiftPx,
            minVerticalDragRangePx = 600f,
            maxVerticalDragRangePx = 1200f,
        )
        assertEquals(PREDICTIVE_BACK_MIN_SCALE, fromLeft.scale, 0.0001f)
        assertTrue(fromLeft.translationX > 0f)
        val rightEdgeAfter = widthPx / 2f + (widthPx * fromLeft.scale) / 2f + fromLeft.translationX
        assertTrue(rightEdgeAfter < widthPx)

        val fromRight = computePredictiveBackTransform(
            progress = 1f,
            swipeEdge = BackEventCompat.EDGE_RIGHT,
            widthPx = widthPx,
            heightPx = heightPx,
            touchDeltaYPx = 0f,
            maxShiftPx = maxShiftPx,
            minVerticalDragRangePx = 600f,
            maxVerticalDragRangePx = 1200f,
        )
        assertEquals(PREDICTIVE_BACK_MIN_SCALE, fromRight.scale, 0.0001f)
        assertEquals(-fromLeft.translationX, fromRight.translationX, 0.001f)
        val leftEdgeAfter = widthPx / 2f - (widthPx * fromRight.scale) / 2f + fromRight.translationX
        assertTrue(leftEdgeAfter > 0f)
    }

    @Test
    fun `vertical finger drag shifts dialog symmetrically up and down within bounds`() {
        val heightPx = 800f
        val down = computePredictiveBackTransform(
            progress = 1f,
            swipeEdge = BackEventCompat.EDGE_LEFT,
            widthPx = 900f,
            heightPx = heightPx,
            touchDeltaYPx = 400f,
            maxShiftPx = 108f,
            minVerticalDragRangePx = 600f,
            maxVerticalDragRangePx = 1200f,
        )
        val up = computePredictiveBackTransform(
            progress = 1f,
            swipeEdge = BackEventCompat.EDGE_LEFT,
            widthPx = 900f,
            heightPx = heightPx,
            touchDeltaYPx = -400f,
            maxShiftPx = 108f,
            minVerticalDragRangePx = 600f,
            maxVerticalDragRangePx = 1200f,
        )

        assertTrue(down.translationY > 0f)
        assertEquals(-down.translationY, up.translationY, 0.001f)
        val bottomEdgeAfter = heightPx / 2f + (heightPx * down.scale) / 2f + down.translationY
        assertTrue(bottomEdgeAfter < heightPx)
        val topEdgeAfter = heightPx / 2f - (heightPx * up.scale) / 2f + up.translationY
        assertTrue(topEdgeAfter > 0f)
    }

    @Test
    fun `large surfaces cap shift at maxShiftPx`() {
        val maxShiftPx = 108f
        val transform = computePredictiveBackTransform(
            progress = 1f,
            swipeEdge = BackEventCompat.EDGE_LEFT,
            widthPx = 2400f,
            heightPx = 2400f,
            touchDeltaYPx = 1200f,
            maxShiftPx = maxShiftPx,
            minVerticalDragRangePx = 600f,
            maxVerticalDragRangePx = 1200f,
        )

        assertEquals(maxShiftPx, transform.translationX, 0.001f)
        assertEquals(maxShiftPx, transform.translationY, 0.001f)
    }
}
