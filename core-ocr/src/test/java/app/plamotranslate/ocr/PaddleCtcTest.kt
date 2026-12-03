package app.plamotranslate.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.FloatBuffer

class PaddleCtcTest {
    private val vocab = listOf("<blank>", "オ", "才", "毛", "𠮷", "…", "あ", "い", "う", "え", "お", "か")

    @Test
    fun 全ラベルの上位10位から仮名を出力した位置の漢字だけを残す() {
        val rows = intArrayOf(4, 1, 1, 0, 1, 5)
        val scores = rows.flatMapIndexed { step, best ->
            vocab.indices.map { token ->
                when {
                    token == best -> 1f
                    token == 2 -> 0.2f
                    token == 3 -> 0.1f
                    token == 4 && step != 0 -> 0f
                    else -> 0.5f
                }
            }
        }.toFloatArray()
        val decoded = PaddleCtc.decode(FloatBuffer.wrap(scores), rows.size, vocab.size, vocab, true)
        assertEquals("𠮷オオ…", decoded.text)
        assertEquals(1f, decoded.confidence, 0f)
        assertEquals(mapOf(2 to listOf('才'.code), 3 to listOf('才'.code)), decoded.hanAlternatives)

        val plain = PaddleCtc.decode(FloatBuffer.wrap(scores), rows.size, vocab.size, vocab, false)
        assertEquals(decoded.text, plain.text)
        assertEquals(decoded.confidence, plain.confidence, 0f)
        assertNull(plain.hanAlternatives)
    }
}
