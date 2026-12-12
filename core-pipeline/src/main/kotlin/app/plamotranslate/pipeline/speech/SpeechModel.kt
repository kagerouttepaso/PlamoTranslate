package app.plamotranslate.pipeline.speech

import app.plamotranslate.llm.Language
import app.plamotranslate.llm.isChinese

private val cohereLanguages = setOf("ar", "de", "el", "en", "es", "fr", "it", "ja", "ko", "nl", "pl", "pt", "vi", "zh")

/** 言語を知る手段。途中で識別器を使う場合でも、確定文の言語を自分で判定できるモデルがある。 */
enum class LanguageDetection { TRANSCRIPT, IDENTIFIER, IDENTIFIER_AND_TRANSCRIPT }

/** モデルの性質で決まる処理。端末の速さや話し手の交代条件はここに入れない。 */
data class RecognitionPolicy(
    val detection: LanguageDetection,
    val trimLeadingSilence: Boolean,
    /** 途中の書き起こしの間隔は、実際にかかった時間の何倍以上にするか。 */
    val partialCostRatio: Int,
    val identificationCandidates: Set<String>? = null,
    val traditionalChineseCode: String = "zh",
) {
    val needsIdentifier get() = detection != LanguageDetection.TRANSCRIPT
    val verifiesFinalLanguage get() = detection == LanguageDetection.IDENTIFIER_AND_TRANSCRIPT

    /** 繁体字で話者を指定したとき、SenseVoice は広東語として聞き直す。 */
    internal fun languageCode(language: Language): String = when (language) {
        Language.ZH_HANT -> traditionalChineseCode
        Language.ZH -> "zh"
        else -> language.code
    }

    /** 確定文の言語を検証するモデルでは、候補外として退けた言語を再び使わない。 */
    internal fun finalLanguage(fixed: String?, judged: String?, transcript: String?) =
        fixed ?: judged ?: transcript.takeUnless { verifiesFinalLanguage }

    internal fun instruction(languages: SpeechLanguages, language: String?, fallback: String?,
                             final: Boolean, hasIdentifier: Boolean): TranscriptLanguage {
        languages.specified?.let { return TranscriptLanguage.Specified(it) }
        if (final && verifiesFinalLanguage) {
            return if (languages.groups != null && fallback != null) TranscriptLanguage.Conversation(languages.groups, fallback)
            else TranscriptLanguage.Unspecified
        }
        if (language != null && (hasIdentifier || verifiesFinalLanguage)) return TranscriptLanguage.Specified(language)
        return if (hasIdentifier) TranscriptLanguage.Identify(languages, fallback) else TranscriptLanguage.Unspecified
    }
}

/** 会話で選べる言語は、モデルが聞ける言語のうち PLaMo が訳せるもの。 */
enum class SpeechModel(
    val label: String,
    val note: String,
    val languages: List<Language>,
    val recognition: RecognitionPolicy,
) {
    SENSE_VOICE(
        "SenseVoice Small",
        "日・韓・英・中の5言語。速い（5秒の発話を約0.15秒で書き起こす）",
        listOf(Language.JA, Language.KO, Language.EN, Language.ZH, Language.ZH_HANT),
        RecognitionPolicy(LanguageDetection.TRANSCRIPT, trimLeadingSilence = false, partialCostRatio = 3, traditionalChineseCode = "yue"),
    ),

    /** Qwen3-ASR は30言語を聞く。そのうち PLaMo が訳せる言語（ポルトガル語・トルコ語などは PLaMo に無い）。 */
    QWEN3_ASR(
        "Qwen3-ASR 0.6B",
        "21言語。話し中は ECAPA-TDNN が言語を識別し、文が終わると書き起こしでも言語を判定する",
        listOf(
            Language.JA, Language.KO, Language.EN, Language.ZH, Language.ZH_HANT,
            Language.AR, Language.IT, Language.ID, Language.NL, Language.ES, Language.TH, Language.TL, Language.DE,
            Language.HU, Language.HI, Language.FR, Language.VI, Language.FA, Language.PL, Language.MS, Language.RU,
        ),
        RecognitionPolicy(LanguageDetection.IDENTIFIER_AND_TRANSCRIPT, trimLeadingSilence = true, partialCostRatio = 2),
    ),
    COHERE_NANO(
        "Cohere Transcribe 2 Nano",
        "14言語の音声認識。会話翻訳では PLaMo が対応する12言語を選べます",
        Language.entries.filter { (if (it.isChinese) "zh" else it.code) in cohereLanguages },
        RecognitionPolicy(LanguageDetection.IDENTIFIER, trimLeadingSilence = true, partialCostRatio = 2,
            identificationCandidates = cohereLanguages),
    ),
    ;

    val identifiesLanguage get() = !recognition.needsIdentifier

    companion object {
        val DEFAULT = SENSE_VOICE
    }
}

