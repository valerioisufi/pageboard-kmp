package io.github.valerioisufi.pageboard.handwriting.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.github.takahirom.roborazzi.captureRoboImage
import io.github.valerioisufi.pageboard.handwriting.InkReading
import io.github.valerioisufi.pageboard.ui.theme.LocalCanvasColors
import io.github.valerioisufi.pageboard.ui.theme.PageboardTheme
import java.util.Locale
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * The preview of "Convert to text", light and dark: a reading with its other readings, and
 * nothing read.
 *
 * `./gradlew :pageboard-handwriting-ui:recordRoborazziJvm` records them in `screenshots/` (in the
 * image of `tools/screenshots` only).
 */
@OptIn(ExperimentalTestApi::class)
class ConversionScreenshotTest {
    @BeforeTest
    fun setUp() {
        Locale.setDefault(Locale.US)
    }

    private fun capture(name: String, reading: InkReading?, width: Int = 560, height: Int = 520, themes: List<Boolean> = listOf(false, true)) {
        for (dark in themes) {
            runDesktopComposeUiTest(width = width, height = height) {
                setContent {
                    PageboardTheme(darkTheme = dark, dynamicColor = false) {
                        Box(modifier = Modifier.fillMaxSize().background(LocalCanvasColors.current.desk))
                        ConversionDialog(
                            read = true,
                            reading = reading,
                            text = reading?.text.orEmpty(),
                            onTextChange = {},
                            canConvert = true,
                            onConvert = {},
                            onDismiss = {}
                        )
                    }
                }
                waitForIdle()
                captureToImage().captureRoboImage("screenshots/$name-${if (dark) "dark" else "light"}.png")
            }
        }
    }

    @Test
    fun aReadingWithItsOtherReadings() = capture(
        "convert-to-text",
        InkReading("a continuous function on a closed interval", listOf("a continuous function on a closed interual", "a continuous junction on a closed interval"))
    )

    /**
     * A phone in landscape, 411 dp high: the readings scroll between the title and the buttons,
     * which stay in sight.
     */
    @Test
    fun inALowWindow() = capture(
        "convert-to-text-low",
        InkReading("a continuous function on a closed interval", listOf("a continuous function on a closed interual", "a continuous junction on a closed interval", "a continuous function on a cloud interval")),
        width = 891, height = 411, themes = listOf(false)
    )

    @Test
    fun nothingRead() = capture("convert-to-text-nothing-read", null)

    /** The chip of the reading while writing (see `docs/plans/live-handwriting.md`), on the desk. */
    @Test
    fun theChipOfTheLineJustWritten() {
        for (dark in listOf(false, true)) {
            runDesktopComposeUiTest(width = 360, height = 80) {
                setContent {
                    PageboardTheme(darkTheme = dark, dynamicColor = false) {
                        Box(modifier = Modifier.fillMaxSize().background(LocalCanvasColors.current.desk).padding(16.dp)) {
                            LiveChip(InkReading("the derivative of x squared", listOf("the derivative of x squarer")), onAccept = {})
                        }
                    }
                }
                waitForIdle()
                captureToImage().captureRoboImage("screenshots/live-reading-chip-${if (dark) "dark" else "light"}.png")
            }
        }
    }

    /** The preview of the conversion of a page: a title, a paragraph, a formula, a drawing kept as ink. */
    @Test
    fun thePreviewOfAPage() {
        for (dark in listOf(false, true)) {
            runDesktopComposeUiTest(width = 560, height = 720) {
                val blocks = listOf(
                    EditedBlock(ConvertedBlock(emptyList(), InkReading("Limits"), ConvertedBlock.Kind.TEXT)),
                    EditedBlock(ConvertedBlock(emptyList(), InkReading("A function is continuous at a point when its limit is its value"), ConvertedBlock.Kind.TEXT)),
                    EditedBlock(ConvertedBlock(emptyList(), InkReading("lim f(x) = f(a)"), ConvertedBlock.Kind.FORMULA)).apply { latex = "\\lim_{x \\to a} f(x) = f(a)" },
                    EditedBlock(ConvertedBlock(emptyList(), null, ConvertedBlock.Kind.INK))
                )
                setContent {
                    PageboardTheme(darkTheme = dark, dynamicColor = false) {
                        Box(modifier = Modifier.fillMaxSize().background(LocalCanvasColors.current.desk))
                        PageConversionDialog(read = true, blocks = blocks, canConvert = true, onConvert = {}, onDismiss = {})
                    }
                }
                waitForIdle()
                captureToImage().captureRoboImage("screenshots/convert-page-${if (dark) "dark" else "light"}.png")
            }
        }
    }
}
