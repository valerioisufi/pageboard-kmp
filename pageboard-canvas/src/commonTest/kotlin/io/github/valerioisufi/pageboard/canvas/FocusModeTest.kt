package io.github.valerioisufi.pageboard.canvas

import io.github.valerioisufi.pageboard.canvas.controller.FocusMode
import io.github.valerioisufi.pageboard.canvas.controller.PageboardController
import io.github.valerioisufi.pageboard.model.Document
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** The bars away while writing (see `docs/plans/focus-mode.md`). */
class FocusModeTest {

    private fun TestScope.controller(): PageboardController {
        val controller = PageboardController(document = Document(), coroutineScope = backgroundScope)
        controller.viewport.setSize(800f, 1200f)
        controller.focusMode.updateEnabled(true)
        return controller
    }

    @Test
    fun theBarsGoWhileWritingAndComeBackAfterTheDelay() = runTest {
        val controller = controller()
        val focus = controller.focusMode
        assertFalse(focus.areBarsAway)
        focus.strokeStarted()
        assertTrue(focus.areBarsAway)
        focus.strokeEnded()
        advanceTimeBy(FocusMode.BARS_DELAY_MS - 100)
        runCurrent()
        assertTrue(focus.areBarsAway, "not yet")
        // A new stroke before the delay: still away, the delay from its end
        focus.strokeStarted()
        focus.strokeEnded()
        advanceTimeBy(FocusMode.BARS_DELAY_MS - 100)
        runCurrent()
        assertTrue(focus.areBarsAway)
        advanceTimeBy(200)
        runCurrent()
        assertFalse(focus.areBarsAway, "back after the delay")
    }

    @Test
    fun theBarsComeBackWhenAskedAndStayOutOfFocusMode() = runTest {
        val controller = controller()
        val focus = controller.focusMode
        focus.strokeStarted()
        focus.strokeEnded()
        focus.showBars()
        assertFalse(focus.areBarsAway, "at once")

        focus.updateEnabled(false)
        focus.strokeStarted()
        assertFalse(focus.areBarsAway, "off: the bars stay")
        assertTrue(focus.isWriting)
        focus.strokeEnded()
    }

    @Test
    fun whatTheBarsHoldTheControlsOfKeepsThem() = runTest {
        val controller = controller()
        val focus = controller.focusMode
        focus.strokeStarted()
        controller.find.open()
        assertFalse(focus.areBarsAway, "the search open")
        controller.find.close()
        controller.textEditorManager.startNewText(0, 20f, 20f)
        assertFalse(focus.areBarsAway, "a text being written")
        controller.textEditorManager.cancelEditing()
        assertTrue(focus.areBarsAway)
        focus.strokeEnded()
    }
}
