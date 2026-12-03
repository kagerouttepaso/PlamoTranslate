package app.plamotranslate.ocr

import android.graphics.Rect

/**
 * 1つの認識器が返した1行（縦書きなら1列）。[bounds] は撮影画像の座標。
 * [source] と [confidence] は認識器から来た行だけが持つ（束ね直すときの行は持たない）。
 * [hanAlternatives] は仮名を読んだ位置（UTF-16 のオフセット）ごとの、CTC 上位の漢字。
 */
internal data class Candidate(
    val text: String,
    val bounds: Rect,
    val source: Source? = null,
    val confidence: Float? = null,
    val hanAlternatives: Map<Int, List<Int>>? = null,
)

/**
 * 認識器ごとの行を、行ごとに文字種に合うものを選んで1つにする（docs/設計/画面翻訳.md「行の選び方とまとめ方」）。
 *
 * 処理の順番：
 * 1. 縦書きの行を先に採る。縦書きを読める認識器（[Source.readsVertical]）があればその行を採り、無ければ ML Kit 中国語の
 *    1文字ずつの位置から列を組み直す（[VerticalColumns]）。その範囲に重なるほかの行（縦書きを横に読み違えた行）は捨てる。
 * 2. 残りの行を、位置が重なるものどうしで突き合わせ（[LineGroup]）、[LineChoice] に1つ選ばせる。
 * 3. 選んだ行を読み順に並べる。吹き出し・段落にまとめるのは、読む工程の後（中核の `LineGrouper`）。
 *
 * 段落ごとに選ぶと、日本語の解説に韓国語の引用が混ざった段落で、片方の言語が崩れた文字列になった
 * （2026-11-05実機）。そのため行ごとに選ぶ。
 *
 * 認識器の能力は [Source]、採る方針（確信度の下限・優先順）は [ChoicePolicy] が持つ。
 */
internal object BlockMerger {
    /** 同じ位置の行を、認識器ごとに読んだ版。 */
    private class LineGroup(val bounds: Rect) {
        val versions = mutableMapOf<Source, Candidate>()

        fun pick(): Candidate {
            val readings = versions.map { (source, c) -> c.reading(source) }
            return versions.getValue(LineChoice.choose(readings).source)
        }
    }

    /**
     * [read] は認識器ごとの行。動かさなかった認識器は入れない。採ってよい行（[ChoicePolicy.accepts]）だけをここで残す。
     * [glyphs] は1文字ずつの位置（[Source.buildsColumns] の認識器のもの）で、縦書きを読める認識器が無いときに列を組み直すのに使う。
     */
    fun merge(
        read: Map<Source, List<Candidate>>,
        glyphs: List<Glyph> = emptyList(),
        paddleKoMinConfidence: Float = ChoicePolicy.PADDLE_KO_MIN_CONFIDENCE,
        language: OcrLanguage,
    ): List<OcrLine> {
        val lines = read.mapValues { (source, list) ->
            list.filter { ChoicePolicy.accepts(source, it.text, it.confidence, paddleKoMinConfidence) }
        }
        // 縦書きを読める認識器の行を先に採る。確信度が低く、韓国語の行と重なる範囲は韓国語の行に譲る
        val koreanLines = lines.flatMap { (source, list) -> list.filter { ChoicePolicy.isKoreanLine(it.reading(source)) } }
        val verticalSources = lines.keys.filter { it.readsVertical }
        val claimed = verticalSources.associateWith { source ->
            lines.getValue(source).filter { v ->
                !ChoicePolicy.yieldsToKorean(v.reading(source)) || koreanLines.none { overlaps(it.bounds, v.bounds) }
            }
        }
        // 縦書きを読める認識器が無いときだけ、1文字ずつの位置から縦書きの列を組み直す
        val columnSource = Source.entries.firstOrNull { it.buildsColumns && it in lines }
        val columns = if (verticalSources.isEmpty() && columnSource != null) {
            VerticalColumns.build(glyphs).map { it.copy(source = columnSource) }
        } else {
            emptyList()
        }
        val covered = claimed.values.flatten() + columns
        // 採用した行の範囲に重なるほかの行（縦書きを横に読み違えた行など）は捨てる
        fun outside(list: List<Candidate>) = list.filter { c -> covered.none { overlaps(c.bounds, it.bounds) } }

        val groups = mutableListOf<LineGroup>()
        for (source in Source.entries) {
            val list = when {
                source in claimed -> claimed.getValue(source)
                source == columnSource -> columns + outside(lines[source].orEmpty())
                else -> outside(lines[source].orEmpty())
            }
            for (c in list) {
                val tagged = if (c.source == source) c else c.copy(source = source)
                val group = groups.firstOrNull { Geometry.iou(it.bounds, tagged.bounds) >= Geometry.SAME_LINE_IOU }
                if (group == null) {
                    groups += LineGroup(Rect(tagged.bounds)).also { it.versions[source] = tagged }
                } else if (source !in group.versions) {
                    group.versions[source] = tagged
                }
            }
        }

        return groups.map { it.pick() }
            .filter { it.text.isNotBlank() }
            .map {
                val text = restoreText(it, language, lines[Source.MLKIT_ZH].orEmpty())
                OcrLine(text, it.bounds, ScriptDetector.detect(text))
            }
            // 行は上から並べるだけ。単位の読み順は、まとめた後に中核（ReadingOrder）が決める
            .sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
    }

    private fun restoreText(row: Candidate, language: OcrLanguage, mlKitRows: List<Candidate>): String {
        if (!ChineseOcrText.applies(language, row.source)) return row.text
        // 重なりで除外した候補も参照し、採った行の枠と読み順を使う。
        val sameLineReadings = if (mlKitRows.isNotEmpty() && ScriptDetector.hasKana(row.text)) {
            mlKitRows.mapNotNull { other ->
                val iou = Geometry.iou(row.bounds, other.bounds)
                if (iou >= Geometry.SAME_LINE_IOU && ScriptDetector.hasHan(other.text)) other.text to iou else null
            }.sortedByDescending { it.second }.map { it.first }
        } else emptyList()
        return ChineseOcrText.restore(row.text, language, row.source, sameLineReadings, row.hanAlternatives)
    }

    private fun Candidate.reading(source: Source) = Reading(source, text, confidence)

    /** どちらかの面積の3割以上が重なるか。 */
    private fun overlaps(a: Rect, b: Rect): Boolean = Geometry.overlaps(a, b, 0.3f)
}
