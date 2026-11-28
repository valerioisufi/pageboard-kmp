package io.github.valerioisufi.pageboard.ui.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import io.github.valerioisufi.pageboard.canvas.controller.PageboardController
import io.github.valerioisufi.pageboard.ui.adaptive.currentAdaptiveInfo
import io.github.valerioisufi.pageboard.ui.components.DesignIconButton
import io.github.valerioisufi.pageboard.ui.generated.resources.Res
import io.github.valerioisufi.pageboard.ui.generated.resources.common_action_close
import io.github.valerioisufi.pageboard.ui.generated.resources.find_count
import io.github.valerioisufi.pageboard.ui.generated.resources.find_next
import io.github.valerioisufi.pageboard.ui.generated.resources.find_none
import io.github.valerioisufi.pageboard.ui.generated.resources.find_placeholder
import io.github.valerioisufi.pageboard.ui.generated.resources.find_not_replaceable_count
import io.github.valerioisufi.pageboard.ui.generated.resources.find_previous
import io.github.valerioisufi.pageboard.ui.generated.resources.find_replace
import io.github.valerioisufi.pageboard.ui.generated.resources.find_replace_all
import io.github.valerioisufi.pageboard.ui.generated.resources.find_replace_placeholder
import io.github.valerioisufi.pageboard.ui.generated.resources.find_replaced_count
import io.github.valerioisufi.pageboard.ui.generated.resources.find_show_list
import io.github.valerioisufi.pageboard.ui.generated.resources.find_show_replace
import io.github.valerioisufi.pageboard.ui.theme.PageboardIcons
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * The bar of the search in the document (see `DocumentFind`): the text looked for, how many places
 * were found and which one is shown, the previous and the next (Shift+Enter and Enter), Close
 * (Escape). It takes the focus when it opens, with its text selected.
 *
 * Under it, when shown (its button), the list of the places with their context
 * ([FindResultsList]); when shown (its button, or ⌥⌘F), the field of the replacement with Replace (Enter) and
 * Replace all; never in a document that may only be read (see `docs/plans/find-replace.md`).
 */
