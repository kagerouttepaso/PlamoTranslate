package app.plamotranslate.llm

import app.plamotranslate.pipeline.compute.ComputeResources
import app.plamotranslate.pipeline.diagnostics.InferenceTarget
import app.plamotranslate.pipeline.speech.LanguageSource
import app.plamotranslate.pipeline.speech.Recognition
import app.plamotranslate.pipeline.speech.RecognitionPriority
import app.plamotranslate.pipeline.speech.SpeechRecognizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import kotlin.coroutines.resume

/** CPU の貸出数を推論ごとに設定する。同じ重みを保持したままスレッド数を変えられる。 */
class CohereAudioRecognizer internal constructor(
    private var handle: Long,
    override val cpuThreads: Int,
    private val freeHandle: (Long) -> Unit = { h -> LlamaRuntime.process.native { LlamaNative.nativeFreeCohere(h) } },
    private val compute: ComputeResources = ProcessCompute,
) : SpeechRecognizer {
    override fun recognize(samples: FloatArray) = recognizeAs(samples, null)
    override fun recognizeAs(samples: FloatArray, language: String?) = runBlocking {
        transcribe(samples, language, RecognitionPriority.PARTIAL)
    }

    private val execution = Mutex()
    private val requests = mutableSetOf<Job>()
    private var closing = false
    internal var ownsModelSlot = false

    override suspend fun transcribe(samples: FloatArray, language: String?, priority: RecognitionPriority): Recognition = coroutineScope {
        val job = coroutineContext.job
        synchronized(requests) {
            check(!closing) { "認識器は閉じています" }
            requests.add(job)
        }
        try {
            val text = if (samples.isEmpty()) "" else execution.withLock {
                compute.borrow(false, cpuThreads, priority.work) { count, _ ->
                    suspendCancellableCoroutine<ByteArray> { result ->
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
                    }.decodeToString()
                }
            }
            Recognition(text, language, source = LanguageSource.SPECIFIED)
        } finally {
            synchronized(requests) { requests.remove(job) }
        }
    }

    @Synchronized override fun close() {
        val active = synchronized(requests) {
            if (closing) return
            closing = true
            requests.toList()
        }
        active.forEach { it.cancel() }
        runBlocking { active.forEach { it.join() } }
        if (handle != 0L) {
            freeHandle(handle)
            handle = 0
        }
        if (ownsModelSlot) GgufAudioModelSlot.unlock()
    }

    companion object {
        internal suspend fun <T> loadExclusive(create: suspend () -> Pair<CohereAudioRecognizer, T>): Pair<CohereAudioRecognizer, T> =
            GgufAudioModelSlot.loadExclusive(create, { it.ownsModelSlot = true }, { it.close() })

        suspend fun load(file: File, nativeDir: String, variant: String, target: InferenceTarget, threads: Int): CohereAudioRecognizer =
            loadExclusive { loadCandidate(file, nativeDir, variant, target, threads) to Unit }.first

        private suspend fun loadCandidate(file: File, nativeDir: String, variant: String, target: InferenceTarget, threads: Int): CohereAudioRecognizer {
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
                // 貸出から戻るときに取り消された場合も、作成済みの認識器を解放する。
                loaded?.close()
                throw failure
            }
        }
    }
}
