package app.plamotranslate

import app.plamotranslate.pipeline.compute.ComputeWork
import app.plamotranslate.pipeline.compute.ThreadBenchmark
import app.plamotranslate.llm.ProcessCompute
import app.plamotranslate.ocr.OcrCompute
import app.plamotranslate.ocr.OcrLoad
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import app.plamotranslate.tts.TtsCompute

internal object AndroidCpuCompute : OcrCompute, TtsCompute {
    private val paddleWork = ComputeWork(name = OCR_NAME)
    override suspend fun <T> measured(component: String, version: String, directory: java.io.File,
        sample: suspend (Int) -> Long, action: suspend (Int) -> T): T {
        val benchmark = ThreadBenchmark(ThreadBenchmark.Purpose.SpeechSynthesis, component, version, directory.resolve("thread-profiles"), sample)
        val work = ComputeWork(name = component, benchmark = benchmark)
        return ProcessCompute.borrow(false, work = work) { n, _ -> action(n) }
    }

    override suspend fun <T> read(load: OcrLoad, action: suspend (Int) -> T): T = withContext(Dispatchers.Default) {
        // PP-OCR の検出と行認識は内部で並列計算する。ML Kit だけなら、翻訳中も空きで開始する。
        val work = if (load.usesPaddle) paddleWork else ComputeWork.ImageReading
        val requested = if (load.usesPaddle) Int.MAX_VALUE else load.mlKitCalls
        ProcessCompute.borrow(false, requested, work) { count, _ -> action(count) }
    }
}

internal val OCR_NAME = ComputeWork.ImageReading.name
