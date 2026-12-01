package app.plamotranslate.pipeline.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 話し手の交代の根拠になる言語か（[LanguageEvidence]）。例は作者の会話の録音で、誤って区切った判定。 */
class LanguageEvidenceTest {
    private val jaKo = SpeechLanguages(setOf("ja", "ko", "en"))

    private fun of(text: String, lang: String?, languages: SpeechLanguages = jaKo) = LanguageEvidence.of(Recognition(text, lang), languages)

    @Test
    fun 中国語の相手でなければ中国語の判定は日本語と同じ話し手とみなす() {
        assertEquals("ja", LanguageEvidence.group("zh", separateChinese = false))
        assertEquals("ja", LanguageEvidence.group("yue", separateChinese = false))
        assertEquals("zh", LanguageEvidence.group("zh", separateChinese = true))
        assertEquals("zh", LanguageEvidence.group("yue", separateChinese = true))
        assertEquals("ko", LanguageEvidence.group("ko", separateChinese = true))
    }

    @Test
    fun 確かな判定は根拠にする() {
        assertEquals("ko", of("안녕하세요", "ko"))
        assertEquals("en", of("Nice to meet you.", "en"))
        assertEquals("ja", of("この3段階の", "ja"))
        // 漢字の多い日本語を中国語と判定しても、日本語の組の根拠になる
        assertEquals("ja", of("嗯手哒呢", "zh"))
    }

    @Test
    fun 判定した言語と文字の種類が合わなければ根拠にしない() {
        assertNull(of("ま。", "ko"))
        assertNull(of("これ?", "ko"))
        assertNull(of("やぱ.", "en"))
        assertNull(of("我。", "en"))
        assertNull(of("てます。", "zh", SpeechLanguages(setOf("ja", "zh"), separateChinese = true)))
    }

    @Test
    fun 中身が1語だけなら根拠にしない() {
        assertNull(of("Now.", "en"))
        assertNull(of("Okay.", "en"))
        assertNull(of("응.", "ko"))
        assertNull(of("はい", "ja"))
    }

    @Test
    fun 会話の言語でなければ根拠にしない() {
        assertNull(of("Nice to meet you.", "en", SpeechLanguages(setOf("ja", "ko"))))
        assertEquals("en", of("Nice to meet you.", "en", SpeechLanguages.ANY))
    }

    @Test
    fun 雑音は根拠にならない() {
        assertNull(of("", null))
    }

    @Test
    fun ラテン文字の言語の語はラテン文字の語だけを数える() {
        assertEquals("en", of("Ｈｅｌｌｏ ｗｏｒｌｄ", "en", SpeechLanguages.ANY))
        assertNull(of("Hello 안녕", "fr", SpeechLanguages.ANY))
        assertEquals("fr", of("Ça va très bien", "fr", SpeechLanguages.ANY))
    }

    @Test
    fun 絵文字は中身の文字に数えない() {
        assertNull(of("😀응", "ko"))
    }

    @Test
    fun 文の文字種が表示言語と明確に矛盾する場合は書き起こしの言語を採れる() {
        val text = "明日また確認しよう。"
        assertEquals("ja", LanguageEvidence.fromConflictingTranscript(Recognition(text, "ja"), "ko", jaKo))
        val forced = Recognition(text, "ko", source = LanguageSource.SPECIFIED)
        assertEquals("ja", LanguageEvidence.fromConflictingTranscript(forced, "ko", jaKo))
        assertNull(LanguageEvidence.fromConflictingTranscript(forced.copy(lang = "ja"), "ko", jaKo))
        assertNull(LanguageEvidence.fromConflictingTranscript(forced, "ko", jaKo.copy(specified = "ko")))
        assertNull(LanguageEvidence.fromConflictingTranscript(forced, "ko", SpeechLanguages(setOf("ko"))))
        assertNull(LanguageEvidence.fromConflictingTranscript(forced.copy(source = LanguageSource.GUESSED), "ko", jaKo))
    }

    @Test
    fun 短い相づちや借用語や漢字だけの文では表示言語を上書きしない() {
        val languages = SpeechLanguages(setOf("ja", "ko", "zh"), separateChinese = true)
        for (text in listOf("うん。", "はい。", "東京だ。", "コンピューター", "会社変更", "继续讨论", "これは 한국어")) {
            assertNull(text, LanguageEvidence.fromConflictingTranscript(Recognition(text, "ja"), "ko", languages))
        }
        assertNull(LanguageEvidence.fromConflictingTranscript(Recognition("컴퓨터", "ko"), "ja", languages))
        assertEquals("ko", LanguageEvidence.fromConflictingTranscript(Recognition("이어서 이야기해요", "ko"), "ja", languages))
    }

    @Test
    fun 韓国語の文字種訂正では句読点で分かれたハングルも別の語として数える() {
        for (text in listOf("네, 감사합니다", "네。감사합니다", "네　감사합니다")) {
            assertEquals(text, "ko", LanguageEvidence.fromConflictingTranscript(Recognition(text, "ko"), "ja", jaKo))
        }
        val oneWord = Recognition("감사합니다.", "ko")
        assertNull(LanguageEvidence.fromConflictingTranscript(oneWord, "ja", jaKo))
        assertEquals("ko", LanguageEvidence.fromJudgedTranscript(oneWord, jaKo))
    }
}
