package app.plamotranslate.llm

import app.plamotranslate.pipeline.compute.ComputeResources
import app.plamotranslate.pipeline.compute.ComputeWork
import app.plamotranslate.pipeline.compute.ThreadBenchmark
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class GgufAudioSessionTest {
    @Test fun 試走と予算の変化で本数を変えても認識器は同じものを使う() = runBlocking {
        var budget = 8
        val compute = object : ComputeResources {
            override suspend fun selectThreads(benchmark: ThreadBenchmark, requested: Int, gpu: Boolean, capacity: Int, reserved: Int) = requested
            override suspend fun <T> borrow(gpu: Boolean, threads: Int, work: ComputeWork,
                action: suspend (Int, () -> Boolean) -> T) = action(minOf(threads, budget)) { false }
        }
        val released = mutableListOf<Long>()
        val session = GgufAudioSession(compute, false, 1, 9L, released::add)
        suspend fun count() = session.use(ComputeWork.Regular) { handle, threads ->
            assertEquals(9L, handle)
            threads
        }
        assertEquals(1, count())
        session.configure(4)
        assertEquals(4, count())
        budget = 2
        assertEquals(2, count())
        budget = 8
        assertEquals(4, count())
        assertEquals(emptyList<Long>(), released)
        session.close()
        session.close()
        assertEquals(listOf(9L), released)
    }
}
