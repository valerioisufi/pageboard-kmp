package io.github.valerioisufi.pageboard.canvas.controller

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.valerioisufi.pageboard.model.StrokePoint
import io.github.valerioisufi.pageboard.model.StrokeTool
import io.github.valerioisufi.pageboard.model.change.AddElements
import io.github.valerioisufi.pageboard.model.change.ElementData
import io.github.valerioisufi.pageboard.model.change.RemoveElements
import io.github.valerioisufi.pageboard.model.change.toData
import io.github.valerioisufi.pageboard.model.ink.Scribble
import io.github.valerioisufi.pageboard.model.ink.isHandwriting
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Scribble to erase (see `docs/plans/live-handwriting.md`): a stroke of the pen going back and
 * forth over strokes ([Scribble]) erases the strokes it covers, those whose samples are inside its
 * box for [COVERED_SHARE] or more, in one change; the scribble itself is not added. A scribble over
 * nothing, or over strokes it does not cover enough, stays a stroke as any other. On by default
 * ([isEnabled]), a preference of the user.
 */
public class ScribbleEraser internal constructor(private val controller: PageboardController) {

    /** What a scribble erased: the page and the strokes, to put back ([restore]). */
    public class Erased internal constructor(public val pageId: String, internal val strokes: List<ElementData>) {
        /** How many strokes were erased. */
        public val count: Int get() = strokes.size
    }

    /** Whether a scribble erases what it covers (a preference of the user). */
    public var isEnabled: Boolean by mutableStateOf(true)
        private set

    private val erasedFlow = MutableSharedFlow<Erased>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** What each scribble erased, as it does: told with Undo ([restore]). */
    public val erased: SharedFlow<Erased> = erasedFlow.asSharedFlow()

    public fun updateEnabled(enabled: Boolean) {
        if (isEnabled == enabled) return
        isEnabled = enabled
        controller.preferencesChanged()
    }

    internal fun applyPreferences(preferences: EditorPreferences) {
        isEnabled = preferences.isScribbleEraseEnabled
    }

    /**
     * Erases the strokes the scribble [points] (page millimeters) drawn with [tool] covers on the
     * page at [pageIndex], in one change; whether it did (the scribble is then not to be added).
     */
    internal fun erase(points: List<StrokePoint>, pageIndex: Int, tool: StrokeTool): Boolean {
        if (!isEnabled || controller.isReadOnly) return false
        // The pens only: a highlighter shades
        if (!tool.isHandwriting) return false
        if (!Scribble.isScribble(points)) return false
        val page = controller.document.pages.getOrNull(pageIndex) ?: return false
        val margin = MARGIN_MM
        val left = points.minOf { it.x } - margin
        val right = points.maxOf { it.x } + margin
        val top = points.minOf { it.y } - margin
        val bottom = points.maxOf { it.y } + margin
        val covered = page.strokes.filter { stroke ->
            if (stroke.locked) return@filter false
            val samples = stroke.mesh.points.ifEmpty { return@filter false }
            val inside = samples.count { it.x in left..right && it.y in top..bottom }
            inside >= COVERED_SHARE * samples.size
        }
        if (covered.isEmpty()) return false
        controller.selectionManager.clearSelection()
        val data = covered.map { it.toData() }
        controller.session.submit(RemoveElements(page.id, covered.map { it.id })) ?: return false
        erasedFlow.tryEmit(Erased(page.id, data))
        return true
    }

    /** Puts back what a scribble erased ([erased]), as a new change. */
    public fun restore(erased: Erased) {
        if (controller.isReadOnly) return
        if (controller.document.pages.none { it.id == erased.pageId }) return
        controller.session.submit(AddElements(erased.pageId, erased.strokes))
    }

    public companion object {
        /** The share of the samples of a stroke inside the box of the scribble for it to be erased. */
        public const val COVERED_SHARE: Float = 0.6f

        /** How much the box of the scribble is grown on each side (millimeters). */
        public const val MARGIN_MM: Float = 1f
    }
}
