package app.plamotranslate.ocr

import org.junit.Assert.assertEquals
import org.junit.Test

class ScriptDetectorTest {
    @Test
    fun 文字種を優先順に判定する() {
        assertEquals(Script.HANGUL, ScriptDetector.detect("오늘 SALE 50%"))
        assertEquals(Script.KANA, ScriptDetector.detect("設定を開く"))
        assertEquals(Script.HAN, ScriptDetector.detect("这个菜太辣了"))
        assertEquals(Script.LATIN, ScriptDetector.detect("Sign in"))
        assertEquals(Script.OTHER, ScriptDetector.detect("12:34"))
    }

    @Test
    fun 長音符や中黒を仮名に数えない() {
        assertEquals(Script.HAN, ScriptDetector.detect("那麼醫生ー"))
        assertEquals(Script.HAN, ScriptDetector.detect("明白了ー"))
        assertEquals(Script.HAN, ScriptDetector.detect("約翰・史密斯"))
        assertEquals(Script.LATIN, ScriptDetector.detect("A・B"))
        assertEquals(Script.OTHER, ScriptDetector.detect("ーｰ・･゛゜〜\u3099\u309Aﾞﾟゝゞヽヾ"))
    }

    @Test
    fun ひらがなとカタカナの文字を仮名に数える() {
        for (text in listOf("ひらがな", "コーヒー", "ｱｲｳ", "ｶﾞ", "𛀀")) {
            assertEquals(text, Script.KANA, ScriptDetector.detect(text))
        }
    }
}
