package app.plamotranslate.screen

import app.plamotranslate.models.TranslationModel
import app.plamotranslate.pipeline.screen.SceneProfile
import android.graphics.Bitmap
import android.graphics.Rect
import app.plamotranslate.llm.Language
import app.plamotranslate.ocr.OcrCandidateTrace
import app.plamotranslate.ocr.OcrLanguage
import app.plamotranslate.ocr.OcrLine
import app.plamotranslate.overlay.TextBlock
import app.plamotranslate.overlay.TranslationTarget
import app.plamotranslate.overlay.groupLines
import app.plamotranslate.overlay.recognizers
import app.plamotranslate.overlay.selectTargets
import app.plamotranslate.overlay.skipReason
import app.plamotranslate.pipeline.layout.Grouping
import app.plamotranslate.pipeline.screen.ScreenSettings
import app.plamotranslate.pipeline.screen.Thumb
import app.plamotranslate.pipeline.translation.TranslationStream
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

/*
 * 1回の翻訳（セッション）のデータ（docs/設計/画面翻訳.md「工程とデータ」）。データは1方向に流れ、2種類に分ける。
 * - 前提（ScreenFrame）：撮れたときに1度だけ作る変わらない値。どの工程も読むだけ。
 * - 工程の結果（PageLayout・TranslationRun）：各工程が1度だけ Work に置き、後の工程は読むだけ。
 * 撮影画像は寿命のある資源なので、前提に入れず Work が持ち、枠を決めたら捨てる。
 * 状態遷移（ScreenSession）は番号だけを持ち、データはここにある。どれもメインスレッドだけで触る。
 */

/** 1回の翻訳で使う工程の中身。撮るときに1度だけ、メニューの設定から作る（[of]）。セッションの間は変えない。 */
internal data class LayoutChoice(
    /** 原文の言語。null は自動（翻訳モデルが原文から判定する）。 */
    val source: Language?,
    val outlined: Boolean,
    val grouping: Grouping,
    val fitBubbles: Boolean,
) {
    /** 動かす認識器の組。原文の言語から決まり、自動ならすべて（docs/設計/画面翻訳.md「原文の言語の指定」）。 */
    val ocrLanguage: OcrLanguage get() = source.recognizers

    companion object {
        /**
         * 原文の言語と工程の中身の組、場面の設定 [scene] から作る。[scene] は撮り方と判定器に使っているもの（サービスが
         * 設定を変えたときに作り直す1つ）を渡し、ここで設定から作り直さない（2つの場面の設定が食い違わないように）。
         */
        fun of(source: Language?, settings: ScreenSettings, scene: SceneProfile) =
            LayoutChoice(source, scene.outlinedText, settings.grouping, settings.fit)
    }
}

/** 1回の翻訳の前提（変わらない値）。 */
internal class ScreenFrame(
    /** 判定Bの基準（撮った画面のグリッド）。 */
    val reference: Thumb,
    /** 重ねた枚数（1なら重ねていない）と、撮るのにかかった時間。 */
    val frames: Int,
    val captureMillis: Long,
    /** 撮った画面の大きさ。 */
    val width: Int,
    val height: Int,
    /** 撮ったときのステータスバーの高さ（px）。これより上の単位は訳さない。 */
    val statusBar: Int,
    val choice: LayoutChoice,
) {
    val size: String get() = "${width}x$height"
}

/**
 * 画面上のデバッグ表示（[ScreenDebugOverlay]）に渡す1回分の途中経過。
 * メモリ上だけに保持し、表示を消すか次の撮影を始めると破棄する（ファイルやログには残さない）。
 */
internal data class ScreenDebugUnit(
    val block: TextBlock,
    val skipReason: String?,
    val drawnRect: Rect?,
    val expanded: Boolean,
    val lineIndices: List<Int>,
    val segmentIndex: Int?,
)

internal data class ScreenDebugData(
    val detSize: String?,
    val candidates: List<OcrCandidateTrace>,
    val lines: List<OcrLine>,
    val units: List<ScreenDebugUnit>,
) {
    val candidateLines = matchDebugCandidates(lines, candidates)
}

