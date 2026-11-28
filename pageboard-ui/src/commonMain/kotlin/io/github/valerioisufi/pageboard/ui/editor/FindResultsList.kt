package io.github.valerioisufi.pageboard.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.github.valerioisufi.pageboard.canvas.controller.DocumentFind
import io.github.valerioisufi.pageboard.ui.generated.resources.Res
import io.github.valerioisufi.pageboard.ui.generated.resources.find_kind_formula
import io.github.valerioisufi.pageboard.ui.generated.resources.find_kind_handwriting
import io.github.valerioisufi.pageboard.ui.generated.resources.find_kind_other
import io.github.valerioisufi.pageboard.ui.generated.resources.find_kind_pdf
import io.github.valerioisufi.pageboard.ui.generated.resources.find_kind_text
import io.github.valerioisufi.pageboard.ui.generated.resources.find_maybe
import io.github.valerioisufi.pageboard.ui.generated.resources.find_not_replaceable
import io.github.valerioisufi.pageboard.ui.generated.resources.find_page
import io.github.valerioisufi.pageboard.ui.theme.PageboardElevation
import io.github.valerioisufi.pageboard.ui.theme.elevation
import org.jetbrains.compose.resources.stringResource

/**
 * The places found by the bar of the search (see `docs/plans/find-replace.md`), under it: each row
 * its page, its kind and the words around it, the words found in bold; a tap shows the place, the
 * current one selected and kept in view. At most [MAX_ROWS] rows, the bar counting them all.
 *
 * @param showsReplaceable whether the rows say which places cannot be replaced (while the field of
 *   the replacement is shown).
 */
@Composable
internal fun FindResultsList(find: DocumentFind, showsReplaceable: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(20.dp)
    val matches = find.matches.take(MAX_ROWS)
    val state = rememberLazyListState()
    LaunchedEffect(find.current) {
        if (find.current in matches.indices) state.animateScrollToItem(find.current)
    }
    LazyColumn(
        state = state,
        modifier = modifier
            .heightIn(max = 320.dp)
            .elevation(PageboardElevation.Level2, shape)
            .clip(shape)
            .background(colors.surfaceContainerHigh)
            .padding(vertical = 6.dp)
    ) {
        itemsIndexed(matches) { index, match ->
            val current = index == find.current
            val labels = buildList {
                add(stringResource(Res.string.find_page, match.pageIndex + 1))
                add(kindLabel(match.source))
                if (match.isCandidate) add(stringResource(Res.string.find_maybe))
                if (showsReplaceable && !match.isReplaceable) add(stringResource(Res.string.find_not_replaceable))
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { selected = current }
                    .clickable { find.show(index) }
                    .background(if (current) colors.secondaryContainer else colors.surfaceContainerHigh)
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Text(labels.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, maxLines = 1)
                Text(
                    buildAnnotatedString {
                        append(match.context.before)
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(match.context.text) }
                        append(match.context.after)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun kindLabel(source: DocumentFind.Source): String = stringResource(
    when (source) {
        DocumentFind.Source.TEXT -> Res.string.find_kind_text
        DocumentFind.Source.FORMULA -> Res.string.find_kind_formula
        DocumentFind.Source.PDF -> Res.string.find_kind_pdf
        DocumentFind.Source.HANDWRITING -> Res.string.find_kind_handwriting
        DocumentFind.Source.OTHER -> Res.string.find_kind_other
    }
)

/** The rows of the list at most. */
private const val MAX_ROWS = 1_000
