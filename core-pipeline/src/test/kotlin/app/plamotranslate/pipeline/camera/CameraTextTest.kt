package app.plamotranslate.pipeline.camera

import app.plamotranslate.pipeline.layout.TextGrouper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** カメラ翻訳の、文字列だけで決まる判定（docs/設計/カメラ翻訳.md）。枠の位置を使う判定は CameraSessionTest。 */
class CameraTextTest {
    @Test
    fun keyKeepsOnlyLettersAndDigits() {
        assertEquals("1이제품의품질보증기간은", TextSimilarity.key("1. 이 제품의 품질보증기간은,").value)
        assertEquals("coldbrew", TextSimilarity.key("COLD  BREW").value)
    }

    @Test
    fun 連続する同じ文字や混在する文字種を辞書で数えた時と同じ票数になる() {
        val random = Random(123)
        val letters = "11122aab한字ツ, -Ａ"
        fun sample() = TextSimilarity.key(List(random.nextInt(24)) { letters.random(random) }.joinToString(""))
        repeat(1000) {
            val a = sample()
            val b = sample()
            val left = a.value.windowed(2).groupingBy { it }.eachCount()
            val right = b.value.windowed(2).groupingBy { it }.eachCount()
            val common = left.entries.sumOf { (g, n) -> minOf(n, right[g] ?: 0) }
            val expected = when {
                a.value == b.value -> 1.0
                left.isEmpty() || right.isEmpty() -> 0.0
                else -> 2.0 * common / (a.value.length + b.value.length - 2)
            }
            assertEquals(expected, TextSimilarity.dice(a, b), 0.0)
            assertEquals(expected, TextSimilarity.dice(b, a), 0.0)
        }
    }

    @Test
    fun similarAcceptsSmallReadingNoise() {
        val a = TextSimilarity.key("이 제품의 품질보증기간은 구입일로부터 1년이며")
        val b = TextSimilarity.key("이 제품의 품질보증기간은 구입일로부터 1년이머")
        assertTrue(TextSimilarity.similar(a, b))
    }

    @Test
    fun similarRejectsDifferentOrShortWords() {
        // 短い語は1文字違えば別の語
        assertFalse(TextSimilarity.similar(TextSimilarity.key("정지"), TextSimilarity.key("정자")))
        assertFalse(TextSimilarity.similar(TextSimilarity.key("냉방 운전"), TextSimilarity.key("난방 운전 예약 설정")))
        assertTrue(TextSimilarity.similar(TextSimilarity.key("세기"), TextSimilarity.key("세기")))
    }

    @Test
    fun itemStartsNewParagraph() {
        listOf("1. 제품의 임의 분해", "2) 제품 위로", "3 모서리에 부딪쳐", "① 주의", "・注意", "※ 안내", "- item").forEach {
            assertTrue(it, TextGrouper.ITEM_START.containsMatchIn(it))
        }
        // 数字のすぐ後に文字が続くのは項目の番号ではない
        listOf("2인분부터 주문 가능해요", "500ml 80kcal", "이 제품은", "COLD BREW").forEach {
            assertFalse(it, TextGrouper.ITEM_START.containsMatchIn(it))
        }
    }

    @Test
    fun joinUsesSpacesOnlyForKoreanAndLatin() {
        assertEquals("바람 세기", CameraText.join(listOf("바람", " 세기 ")))
        assertEquals("Do not use near fire", CameraText.join(listOf("Do not use", "near fire")))
        assertEquals("製品の上に登らないでください", CameraText.join(listOf("製品の上に登らないで", "ください")))
    }
}
