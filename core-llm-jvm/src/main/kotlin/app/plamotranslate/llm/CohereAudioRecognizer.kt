package app.plamotranslate.llm

import app.plamotranslate.pipeline.compute.ComputeResources
import app.plamotranslate.pipeline.compute.ThreadBenchmark
import app.plamotranslate.pipeline.diagnostics.InferenceTarget
import app.plamotranslate.pipeline.models.SharedModelCatalog
import app.plamotranslate.pipeline.speech.LanguageSource
import app.plamotranslate.pipeline.speech.Recognition
import app.plamotranslate.pipeline.speech.RecognitionPriority
import app.plamotranslate.pipeline.speech.SpeechRecognizer
import app.plamotranslate.pipeline.speech.SpeechTrialAudio
import app.plamotranslate.pipeline.speech.SpeechThreads
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.system.measureNanoTime

/** CPU の貸出数を推論ごとに設定する。同じ重みを保持したままスレッド数を変えられる。 */
class CohereAudioRecognizer internal constructor(
    handle: Long,
    threads: Int,
    freeHandle: (Long) -> Unit = { h -> LlamaRuntime.process.native { LlamaNative.nativeFreeCohere(h) } },
    compute: ComputeResources = ProcessCompute,
    private val plan: SpeechThreads = SpeechThreads(),
) : SpeechRecognizer {
    override fun recognize(samples: FloatArray) = recognizeAs(samples, null)
    override fun recognizeAs(samples: FloatArray, language: String?) = runBlocking {
        transcribe(samples, language, RecognitionPriority.PARTIAL)
    }

    private val session = GgufAudioSession(compute, false, threads, handle, freeHandle)
    override val cpuThreads get() = session.cpuThreads

    override suspend fun transcribe(samples: FloatArray, language: String?, priority: RecognitionPriority): Recognition {
        val text = session.use(plan.work(priority)) { handle, count ->
            if (samples.isEmpty()) "" else decode(handle, samples, language ?: "auto", count)
        }
        return Recognition(text, language, source = LanguageSource.SPECIFIED)
    }

    override fun close() = session.close()

    companion object {
        internal suspend fun <T> loadExclusive(create: suspend () -> Pair<CohereAudioRecognizer, T>): Pair<CohereAudioRecognizer, T> =
            GgufAudioModelSlot.loadExclusive(create, { it.session.ownsModelSlot = true }, { it.close() })

        private suspend fun decode(handle: Long, samples: FloatArray, language: String, count: Int) =
            GgufAudioSession.decode { request ->
                LlamaNative.nativeTranscribeCohere(handle, request, samples, language, count)
            }

        suspend fun load(file: File, nativeDir: String, variant: String, target: InferenceTarget,
                         threads: SpeechThreads, cacheDir: File): CohereAudioRecognizer = loadExclusive {
            val requested = threads.transcriptionCandidates(ProcessCompute.availableTopology()).last()
            val runtime = LlamaRuntime.process
            var handle = 0L
            try {
                ProcessCompute.borrow(false, requested) { count, _ ->
                    runtime.initialize(nativeDir, variant, target.copy(requestGpu = false))
                    handle = runtime.native { LlamaNative.nativeLoadCohere(file.absolutePath, count) }
                }
                // 試走は CPU の貸出を受けて呼ばれる。同じモデルでスレッド数だけを変える。
                val version = "${SharedModelCatalog.cohereNano.sha256}/$variant/${SpeechTrialAudio.version}"
                val benchmark = ThreadBenchmark(ThreadBenchmark.Purpose.Transcription, "Cohere", version, cacheDir) { n ->
                    measureNanoTime { check(decode(handle, SpeechTrialAudio.samples, "en", n).isNotEmpty()) }
                }
                val selected = ProcessCompute.selectThreads(benchmark, threads.transcription, reserved = threads.reservedForIdentification)
                CohereAudioRecognizer(handle, threads.requested(selected), plan = threads) to Unit
            } catch (failure: Throwable) {
                if (handle != 0L) runtime.native { LlamaNative.nativeFreeCohere(handle) }
                throw failure
            }
        }.first
    }
}