/** 読む・まとめる・選ぶ・枠を決める工程の結果。 */
internal class PageLayout(
    val lines: Int,
    val units: Int,
    val targets: List<TranslationTarget>,
    val ocrMillis: Long,
    val ocrWaitMillis: Long,
    val error: String?,
    val debug: ScreenDebugData? = null,
) {
    companion object {
        /**
         * 読んだ行から、まとめる・選ぶ・枠を決める工程を続けて行う。前提 [frame] と撮影画像 [image] は読むだけ。
         * 判断は中核（まとめ方・占めてよい範囲）と overlay（選ぶ・枠を決める）にあり、ここは順番だけを持つ。
         */
        fun of(
            frame: ScreenFrame,
            image: Bitmap,
            lines: List<OcrLine>,
            ocrMillis: Long,
            ocrWaitMillis: Long,
            error: String?,
            candidates: List<OcrCandidateTrace>? = null,
            detSize: String? = null,
            drawnRects: ((TranslationTarget) -> Rect)? = null,
        ): PageLayout {
            val choice = frame.choice
            // 同じ範囲に単位があっても、OCR の行は実際にグルーピングした単位に結び付ける。
            val members = candidates?.let { java.util.IdentityHashMap<TextBlock, List<Int>>() }
            val units = groupLines(lines, choice.grouping, frame.width, frame.height,
                onGroup = members?.let { groups -> { block, indices -> groups[block] = indices } },
            )
            val targets = selectTargets(units, image, frame.statusBar, SCREEN_TARGET, fitBubbles = choice.fitBubbles)
            val debug = candidates?.let { raw ->
                val targetIndices = java.util.IdentityHashMap<TextBlock, Int>()
                targets.forEachIndexed { i, target -> targetIndices[target.block] = i }
                val debugUnits = units.map { block ->
                    val index = targetIndices[block]
                    val hit = index?.let(targets::get)
                    val reason = if (hit != null) null else block.skipReason(frame.statusBar, SCREEN_TARGET)
                    ScreenDebugUnit(
                        block = block,
                        skipReason = reason,
                        drawnRect = hit?.let { t -> drawnRects?.invoke(t) ?: t.slot.rect },
                        expanded = hit?.slot?.bubble == true,
                        lineIndices = members?.getValue(block).orEmpty(),
                        segmentIndex = index,
                    )
                }
                ScreenDebugData(
                    detSize = detSize,
                    candidates = raw,
                    lines = lines,
                    units = debugUnits,
                )
            }
            return PageLayout(lines.size, units.size, targets, ocrMillis, ocrWaitMillis, error, debug)
        }
    }
}

/** 訳す工程の結果。[stats] はストリームを閉じるまで増える。 */
internal class TranslationRun(val startedAt: Long, private val stream: TranslationStream) {
    var stats: TranslationStream.Stats? = null

    /** 訳したモデルの名前（ストリームが訳し始めたときのモデル。閉じた後に分かる）。 */
    val model: String
        get() = stats?.model?.let { origin -> TranslationModel.entries.firstOrNull { it.origin == origin }?.label } ?: "モデル不明"

    /** 閉じたか。閉じた後に届いた更新は、流し込む工程が捨てる。 */
    var closed = false
        private set

    /** 翻訳のストリームを閉じる（訳し終えた・失敗した・取り消した）。1回だけ効く。 */
    fun close() {
        if (closed) return
        closed = true
        stats = stream.stats
        stream.close()
    }
}

/**
 * 1回の翻訳の作業と、工程ごとの結果。結果は工程ごとの入口からしか書けず、2度は書けない（[captured]・[laidOut]・[translating]）。
 */
internal class Work(val session: Int, val startedAt: Long, parent: Job) {
    /** 撮影の開始から最初に空でない訳を枠へ渡すまで。 */
    var firstTextMillis: Long? = null
    val job: CompletableJob = SupervisorJob(parent)

    /**
     * 撮影画像。撮る工程が置き、読む工程が受け取って（[takeImage]）持ち主になり、使い終えたら解放する。
     * 受け取られる前に取り消したら、[release] が解放する（読む途中の画像を、読んでいる認識器から取り上げない）。
     */
    private var image: Bitmap? = null
    var frame: ScreenFrame? = null
        private set
    var page: PageLayout? = null
        private set
    var run: TranslationRun? = null
        private set

    /** 撮る工程の結果を置く。 */
    fun captured(image: Bitmap, frame: ScreenFrame) {
        check(this.frame == null) { "前提は1度だけ作る" }
        this.image = image
        this.frame = frame
    }

    /** 読む工程が撮影画像を受け取る。受け取った側が解放する。2度目は null。 */
    fun takeImage(): Bitmap? = image.also { image = null }

    /** 読む〜枠を決める工程の結果を置く。 */
    fun laidOut(page: PageLayout) {
        check(this.page == null) { "枠を決める工程の結果は1度だけ置く" }
        this.page = page
    }

    /** 訳す工程の結果を置く。 */
    fun translating(run: TranslationRun) {
        check(this.run == null) { "訳す工程の結果は1度だけ置く" }
        this.run = run
    }

    /** 作業を取り消し、まだ受け取られていない撮影画像を捨てる。 */
    fun release() {
        job.cancel()
        image?.recycle()
        image = null
    }
}
