package app.plamotranslate.overlay

import android.graphics.Rect
import app.plamotranslate.llm.Language
import app.plamotranslate.ocr.Script
import app.plamotranslate.ocr.ScriptDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import app.plamotranslate.pipeline.layout.UnitKind

/**
 * 訳す必要があるかの判定は訳す先で変わる。呼ぶ側（画面翻訳・カメラ翻訳）は自分の訳す先を渡す
 * （2026-11-09、カメラ翻訳が画面翻訳の訳す先「日本語」で判定し、訳す先を日本語以外にすると日本語の看板を訳さなかった）。
 */
class TranslationTargetsTest {
    private fun block(text: String, script: Script) = TextBlock(text, Rect(), script, vertical = false, kind = UnitKind.BUBBLE)

    @Test
    fun japaneseIsSkippedOnlyWhenTargetIsJapanese() {
        val sign = block("押してください", Script.KANA)
        assertEquals("日本語", sign.skipReason(0, Language.JA))
        assertNull(sign.skipReason(0, Language.EN))
        assertNull(sign.skipReason(0, Language.KO))
    }

    @Test
    fun koreanIsSkippedOnlyWhenTargetIsKorean() {
        val label = block("송풍", Script.HANGUL)
        assertNull(label.skipReason(0, Language.JA))
        assertEquals("韓国語", label.skipReason(0, Language.KO))
    }

    @Test
    fun koreanBubbleWithMisreadSymbolsAndMixedLettersIsTranslated() {
        assertNull(block("안녕… 좋아해♡||", Script.HANGUL).skipReason(0, Language.JA))
        assertNull(block("SNS에서 봤어", Script.HANGUL).skipReason(0, Language.JA))
        assertEquals("記号・数字", block("…♡||", Script.OTHER).skipReason(0, Language.JA))
    }

    @Test
    fun restoredHanReadingCanBeTranslatedIntoJapanese() {
        assertEquals("日本語", block("オ不是", ScriptDetector.detect("オ不是")).skipReason(0, Language.JA))
        for (restored in listOf("才不是", "𠮷")) {
            assertNull(restored, block(restored, ScriptDetector.detect(restored)).skipReason(0, Language.JA))
        }
    }

    @Test
    fun 長音符や中黒があっても中国語の吹き出しを訳す() {
        for (text in listOf("那麼醫生ー", "明白了ーー", "約翰・史密斯")) {
            assertNull(text, block(text, ScriptDetector.detect(text)).skipReason(0, Language.JA))
        }
    }
}
