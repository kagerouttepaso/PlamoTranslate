package app.plamotranslate.ocr

import android.graphics.Bitmap
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.File

/** 貸出中はバックグラウンドで処理し、同時に走らせてよい認識器の数を受け取る。 */
interface OcrCompute {
    suspend fun <T> read(load: OcrLoad, action: suspend (Int) -> T): T
}

/**
 * 原文の言語で決めた認識器を並列に動かし（CPU は文字認識の1回分でまとめて借りる。[OcrCompute]）、行ごとに文字種に合う読みを選んでまとめる（docs/設計/画面翻訳.md「読む流れ」）。
 * このクラスは流れの順番だけを持つ。認識器は [LineReader]、行の選び方とまとめ方は [BlockMerger]、言語ごとの認識器の組は [Recognizers]。
 *
 * - ML Kitの中国語・日本語・韓国語・英字の認識器（横書き）。
 * - [paddleDir]（`files/models/ocr/`）に PP-OCR のモデルがあれば、その認識器も動かす（[PaddleReader]）。
 *
 * 返すのは1行ずつの読み取り（[OcrLine]）。吹き出し・段落にまとめるのは呼ぶ側（中核の `LineGrouper`）。
 */
class MultiScriptOcr(private val paddleDir: File? = null, private val compute: OcrCompute) : OcrEngine {
    companion object {
        const val DEFAULT_PADDLE_KO_MIN_CONFIDENCE = ChoicePolicy.PADDLE_KO_MIN_CONFIDENCE
    }

    private val readers = mapOf(
        Source.MLKIT_ZH to lazy { MlKitReader(Source.MLKIT_ZH, TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()), keepGlyphs = true) },
        Source.MLKIT_JA to lazy { MlKitReader(Source.MLKIT_JA, TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())) },
        Source.MLKIT_KO to lazy { MlKitReader(Source.MLKIT_KO, TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())) },
        Source.MLKIT_LATIN to lazy { MlKitReader(Source.MLKIT_LATIN, TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)) },
    )
    private val available = lazy {
        val dir = paddleDir ?: return@lazy emptySet()
        if (!File(dir, PaddleModels.DETECTOR).isFile) return@lazy emptySet()
        PaddleModels.recognizers.filterValues { File(dir, it.model).isFile && File(dir, it.dict).isFile }.keys
    }
    private var paddle: PaddleReader? = null
    private var paddleThreads = 0
    private val gate = ReaderSession {
        paddle?.close()
        paddle = null
        readers.values.filter { it.isInitialized() }.forEach { it.value.close() }
    }

    private suspend fun <T> use(plan: OcrPlan, block: suspend (Int) -> T): T = gate.read {
        compute.read(plan.load) { limit ->
            if (plan.load.usesPaddle) {
                val count = PaddleModels.threads(limit)
                if (paddleThreads != count) {
                    paddle?.close()
                    paddle = PaddleReader.load(checkNotNull(paddleDir), count)
                    paddleThreads = count
                }
                paddle?.prepare(plan.primary)
            }
            block(limit)
        }
    }

    private fun plan(language: OcrLanguage, outlined: Boolean) =
        OcrPlan(language, Recognizers.of(language).any { it in available.value }, outlined)

    /** 評価時も、選択した言語に必要なモデルだけを準備する。 */
    suspend fun prepare(language: OcrLanguage): Set<String> {
        val plan = plan(language, false)
        return use(plan) {
            if (plan.load.usesPaddle) paddle?.sources.orEmpty().map { it.name }.toSet() else emptySet()
        }
    }

    override suspend fun readPage(bitmap: Bitmap, language: OcrLanguage, outlined: Boolean, confidence: Float,
                         trace: Boolean): OcrTraceResult {
        val plan = plan(language, outlined)
        return use(plan) { limit ->
            val slots = OcrSlots(limit, if (plan.load.usesPaddle && paddle != null) paddleThreads else 0)
            val original = if (trace) OcrPassTrace(confidence) else null
            val alternate = if (trace && outlined) OcrPassTrace(confidence) else null
            suspend fun primary() = read(slots, bitmap, language, plan.primary, confidence, original)
            val lines = if (!outlined) primary() else coroutineScope {
                val first = async { primary() }
                val white = OutlinedText.whiteness(bitmap)
                val second = try {
                    read(slots, white, language, plan.light, confidence, alternate)
                } finally {
                    white.recycle()
                }
                OutlinedText.pick(first.await(), second)
            }
            val candidates = if (original == null) emptyList() else buildList {
                original.appendCandidates(this, lines)
                alternate?.appendCandidates(this, lines, labelSuffix = "・白縁")
            }
            OcrTraceResult(lines, candidates, original?.detSize)
        }
    }

    private suspend fun read(slots: OcrSlots, bitmap: Bitmap, language: OcrLanguage, use: Set<Source>,
                             confidence: Float, trace: OcrPassTrace?): List<OcrLine> = coroutineScope {
        val active = buildList<LineReader> {
            if (use.any { it in PaddleModels.recognizers }) paddle?.let { add(it) }
            for ((source, reader) in readers) if (source in use) add(reader.value)
        }
        suspend fun runReader(reader: LineReader) = slots.run(reader === paddle) {
            reader.read(bitmap, use, language, trace != null)
        }
        val readings = if (active.size == 1) listOf(runReader(active.single()))
            else active.map { reader -> async { runReader(reader) } }.awaitAll()
        val combined = buildMap { readings.forEach { putAll(it.lines) } }
        val lines = BlockMerger.merge(combined, readings.flatMap { it.glyphs }, confidence, language)
        trace?.record(lines, combined, readings.firstNotNullOfOrNull { it.detSize })
        lines
    }

    override fun close() = gate.close()
}
