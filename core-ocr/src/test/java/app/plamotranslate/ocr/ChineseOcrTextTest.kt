package app.plamotranslate.ocr

import org.junit.Assert.assertEquals
import org.junit.Test

class ChineseOcrTextTest {
    @Test
    fun isolatedLookalikesNextToHanAreRestoredBeforeScriptDetection() {
        val pairs = mapOf(
            "オ不是" to "才不是",
            "オ没有" to "才没有",
            "オ不要" to "才不要",
            "ニ个人" to "二个人",
            "第ニ次" to "第二次",
            "努カ" to "努力",
            "エ作" to "工作",
            "ロ气" to "口气",
            "タ阳" to "夕阳",
            "「タ陽，オ沒有。」" to "「夕陽，才沒有。」",
            "大オ子" to "大才子",
        )
        for ((raw, expected) in pairs) {
            val restored = restore(raw)
            assertEquals(raw, expected, restored)
            assertEquals(raw, Script.HAN, ScriptDetector.detect(restored))
        }
    }

    @Test
    fun katakanaRunsAndCharactersWithoutAnAdjacentHanAreKept() {
        for (text in listOf("アニメ", "アニメ版", "酒店ホテル", "コーヒー店", "才不是オニ", "カレー店", "タｰ陽",
            "人カ\u3099", "オ", "Aエ。", "オ。不是", "中 ロ", "ト卦", "ハ方", "メ人",
        )) {
            assertEquals(text, text, restore(text))
        }
        assertEquals("才不是オニ", restore("オ不是オニ"))
    }

    @Test
    fun onlyExplicitChineseAndPaddleMangaAreCorrected() {
        val raw = "オ不是"
        for (language in OcrLanguage.entries.filter { it != OcrLanguage.CHINESE }) {
            assertEquals(raw, ChineseOcrText.restore(raw, language, Source.PADDLE_ZH_JA))
        }
        assertEquals(raw, ChineseOcrText.restore(raw, OcrLanguage.CHINESE, Source.MLKIT_ZH))
    }

    @Test
    fun restoredPaddleReadingMatchesAnAllHanMlKitReadingOfTheSameLine() {
        val mlKit = ChineseOcrText.restore("才沒有", OcrLanguage.CHINESE, Source.MLKIT_ZH)
        assertEquals(mlKit, restore("オ沒有"))
    }

    private fun restore(text: String) = ChineseOcrText.restore(text, OcrLanguage.CHINESE, Source.PADDLE_ZH_JA)
}
