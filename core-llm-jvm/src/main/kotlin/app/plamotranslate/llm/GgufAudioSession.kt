package app.plamotranslate.llm

import app.plamotranslate.pipeline.compute.ComputeResources
import app.plamotranslate.pipeline.compute.ComputeWork
import app.plamotranslate.pipeline.compute.CpuTopology
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.ByteBuffer
import kotlin.coroutines.resume

/**
 * GGUF 音声モデルの寿命と貸出を管理する。推論は1件ずつ。試走中も貸出本数が変わったときも
 * 同じ重みを使い、ネイティブ呼び出しごとに今回の本数を渡す。
 */
internal class GgufAudioSession(
    private val compute: ComputeResources,
    private val gpu: Boolean,
    private var requested: Int,
    private val handle: Long,
    private val free: (Long) -> Unit,
) : AutoCloseable {
    val cpuThreads get() = if (gpu) 0 else requested
    private val execution = Mutex()
    private val requests = mutableSetOf<Job>()
    private var closing = false
    var ownsModelSlot = false

    /** 認識器を引き渡す前にだけ、試走する本数と採用する本数を設定する。 */
    fun configure(threads: Int) {
        check(!gpu && threads > 0 && !ownsModelSlot)
        requested = threads
    }

    suspend fun <T> use(work: ComputeWork, action: suspend (Long, Int) -> T): T = coroutineScope {
        val job = coroutineContext.job
        synchronized(requests) {
            check(!closing) { "認識器は閉じています" }
            requests.add(job)
        }
        try {
            execution.withLock {
                compute.borrow(gpu, requested, work) { count, _ ->
                    if (!gpu && work.exclusiveCpu && count != requested) throw CpuTopology.Changed()
                    action(handle, count)
                }
            }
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
        try {
            free(handle)
        } finally {
            if (ownsModelSlot) GgufAudioModelSlot.unlock()
        }
    }

    companion object {
        /** 取消は要求ごとに伝え、ネイティブが戻るまでハンドルを解放しない。 */
        suspend fun decode(infer: (ByteBuffer) -> ByteArray?): String =
            suspendCancellableCoroutine<ByteArray> { result ->
                LlamaRuntime.process.native {
                    val request = LlamaNative.nativeNewAudioRequest()
                    result.invokeOnCancellation { LlamaNative.nativeCancel(request) }
                    if (result.isActive) {
                        val bytes = infer(request)
                        if (bytes == null) result.cancel(CancellationException("書き起こしを取り消しました"))
                        else result.resume(bytes)
                    }
                }
            }.decodeToString()
    }
}
