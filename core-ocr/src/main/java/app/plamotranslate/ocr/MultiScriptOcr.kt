package app.plamotranslate.ocr

import android.graphics.Bitmap
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.File

/**
 * 文字認識が計算資源を借りる口。ML Kit はスレッド数を指定できないので、文字認識の1回分（並べて動かす認識器すべて）で
 * プロセスの CPU の予算を全部借りる。中の認識器はその間だけ並列に動かす。
 */
interface OcrCompute {
    suspend fun <T> exclusive(action: suspend (CoroutineDispatcher) -> T): T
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

    private val readers = lazy {
        val paddle = paddleDir?.let { runCatching { PaddleReader.load(it) }.getOrNull() }
        listOfNotNull(
            paddle,
            MlKitReader(Source.MLKIT_ZH, TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()), keepGlyphs = true),
            MlKitReader(Source.MLKIT_JA, TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())),
            MlKitReader(Source.MLKIT_KO, TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())),
            MlKitReader(Source.MLKIT_LATIN, TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)),
        )
    }

    /** PP-OCR で読める認識器の一覧（評価・ログ用）。 */
    suspend fun paddleSources(): Set<String> = compute.exclusive {
        readers.value.filterIsInstance<PaddleReader>().flatMap { it.sources }.map { it.name }.toSet()
    }

    override suspend fun recognize(bitmap: Bitmap, language: OcrLanguage): List<OcrLine> =
        recognize(bitmap, language, DEFAULT_PADDLE_KO_MIN_CONFIDENCE)

    suspend fun recognize(
        bitmap: Bitmap,
        language: OcrLanguage,
        paddleKoMinConfidence: Float = DEFAULT_PADDLE_KO_MIN_CONFIDENCE,
    ): List<OcrLine> = compute.exclusive { dispatcher ->
        read(dispatcher, bitmap, language, Recognizers.of(language), paddleKoMinConfidence)
    }

    /**
     * 白縁取り・白抜きの文字にも強く読む（画面翻訳の動く画面のモード。[OutlinedText]）。元の画像と、RGBの最小値を取った画像を
     * 並べて読み、行ごとに崩れの少ない方を採る。文字認識が1回分多くかかる。最小値の画像には重い認識器（PP-OCR）を使わない。
     */
    suspend fun recognizeOutlined(
        bitmap: Bitmap,
        language: OcrLanguage,
        paddleKoMinConfidence: Float = DEFAULT_PADDLE_KO_MIN_CONFIDENCE,
    ): List<OcrLine> = compute.exclusive { dispatcher ->
        readOutlined(dispatcher, bitmap, language, paddleKoMinConfidence)
    }

    /** 画面上のデバッグ表示向けに、認識器ごとの候補と最終行を返す。 */
    suspend fun recognizeWithTrace(
        bitmap: Bitmap,
        language: OcrLanguage,
        outlined: Boolean = false,
        paddleKoMinConfidence: Float = DEFAULT_PADDLE_KO_MIN_CONFIDENCE,
    ): OcrTraceResult = compute.exclusive { dispatcher ->
        val original = OcrPassTrace(paddleKoMinConfidence)
        val alternate = if (outlined) OcrPassTrace(paddleKoMinConfidence) else null
        val lines = if (outlined) {
            readOutlined(dispatcher, bitmap, language, paddleKoMinConfidence, original, alternate)
        } else {
            read(dispatcher, bitmap, language, Recognizers.of(language), paddleKoMinConfidence, trace = original)
        }
        OcrTraceResult(
            lines,
            buildList {
                original.appendCandidates(this, lines)
                alternate?.appendCandidates(this, lines, labelSuffix = "・白縁")
            },
            original.detSize,
        )
    }

    private suspend fun readOutlined(
        dispatcher: CoroutineDispatcher,
        bitmap: Bitmap,
        language: OcrLanguage,
        paddleKoMinConfidence: Float,
        originalTrace: OcrPassTrace? = null,
        alternateTrace: OcrPassTrace? = null,
    ): List<OcrLine> = coroutineScope {
        val use = Recognizers.of(language)
        // 束ねた後のブロックで比べると、言語の違う行が一緒に束ねられて比べられなかった（2026-11-12）ので、行ごとに比べる
        val primary = async { read(dispatcher, bitmap, language, use, paddleKoMinConfidence, trace = originalTrace) }
        val variant = async(dispatcher) {
            val white = OutlinedText.whiteness(bitmap)
            try {
                read(dispatcher, white, language, use, paddleKoMinConfidence, light = true, trace = alternateTrace)
            } finally {
                white.recycle()
            }
        }
        OutlinedText.pick(primary.await(), variant.await())
    }

    /** [light] なら重い認識器（[LineReader.heavy]）を使わない。 */
    private suspend fun read(
        dispatcher: CoroutineDispatcher,
        bitmap: Bitmap,
        language: OcrLanguage,
        use: Set<Source>,
        paddleKoMinConfidence: Float,
        light: Boolean = false,
        trace: OcrPassTrace? = null,
    ): List<OcrLine> = coroutineScope {
        val readings = readers.value.filter { r -> r.sources.any { it in use } && !(light && r.heavy) }
            .map { reader ->
                async(dispatcher) {
                    if (trace != null) reader.readForTrace(bitmap, use) else reader.read(bitmap, use)
                }
            }
            .awaitAll()
        val combined = readings.fold(mapOf<Source, List<Candidate>>()) { acc, r -> acc + r.lines }
        val lines = BlockMerger.merge(
            read = combined,
            glyphs = readings.flatMap { it.glyphs },
            paddleKoMinConfidence = paddleKoMinConfidence,
            language = language,
        )
        if (trace != null) trace.record(lines, combined, readings.firstNotNullOfOrNull { it.detSize })
        lines
    }

    override fun close() {
        if (readers.isInitialized()) readers.value.forEach { it.close() }
    }
}

