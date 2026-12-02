package app.plamotranslate.ocr

import android.graphics.Rect

/** 画面上のデバッグ表示で使う、認識器1つ分の読み取り候補（メモリ上のみ、端末へ保存しない）。 */
data class OcrCandidateTrace(
    val sourceLabel: String,
    val paddle: Boolean,
    val text: String,
    val bounds: Rect,
    val confidence: Float?,
    val outcome: OcrCandidateOutcome,
)

sealed interface OcrCandidateOutcome {
    data object Accepted : OcrCandidateOutcome
    data class Filtered(val reason: String) : OcrCandidateOutcome
    /** 認識結果は選択の条件を満たしたが、行の突き合わせや白縁の読み比べで他の候補を採った。 */
    data object NotSelected : OcrCandidateOutcome
}

internal fun candidateOutcome(
    source: Source,
    text: String,
    confidence: Float?,
    selected: Boolean,
    paddleKoMinConfidence: Float = ChoicePolicy.PADDLE_KO_MIN_CONFIDENCE,
): OcrCandidateOutcome {
    if (selected) return OcrCandidateOutcome.Accepted
    val reason = if (text.isBlank()) "認識が空"
        else ChoicePolicy.rejectionReason(source, text, confidence, paddleKoMinConfidence)
    return reason?.let { OcrCandidateOutcome.Filtered(it) } ?: OcrCandidateOutcome.NotSelected
}

/** 1回の文字認識の結果と、画面上のデバッグ表示で使う途中経過。 */
data class OcrTraceResult(
    val lines: List<OcrLine>,
    val candidates: List<OcrCandidateTrace>,
    val detSize: String?,
)
