package io.github.valerioisufi.pageboard.search.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.github.valerioisufi.pageboard.canvas.controller.PageboardController
import io.github.valerioisufi.pageboard.canvas.tool.Tool
import io.github.valerioisufi.pageboard.search.SearchAnchor
import io.github.valerioisufi.pageboard.search.SearchChunk
import io.github.valerioisufi.pageboard.search.SearchChunkKind
import io.github.valerioisufi.pageboard.search.SearchIndex
import io.github.valerioisufi.pageboard.search.SearchSource
import io.github.valerioisufi.pageboard.store.DocumentSummary
import io.github.valerioisufi.pageboard.store.InMemoryKeyValueStorage
import io.github.valerioisufi.pageboard.store.KeyValueDocumentStore
import io.github.valerioisufi.pageboard.store.OpenDocuments
import io.github.valerioisufi.pageboard.ui.extension.EditorContext
import io.github.valerioisufi.pageboard.ui.extension.TextBeingWritten
import io.github.valerioisufi.pageboard.ui.extension.TextSuggester
import io.github.valerioisufi.pageboard.ui.screen.EditorScreen
import io.github.valerioisufi.pageboard.ui.theme.PageboardTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The words of the slides of a document, indexed by the search, suggested while writing in its
 * editor (`docs/plans/writing-suggestions.md`): the whole way, from the index to the text box.
 */
@OptIn(ExperimentalTestApi::class)
class WritingSuggestionsTest {

    /** The slides of every document: a text layer that names Dijkstra twice. */
    private class Slides : SearchSource {
        override val id: String = "slides"
        override val changes: Flow<Unit> get() = emptyFlow()
        override suspend fun version(document: DocumentSummary): String = "1"
        override suspend fun chunks(document: DocumentSummary): List<SearchChunk> = listOf(
            SearchChunk(id, SearchChunkKind.PDF, SearchAnchor.Page(document.id, "page"), document.name, "L'algoritmo di Dijkstra. Dijkstra trova il cammino minimo.")
        )
    }

    private fun DesktopComposeUiTest.type(text: String) {
        onNode(hasSetTextAction()).performTextInput(text)
        waitForIdle()
    }

    private fun DesktopComposeUiTest.pause() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    private fun DesktopComposeUiTest.tab() {
        onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Tab) }
        waitForIdle()
    }

    private fun scene(enabled: Boolean, block: DesktopComposeUiTest.(PageboardController) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = KeyValueDocumentStore(InMemoryKeyValueStorage(), scope = scope)
        val search = createContentSearch(store, extraSources = listOf(Slides()), indexPath = SearchIndex.MEMORY_PATH)
        val documents = OpenDocuments(store, dispatcher = Dispatchers.Unconfined)
        val open = runBlocking {
            val id = store.createDocument("Grafi").id
            search.start(scope)
            // The slides indexed
            withTimeout(10_000) { search.index.revision.first { search.index.texts(id, setOf(SearchChunkKind.PDF)).isNotEmpty() } }
            checkNotNull(documents.open(id))
        }
        suggester = checkNotNull(search.editorExtension.textSuggestions)
        val controller = PageboardController(document = open.document, coroutineScope = scope, persistence = store.persistence, sharedSession = open.session)
        controller.updateTextSuggestionsEnabled(enabled)
        runDesktopComposeUiTest(width = 1200, height = 900) {
            setContent {
                PageboardTheme(darkTheme = false, dynamicColor = false) {
                    EditorScreen(context = EditorContext(controller), onClose = {}, modifier = Modifier.fillMaxSize(), extension = search.editorExtension)
                }
            }
            waitForIdle()
            runOnIdle {
                controller.selectTool(Tool.TEXT)
                controller.textEditorManager.startDrawnText(0, Rect(30f, 40f, 150f, 50f))
            }
            waitForIdle()
            try {
                block(controller)
            } finally {
                controller.dispose()
                runBlocking { documents.close(open) }
                scope.cancel()
                search.close()
            }
        }
    }

    /** The suggester of the scene shown. */
    private lateinit var suggester: TextSuggester

    /**
     * Asks once, so that the words of the document are built, and waits until they are: the
     * suggester completes "Dij" (built on another thread, in real time).
     */
    private fun DesktopComposeUiTest.warmUp(controller: PageboardController) {
        type("Dij")
        pause()
        val context = EditorContext(controller)
        waitUntil("the words of the document built", timeoutMillis = 20_000) {
            runBlocking { suggester.suggest(context, TextBeingWritten("Dij", 3, 0, null)) } != null
        }
        type(" ")
    }

    @Test
    fun aWordOfTheSlidesIsSuggestedAndTakenByTab() = scene(enabled = true) { controller ->
        warmUp(controller)
        type("il cammino di Dij")
        pause()
        tab()
        runOnIdle { assertEquals("Dij il cammino di Dijkstra", controller.textEditorManager.value.text) }
    }

    @Test
    fun aWordAtTheEndOfALineInTheMiddleIsSuggestedAndTakenThere() = scene(enabled = true) { controller ->
        warmUp(controller)
        type("il cammino di Dij\nla riga dopo")
        // The caret at the end of the first line
        runOnIdle {
            val editor = controller.textEditorManager
            editor.updateValue(editor.value.copy(selection = androidx.compose.ui.text.TextRange(editor.value.text.indexOf('\n'))))
        }
        waitForIdle()
        pause()
        tab()
        runOnIdle { assertEquals("Dij il cammino di Dijkstra\nla riga dopo", controller.textEditorManager.value.text) }
    }

    @Test
    fun turnedOffNothingIsSuggested() = scene(enabled = false) { controller ->
        warmUp(controller)
        type("il cammino di Dij")
        pause()
        tab()
        runOnIdle { assertEquals(false, controller.textEditorManager.value.text.endsWith("Dijkstra")) }
    }
}