/**
 * 原文の言語ごとに動かす認識器の組（docs/設計/画面翻訳.md「原文の言語の指定」）。
 * 言語を決めると要らない認識器を止めるので速い（韓国語の漫画1ページ4.0秒→2.0秒、2026-11-05）。
 *
 * - 中国語：PP-OCR 漫画用（縦書き）＋ML Kit 中国語（横書き・ラテン文字）。
 * - 韓国語：PP-OCR 韓国語＋ML Kit 韓国語（PP-OCR 漫画用は韓国語を読めない）。PP-OCR 韓国語は飾り文字に強く、ML Kit は字の間の空白を保つ。
 *   PP-OCR 韓国語は自動には入れない（中国語・日本語の行の選び方に効くので、評価の画面で前後を比べてから）。
 * - 日本語（カメラ翻訳で訳す先を日本語以外にしたとき）：PP-OCR 漫画用（縦書き）＋ML Kit 日本語（横書き・英数字）。
 * - ラテン文字（英語・フランス語・ベトナム語など）：ML Kit 英字だけ（英語の漫画の手書き風の大文字を、中国語の認識器は読み違えた。2026-11-06評価）。
 * - 自動：PP-OCR 漫画用と ML Kit の4つ。日本語の認識器は、日本語の行を見分けて訳さないために使う。
 */
internal object Recognizers {
    fun of(language: OcrLanguage): Set<Source> = when (language) {
        OcrLanguage.AUTO -> setOf(Source.PADDLE_ZH_JA, Source.MLKIT_ZH, Source.MLKIT_JA, Source.MLKIT_KO, Source.MLKIT_LATIN)
        OcrLanguage.CHINESE -> setOf(Source.PADDLE_ZH_JA, Source.MLKIT_ZH)
        OcrLanguage.KOREAN -> setOf(Source.MLKIT_KO, Source.PADDLE_KO)
        OcrLanguage.LATIN -> setOf(Source.MLKIT_LATIN)
        OcrLanguage.JAPANESE -> setOf(Source.PADDLE_ZH_JA, Source.MLKIT_JA)
    }
}
