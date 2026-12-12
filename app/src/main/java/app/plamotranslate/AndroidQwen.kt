package app.plamotranslate

import android.content.Context
import android.os.Build
import android.os.SystemClock
import app.plamotranslate.llm.QwenAudioRecognizer
import app.plamotranslate.log.Logs
import app.plamotranslate.models.ModelCatalog
import app.plamotranslate.pipeline.diagnostics.InferenceRole
import app.plamotranslate.pipeline.models.SharedModelCatalog
import app.plamotranslate.pipeline.speech.SpeechThreads
import app.plamotranslate.pipeline.speech.SpeechTrialAudio
import app.plamotranslate.pipeline.speech.TranscriptionTuner
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import app.plamotranslate.llm.LlamaRuntime

internal object AndroidQwen {
    private val preparing = Mutex()

    suspend fun load(app: Context, threads: SpeechThreads): QwenAudioRecognizer = preparing.withLock {
        val translation = TranslationPreferences(app)
        val recognition = RecognitionPreferences(app)
        val preference = recognition.transcriptionPreference
        val variant = translation.cpuOptions.variant
        val role = InferenceRole.Transcription
        val processors = Runtime.getRuntime().availableProcessors()
        val start = SystemClock.elapsedRealtime()
        val target = preference.target(androidInferenceTarget(app, translation)) { GpuGuard.allowGpu(app, role) }
        val driver = if (target.useGpu) File("/vendor/lib64/libOpenCL.so").let {
            "OpenCL/${Build.VERSION.INCREMENTAL}/${it.length()}/${it.lastModified()}"
        } else "CPU"
        val environment = TranscriptionTuner.Environment(
            SharedModelCatalog.qwenWeights.sha256, SharedModelCatalog.qwenProjector.sha256,
            "${LlamaRuntime.process.runtimeVersion(app.applicationInfo.nativeLibraryDir)}/$variant", Build.FINGERPRINT,
            "${Build.SOC_MODEL}/${Build.SUPPORTED_ABIS.joinToString()}/$processors", driver, SpeechTrialAudio.version,
        )
        val (engine, choice) = QwenAudioRecognizer.prepare(ModelCatalog.modelsDir(app), app.applicationInfo.nativeLibraryDir,
            variant, target, threads, preference, environment, recognition,
            {
                GpuGuard.beginGpuLoad(app, role)
                Logs.i("書き起こしの OpenCL の準備を開始")
                true
            }, { failure -> GpuGuard.endGpuLoad(app, role, failure) })
        recognition.lastTarget = preference.description(choice, "OpenCL", GpuGuard.disabledNote(app, role))
        Logs.i("書き起こしの準備 ${SystemClock.elapsedRealtime() - start} ms：${recognition.lastTarget}")
        engine
    }
}
