package io.github.valerioisufi.pageboard.handwriting.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.valerioisufi.pageboard.handwriting.ui.generated.resources.Res
import io.github.valerioisufi.pageboard.handwriting.ui.generated.resources.handwriting_action_cancel
import io.github.valerioisufi.pageboard.handwriting.ui.generated.resources.handwriting_action_convert
import io.github.valerioisufi.pageboard.handwriting.ui.generated.resources.handwriting_block
import io.github.valerioisufi.pageboard.handwriting.ui.generated.resources.handwriting_block_formula
import io.github.valerioisufi.pageboard.handwriting.ui.generated.resources.handwriting_block_ink
import io.github.valerioisufi.pageboard.handwriting.ui.generated.resources.handwriting_block_text
import io.github.valerioisufi.pageboard.handwriting.ui.generated.resources.handwriting_convert_page
import io.github.valerioisufi.pageboard.handwriting.ui.generated.resources.handwriting_formula_latex
import io.github.valerioisufi.pageboard.handwriting.ui.generated.resources.handwriting_nothing_on_page
import io.github.valerioisufi.pageboard.handwriting.ui.generated.resources.handwriting_reading_page
import io.github.valerioisufi.pageboard.ui.adaptive.AdaptiveDialog
import io.github.valerioisufi.pageboard.ui.extension.EditorContext
import org.jetbrains.compose.resources.stringResource

/** A block of the preview as the user edits it: what it becomes and its text (or the LaTeX of its formula). */
internal class EditedBlock(val block: ConvertedBlock) {
    var kind by mutableStateOf(block.kind)
    var text by mutableStateOf(block.reading?.text.orEmpty())
    var latex by mutableStateOf(block.formula?.text.orEmpty())

    /** What it becomes, with its text. */
    fun converted(): Pair<ConvertedBlock, String> = ConvertedBlock(block.strokes, block.reading, kind, block.formula) to
        when (kind) {
            ConvertedBlock.Kind.TEXT -> text
            ConvertedBlock.Kind.FORMULA -> latex
            ConvertedBlock.Kind.INK -> ""
        }
}

/** The conversion of a page asked, while its preview is shown. */
internal class PageConversionState {
    var pending by mutableStateOf<Pending?>(null)

    class Pending(val documentId: String, val pageIndex: Int)
}

/**
 * The preview of the conversion of a page (see `docs/plans/page-to-text.md`): its blocks read in
 * their order as they come, each with its reading to edit and what it becomes (text, formula, ink);
 * Convert replaces them with one text box, in one change.
 */
@Composable
internal fun PageConversionSheet(state: PageConversionState, pages: PageConversion, context: EditorContext) {
    val pending = state.pending?.takeIf { it.documentId == context.documentId } ?: return
    val page = remember(pending) { context.document.document.pages.getOrNull(pending.pageIndex) }
    val blocks = remember(pending) { mutableStateListOf<EditedBlock>() }
    var read by remember(pending) { mutableStateOf(false) }
    LaunchedEffect(pending) {
        blocks.clear()
        pages.read(context.document.document, pending.pageIndex) { blocks += EditedBlock(it) }
        read = true
    }
    val dismiss = { state.pending = null }
    PageConversionDialog(
        read = read,
        blocks = blocks,
        canConvert = page != null && read && blocks.any { it.kind != ConvertedBlock.Kind.INK },
        onConvert = {
            if (page != null) {
                val converted = blocks.map { it.converted() }
                pages.replace(context.document, page.id, converted.map { it.first }, converted.map { it.second })
            }
            dismiss()
        },
        onDismiss = dismiss
    )
}

/** The preview: a wheel while the page is read, the blocks read so far, Convert and Cancel. */
@Composable
internal fun PageConversionDialog(
    read: Boolean,
    blocks: List<EditedBlock>,
    canConvert: Boolean,
    onConvert: () -> Unit,
    onDismiss: () -> Unit
) {
    AdaptiveDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.handwriting_convert_page)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!read) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(stringResource(Res.string.handwriting_reading_page), style = MaterialTheme.typography.bodyMedium)
                    }
                } else if (blocks.none { it.block.reading != null || it.block.formula != null }) {
                    Text(stringResource(Res.string.handwriting_nothing_on_page), style = MaterialTheme.typography.bodyMedium)
                }
                LazyColumn(modifier = Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    itemsIndexed(blocks) { index, block -> BlockEditor(index, block) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConvert, enabled = canConvert) { Text(stringResource(Res.string.handwriting_action_convert)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(Res.string.handwriting_action_cancel)) }
        }
    )
}

@Composable
private fun BlockEditor(index: Int, block: EditedBlock) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(Res.string.handwriting_block, index + 1), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((kind, label) in listOf(
                ConvertedBlock.Kind.TEXT to Res.string.handwriting_block_text,
                ConvertedBlock.Kind.FORMULA to Res.string.handwriting_block_formula,
                ConvertedBlock.Kind.INK to Res.string.handwriting_block_ink
            )) {
                FilterChip(selected = block.kind == kind, onClick = { block.kind = kind }, label = { Text(stringResource(label)) })
            }
        }
        when (block.kind) {
            ConvertedBlock.Kind.TEXT -> OutlinedTextField(
                value = block.text,
                onValueChange = { block.text = it },
                modifier = Modifier.fillMaxWidth()
            )
            ConvertedBlock.Kind.FORMULA -> OutlinedTextField(
                value = block.latex,
                onValueChange = { block.latex = it },
                label = { Text(stringResource(Res.string.handwriting_formula_latex)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            ConvertedBlock.Kind.INK -> Unit
        }
    }
}
