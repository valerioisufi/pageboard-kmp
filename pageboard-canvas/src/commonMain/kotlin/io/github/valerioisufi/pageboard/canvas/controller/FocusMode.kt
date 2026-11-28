package io.github.valerioisufi.pageboard.canvas.controller

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Focus mode (see `docs/plans/focus-mode.md`): the bars of the editor go away while the user writes,
 * and come back [BARS_DELAY_MS] after the last stroke, or at once when asked ([showBars]). On or
 * off is a preference of the user ([isEnabled]).
 *
 * The bars stay while something they hold the controls of is going on: a text being written, a
 * selection, the search, a placement, the grid of the pages.
 */
public class FocusMode internal constructor(private val controller: PageboardController) {

    /** Whether focus mode is on (a preference of the user). */
    public var isEnabled: Boolean by mutableStateOf(false)
        private set

    /** Whether a stroke of ink is being drawn now. */
    public var isWriting: Boolean by mutableStateOf(false)
        private set

    // Away since a stroke started, until the delay after the last one or showBars
    private var away by mutableStateOf(false)
    private var comeBack: Job? = null

    /** Whether the bars are away now: focus mode on, the user writing, nothing keeping them. */
    public val areBarsAway: Boolean
        get() = isEnabled && away && !keepsBars()

    /** Turns focus mode on or off, kept with the preferences. */
    public fun updateEnabled(enabled: Boolean) {
        if (isEnabled == enabled) return
        isEnabled = enabled
        if (!enabled) showBars()
        controller.preferencesChanged()
    }

    /** Brings the bars back at once (a tap or the pointer at the top, a menu opened). */
    public fun showBars() {
        comeBack?.cancel()
        away = false
    }

    internal fun applyPreferences(preferences: EditorPreferences) {
        isEnabled = preferences.isFocusModeEnabled
        if (!isEnabled) showBars()
    }

    /** A stroke of ink started: the bars go away, in focus mode. */
    internal fun strokeStarted() {
        isWriting = true
        comeBack?.cancel()
        if (isEnabled) away = true
    }

    /** The stroke of ink ended (drawn, or given up): the bars come back after the delay. */
    internal fun strokeEnded() {
        if (!isWriting) return
        isWriting = false
        comeBack?.cancel()
        if (!away) return
        comeBack = controller.coroutineScope.launch {
            delay(BARS_DELAY_MS)
            away = false
        }
    }

    private fun keepsBars(): Boolean =
        controller.textEditorManager.isEditing ||
            controller.selectionManager.currentSelection != null ||
            controller.find.isOpen ||
            controller.placementManager.isActive ||
            controller.isPageGridVisible

    public companion object {
        /** How long after the last stroke the bars come back (milliseconds). */
        public const val BARS_DELAY_MS: Long = 1_500
    }
}
