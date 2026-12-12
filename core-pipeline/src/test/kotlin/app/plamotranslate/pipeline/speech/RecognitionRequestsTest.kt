package app.plamotranslate.pipeline.speech

import app.plamotranslate.llm.Language
import app.plamotranslate.pipeline.speech.SpeechEngine.Companion.SAMPLE_RATE
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

/** ジョブの出し方と、音声認識モデルの性質による違い（[RecognitionRequests]）。 */
class RecognitionRequestsTest {
    private val jobs = mutableListOf<RecognitionJob>()
    private var now = 0L

    @Test fun 繁体字を指定した書き起こし直しと確定文の言語はモデルの方針に従う() {
        val sense = SpeechModel.SENSE_VOICE.recognition
        val qwen = SpeechModel.QWEN3_ASR.recognition
        assertEquals("yue", sense.languageCode(Language.ZH_HANT))
        assertEquals("zh", qwen.languageCode(Language.ZH_HANT))
        assertEquals("zh", SpeechModel.COHERE_NANO.recognition.languageCode(Language.ZH_HANT))
        assertEquals("ja", sense.finalLanguage(null, null, "ja"))
        assertEquals(null, qwen.finalLanguage(null, null, "ja"))
        assertEquals("en", qwen.finalLanguage(null, "en", "ja"))
        assertEquals("ko", qwen.finalLanguage("ko", "en", "ja"))
    }

    @Test
    fun `確定にはモデルの判定を使い途中は話者に従い固定入力では常に指定を守る`() {
        val requests = RecognitionRequests(true, SpeechModel.QWEN3_ASR.recognition, jobs::add, { now }, JobIds())
        for (priority in listOf(RecognitionPriority.PARTIAL, RecognitionPriority.PHRASE, RecognitionPriority.FINAL)) {
            for (specified in listOf(null, "ko")) {
                requests.transcribe(1, floatArrayOf(), 0, priority, "試験", SpeechLanguages(specified = specified), "ja", "en") {}
                val expected = when {
                    specified != null -> TranscriptLanguage.Specified(specified)
                    priority == RecognitionPriority.PARTIAL -> TranscriptLanguage.Specified("ja")
                    else -> TranscriptLanguage.Unspecified
                }
                assertEquals(expected, (jobs.last() as RecognitionJob.Transcribe).language)
            }
        }
    }

    private class RecordingRecognizer(val judged: Recognition, val onFirst: () -> Unit = {}) : SpeechRecognizer {
        val calls = mutableListOf<String?>()
        override fun recognize(samples: FloatArray) = error("言語指定を含む呼び出しを記録する")
        override fun recognizeAs(samples: FloatArray, language: String?): Recognition {
            calls += language
            if (language == null) {
                onFirst()
                return judged
            }
            return Recognition("そうです。", language, source = LanguageSource.SPECIFIED)
        }
        override fun close() {}
    }

    private suspend fun finalTranscript(groups: Set<String>?, recognizer: RecordingRecognizer): Recognition {
        val requests = RecognitionRequests(true, SpeechModel.QWEN3_ASR.recognition, jobs::add, { now }, JobIds())
        lateinit var result: Recognition
        requests.transcribe(1, floatArrayOf(0.1f), 1, RecognitionPriority.FINAL, "確定",
            SpeechLanguages(groups), language = null, fallback = "ja") { result = it }
        val job = jobs.last()
        requests.onResult(job.id, RecognitionRunner(recognizer).run(job))
        return result
    }

    @Test
    fun `会話の候補内と候補指定なしでは最初の本文と言語を使う`() = runBlocking {
        for ((groups, lang) in listOf(setOf("ja", "en") to "en", setOf("ja", "zh") to "zh",
            setOf("ja", "zh") to "yue", null to "zh")) {
            val recognizer = RecordingRecognizer(Recognition("123", lang))
            assertEquals(recognizer.judged, finalTranscript(groups, recognizer))
            assertEquals(listOf(null), recognizer.calls)
        }
    }

