package io.github.valerioisufi.pageboard.model.text

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class WellFormedTest {

    @Test
    fun aHalfAloneIsReplacedAndAPairKept() {
        assertEquals("end �", wellFormed("end \uD835"))
        assertEquals("� start", wellFormed("\uDC22 start"))
        assertEquals("�x", wellFormed("\uD835x"))
        // Two first halves, then the second one of the last: only the first half is alone
        assertEquals("�𝐢", wellFormed("\uD835𝐢"))
        assertEquals("��", wellFormed("\uDC22\uD835"))
    }

    @Test
    fun aWellFormedTextIsTheSameOne() {
        for (text in listOf("", "plain", "pair 𝐢 kept")) assertSame(text, wellFormed(text))
    }
}
