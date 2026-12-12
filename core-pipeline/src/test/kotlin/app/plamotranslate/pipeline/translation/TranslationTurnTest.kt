package app.plamotranslate.pipeline.translation

import org.junit.Assert.*
import org.junit.Test

class TranslationTurnTest {
    @Test fun `先頭の組が枠より少なくても後から足された文を先読みしない`() {
        var checks = 0
        val turn = TranslationTurn(4) { ++checks == 1 }
        assertEquals("最初の文", turn.next { "最初の文" })
        assertNull(turn.next<String> { null })
        repeat(2) { assertNull(turn.next<String> { error("待っている利用者の前で次の文を取った") }) }
        assertEquals(1, checks)
        assertTrue(turn.yielded)
    }
}