    @Test
    fun `日英の会話で中国語を返したらカードの言語で書き直した本文を使う`() = runBlocking {
        val recognizer = RecordingRecognizer(Recognition("是吧？", "zh"))
        assertEquals(Recognition("そうです。", "ja", source = LanguageSource.SPECIFIED),
            finalTranscript(setOf("ja", "en"), recognizer))
        assertEquals(listOf(null, "ja"), recognizer.calls)
    }

    @Test
    fun `何も聞き取れなかった確定文は書き直さない`() = runBlocking {
        val recognizer = RecordingRecognizer(Recognition("", null))
        assertEquals(recognizer.judged, finalTranscript(setOf("ja", "en"), recognizer))
        assertEquals(listOf(null), recognizer.calls)
    }

    @Test
    fun `最初の書き起こし中に取り消されたら書き直さない`() = runBlocking {
        lateinit var recognizer: RecordingRecognizer
        val job = launch {
            recognizer = RecordingRecognizer(Recognition("是吧？", "zh")) { cancel() }
            finalTranscript(setOf("ja", "en"), recognizer)
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf(null), recognizer.calls)
    }

    private fun requests(heavy: Boolean) =
        RecognitionRequests(identifies = heavy, policy = (if (heavy) SpeechModel.QWEN3_ASR else SpeechModel.SENSE_VOICE).recognition, submit = { jobs += it }, clock = { now }, jobIds = JobIds())
            .apply { beginCard(0) }

    /** 途中結果を1件頼み、[millis] たってから結果を返す。 */
    private fun RecognitionRequests.partial(millis: Long, paced: Boolean = true) {
        transcribe(0, FloatArray(0), 0, RecognitionPriority.PARTIAL, "途中", SpeechLanguages.ANY, "ja", null, paced) {}
        now += millis * 1_000_000
        onResult(jobs.last().id, RecognitionOutput.Transcribed(Recognition("あ", "ja")))
    }

    @Test
    fun `途中結果の間隔はかかった時間の3倍、書き起こしの重いモデルは2倍で、0点5秒より短くしない`() {
        val light = requests(heavy = false)
        light.partial(millis = 1000)
        assertEquals(SAMPLE_RATE * 3, light.partialInterval)

        val heavy = requests(heavy = true)
        heavy.partial(millis = 1000)
        assertEquals(SAMPLE_RATE * 2, heavy.partialInterval)

        heavy.partial(millis = 10)
        assertEquals(SAMPLE_RATE / 2, heavy.partialInterval)
    }

    @Test
    fun `間隔は頼んだ側が明示したジョブだけで直す`() {
        val r = requests(heavy = false)
        r.partial(millis = 1000, paced = false)
        assertEquals(SAMPLE_RATE / 2, r.partialInterval)

        r.scores(0, FloatArray(0), 0, RecognitionPriority.LANGUAGE, "話し中の区間", SpeechLanguages.ANY, paced = true) { _, _ -> }
        now += 1_000_000_000
        r.onResult(jobs.last().id, RecognitionOutput.Scored(null))
        assertEquals(SAMPLE_RATE * 3, r.watchInterval)
    }

    @Test
    fun `書き起こしの重いモデルだけ、頭から渡す音声の声の始まりより前を除く`() {
        // 話し始めの前に足した1秒のうち、前半は無音、後半から声
        val buffer = SpeechBuffer(SAMPLE_RATE, SAMPLE_RATE * 10)
        buffer.speaking(FloatArray(SAMPLE_RATE / 2) + FloatArray(SAMPLE_RATE / 2) { 0.3f } + FloatArray(SAMPLE_RATE) { 0.3f })
        val preroll = SAMPLE_RATE
        assertEquals(0, requests(heavy = false).captureStart(buffer, 0, buffer.size, preroll))
        val start = requests(heavy = true).captureStart(buffer, 0, buffer.size, preroll)
        assertEquals(true, start > 0 && start < SAMPLE_RATE / 2)
        // 頭から始まらない区間はそのまま
        assertEquals(SAMPLE_RATE, requests(heavy = true).captureStart(buffer, SAMPLE_RATE, buffer.size, preroll))
    }
}
