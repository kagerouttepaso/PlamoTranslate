package app.plamotranslate.pipeline.speech

import app.plamotranslate.pipeline.speech.SpeakerTrack.Verdict
import app.plamotranslate.pipeline.speech.SpeechEngine.Companion.SAMPLE_RATE
import org.junit.Assert.assertEquals
import org.junit.Test

/** 話し手の時系列（[SpeakerTrack]）の約束。位置は秒で書き、サンプル数に直して渡す。 */
class SpeakerTrackTest {
    private fun s(seconds: Double) = (seconds * SAMPLE_RATE).toLong()

    /** 話し始め（0秒）のカード。同じ言語の根拠が2秒の音声にわたれば、その話し手が話したとみなす。 */
    private fun track() = SpeakerTrack(start = 0, minTurn = s(2.0), deferShortOpening = true)

    /** [at] 秒で終わる1.5秒の区間。 */
    private fun SpeakerTrack.window(at: Double, lang: String?) = window(s(at - 1.5), s(at), lang)

    private fun SpeakerTrack.phrase(from: Double, to: Double, lang: String?) = phrase(s(from), s(to), lang)

    /** 日本語と確かになったカード（0.5〜2.5秒の日本語の根拠。最後の区間の頭は1秒）。 */
    private fun sureJa() = track().apply {
        window(2.0, "ja")
        window(2.5, "ja")
        assertEquals(true, sure)
    }

    @Test
    fun 最初の区間で仮の言語を決め同じ言語の根拠が決めた長さに届けば確かにする() {
        val t = track()
        assertEquals(Verdict.Assign("ja"), t.window(2.0, "ja"))
        assertEquals(false, t.sure)
        t.window(2.5, "ja")
        assertEquals("ja", t.lang)
        assertEquals(true, t.sure)
    }

    @Test
    fun 違う言語の根拠は区間の数ではなく音声の長さで数える() {
        val t = sureJa()
        assertEquals(Verdict.Keep, t.window(4.0, "en"))
        assertEquals(Verdict.Seek("en", s(1.0), s(4.0)), t.window(4.5, "en"))

        // 区間の間隔が空く端末でも、2つの区間が2秒にわたれば同じ
        val slow = sureJa()
        assertEquals(Verdict.Keep, slow.window(4.0, "en"))
        assertEquals(Verdict.Seek("en", s(1.0), s(4.0)), slow.window(6.0, "en"))
    }

    @Test
    fun 決められなかった区間は根拠を伸ばしも切りもしない() {
        val t = sureJa()
        t.window(4.0, "en")
        t.window(4.3, null)
        assertEquals(Verdict.Seek("en", s(1.0), s(4.0)), t.window(4.5, "en"))
    }

    @Test
    fun 同じ言語の区間が挟まれば違う言語の根拠は数え直す() {
        val t = sureJa()
        t.window(4.0, "en")
        t.window(4.3, "ja")
        assertEquals(Verdict.Keep, t.window(5.5, "en"))
        assertEquals(Verdict.Seek("en", s(2.8), s(5.5)), t.window(6.0, "en"))
    }

    @Test
    fun 交代に気づくのが遅れても境界はカードの話し手と同じだった最後の区間から探させる() {
        val t = sureJa()
        t.window(8.0, "en")
        // 気づくのは10秒の区間だが、探すのは日本語と決まった最後の区間（1〜2.5秒）の頭から、英語の最初の区間の終わり（8秒）まで
        assertEquals(Verdict.Seek("en", s(1.0), s(8.0)), t.window(10.0, "en"))
        // 探している間は、同じ交代で探させ直さない
        assertEquals(Verdict.Keep, t.window(10.5, "en"))
    }

    @Test
    fun 境界が見つからなければその根拠を使い終え次の区間から数え直す() {
        val t = sureJa()
        t.window(4.0, "en")
        t.window(4.5, "en")
        t.seamMissed()
        assertEquals(Verdict.Keep, t.window(5.0, "en"))
        assertEquals(Verdict.Seek("en", s(1.0), s(5.0)), t.window(6.0, "en"))
    }

