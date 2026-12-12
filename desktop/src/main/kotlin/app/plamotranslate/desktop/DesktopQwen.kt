package app.plamotranslate.desktop

import app.plamotranslate.llm.QwenAudioRecognizer
import app.plamotranslate.llm.LlamaRuntime
import app.plamotranslate.pipeline.speech.SpeechTrialAudio
import app.plamotranslate.pipeline.speech.SpeechThreads
import app.plamotranslate.pipeline.diagnostics.InferencePolicy
import app.plamotranslate.pipeline.diagnostics.InferenceRole
import app.plamotranslate.pipeline.models.SharedModelCatalog
import app.plamotranslate.pipeline.speech.TranscriptionTuner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID

internal class DesktopQwen(private val settings: DesktopSettings, private val nativeDir: String, private val permitGpu: Boolean) {
    private val preparing = Mutex()
    private val role = InferenceRole.Transcription
    private val status = MutableStateFlow("未準備")
    val state = status.asStateFlow()
    private external fun nativeDisplayDrivers(): String
    private val unknownEnvironment = UUID.randomUUID().toString()
    private val driver by lazy {
        System.loadLibrary("plamo-llm")
        nativeDisplayDrivers().ifBlank { unknownEnvironment }
    }
    private val runtime by lazy { LlamaRuntime.process.runtimeVersion(nativeDir) }

    suspend fun load(threads: SpeechThreads): QwenAudioRecognizer = preparing.withLock {
        status.value = "書き起こしを準備中"
        val processors = Runtime.getRuntime().availableProcessors()
        val weights = SharedModelCatalog.qwenWeights
        val projector = SharedModelCatalog.qwenProjector
        val preference = settings.transcriptionPreference
        val target = preference.target(InferencePolicy.target(permitGpu, settings.cpuOnly, true)) {
            File(nativeDir, "ggml-vulkan.dll").isFile && settings.gpuFallback(role) == null
        }
        try {
            val environment = TranscriptionTuner.Environment(weights.sha256, projector.sha256, runtime,
                listOf("os.name", "os.version", "os.arch").joinToString { System.getProperty(it) },
                "${System.getenv("PROCESSOR_IDENTIFIER")?.takeIf { it.isNotBlank() } ?: unknownEnvironment}:$processors", if (target.useGpu) driver else "CPU", SpeechTrialAudio.version)
            val (engine, choice) = QwenAudioRecognizer.prepare(settings.modelDirectory.toFile(), nativeDir, "",
                target, threads, preference, environment, settings,
                { settings.beginGpuLoad(role) }, { settings.endGpuLoad(role, it) })
            status.value = preference.description(choice, "Vulkan", settings.gpuFallback(role))
            engine
        } catch (error: Throwable) {
            status.value = if (error is CancellationException) "未準備" else "準備失敗：${error.message}"
            throw error
        }
    }
}