@Composable
internal fun FindBar(controller: PageboardController, modifier: Modifier = Modifier) {
    val find = controller.find
    if (!find.isOpen) return
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    val replaceFocus = remember { FocusRequester() }
    var field by remember { mutableStateOf(TextFieldValue(find.query, TextRange(0, find.query.length))) }
    var replacement by remember { mutableStateOf(TextFieldValue("")) }
    // How many places the last Replace all changed, shown until the search changes
    var replaced by remember { mutableStateOf<Int?>(null) }
    // The list of the places, under the bars
    var listShown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { focus.requestFocus() }
    LaunchedEffect(find.isReplaceShown) { if (find.isReplaceShown) replaceFocus.requestFocus() }
    fun closeOnEscape(event: androidx.compose.ui.input.key.KeyEvent): Boolean {
        if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
            find.close()
            return true
        }
        return false
    }
    // In a compact window the bars take its width, the fields what the buttons leave
    val compact = currentAdaptiveInfo().window.isCompact
    val barModifier = if (compact) Modifier.fillMaxWidth() else Modifier
    Column(
        modifier = modifier.padding(top = 8.dp, end = 12.dp, start = if (compact) 12.dp else 0.dp),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        ActionBar(modifier = barModifier, scrolls = false) {
            Icon(PageboardIcons.Search, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp, end = 4.dp).size(18.dp))
            FieldBox(field.text.isEmpty(), stringResource(Res.string.find_placeholder), compact) {
                BasicTextField(
                    value = field,
                    onValueChange = {
                        val changed = it.text != field.text
                        field = it
                        if (changed) {
                            replaced = null
                            find.search(it.text)
                        }
                    },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { find.next() }),
                    modifier = Modifier
                        .focusRequester(focus)
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when (event.key) {
                                Key.Enter, Key.NumPadEnter -> {
                                    if (event.isShiftPressed) find.previous() else find.next()
                                    true
                                }
                                else -> closeOnEscape(event)
                            }
                        }
                )
            }
            val count = find.matches.size
            val label = when {
                field.text.isBlank() -> ""
                count == 0 && !find.isSearching -> stringResource(Res.string.find_none)
                count == 0 -> ""
                else -> stringResource(Res.string.find_count, find.current + 1, count)
            }
            Text(label, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1, modifier = Modifier.widthIn(min = if (compact) 0.dp else 56.dp).padding(horizontal = 4.dp))
            DesignIconButton(PageboardIcons.ChevronUp, stringResource(Res.string.find_previous), { find.previous() }, enabled = count > 0, tint = colors.onSurface)
            DesignIconButton(PageboardIcons.ChevronDown, stringResource(Res.string.find_next), { find.next() }, enabled = count > 0, tint = colors.onSurface)
            DesignIconButton(
                PageboardIcons.List, stringResource(Res.string.find_show_list), { listShown = !listShown },
                enabled = count > 0 || listShown, tint = if (listShown) colors.primary else colors.onSurface
            )
            if (find.canReplace) {
                DesignIconButton(
                    PageboardIcons.Replace, stringResource(Res.string.find_show_replace), { find.showReplace(!find.isReplaceShown) },
                    tint = if (find.isReplaceShown) colors.primary else colors.onSurface
                )
            }
            DesignIconButton(PageboardIcons.Close, stringResource(Res.string.common_action_close), { find.close() }, tint = colors.onSurface)
        }
        if (find.isReplaceShown && find.canReplace) {
            val replaceable = find.matches.count { it.isReplaceable }
            val notReplaceable = find.matches.size - replaceable
            ActionBar(modifier = barModifier, scrolls = false) {
                Icon(PageboardIcons.Replace, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp, end = 4.dp).size(18.dp))
                FieldBox(replacement.text.isEmpty(), stringResource(Res.string.find_replace_placeholder), compact) {
                    BasicTextField(
                        value = replacement,
                        onValueChange = { replacement = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                        cursorBrush = SolidColor(colors.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { find.replace(replacement.text) }),
                        modifier = Modifier
                            .focusRequester(replaceFocus)
                            .onPreviewKeyEvent { event ->
                                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                when (event.key) {
                                    Key.Enter, Key.NumPadEnter -> {
                                        find.replace(replacement.text)
                                        true
                                    }
                                    else -> closeOnEscape(event)
                                }
                            }
                    )
                }
                val status = when {
                    replaced != null -> pluralStringResource(Res.plurals.find_replaced_count, replaced!!, replaced!!)
                    notReplaceable > 0 -> pluralStringResource(Res.plurals.find_not_replaceable_count, notReplaceable, notReplaceable)
                    else -> ""
                }
                // A compact window has no room for it
                if (status.isNotEmpty() && !compact) {
                    Text(status, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1, modifier = Modifier.padding(horizontal = 4.dp))
                }
                TextButton(onClick = { find.replace(replacement.text) }, enabled = find.matches.getOrNull(find.current)?.isReplaceable == true) {
                    Text(stringResource(Res.string.find_replace), maxLines = 1)
                }
                TextButton(onClick = { replaced = find.replaceAll(replacement.text) }, enabled = replaceable > 0) {
                    Text(stringResource(Res.string.find_replace_all), maxLines = 1)
                }
            }
        }
        if (listShown && find.matches.isNotEmpty()) {
            FindResultsList(
                find = find,
                showsReplaceable = find.isReplaceShown && find.canReplace,
                modifier = if (compact) Modifier.fillMaxWidth() else Modifier.width(360.dp)
            )
        }
    }
}

/** A field of the bar: its [placeholder] while it is [empty]; the room the buttons leave when [fills]. */
@Composable
private fun RowScope.FieldBox(empty: Boolean, placeholder: String, fills: Boolean, field: @Composable () -> Unit) {
    val width = if (fills) Modifier.weight(1f) else Modifier.widthIn(min = 140.dp, max = 220.dp)
    Box(modifier = width.padding(horizontal = 4.dp), contentAlignment = Alignment.CenterStart) {
        if (empty) {
            Text(placeholder, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        field()
    }
}
