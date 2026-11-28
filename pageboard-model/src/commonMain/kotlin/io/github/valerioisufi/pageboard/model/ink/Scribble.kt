package io.github.valerioisufi.pageboard.model.ink

import io.github.valerioisufi.pageboard.model.StrokePoint
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * A stroke going back and forth over its own box: the gesture that erases what it covers (see
 * `docs/plans/live-handwriting.md`). Its turns are counted along its longer side, the moves back
 * shorter than [TURN_SHARE] of that side left out, so that a tremor is not a turn; a "w" or an "m"
 * (two or three turns, a path not [LENGTH_FACTOR] times the side) is not a scribble.
 */
public object Scribble {
    /** The turns a scribble makes at least. */
    public const val MIN_TURNS: Int = 4

    /** How many times longer than the longer side of its box the path of a scribble is at least. */
    public const val LENGTH_FACTOR: Float = 4f

    /** The share of the longer side a move back must reach to be a turn. */
    public const val TURN_SHARE: Float = 0.1f

    /** The longer side of a scribble at least (millimeters): a dot is not one. */
    public const val MIN_SIDE_MM: Float = 3f

    /** Whether [points] (page millimeters, in the order drawn) scribble. */
    public fun isScribble(points: List<StrokePoint>): Boolean {
        if (points.size < 2 * MIN_TURNS) return false
        val minX = points.minOf { it.x }
        val maxX = points.maxOf { it.x }
        val minY = points.minOf { it.y }
        val maxY = points.maxOf { it.y }
        val alongX = maxX - minX >= maxY - minY
        val side = max(maxX - minX, maxY - minY)
        if (side < MIN_SIDE_MM) return false
        var length = 0f
        for (i in 1 until points.size) length += hypot(points[i].x - points[i - 1].x, points[i].y - points[i - 1].y)
        if (length < LENGTH_FACTOR * side) return false
        return turns(points.map { if (alongX) it.x else it.y }, TURN_SHARE * side) >= MIN_TURNS
    }

    /** The turns of [values] going back by [threshold] or more from the farthest point of their way. */
    private fun turns(values: List<Float>, threshold: Float): Int {
        var turns = 0
        var direction = 0
        var extreme = values.first()
        for (v in values.drop(1)) {
            when (direction) {
                0 -> if (abs(v - extreme) >= threshold) {
                    direction = if (v > extreme) 1 else -1
                    extreme = v
                }
                1 -> if (v > extreme) extreme = v else if (extreme - v >= threshold) {
                    turns++
                    direction = -1
                    extreme = v
                }
                else -> if (v < extreme) extreme = v else if (v - extreme >= threshold) {
                    turns++
                    direction = 1
                    extreme = v
                }
            }
        }
        return turns
    }
}
