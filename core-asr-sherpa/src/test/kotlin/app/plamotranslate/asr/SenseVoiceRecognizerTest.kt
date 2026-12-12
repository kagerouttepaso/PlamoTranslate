package app.plamotranslate.asr

import app.plamotranslate.pipeline.speech.SpeechBreak
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SenseVoiceRecognizerTest {
    @Test
    fun 言語タグからコードを取り出す() {
        assertEquals("ja", SenseVoiceRecognizer.parseLang("<|ja|>"))
        assertEquals("ko", SenseVoiceRecognizer.parseLang("<|ko|>"))
        assertEquals("en", SenseVoiceRecognizer.parseLang("en"))
    }

    @Test
    fun 判定なしはnull() {
        assertNull(SenseVoiceRecognizer.parseLang("<|nospeech|>"))
        assertNull(SenseVoiceRecognizer.parseLang(""))
        assertNull(SenseVoiceRecognizer.parseLang(null))
    }

    @Test
    fun 日本語の語の間の空白を取る() {
        assertEquals("うちの中学は弁当制で", SenseVoiceRecognizer.removeCjkSpaces("うち の 中学 は 弁当 制で", "ja"))
        assertEquals("場合は、50円の学校", SenseVoiceRecognizer.removeCjkSpaces("場 合は、50円 の学校", "ja"))
        assertEquals("iPhone 16を買う", SenseVoiceRecognizer.removeCjkSpaces("iPhone 16 を 買う", "ja"))
    }

    @Test
    fun 韓国語と英語の空白は残す() {
        assertEquals("훨씬 편할 거야", SenseVoiceRecognizer.removeCjkSpaces("훨씬 편할 거야", "ko"))
        assertEquals("Thank you", SenseVoiceRecognizer.removeCjkSpaces("Thank you", "en"))
    }

    @Test
    fun 句読点のトークンの時刻から文の切れ目を作る() {
        val breaks = SenseVoiceRecognizer.breaksOf(arrayOf("ど", "、", "こ", "？"), floatArrayOf(7.86f, 8.1f, 9.3f, 14.64f))
        assertEquals(listOf(SpeechBreak(129_600, sentence = false), SpeechBreak(234_240, sentence = true)), breaks)
        // 時刻が無ければ切れ目も無い
        assertEquals(emptyList<SpeechBreak>(), SenseVoiceRecognizer.breaksOf(arrayOf("。"), floatArrayOf()))
    }
}