/** インターフェース：話された言語を見分ける（認識モデルに依らない既定の層）。実装は `core-asr-sherpa`（ECAPA-TDNN）。 */
interface LanguageIdentifier : AutoCloseable {
    val identificationThreads: Int get() = 0

    /**
     * 候補の言語（[candidates]、"ja"・"ru" などのコード。null なら識別器が知るすべての言語）ごとの確率（合計1）。
     * 判定できなければ null。どちらの言語に近いかを比べるので、一番の言語の名前ではなくスコアを返す。
     */
    fun scores(samples: FloatArray, candidates: Set<String>?): Map<String, Float>?
    suspend fun scores(samples: FloatArray, candidates: Set<String>?, priority: RecognitionPriority): Map<String, Float>? =
        scores(samples, candidates)
}

/**
 * 処理のブロックをつなぐ：言語の識別（会話の言語ごとのスコア）と、決めた言語を指定した書き起こし。
 * 識別は会話の言語（[SpeechLanguages.groups]）の中で比べる。違う言語を指定すると書き起こしが崩れる（端末で、アラビア語を
 * トルコ語と誤って指定するとローマ字になった）ので、会話の言語の外は選ばない。
 */
class IdentifiedRecognizer(
    private val identifier: LanguageIdentifier,
    private val recognizer: SpeechRecognizer,
) {
    /**
     * 言語を指定せずに書き起こすとき（テキスト翻訳の音声入力など）は、識別して一番の言語を指定する。判定できなければ
     * [fallback] として書き起こす。言語を指定しないと、Qwen3-ASR が中国語で書くことがある。
     */
    suspend fun identifyAndRecognize(samples: FloatArray, languages: SpeechLanguages, fallback: String? = null, priority: RecognitionPriority): Recognition {
        val groups = languages.groups
        val identified = SpeakerJudge.decide(identifier.groupedScores(samples, languages, priority), languages.copy(primary = null), 0f)
        if (identified != null) return recognizeAs(samples, identified, groups, LanguageSource.JUDGED, priority)
        return recognizeAs(samples, fallback?.takeIf { groups == null || it in groups }, groups, LanguageSource.SPECIFIED, priority)
    }

    /** [lang] として書き起こす（[source] はその言語の出どころ）。言語が無ければ指定せずに書き起こし、文字の種類から推定する。 */
    private suspend fun recognizeAs(samples: FloatArray, lang: String?, groups: Set<String>?, source: LanguageSource, priority: RecognitionPriority): Recognition {
        val r = recognizer.transcribe(samples, lang, priority)
        return if (lang != null) r.copy(lang = lang, source = source) else r.copy(lang = ScriptLanguage.guess(r.text, groups), source = LanguageSource.GUESSED)
    }

}

internal suspend fun LanguageIdentifier.groupedScores(samples: FloatArray, languages: SpeechLanguages, priority: RecognitionPriority): Map<String, Float>? {
    val raw = scores(samples, languages.groups, priority) ?: return null
    val grouped = HashMap<String, Float>()
    for ((lang, p) in raw) {
        val group = LanguageEvidence.group(lang, separateChinese = true) ?: continue
        grouped[group] = (grouped[group] ?: 0f) + p
    }
    return grouped
}
