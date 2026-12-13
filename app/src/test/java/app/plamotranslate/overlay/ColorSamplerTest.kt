package app.plamotranslate.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorSamplerTest {
    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    private val white = rgb(255, 255, 255)
    private val black = rgb(0, 0, 0)

    @Test
    fun 各色の度数で求めた文字色が偶数個を含めて従来の中央値と一致する() {
        val random = kotlin.random.Random(27)
        for (n in 0..48) {
            val colors = List(n) { rgb(random.nextInt(100), random.nextInt(100), random.nextInt(100)) }
            val pixels = IntArray(16 * 16) { white }
            colors.forEachIndexed { i, c -> pixels[(i / 8 + 4) * 16 + i % 8 + 4] = c }
            fun median(shift: Int) = colors.map { it shr shift and 255 }.sorted()[n / 2]
            val expected = if (n < 8) black else ColorSampler.readable(rgb(median(16), median(8), median(0)), white)
            assertEquals(BoxColors(white, expected), ColorSampler.colors(pixels, 16, 16, 4, 4, 12, 12))
        }
    }

    @Test
    fun 白地の灰色の文字は黒にする() {
        assertEquals(black, ColorSampler.readable(rgb(110, 110, 110), white))
    }

    @Test
    fun 黒地の灰色の文字は白にする() {
        assertEquals(white, ColorSampler.readable(rgb(150, 150, 150), rgb(20, 20, 24)))
    }

    @Test
    fun 色の付いた文字は色味を残してコントラスト7まで濃くする() {
        val red = rgb(230, 60, 60)
        val c = ColorSampler.readable(red, white)
        assertTrue(ColorSampler.contrast(c, white) >= 7.0)
        // 赤みが残っている
        assertTrue(((c shr 16) and 0xFF) > (c and 0xFF))
    }

    @Test
    fun 十分に読める色はそのまま() {
        val navy = rgb(20, 30, 120)
        assertEquals(navy, ColorSampler.readable(navy, white))
    }
}
