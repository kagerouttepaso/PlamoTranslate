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
        val raw = "オ不是ー，約翰・史密斯︙"
        for (language in OcrLanguage.entries.filter { it != OcrLanguage.CHINESE }) {
            assertEquals(raw, ChineseOcrText.restore(raw, language, Source.PADDLE_ZH_JA))
        }
        assertEquals(raw, ChineseOcrText.restore(raw, OcrLanguage.CHINESE, Source.MLKIT_ZH))
    }

    @Test
    fun 漢字に隣接する長音符を破折号に戻す() {
        val pairs = mapOf(
            "那麼醫生ー" to "那麼醫生—",
            "明白了ーー" to "明白了——",
            "ｰ漢字" to "—漢字",
            "等等ーｰ，先別走" to "等等——，先別走",
            "我ー你" to "我—你",
        )
        for ((raw, expected) in pairs) {
            val restored = restore(raw)
            assertEquals(raw, expected, restored)
            assertEquals(raw, Script.HAN, ScriptDetector.detect(restored))
        }
    }

    @Test
    fun 仮名に続く長音符や漢字の隣にない長音符は残す() {
        for (text in listOf("コーヒー店", "前ーーコーヒー", "漢あーー漢", "漢ｺｰﾋｰ店",
            "カ\u3099ー店", "ｶﾞｰ店", "ー", "AｰB", "漢 ー",
        )) {
            assertEquals(text, text, restore(text))
        }
    }

    @Test
    fun 漢字どうしの中黒と縦書きの約物を戻す() {
        assertEquals("約翰·史密斯、瑪麗·史密斯", restore("約翰・史密斯、瑪麗･史密斯"))
        assertEquals("「約翰」…—", restore("「約翰」︙︱"))
        assertEquals("A・B 漢･カ 漢・ ・漢", restore("A・B 漢･カ 漢・ ・漢"))
    }

    @Test
    fun restoredPaddleReadingMatchesAnAllHanMlKitReadingOfTheSameLine() {
        val mlKit = ChineseOcrText.restore("才沒有", OcrLanguage.CHINESE, Source.MLKIT_ZH)
        assertEquals(mlKit, restore("オ沒有"))
    }

    private fun restore(text: String) = ChineseOcrText.restore(text, OcrLanguage.CHINESE, Source.PADDLE_ZH_JA)
}
