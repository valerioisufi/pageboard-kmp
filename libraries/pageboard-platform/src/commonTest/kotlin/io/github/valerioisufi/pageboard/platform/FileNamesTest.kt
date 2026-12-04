package io.github.valerioisufi.pageboard.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The names of files are valid on every system (see [FileNames.sanitize]). */
class FileNamesTest {
    @Test
    fun theCharactersASystemForbidsAreReplaced() {
        assertEquals("Physics_ waves_ _1_2_", FileNames.sanitize("Physics: waves? <1/2>"))
        assertEquals("a_b_c_d_e", FileNames.sanitize("a\\b*c\"d|e"))
        assertEquals("tab_new_line", FileNames.sanitize("tab\tnew\nline"))
    }

    @Test
    fun theDotsAndSpacesAtTheEndAreLeftOut() {
        assertEquals("Notes", FileNames.sanitize("  Notes... "))
        assertEquals("v1.2", FileNames.sanitize("v1.2."))
    }

    @Test
    fun theNamesWindowsReservesAreChanged() {
        assertEquals("CON_", FileNames.sanitize("CON"))
        assertEquals("nul_", FileNames.sanitize("nul"))
        assertEquals("com1_.txt", FileNames.sanitize("com1.txt"))
        assertEquals("LPT9_", FileNames.sanitize("LPT9"))
        // Only the whole stem: a word beginning with one is a name like any other
        assertEquals("Console", FileNames.sanitize("Console"))
        assertEquals("CON notes", FileNames.sanitize("CON notes"))
    }

    @Test
    fun aNameWithNothingLeftIsTheFallback() {
        assertEquals("Untitled", FileNames.sanitize(""))
        assertEquals("Document", FileNames.sanitize(" . ", fallback = "Document"))
    }

    @Test
    fun aLongNameIsCut() {
        val cut = FileNames.sanitize("a".repeat(300))
        assertEquals(FileNames.MAX_LENGTH, cut.length)
        assertTrue(FileNames.sanitize("b".repeat(199) + " .x").length <= FileNames.MAX_LENGTH)
    }
}
