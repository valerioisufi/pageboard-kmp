package io.github.valerioisufi.pageboard.explorer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.valerioisufi.pageboard.explorer.generated.resources.Res
import io.github.valerioisufi.pageboard.explorer.generated.resources.explorer_save_failed_advice
import io.github.valerioisufi.pageboard.explorer.generated.resources.explorer_save_failed_many
import io.github.valerioisufi.pageboard.explorer.generated.resources.explorer_save_failed_ok
import io.github.valerioisufi.pageboard.explorer.generated.resources.explorer_save_failed_one
import io.github.valerioisufi.pageboard.explorer.generated.resources.explorer_save_failed_reason
import io.github.valerioisufi.pageboard.explorer.generated.resources.explorer_untitled_note
import io.github.valerioisufi.pageboard.store.OpenDocuments
import io.github.valerioisufi.pageboard.store.SaveFailure
import io.github.valerioisufi.pageboard.ui.adaptive.AdaptiveDialog
import io.github.valerioisufi.pageboard.ui.theme.PageboardIcons
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Tells the user that changes of notes of [documents] could not be written, even tried again (see
 * [OpenDocuments.saveFailures] and `docs/plans/reliability-fixes.md`), until they dismiss it. An
 * application shows it in one of its windows: [io.github.valerioisufi.pageboard.explorer.DocumentLibrary]
 * does by default.
 */
@Composable
public fun SaveFailureDialog(documents: OpenDocuments) {
    val failures by documents.saveFailures.collectAsState()
    if (failures.isEmpty()) return
    SaveFailureDialog(failures, onDismiss = documents::dismissSaveFailures)
}

/** The dialog of [failures] (one or more notes), dismissed by [onDismiss]. */
@Composable
internal fun SaveFailureDialog(failures: List<SaveFailure>, onDismiss: () -> Unit) {
    AdaptiveDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(PageboardIcons.TriangleAlert, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
        title = { Text(text = saveFailureTitle(failures), textAlign = TextAlign.Center) },
        text = { SaveFailureText(failures) },
        confirmButton = {
            Button(onClick = onDismiss) { Text(stringResource(Res.string.explorer_save_failed_ok)) }
        },
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
    )
}

/** The title of the dialog: the note that could not be saved, or how many. */
@Composable
internal fun saveFailureTitle(failures: List<SaveFailure>): String {
    val untitled = stringResource(Res.string.explorer_untitled_note)
    return if (failures.size == 1) {
        stringResource(Res.string.explorer_save_failed_one, failures.single().title.ifBlank { untitled })
    } else {
        pluralStringResource(Res.plurals.explorer_save_failed_many, failures.size, failures.size)
    }
}

/** The text of the dialog: the notes (when several), what to do, and the reason the store gave (for one). */
@Composable
internal fun SaveFailureText(failures: List<SaveFailure>) {
    val untitled = stringResource(Res.string.explorer_untitled_note)
    val reason = failures.singleOrNull()?.message?.takeIf { it.isNotBlank() }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (failures.size > 1) {
            Text(
                text = failures.joinToString(", ") { it.title.ifBlank { untitled } },
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
        Text(
            text = stringResource(Res.string.explorer_save_failed_advice),
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
        if (reason != null) {
            Text(
                text = stringResource(Res.string.explorer_save_failed_reason, reason),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
