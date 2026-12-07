package app.plamotranslate.desktop

import ai.onnxruntime.OrtEnvironment
import app.plamotranslate.asr.EcapaLanguageIdentifier
import app.plamotranslate.asr.JvmSenseVoice
import app.plamotranslate.asr.SileroVoiceActivity
import app.plamotranslate.pipeline.models.SharedModelCatalog
import app.plamotranslate.pipeline.speech.SegmentationProfile
import app.plamotranslate.pipeline.speech.SpeechEngine
import app.plamotranslate.pipeline.speech.SpeechModel
import app.plamotranslate.pipeline.speech.SpeechPipeline
import app.plamotranslate.pipeline.speech.UtteranceRetention
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import app.plamotranslate.llm.ProcessCompute
import app.plamotranslate.pipeline.speech.ScheduledSpeech
import java.nio.file.Path

internal enum class AudioSource(val label: String) {
    MICROPHONE("マイク"),
    PLAYBACK("PC の再生音"),
}

internal fun interface AudioCapture {
    suspend fun capture(source: AudioSource, started: () -> Unit, accept: (FloatArray) -> Unit)
}

internal data class DesktopRecognitionSettings(
    val model: SpeechModel = SpeechModel.DEFAULT,
    val transcribeThreads: Int = 0,
    val identifyThreads: Int = 0,
    val cardLanguageSeconds: Float = SegmentationProfile.CONVERSATION.cardLanguageSeconds,
    val vadThreshold: Float = 0.5f,
    val vadMinSpeechSeconds: Float = 0.25f,
)

internal object WindowsAudio : AudioCapture {
    private val library by lazy { System.loadLibrary("mockingword-audio") }
    private val microphone = Mutex()

    override suspend fun capture(source: AudioSource, started: () -> Unit, accept: (FloatArray) -> Unit) {
        val mic = source == AudioSource.MICROPHONE
        check(!mic || microphone.tryLock()) { "マイクは音声翻訳で使用中です。先に停止してください。" }
        try {
            // COM の初期化・読み取り・解放を同じスレッドで行う。このブロック内では中断しない。
            withContext(Dispatchers.IO) {
                library
                val handle = open(!mic)
                try {
                    if (isActive) started()
                    while (isActive) {
                        val samples = read(handle)
                        if (samples != null && isActive) accept(samples)
                    }
                } finally {
                    close(handle)
                }
            }
        } finally {
            if (mic) microphone.unlock()
        }
    }

    private external fun open(loopback: Boolean): Long
    private external fun read(handle: Long): FloatArray?
    private external fun close(handle: Long)
}

internal class DesktopAsr(private val models: Path, private val qwen: DesktopQwen) {
    private val directory = models.resolve("asr").toFile()
    private val runtime by lazy {
        // sherpa-onnx JNI より先に JVM 版の ONNX Runtime を読み込み、同じ DLL を使う。
        OrtEnvironment.getEnvironment()
    }

    fun supportsAutomatic(model: SpeechModel): Boolean = model.identifiesLanguage || automaticFilesAvailable(verify = false)

    private fun automaticFilesAvailable(verify: Boolean): Boolean =
        SharedModelCatalog.ecapaLanguageId.all { DesktopSpeechModels.isInstalled(models, it, verify) }

    fun hasRequiredFiles(model: SpeechModel): Boolean =
        DesktopSpeechModels.requiredFiles(model).all { DesktopSpeechModels.isInstalled(models, it) }

    suspend fun load(selection: AudioSelection): SpeechEngine =
        load(selection.recognition, selection.specifiedCode, requireIdentifier = selection.source == AudioSource.MICROPHONE)

    suspend fun load(settings: DesktopRecognitionSettings, specified: String?): SpeechEngine =
        load(settings, specified, requireIdentifier = false)

    private suspend fun load(settings: DesktopRecognitionSettings, specified: String?, requireIdentifier: Boolean): SpeechEngine {
        val vad = models.resolve(SharedModelCatalog.sileroVad.path).toFile()
        val missing = DesktopSpeechModels.requiredFiles(settings.model)
            .firstOrNull { !DesktopSpeechModels.isInstalled(models, it) }
        require(missing == null) { if (missing in SharedModelCatalog.qwenGguf) "Qwen3-ASR のモデル更新が必要です。設定の「音声認識」で取得量を確認してください。"
            else "音声認識モデルがありません。設定の「音声認識」からダウンロードしてください。\n${missing?.path}" }
        val automatic = specified == null && settings.model == SpeechModel.QWEN3_ASR
        val identify = automatic && automaticFilesAvailable(verify = true)
        require(!requireIdentifier || !automatic || identify) {
            "話者の自動判定には ECAPA-TDNN が必要です。設定の「音声認識」からダウンロードしてください。"
        }

        runtime
        val profile = SegmentationProfile.CONVERSATION.copy(cardLanguageSeconds = settings.cardLanguageSeconds)
        val voice = SileroVoiceActivity.load(vad, profile.phraseSilenceSeconds, settings.vadThreshold, settings.vadMinSpeechSeconds)
        return try {
            val recognizer = when (settings.model) {
                SpeechModel.COHERE_NANO -> error("Cohere Transcribe 2 Nano は Android 版で利用できます")
                SpeechModel.QWEN3_ASR -> qwen.load(settings.transcribeThreads)
                SpeechModel.SENSE_VOICE -> ScheduledSpeech.senseVoice(ProcessCompute, settings.transcribeThreads, directory.resolve("thread-profiles")) { JvmSenseVoice(directory, it, specified) }
            }
            val identifier = try {
                if (identify) ScheduledSpeech.identifier(
                    ProcessCompute, settings.identifyThreads, directory.resolve("thread-profiles"), recognizer.cpuThreads,
                ) { EcapaLanguageIdentifier.load(directory, it) } else null
            } catch (error: Throwable) {
                recognizer.close()
                throw error
            }
            SpeechPipeline(voice, recognizer, profile, identifier = identifier, heavy = settings.model.heavy, retainUtterances = UtteranceRetention.KEEP_UTTERANCES)
        } catch (error: Throwable) {
            voice.close()
            throw error
        }
    }
}
