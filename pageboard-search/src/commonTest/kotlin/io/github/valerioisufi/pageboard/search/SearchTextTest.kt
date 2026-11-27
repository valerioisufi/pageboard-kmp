package io.github.valerioisufi.pageboard.search

import kotlin.test.Test
import kotlin.test.assertEquals

/** The text of the notes as it is searched: without the marks of Markdown. */
class SearchTextTest {

    @Test
    fun aTableKeepsTheWordsOfItsCells() {
        val text = "| Limit | Value |\n|---|:-:|\n| **sin x / x** | 1 |"
        assertEquals("Limit Value\n\nsin x / x 1", cleanMarkdownForSearch(text).lines().joinToString("\n") { it.trim().replace(Regex(" +"), " ") })
    }

    @Test
    fun theMarkersOfTheListsGo() {
        assertEquals("one\n  more\ntwo", cleanMarkdownForSearch("- one\n  more\n- two"))
    }

    @Test
    fun theMarkersOfAQuoteAreNotWords() {
        assertEquals("one two\nthree\nitem", cleanMarkdownForSearch("> one **two**\n> three\n> * item"))
        assertEquals("a > b", cleanMarkdownForSearch("a > b"))
    }

    @Test
    fun theWordsSearchedAreFoundInTheSnippetAsTheSearchFindsThem() {
        val snippet = "…the Fourier transform of a periodic signal, the transformée of Fourier…"
        val ranges = highlightsOf(snippet, "fourier transf")
        assertEquals(listOf("Fourier", "transf", "transf", "Fourier"), ranges.map { snippet.substring(it) })
        // Not inside a word, and nothing for an empty query
        assertEquals(emptyList(), highlightsOf("information", "form"))
        assertEquals(emptyList(), highlightsOf(snippet, "  "))
        // Accents and case ignored, the indexes those of the snippet
        assertEquals(listOf("Élan"), highlightsOf("Un Élan vital", "elan").map { "Un Élan vital".substring(it) })
    }
}
