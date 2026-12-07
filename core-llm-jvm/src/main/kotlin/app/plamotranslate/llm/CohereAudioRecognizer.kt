package app.plamotranslate.llm

import app.plamotranslate.pipeline.diagnostics.InferenceTarget
import app.plamotranslate.pipeline.speech.LanguageSource
import app.plamotranslate.pipeline.speech.Recognition
import app.plamotranslate.pipeline.speech.RecognitionPriority
import app.plamotranslate.pipeline.speech.SpeechRecognizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume

/** CPU の貸出数を推論ごとに設定する。同じ重みを保持したままスレッド数を変えられる。 */
class CohereAudioRecognizer private constructor(private var handle: Long, override val cpuThreads: Int) : SpeechRecognizer {
    override fun recognize(samples: FloatArray) = recognizeAs(samples, null)
    override fun recognizeAs(samples: FloatArray, language: String?) = runBlocking {
        transcribe(samples, language, RecognitionPriority.PARTIAL)
    }

    override suspend fun transcribe(samples: FloatArray, language: String?, priority: RecognitionPriority): Recognition {
        val text = if (samples.isEmpty()) "" else ProcessCompute.borrow(false, cpuThreads, priority.work) { count, _ ->
            suspendCancellableCoroutine<ByteArray> { result ->
                synchronized(this) {
                    check(handle != 0L) { "認識器は閉じています" }
                    LlamaRuntime.process.native {
                        val request = LlamaNative.nativeNewAudioRequest()
                        result.invokeOnCancellation { LlamaNative.nativeCancel(request) }
                        if (result.isActive) {
                            val bytes = LlamaNative.nativeTranscribeCohere(handle, request, samples, language ?: "auto", count)
                            if (bytes == null) result.cancel(CancellationException("書き起こしを取り消しました"))
                            else result.resume(bytes)
                        }
                    }
                }
            }.decodeToString()
        }
        return Recognition(text, language, source = LanguageSource.SPECIFIED)
    }

    @Synchronized override fun close() {
        if (handle != 0L) {
            LlamaRuntime.process.native { LlamaNative.nativeFreeCohere(handle) }
            handle = 0
        }
    }

    companion object {
        suspend fun load(file: File, nativeDir: String, variant: String, target: InferenceTarget, threads: Int): CohereAudioRecognizer {
            val topology = ProcessCompute.availableTopology()
            val requested = topology.candidates(threads).last()
            var loaded: CohereAudioRecognizer? = null
            try {
                return ProcessCompute.borrow(false, requested) { count, _ ->
                    val runtime = LlamaRuntime.process
                    runtime.initialize(nativeDir, variant, target.copy(requestGpu = false))
                    runtime.native { CohereAudioRecognizer(LlamaNative.nativeLoadCohere(file.absolutePath, count), requested) }
                        .also { loaded = it }
                }
            } catch (failure: Throwable) {
                loaded?.close()
                throw failure
            }
        }
    }
}
