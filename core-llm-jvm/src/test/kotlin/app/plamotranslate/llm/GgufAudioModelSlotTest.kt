package app.plamotranslate.llm

import app.plamotranslate.pipeline.compute.ComputeResources
import app.plamotranslate.pipeline.compute.ComputeWork
import app.plamotranslate.pipeline.compute.ThreadBenchmark
import app.plamotranslate.pipeline.speech.Recognition
import app.plamotranslate.pipeline.speech.RecognitionPriority
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/** GGUF 音声モデル（Qwen3-ASR / Cohere Transcribe 2 Nano）の同時読み込み排他。 */
class GgufAudioModelSlotTest {
    @Test fun Qwen保持中はCohereを載せず解放後に載せられる() = runBlocking {
        withTimeout(5_000) {
            val qwen = FakeQwen()
            val cohere = FakeCohere()
            qwen.load().use { first ->
                val next = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { cohere.load() }
                assertFalse(next.isCompleted)
                assertEquals(0, cohere.loads)
                first.close()
                next.await().close()
            }
            assertEquals(1, qwen.loads)
            assertEquals(1, cohere.loads)
            assertEquals(listOf(7L), cohere.freed)
            assertFalse(qwen.live)
            assertFalse(cohere.live)
        }
    }

    @Test fun Cohere保持中はQwenを載せず解放後に載せられる() = runBlocking {
        withTimeout(5_000) {
            val qwen = FakeQwen()
            val cohere = FakeCohere()
            cohere.load().use { first ->
                val next = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { qwen.load() }
                assertFalse(next.isCompleted)
                assertEquals(0, qwen.loads)
                first.close()
                next.await().close()
            }
            assertEquals(1, cohere.loads)
            assertEquals(1, qwen.loads)
            assertEquals(listOf(7L), cohere.freed)
            assertFalse(qwen.live)
            assertFalse(cohere.live)
        }
    }

    @Test fun 同種のCohereの二重読込は前の解放を待つ() = runBlocking {
        withTimeout(5_000) {
            val cohere = FakeCohere()
            cohere.load().use { first ->
                val next = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { cohere.load() }
                assertFalse(next.isCompleted)
                assertEquals(1, cohere.loads)
                first.close()
                next.await().close()
            }
            assertEquals(2, cohere.loads)
            assertEquals(listOf(7L, 7L), cohere.freed)
            assertFalse(cohere.live)
        }
    }

    @Test fun 読込失敗でもスロットは解放され異種を載せられる() = runBlocking {
        withTimeout(5_000) {
            assertTrue(runCatching {
                QwenAudioRecognizer.loadExclusive<Unit> { error("読み込み失敗") }
            }.exceptionOrNull() is IllegalStateException)
            val cohere = FakeCohere()
            cohere.load().close()
            assertEquals(listOf(7L), cohere.freed)

            assertTrue(runCatching {
                CohereAudioRecognizer.loadExclusive<Unit> { error("読み込み失敗") }
            }.exceptionOrNull() is IllegalStateException)
            val qwen = FakeQwen()
            qwen.load().close()
            assertFalse(qwen.live)
        }
    }

    @Test fun 待機中の取消は異種でも保持を奪わず次を載せられる() = runBlocking {
        withTimeout(5_000) {
            val qwen = FakeQwen()
            val cohere = FakeCohere()
            qwen.load().use { first ->
                val cancelled = async(start = CoroutineStart.UNDISPATCHED) { cohere.load() }
                val next = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { cohere.load() }
                assertFalse(cancelled.isCompleted)
                assertFalse(next.isCompleted)
                cancelled.cancelAndJoin()
                first.close()
                next.await().close()
            }
            assertEquals(1, cohere.loads)
            assertEquals(listOf(7L), cohere.freed)
            assertFalse(cohere.live)
        }
    }

    @Test fun 引き渡し前の取消でCohereを解放し次を載せられる() = runBlocking {
        withTimeout(5_000) {
            val cohere = FakeCohere()
            val cancelled = async {
                cohere.load { currentCoroutineContext().cancel() }
            }
            cancelled.join()
            assertTrue(cancelled.isCancelled)
            assertEquals(listOf(7L), cohere.freed)
            assertFalse(cohere.live)
            cohere.load().close()
            assertEquals(2, cohere.loads)
            assertEquals(listOf(7L, 7L), cohere.freed)
        }
    }

    @Test fun closeは進行中の要求を終えてから解放し以後の要求を拒む() = runBlocking {
        withTimeout(5_000) {
            val cohere = FakeCohere(BlockingCompute())
            val recognizer = cohere.load()
            lateinit var inFlight: Deferred<Recognition>
            val completedAtFree = mutableListOf<Boolean>()
            cohere.onFree = { completedAtFree += inFlight.isCompleted }
            inFlight = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                recognizer.transcribe(floatArrayOf(0.1f), null, RecognitionPriority.PARTIAL)
            }
            recognizer.close()
            assertTrue(inFlight.isCancelled)
            assertTrue(inFlight.isCompleted)
            assertEquals(listOf(7L), cohere.freed)
            assertEquals(listOf(true), completedAtFree)
            assertTrue(runCatching {
                recognizer.transcribe(floatArrayOf(0.1f), null, RecognitionPriority.PARTIAL)
            }.exceptionOrNull() is IllegalStateException)
            assertTrue(runCatching {
                recognizer.transcribe(FloatArray(0), null, RecognitionPriority.PARTIAL)
            }.exceptionOrNull() is IllegalStateException)
            recognizer.close()
            assertEquals(listOf(7L), cohere.freed)
            val qwen = FakeQwen()
            qwen.load().close()
            assertFalse(qwen.live)
        }
    }

    private class FakeQwen {
        var loads = 0
            private set
        var live = false
            private set

        suspend fun load(afterLoad: suspend () -> Unit = {}): QwenAudioRecognizer = QwenAudioRecognizer.loadExclusive {
            assertFalse(live)
            live = true
            loads++
            val session = QwenAudioSession(ProcessCompute, false, 1, 1, 1L, { error("読み直しは試験の対象外") }) {
                assertTrue(live)
                live = false
            }
            val recognizer = QwenAudioRecognizer(session)
            afterLoad()
            recognizer to Unit
        }.first
    }

    /** 貸出で止まり続ける。close からの取消で終わることを確かめる。 */
    private class BlockingCompute : ComputeResources {
        override suspend fun selectThreads(benchmark: ThreadBenchmark, requested: Int, gpu: Boolean, capacity: Int, reserved: Int) = requested
        override suspend fun <T> borrow(gpu: Boolean, threads: Int, work: ComputeWork,
            action: suspend (Int, () -> Boolean) -> T): T = awaitCancellation()
    }

    private class FakeCohere(private val compute: ComputeResources = ProcessCompute) {
        var loads = 0
            private set
        var live = false
            private set
        val freed = mutableListOf<Long>()
        var onFree: () -> Unit = {}

        suspend fun load(afterLoad: suspend () -> Unit = {}): CohereAudioRecognizer = CohereAudioRecognizer.loadExclusive {
            assertFalse(live)
            live = true
            loads++
            val recognizer = CohereAudioRecognizer(7L, 1, { handle ->
                assertTrue(live)
                live = false
                freed += handle
                onFree()
            }, compute)
            afterLoad()
            recognizer to Unit
        }.first
    }
}
