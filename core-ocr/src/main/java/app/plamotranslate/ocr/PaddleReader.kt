package app.plamotranslate.ocr

import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.Rect
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ensureActive
import java.io.File

/**
 * PP-OCR の認識器。検出（[PaddleDetector]）を1回動かし、見つけた行ごとに、求められた認識器（[PaddleRecognizer]）を当てる。
 * 1行読むごとに取り消されていないかを確かめ、取り消されたらそこでやめる。
 */
internal class PaddleReader(
    private val detector: PaddleDetector,
    private val dir: File,
    private val threads: Int,
) : LineReader {
    private val recognizers = mutableMapOf<Source, PaddleRecognizer>()
    private val attempted = mutableSetOf<Source>()
    val sources: Set<Source> get() = recognizers.keys

    /** 画像は1枚ずつ受け付ける。必要になったモデルだけを開き、失敗した場合は ML Kit の読みを残す。 */
    fun prepare(wanted: Set<Source>) {
        for ((source, files) in PaddleModels.recognizers) {
            if (source !in wanted || !attempted.add(source)) continue
            val recognizer = runCatching {
                options(1).use { PaddleRecognizer.load(File(dir, files.model), File(dir, files.dict), it) }
            }.getOrNull()
            if (recognizer != null) recognizers[source] = recognizer
        }
    }

    override suspend fun read(
        bitmap: Bitmap,
        wanted: Set<Source>,
        language: OcrLanguage,
        trace: Boolean,
    ): LineReading = coroutineScope {
        val use = recognizers.filterKeys { it in wanted }
        if (use.isEmpty()) return@coroutineScope LineReading(emptyMap())
        var detSize: String? = null
        val onInputSize: ((Int, Int) -> Unit)? = if (trace) {
            { w, h -> detSize = "${w}x${h}" }
        } else null
        val boxes = detector.detect(bitmap, onInputSize)
        // 検出は画像全体を並列計算し、認識は同じセッションで複数行を1本ずつ処理する。
        // 処理が終わった順でなく、検出順で候補を渡す。
        val lines = use.mapValues { (source, recognizer) ->
            val collectHan = ChineseOcrText.applies(language, source)
            val next = AtomicInteger()
            val cache = recognizer.newPage(collectHan)
            val result = arrayOfNulls<Candidate>(boxes.size)
            List(minOf(threads, boxes.size)) {
                async {
                    while (true) {
                        ensureActive()
                        val index = next.getAndIncrement()
                        val box = boxes.getOrNull(index) ?: break
                        val recognized = recognizer.recognize(bitmap, box, cache)
                        if (recognized == null && !trace) continue
                        result[index] = Candidate(
                            recognized?.text.orEmpty(), if (trace) Rect(box) else box,
                            source, recognized?.confidence, recognized?.hanAlternatives,
                        )
                    }
                }
            }.awaitAll()
            result.filterNotNull()
        }
        LineReading(lines, detSize = detSize)
    }

    override fun close() {
        detector.close()
        recognizers.values.forEach { it.close() }
    }

    companion object {
        private fun options(threads: Int) = OrtSession.SessionOptions().apply { setIntraOpNumThreads(threads) }

        fun load(dir: File, threads: Int): PaddleReader? {
            val detector = runCatching {
                options(threads).use { PaddleDetector.load(File(dir, PaddleModels.DETECTOR), it) }
            }.getOrNull() ?: return null
            return PaddleReader(detector, dir, threads)
        }
    }
}
