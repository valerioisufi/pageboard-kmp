package io.github.valerioisufi.pageboard.handwriting.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.valerioisufi.pageboard.handwriting.InkReading
import io.github.valerioisufi.pageboard.handwriting.ui.generated.resources.Res
import io.github.valerioisufi.pageboard.handwriting.ui.generated.resources.handwriting_live_convert
import io.github.valerioisufi.pageboard.handwriting.ui.generated.resources.handwriting_other_readings
import io.github.valerioisufi.pageboard.ui.extension.EditorContext
import io.github.valerioisufi.pageboard.ui.theme.PageboardIcons
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/**
 * The line just written as it was read (see [LiveReading]), in a chip under the line, in the colors
 * of the theme, never in the ink: a tap converts the line, its arrow shows the other readings. It goes
 * when the page moves under it or a selection is shown.
 */
@Composable
internal fun BoxScope.LiveReadingChip(live: LiveReading, context: EditorContext) {
    val offered = live.suggestion ?: return
    // Read in the composition: the chip follows the canvas, and goes when the page moves
    context.pages.frames
    val mmToScreen = context.pages.pageMmToScreen(offered.pageIndex) ?: return
    val anchor = mmToScreen.mapPoint(offered.bounds.left, offered.bounds.bottom)
    val placed = remember(offered) { anchor }
    LaunchedEffect(offered, anchor, context.edits.selection) {
        val moved = kotlin.math.abs(anchor.x - placed.x) > 1f || kotlin.math.abs(anchor.y - placed.y) > 1f
        if (moved || context.edits.selection != null) live.dismiss()
    }
    Box(modifier = Modifier.align(Alignment.TopStart).offset { IntOffset(anchor.x.roundToInt(), anchor.y.roundToInt() + 6) }) {
        LiveChip(offered.reading, onAccept = { live.accept(it) })
    }
}

/** The chip of a [reading]: a tap gives its text to [onAccept], its arrow its other readings. */
@Composable
internal fun LiveChip(reading: InkReading, onAccept: (String) -> Unit) {
    val label = stringResource(Res.string.handwriting_live_convert, reading.text)
    var others by remember(reading) { mutableStateOf(false) }
    Box {
        Surface(
            onClick = { onAccept(reading.text) },
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            shadowElevation = 2.dp,
            modifier = Modifier.semantics { contentDescription = label }
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 12.dp, end = if (reading.alternatives.isEmpty()) 12.dp else 0.dp)) {
                Text(
                    reading.text,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 320.dp).padding(vertical = 6.dp)
                )
                if (reading.alternatives.isNotEmpty()) {
                    IconButton(onClick = { others = true }, modifier = Modifier.size(32.dp)) {
                        Icon(PageboardIcons.ChevronDown, contentDescription = stringResource(Res.string.handwriting_other_readings), modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
        DropdownMenu(expanded = others, onDismissRequest = { others = false }) {
            for (other in reading.alternatives.take(MAX_OTHERS)) {
                DropdownMenuItem(text = { Text(other) }, onClick = {
                    others = false
                    onAccept(other)
                })
            }
        }
    }
}

/** The other readings offered at most. */
private const val MAX_OTHERS = 3
