package io.github.valerioisufi.pageboard.model.ink

import io.github.valerioisufi.pageboard.model.StrokePoint
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The gesture that erases what it covers (see `docs/plans/live-handwriting.md`). */
class ScribbleTest {

    /** A zigzag of [turns] turns [width] mm wide, going down by [drift] mm each way. */
    private fun zigzag(turns: Int, width: Float = 20f, drift: Float = 0.8f): List<StrokePoint> = buildList {
        for (way in 0..turns) {
            val y = 10f + way * drift
            for (k in 0..10) {
                val t = k / 10f
                val x = if (way % 2 == 0) 10f + width * t else 10f + width * (1f - t)
                add(StrokePoint(x, y + drift * t))
            }
        }
    }

    @Test
    fun aZigzagOverItsBoxScribbles() {
        assertTrue(Scribble.isScribble(zigzag(turns = 6)))
        assertTrue(Scribble.isScribble(zigzag(turns = 4)))
    }

    @Test
    fun aFewTurnsDoNot() {
        assertFalse(Scribble.isScribble(zigzag(turns = 2)), "a back and forth: a line twice")
    }

    @Test
    fun aWritten_wIsNotAScribble() {
        // w: down, up, down, up along x, its path not four times its width
        val w = listOf(0f to 0f, 2f to 6f, 4f to 2f, 6f to 6f, 8f to 0f).flatMap { (x, y) -> listOf(StrokePoint(10f + x, 10f + y)) }
        val sampled = w.zipWithNext().flatMap { (a, b) -> (0..5).map { k -> StrokePoint(a.x + (b.x - a.x) * k / 5f, a.y + (b.y - a.y) * k / 5f) } }
        assertFalse(Scribble.isScribble(sampled))
    }

    @Test
    fun aCircleIsNotAScribble() {
        val circle = (0..60).map { k -> StrokePoint(20f + 8f * cos(k * 2 * PI.toFloat() / 30f), 20f + 8f * sin(k * 2 * PI.toFloat() / 30f)) }
        assertFalse(Scribble.isScribble(circle), "two rounds: two turns a side")
    }

    @Test
    fun aTremorIsNotATurn() {
        // A line 20 mm long trembling by 0.5 mm, back and forth along it
        val line = (0..200).map { k -> StrokePoint(10f + k * 0.1f + if (k % 2 == 0) 0.5f else -0.5f, 10f) }
        assertFalse(Scribble.isScribble(line))
    }

    @Test
    fun aDotIsNotAScribble() {
        assertFalse(Scribble.isScribble(zigzag(turns = 8, width = 1f, drift = 0.1f)))
    }
}
