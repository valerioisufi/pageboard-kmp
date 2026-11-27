package io.github.valerioisufi.pageboard.explorer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.takahirom.roborazzi.captureRoboImage
import io.github.valerioisufi.pageboard.explorer.ui.SaveFailureText
import io.github.valerioisufi.pageboard.explorer.ui.saveFailureTitle
import io.github.valerioisufi.pageboard.store.SaveFailure
import io.github.valerioisufi.pageboard.ui.theme.PageboardIcons
import io.github.valerioisufi.pageboard.ui.theme.PageboardTheme
import java.util.Locale
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * Screenshots of the dialog telling the changes that could not be written (`docs/plans/reliability-fixes.md`),
 * as the dialog draws it (the dialog itself opens in a window the screenshots do not take): one note
 * with the reason, several notes.
 */
@OptIn(ExperimentalTestApi::class)
class SaveFailureScreenshotTest {

    @BeforeTest
    fun setUp() {
        Locale.setDefault(Locale.US)
    }

    @Test
    fun oneNote() = capture("save-failure-one", listOf(SaveFailure("a", "Physics", "database or disk is full")))

    @Test
    fun severalNotes() = capture("save-failure-many", listOf(SaveFailure("a", "Physics", null), SaveFailure("b", "", null), SaveFailure("c", "Chemistry", null)))

    private fun capture(name: String, failures: List<SaveFailure>) = runDesktopComposeUiTest(width = 440, height = 420) {
        setContent {
            PageboardTheme(darkTheme = false, dynamicColor = false) {
                Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(24.dp), contentAlignment = Alignment.Center) {
                    Column(
                        modifier = Modifier
                            .width(360.dp)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(28.dp))
                            .padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(PageboardIcons.TriangleAlert, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                        Text(saveFailureTitle(failures), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                        SaveFailureText(failures)
                        Button(onClick = {}, modifier = Modifier.align(Alignment.End)) { Text("OK") }
                    }
                }
            }
        }
        waitForIdle()
        captureToImage().captureRoboImage("screenshots/$name.png")
    }
}
