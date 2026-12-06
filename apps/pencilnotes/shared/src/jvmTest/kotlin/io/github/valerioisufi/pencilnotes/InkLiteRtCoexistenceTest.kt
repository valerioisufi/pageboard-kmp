package io.github.valerioisufi.pencilnotes

import io.github.valerioisufi.pageboard.ink.InkStrokeEngine
import io.github.valerioisufi.pageboard.ml.litert.LiteRtRuntime
import io.github.valerioisufi.pageboard.model.BrushConfig
import io.github.valerioisufi.pageboard.model.InputToolType
import io.github.valerioisufi.pageboard.model.StrokePoint
import io.github.valerioisufi.pageboard.model.StrokeTool
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class InkLiteRtCoexistenceTest {

    @Test
    fun inkModelingDoesNotCollideWithLiteRtAbseilSymbols() {
        // Load LiteRT-LM before Google Ink, matching app startup on supported desktop hosts.
        LiteRtRuntime(cacheDirectory = null).isAvailable

        val engine = InkStrokeEngine()
        try {
            assertTrue(engine.isNative, "Expected native Google Ink engine on desktop JVM")

            val brushes = listOf(
                BrushConfig(
                    tool = StrokeTool.PRESSURE_PEN,
                    size = 14f,
                    color = 0xFF0000FF.toInt(),
                    epsilon = 0.05f
                ),
                BrushConfig(
                    tool = StrokeTool.PRESSURE_PEN,
                    size = 24f,
                    color = 0xFF0000FF.toInt(),
                    epsilon = 0.05f
                )
            )

            for (brush in brushes) {
                // Tight self-intersecting loops and sharp 180-degree hairpins with predictions
                // to exercise GiveUpIntersectionHandling and saved_opposite_side_offsets growth.
                engine.startStroke(brush)
                var timeMs = 16L
                var lastX = 100f
                var lastY = 100f
                for (step in 0 until 240) {
                    val angle = step * 0.45
                    val radius = 2.5f + (step % 16) * 0.4f
                    val x = 100f + (step * 0.35f) + (cos(angle) * radius).toFloat()
                    val y = 100f + (sin(angle * 2.0) * radius * 1.4f).toFloat()
                    val pressure = 0.3f + ((step % 10) * 0.06f)
                    engine.addInput(x, y, pressure, timeMs, InputToolType.STYLUS)
                    lastX = x
                    lastY = y
                    timeMs += 8L

                    val predicted = listOf(
                        StrokePoint(lastX + 1.5f, lastY - 2.0f, pressure, timeMs + 8L),
                        StrokePoint(lastX - 1.5f, lastY + 2.0f, pressure, timeMs + 16L)
                    )
                    engine.predict(predicted)
                }

                val loopMesh = engine.finishStroke()
                assertNotNull(loopMesh, "Self-intersecting loop stroke should produce a mesh")
                assertFalse(loopMesh.isEmpty, "Self-intersecting loop mesh should not be empty")
                assertNotNull(loopMesh.outline, "Self-intersecting loop mesh should carry outline")

                // Sharp 180-degree hairpin zig-zags without predictions.
                engine.startStroke(brush)
                var t = 16L
                for (i in 0 until 120) {
                    val x = if (i % 2 == 0) 200f + i * 0.25f else 200f + i * 0.25f - 8f
                    val y = 200f + (i % 4) * 1.2f
                    engine.addInput(x, y, 0.7f, t, InputToolType.STYLUS)
                    t += 8L
                }
                val hairpinMesh = engine.finishStroke()
                assertNotNull(hairpinMesh, "Hairpin stroke should produce a mesh")
                assertFalse(hairpinMesh.isEmpty, "Hairpin mesh should not be empty")
                assertNotNull(hairpinMesh.outline, "Hairpin mesh should carry outline")

                // Tight figure-8 scribble.
                engine.startStroke(brush)
                var t8 = 16L
                for (i in 0 until 200) {
                    val theta = (i.toDouble() / 20.0) * PI
                    val x = 300f + (sin(theta) * 6.0).toFloat()
                    val y = 300f + (sin(2.0 * theta) * 6.0).toFloat()
                    engine.addInput(x, y, 0.5f, t8, InputToolType.STYLUS)
                    t8 += 8L
                }
                val figure8Mesh = engine.finishStroke()
                assertNotNull(figure8Mesh, "Figure-8 stroke should produce a mesh")
                assertFalse(figure8Mesh.isEmpty, "Figure-8 mesh should not be empty")
                assertNotNull(figure8Mesh.outline, "Figure-8 mesh should carry outline")
            }
        } finally {
            engine.release()
        }
    }
}
