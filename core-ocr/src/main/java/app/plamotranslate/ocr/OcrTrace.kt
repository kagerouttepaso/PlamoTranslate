package app.plamotranslate.ocr

import android.graphics.Rect

/** 画面上のデバッグ表示で使う、認識器1つ分の読み取り候補（メモリ上のみ、端末へ保存しない）。 */
data class OcrCandidateTrace(
    val sourceLabel: String,
    val paddle: Boolean,
    val text: String,
    val bounds: Rect,
    val confidence: Float?,
    val accepted: Boolean,
    val dropReason: String?,
)

/** 1回の文字認識の結果と、画面上のデバッグ表示で使う途中経過。 */
data class OcrTraceResult(
    val lines: List<OcrLine>,
    val candidates: List<OcrCandidateTrace>,
    val detSize: String?,
)
