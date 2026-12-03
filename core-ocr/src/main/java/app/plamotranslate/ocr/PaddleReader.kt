package app.plamotranslate.ocr

import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.Rect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

/**
 * PP-OCR の認識器。検出（[PaddleDetector]）を1回動かし、見つけた行ごとに、求められた認識器（[PaddleRecognizer]）を当てる。
 * 1行読むごとに取り消されていないかを確かめ、取り消されたらそこでやめる。
 */
internal class PaddleReader(
    private val detector: PaddleDetector,
    private val recognizers: Map<Source, PaddleRecognizer>,
) : LineReader {
    override val sources: Set<Source> = recognizers.keys
    override val heavy = true

    override suspend fun read(
        bitmap: Bitmap,
        wanted: Set<Source>,
        language: OcrLanguage,
        trace: Boolean,
    ): LineReading = withContext(Dispatchers.Default) {
        val use = recognizers.filterKeys { it in wanted }
        if (use.isEmpty()) return@withContext LineReading(emptyMap())
        var detSize: String? = null
        val onInputSize: ((Int, Int) -> Unit)? = if (trace) {
            { w, h -> detSize = "${w}x${h}" }
        } else null
        val boxes = detector.detect(bitmap, onInputSize)
        val lines = use.keys.associateWith { mutableListOf<Candidate>() }
        for (box in boxes) {
            for ((source, recognizer) in use) {
                coroutineContext.ensureActive()
                val collectHanAlternatives = ChineseOcrText.applies(language, source)
                val recognized = recognizer.recognize(bitmap, box, collectHanAlternatives)
                if (recognized == null && !trace) continue
                // 診断では認識器ごとの候補を Rect の参照で区別する。
                val bounds = if (trace) Rect(box) else box
                lines.getValue(source) += Candidate(
                    recognized?.text.orEmpty(), bounds, source, recognized?.confidence, recognized?.hanAlternatives,
                )
            }
        }
        LineReading(lines, detSize = detSize)
    }

    override fun close() {
        detector.close()
        recognizers.values.forEach { it.close() }
    }

    companion object {
        /**
         * [dir]（端末の `files/models/ocr/`）にあるモデルから作る。ファイルの並びは [PaddleModels]。
         * 読めない認識器だけを外し（壊れたモデルが、ほかの認識器を道連れにしない）、検出か認識器が1つも無ければ null（ML Kit だけで動く）。
         */
        fun load(dir: File, threads: Int = 4): PaddleReader? {
            val options = OrtSession.SessionOptions().apply { setIntraOpNumThreads(threads) }
            val detector = runCatching { PaddleDetector.load(File(dir, PaddleModels.DETECTOR), options) }.getOrNull() ?: return null
            val recognizers = PaddleModels.recognizers.mapNotNull { (source, files) ->
                runCatching { PaddleRecognizer.load(File(dir, files.model), File(dir, files.dict), options) }.getOrNull()
                    ?.let { source to it }
            }.toMap()
            if (recognizers.isEmpty()) {
                detector.close()
                return null
            }
            return PaddleReader(detector, recognizers)
        }
    }
}
