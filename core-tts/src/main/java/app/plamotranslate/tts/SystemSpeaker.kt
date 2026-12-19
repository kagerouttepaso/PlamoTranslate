package app.plamotranslate.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private fun Voice.installedOffline(): Boolean =
    !isNetworkConnectionRequired && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in features

// setLanguage は未導入の音声を取得したり、別の音声を使ったりするため、導入済みの候補から明示的に選ぶ。
internal fun offlineVoice(voices: Set<Voice>, requested: Locale, current: Voice?): Voice? =
    voices.asSequence()
        .filter { it.locale.language == requested.language && it.installedOffline() }
        .maxWithOrNull(compareBy<Voice>(
            { it.locale.country == requested.country },
            { it.name == current?.name },
            { it.quality },
            { it.name },
        ))

/** Androidの音声エンジンで読む。Supertonic 3から切り替わる場合も同じ条件を使う。 */
class SystemSpeaker(context: Context) : Speaker {
    private val ready = CompletableDeferred<Boolean>()
    private val tts = TextToSpeech(context.applicationContext) { status -> ready.complete(status == TextToSpeech.SUCCESS) }

    override fun supports(lang: String): Boolean = true

    override suspend fun speak(text: String, lang: String) {
        if (!ready.await()) throw SpeechException("端末の読み上げエンジンを使えません")
        val voice = offlineVoice(tts.voices.orEmpty(), locale(lang), tts.voice)
            ?: throw SpeechException("この言語のオフライン音声がありません。端末の読み上げ設定で音声を追加してください。")
        if (tts.setVoice(voice) != TextToSpeech.SUCCESS) {
            throw SpeechException("オフライン音声を選択できませんでした。")
        }
        val selected = tts.voice
        if (selected == null || selected.name != voice.name || !selected.installedOffline()) {
            throw SpeechException("通信せずに使える音声を確認できないため、読み上げを中止しました。")
        }
        val id = UUID.randomUUID().toString()
        suspendCancellableCoroutine { cont ->
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String) {}
                override fun onDone(utteranceId: String) {
                    if (utteranceId == id && cont.isActive) cont.resume(Unit)
                }
                override fun onStop(utteranceId: String, interrupted: Boolean) {
                    if (utteranceId == id && cont.isActive) cont.resume(Unit)
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String) {
                    if (utteranceId == id && cont.isActive) cont.resumeWithException(SpeechException("読み上げに失敗しました"))
                }
            })
            cont.invokeOnCancellation { tts.stop() }
            if (tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) {
                cont.resumeWithException(SpeechException("読み上げを始められませんでした"))
            }
        }
    }

    override fun close() {
        tts.stop()
        tts.shutdown()
    }

    private fun locale(lang: String): Locale = when (lang) {
        "zh-hans" -> Locale.SIMPLIFIED_CHINESE
        "zh-hant" -> Locale.TRADITIONAL_CHINESE
        else -> Locale.forLanguageTag(lang)
    }
}