    @Test
    fun 境界が見つからなかった根拠は文の全体の判定を止めない() {
        val t = sureJa().apply { window(4.0, "en"); window(4.5, "en"); seamMissed() }
        assertEquals(Verdict.Cut("en", s(3.0)), t.phrase(3.0, 5.0, "en"))
    }

    @Test
    fun 重なった区間は覆った音声を1回だけ数える() {
        val t = sureJa()
        t.window(4.0, "en")
        // 2.7〜4.2秒の区間は、2.5〜4.0秒の区間と重なるので、覆った音声は1.7秒
        assertEquals(Verdict.Keep, t.window(4.2, "en"))
    }

    @Test
    fun 仮の言語と違う根拠が決めた長さに届けば仮の言語が誤りだったとして替える() {
        val t = track().apply { window(2.0, "ko") }
        assertEquals(Verdict.Keep, t.window(3.0, "ja"))
        assertEquals(Verdict.Assign("ja"), t.window(3.5, "ja"))
        assertEquals(true, t.sure)
    }

    @Test
    fun 文の中で区間が話し手を決めていれば文の全体の多数決で上書きしない() {
        // 日本語のカードで英語が2秒以上続いた文：文の全体が日本語でも、英語の交代は境界探しに任せる
        val switched = sureJa().apply { window(4.0, "en"); window(4.5, "en") }
        assertEquals(Verdict.Keep, switched.phrase(0.0, 5.0, "ja"))
        // 日本語が2秒以上続いた文を、文の全体が英語としても区切らない
        assertEquals(Verdict.Keep, sureJa().phrase(0.0, 3.0, "en"))
        assertEquals("ja", switched.lang)
    }

    @Test
    fun 区間の根拠が無い文は文の全体で決め確かな話し手と違えば文の頭で区切らせる() {
        assertEquals(Verdict.Cut("en", s(4.0)), sureJa().phrase(4.0, 5.5, "en"))
        assertEquals(Verdict.Keep, sureJa().phrase(4.0, 5.5, null))

        // 仮のカードは、文の話し手をカードの話し手にして確かにする
        val provisional = track().apply { window(2.0, "ko") }
        assertEquals(Verdict.Assign("ja"), provisional.phrase(0.0, 2.0, "ja"))
        assertEquals(true, provisional.sure)

        // カードの頭から始まる文は、区切る前が無いので言語を替える
        val head = track().apply { assign("ja", sure = true) }
        assertEquals(Verdict.Assign("en"), head.phrase(0.0, 2.0, "en"))
    }

    @Test
    fun 冒頭の短文では確定せず後続の区間から話し手を決める() {
        val t = track().apply { assign("ko", sure = false) }
        assertEquals(Verdict.Keep, t.phrase(0.0, 1.9, "ko"))
        assertEquals(false, t.sure)
        t.window(3.5, "ja")
        assertEquals(Verdict.Assign("ja"), t.window(4.0, "ja"))
        t.window(6.0, "ko")
        assertEquals(Verdict.Seek("ko", s(2.5), s(6.0)), t.window(6.5, "ko"))
    }

    @Test
    fun 冒頭短文で確定の表示言語を決めるには検査を通った自動判定と全文一致が必要() {
        val t = track().apply { assign("ja", sure = false) }
        val opening = CardTranscript.Phrase(0, s(1.5))
        val languages = SpeechLanguages(setOf("ja", "en"))
        fun label(recognition: Recognition, text: String = recognition.text): String? {
            opening.recognition = recognition
            return t.finalLabel(s(1.5), CardTranscript.Result(listOf(recognition.copy(text = text))), opening, languages)?.lang
        }
        val english = Recognition("Good morning", "en", source = LanguageSource.JUDGED)
        assertEquals("en", label(english))
        assertEquals("ja", label(english, "Good morning everyone"))
        assertEquals("ja", label(english.copy(source = LanguageSource.SPECIFIED)))
        assertEquals("ja", label(english.copy(text = "おはよう")))
        assertEquals("ja", label(english.copy(text = "Hello")))
        assertEquals("ja", label(english.copy(text = "안녕하세요", lang = "ko")))
        t.assign("ja", sure = true)
        assertEquals("ja", label(english))
    }

