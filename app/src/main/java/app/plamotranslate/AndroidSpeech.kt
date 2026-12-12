package app.plamotranslate

import android.content.Context
import app.plamotranslate.asr.AsrTuning
import app.plamotranslate.asr.SpeechEngines
import app.plamotranslate.llm.CohereAudioRecognizer
import app.plamotranslate.llm.ProcessCompute
import app.plamotranslate.log.Logs
import app.plamotranslate.models.ModelBundle
import app.plamotranslate.models.ModelCatalog
import app.plamotranslate.models.present
import app.plamotranslate.pipeline.models.SharedModelCatalog
import app.plamotranslate.pipeline.speech.SegmentationProfile
import app.plamotranslate.pipeline.speech.SpeechEngine
import app.plamotranslate.pipeline.speech.SpeechModel
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** 会話とテキストの両方から呼ぶ。画面を閉じて準備が取り消されたら、引き渡す前の認識器を解放する。 */
internal suspend fun loadSpeechEngine(
    app: Context, model: SpeechModel, profile: SegmentationProfile, tuning: AsrTuning, retain: Int = 0,
): SpeechEngine {
    var loaded: SpeechEngine? = null
    try {
        return withContext(Dispatchers.Default) {
            val missing = ModelBundle.of(model).missing(app, verify = true)
            require(missing.isEmpty() && SharedModelCatalog.sileroVad.present(app, verify = false)) {
                if (missing.any { it in SharedModelCatalog.qwenGguf }) {
                    "Qwen3-ASR のモデル更新が必要です。設定の「音声認識」で取得量を確認してください。"
                } else "音声認識のモデルがありません。モデルの準備を確認してください。"
            }
            SpeechEngines.load(
                model, ModelCatalog.asrDir(app), ProcessCompute, profile, tuning, retain,
                trace = { message -> Logs.text { "会話の認識: ${message()}" } },
                timing = { message -> Logs.i("会話の認識: $message") },
                loadQwen = { AndroidQwen.load(app, it) },
                loadCohere = { threads ->
                    val preferences = TranslationPreferences(app)
                    CohereAudioRecognizer.load(File(ModelCatalog.modelsDir(app), SharedModelCatalog.cohereNano.path),
                        app.applicationInfo.nativeLibraryDir, preferences.cpuOptions.variant,
                        androidInferenceTarget(app, preferences), threads, ModelCatalog.asrDir(app).resolve("thread-profiles"))
                },
            ).also { loaded = it }
        }
    } catch (error: Throwable) {
        loaded?.let { engine ->
            engine.close()
            withContext(NonCancellable) { engine.awaitClosed() }
        }
        throw error
    }
}
