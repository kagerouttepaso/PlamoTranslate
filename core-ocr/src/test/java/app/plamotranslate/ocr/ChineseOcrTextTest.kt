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

    @Test
    fun 中国語の読みとCTC候補がそろった仮名を漢字に戻す() {
        assertEquals("才才沒有", restoreWithEvidence("オオ沒有", "才才沒有", 0 to '才', 1 to '才'))
        assertEquals("才…不", restoreWithEvidence("オ…ネ", "才不", 0 to '才', 2 to '不'))
        assertEquals("才…不—", restoreWithEvidence("オ︙ネー", "才不", 0 to '才', 2 to '不'))
        val rareHan = ChineseOcrText.restore(
            "オ", OcrLanguage.CHINESE, Source.PADDLE_ZH_JA, listOf("𠮷"), mapOf(0 to listOf(0x20BB7)),
        )
        assertEquals("𠮷", rareHan)
        assertEquals(Script.HAN, ScriptDetector.detect(rareHan))
    }

    @Test
    fun 重なる候補に部分読みがあっても行全体が合う読みを使う() {
        assertEquals(
            "才才沒有",
            ChineseOcrText.restore(
                "オオ沒有", OcrLanguage.CHINESE, Source.PADDLE_ZH_JA,
                listOf("才沒有", "才才沒有"), mapOf(0 to listOf('才'.code), 1 to listOf('才'.code)),
            ),
        )
    }

    @Test
    fun 中国語行の裏付けがない日本語はそのまま残る() {
        val title = restoreWithEvidence("春を追う.zip", null, 1 to '春', 3 to '追')
        val sound = restoreWithEvidence("ガタッ", null, 0 to '娘', 1 to '夕')
        assertEquals("春を追う.zip", title)
        assertEquals("ガタッ", sound)
        assertEquals(Script.KANA, ScriptDetector.detect(title))
        assertEquals(Script.KANA, ScriptDetector.detect(sound))
    }

    @Test
    fun 文字数や既存の漢字が合わない行と候補が足りない行は置き換えない() {
        assertEquals("オオ沒有", restoreWithEvidence("オオ沒有", "才沒有", 0 to '才', 1 to '才'))
        assertEquals("オ不是", restoreWithEvidence("オ不是", "才不是的", 0 to '才'))
        assertEquals("オ不是", restoreWithEvidence("オ不是", "才也行", 0 to '才'))
        assertEquals("オ…ネ", restoreWithEvidence("オ…ネ", "才不", 0 to '才', 2 to '木'))
        assertEquals("オ不是—", restoreWithEvidence("オ不是ー", "才不是", 0 to '木'))
        assertEquals("才不是—", restoreWithEvidence("オ不是ー", null, 0 to '木'))
    }

    @Test
    fun 自動と日本語とMLKitの行には照合を適用しない() {
        val alternatives = mapOf(0 to listOf('才'.code), 2 to listOf('不'.code))
        for (language in listOf(OcrLanguage.AUTO, OcrLanguage.JAPANESE)) {
            assertEquals("オ…ネ", ChineseOcrText.restore("オ…ネ", language, Source.PADDLE_ZH_JA, listOf("才不"), alternatives))
        }
        assertEquals("オ…ネ", ChineseOcrText.restore("オ…ネ", OcrLanguage.CHINESE, Source.MLKIT_ZH, listOf("才不"), alternatives))
    }

    private fun restoreWithEvidence(text: String, mlKit: String?, vararg alternatives: Pair<Int, Char>): String =
        ChineseOcrText.restore(
            text, OcrLanguage.CHINESE, Source.PADDLE_ZH_JA, listOfNotNull(mlKit),
            alternatives.associate { (offset, han) -> offset to listOf(han.code) },
        )

    private fun restore(text: String) = ChineseOcrText.restore(text, OcrLanguage.CHINESE, Source.PADDLE_ZH_JA)
}