    @Test
    fun 冒頭短文の確定を文字種訂正より優先する() {
        val t = track().apply { assign("ja", sure = false) }
        val korean = Recognition("이어서 이야기해요", "ko")
        val opening = CardTranscript.Phrase(0, s(1.5)).apply { recognition = korean }
        val result = CardTranscript.Result(listOf(korean))
        val languages = SpeechLanguages(setOf("ja", "ko"))
        assertEquals(SpeakerTrack.Label("ko", LanguageSource.JUDGED), t.label(result, languages))
        assertEquals(SpeakerTrack.Label("ko"), t.finalLabel(s(1.5), result, opening, languages))
    }

    @Test
    fun 閉じた後は区切らせず確かな話し手を決め直さない() {
        val sure = sureJa().apply { close() }
        assertEquals(Verdict.Keep, sure.phrase(4.0, 5.5, "en"))
        assertEquals("ja", sure.lang)

        // まだ確かでなければ、届いた文で決める（言語の無いカードの残り）
        val unknown = track().apply { close() }
        assertEquals(Verdict.Assign("en"), unknown.phrase(0.0, 2.0, "en"))
    }

    @Test
    fun 書き起こしの言語が十分な長さなら表示の言語は書き起こしの言語にする() {
        val t = sureJa()
        t.transcribed(s(0.0), s(3.0), "ko")
        assertEquals("ko", t.label(Long.MAX_VALUE))
        // 区切る位置と書き起こす言語の指定に使う話し手は、区間の根拠のまま
        assertEquals("ja", t.lang)
    }

    @Test
    fun 短いか半分に届かない書き起こしの言語では区間で決めた話し手のまま() {
        val short = sureJa().apply { transcribed(s(0.0), s(1.5), "ko") }
        assertEquals("ja", short.label(Long.MAX_VALUE))
        // 2つの言語が同じ長さなら決めない（区間で決めた話し手が無ければ null）
        val even = track().apply {
            transcribed(s(0.0), s(2.5), "ko")
            transcribed(s(2.5), s(5.0), "ja")
        }
        assertEquals(null, even.label(Long.MAX_VALUE))
    }

    @Test
    fun 表示言語の訂正には書き起こし済みのすべての文が同じ言語を支持する必要がある() {
        val track = track().apply { assign("ko", sure = true) }
        val japanese = Recognition("続けて試すことにします。", "ja")
        val korean = Recognition("이어서 이야기해요", "ko")
        val languages = SpeechLanguages(setOf("ja", "ko"))
        assertEquals(SpeakerTrack.Label("ja", LanguageSource.JUDGED), track.label(CardTranscript.Result(listOf(japanese, japanese)), languages))
        assertEquals(SpeakerTrack.Label("ko"), track.label(CardTranscript.Result(listOf(japanese, korean)), languages))
        assertEquals(SpeakerTrack.Label("ko"), track.label(CardTranscript.Result(emptyList(), japanese), languages))
        assertEquals(SpeakerTrack.Label("ja", LanguageSource.JUDGED), track.label(CardTranscript.Result(listOf(japanese), korean), languages))
        val specified = japanese.copy(lang = "ko", source = LanguageSource.SPECIFIED)
        assertEquals(SpeakerTrack.Label("ja", LanguageSource.SPECIFIED), track.label(CardTranscript.Result(listOf(japanese, specified)), languages))
        assertEquals("ko", track.lang)
    }

    @Test
    fun 同じ頭から書き起こし直した根拠は前の根拠を置き換え区切った後ろは数えない() {
        val t = sureJa()
        // 途中結果は同じ頭から伸びていく。根拠にならない書き起こしは、同じ頭の前の根拠を消す
        t.transcribed(s(0.0), s(3.0), "ko")
        t.transcribed(s(0.0), s(4.0), null)
        assertEquals("ja", t.label(Long.MAX_VALUE))
        // 区切る位置（2秒）より後ろから始まる根拠は、このカードのものではない
        t.transcribed(s(2.0), s(6.0), "ko")
        assertEquals("ja", t.label(s(2.0)))
    }
}
