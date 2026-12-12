package app.plamotranslate.llm

import app.plamotranslate.pipeline.speech.SpeechTrialAudio
import app.plamotranslate.pipeline.compute.ComputeWork
import app.plamotranslate.pipeline.diagnostics.InferenceTarget
import app.plamotranslate.pipeline.speech.RecognitionPriority
import app.plamotranslate.pipeline.speech.QwenTranscript
import app.plamotranslate.pipeline.speech.Recognition
import app.plamotranslate.pipeline.models.SharedModelCatalog
import app.plamotranslate.log.Logs
import app.plamotranslate.pipeline.speech.TranscriptionCandidate
import app.plamotranslate.pipeline.speech.TranscriptionChoice
import app.plamotranslate.pipeline.speech.TranscriptionPreference
import app.plamotranslate.pipeline.speech.TranscriptionTuner
import app.plamotranslate.pipeline.speech.SpeechRecognizer
import kotlinx.coroutines.runBlocking
import app.plamotranslate.pipeline.speech.SpeechThreads
import java.io.File

class QwenAudioRecognizer internal constructor(
    private val session: GgufAudioSession,
    private val threads: SpeechThreads = SpeechThreads(),
) : SpeechRecognizer {
    override val cpuThreads get() = session.cpuThreads
    override fun recognize(samples: FloatArray): Recognition = recognizeAs(samples, null)

    override fun recognizeAs(samples: FloatArray, language: String?): Recognition = runBlocking {
        transcribe(samples, language, RecognitionPriority.PARTIAL)
    }

    override suspend fun transcribe(samples: FloatArray, language: String?, priority: RecognitionPriority): Recognition =
        run(samples, language, threads.work(priority)) {}

    suspend fun trial(samples: FloatArray, clock: () -> Long = System::nanoTime): TranscriptionTuner.Sample {
        var started = 0L
        val result = run(samples, null, ComputeWork(name = "Qwen3-ASR 試走", exclusiveCpu = true)) { started = clock() }
        return TranscriptionTuner.Sample(result, clock() - started)
    }

    private suspend fun run(samples: FloatArray, language: String?, work: ComputeWork, started: () -> Unit): Recognition {
        val name = language?.let { QwenTranscript.names.getValue(it) }.orEmpty()
        val raw = session.use(work) { handle, count ->
            started()
            if (samples.isEmpty()) "" else GgufAudioSession.decode { request ->
                LlamaNative.nativeTranscribe(handle, request, samples, name, count)
            }
        }
        return QwenTranscript.parse(raw, language)
    }

    override fun close() = session.close()

    companion object {
        internal suspend fun <T> loadExclusive(create: suspend () -> Pair<QwenAudioRecognizer, T>): Pair<QwenAudioRecognizer, T> =
            GgufAudioModelSlot.loadExclusive(create, { it.session.ownsModelSlot = true }, { it.close() })

        /** 両 OS の試走とならし運転で同じ音声、候補、実装を使う。 */
        suspend fun prepare(
            models: File, nativeDir: String, variant: String, target: InferenceTarget,
            threads: SpeechThreads, preference: TranscriptionPreference, environment: TranscriptionTuner.Environment,
            store: TranscriptionTuner.Store, beginGpu: () -> Boolean, endGpu: (String?) -> Unit,
        ): Pair<QwenAudioRecognizer, TranscriptionChoice> = loadExclusive {
            ProcessCompute.withStableTopology { topology ->
                val counts = threads.transcriptionCandidates(topology)
                val candidates = counts.map { TranscriptionCandidate(false, it) }
                TranscriptionTuner.prepare(candidates, target.useGpu,
                    preference, environment.copy(cpu = "${environment.cpu}/${topology.key}"), ProcessCompute.trialBoard, SpeechTrialAudio.reference, store,
                    { action -> LlamaRuntime.process.prepare(true, action) }, beginGpu, endGpu, { candidate ->
                        loadCandidate(File(models, SharedModelCatalog.qwenWeights.path), File(models, SharedModelCatalog.qwenProjector.path),
                            nativeDir, variant, target.copy(requestGpu = candidate.gpu), candidate.threads, threads)
                    }, { it.trial(SpeechTrialAudio.samples) }, { Logs.i(it) }, models.resolve("thread-profiles"),
                    range = threads.searchRange(counts), valid = { ProcessCompute.availableTopology().key == topology.key },
                    gpuThreads = topology.candidates(threads.transcription).first(),
                    configureCpu = { engine, count -> engine.session.configure(count) }
                ).also { (engine, choice) ->
                    if (!choice.candidate.gpu) engine.session.configure(threads.requested(choice.candidate.threads))
                }
            }
        }

        suspend fun load(model: File, projector: File, nativeDir: String, cpuVariant: String, target: InferenceTarget, threads: Int? = null): QwenAudioRecognizer =
            loadExclusive { loadCandidate(model, projector, nativeDir, cpuVariant, target, threads) to Unit }.first

        private suspend fun loadCandidate(model: File, projector: File, nativeDir: String, cpuVariant: String, target: InferenceTarget,
            threads: Int?, plan: SpeechThreads = SpeechThreads()): QwenAudioRecognizer {
            val runtime = LlamaRuntime.process
            val requested = threads ?: ProcessCompute.availableTopology().physicalCount
            var loaded: QwenAudioRecognizer? = null
            try {
                return ProcessCompute.borrow(target.useGpu, requested) { count, _ ->
                    val gpu = runtime.initialize(nativeDir, cpuVariant, target)
                    check(!target.useGpu || gpu) { "GPU を使用できません。CPU 専用で起動した場合は再起動が必要です" }
                    fun loadHandle(n: Int) = runtime.native { LlamaNative.nativeLoadAudio(model.absolutePath, projector.absolutePath, gpu, n) }
                    val session = GgufAudioSession(ProcessCompute, gpu, requested, loadHandle(count)) { handle ->
                        runtime.native { LlamaNative.nativeFreeAudio(handle) }
                    }
                    QwenAudioRecognizer(session, plan).also { loaded = it }
                }
            } catch (error: Throwable) {
                // 貸出から戻るときに取り消された場合も、作成済みの認識器を解放する。
                loaded?.close()
                throw error
            }
        }
    }
}
