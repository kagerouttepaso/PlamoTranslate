package app.plamotranslate.ocr

import android.graphics.Rect
import java.util.Collections
import java.util.IdentityHashMap

/** 画面上のデバッグ表示で使う、認識器1つ分の読み取り候補（メモリ上のみ、端末へ保存しない）。 */
data class OcrCandidateTrace(
    val sourceLabel: String,
    val paddle: Boolean,
    val text: String,
    val bounds: Rect,
    val confidence: Float?,
    val outcome: OcrCandidateOutcome,
    val selectedLineIndex: Int? = null,
    val correctedText: String? = null,
)

sealed interface OcrCandidateOutcome {
    data object Accepted : OcrCandidateOutcome
    data class Filtered(val reason: String) : OcrCandidateOutcome
    /** 認識器ごとの条件は満たしたが、行の突き合わせや白縁の読み比べで最終行に残らなかった。 */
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

internal class OcrPassTrace(private val paddleKoMinConfidence: Float) {
    private lateinit var lines: List<OcrLine>
    private lateinit var raw: Map<Source, List<Candidate>>
    var detSize: String? = null
        private set

    fun record(lines: List<OcrLine>, raw: Map<Source, List<Candidate>>, detSize: String?) {
        this.lines = lines
        this.raw = raw
        this.detSize = detSize
    }

    fun appendCandidates(result: MutableList<OcrCandidateTrace>, finalLines: List<OcrLine>, labelSuffix: String = "") {
        // 同じ座標・文字を別の認識器も返しうる。BlockMerger が引き継いだ Rect の参照で候補を照合する。
        val selected = IdentityHashMap<Rect, Int>()
        finalLines.forEachIndexed { index, line -> selected[line.bounds] = index }
        val fromReader = Collections.newSetFromMap(IdentityHashMap<Rect, Boolean>())
        for ((source, candidates) in raw) {
            for (candidate in candidates) {
                fromReader.add(candidate.bounds)
                val selectedLine = selected[candidate.bounds]
                result.add(OcrCandidateTrace(
                    sourceLabel = source.shortLabel() + labelSuffix,
                    paddle = source == Source.PADDLE_ZH_JA || source == Source.PADDLE_KO,
                    text = candidate.text,
                    bounds = Rect(candidate.bounds),
                    confidence = candidate.confidence,
                    outcome = candidateOutcome(
                        source, candidate.text, candidate.confidence, selectedLine != null, paddleKoMinConfidence,
                    ),
                    selectedLineIndex = selectedLine,
                    correctedText = selectedLine?.let { finalLines[it].text }?.takeIf { it != candidate.text },
                ))
            }
        }

        // 字の位置から組み直した縦の列は、認識器が直接返した候補の中にはない。
        val columnSource = Source.entries.firstOrNull { it.buildsColumns && it in raw }
        if (columnSource != null) {
            for (line in lines) {
                val selectedLine = selected[line.bounds] ?: continue
                if (line.bounds in fromReader) continue
                result.add(OcrCandidateTrace(
                    sourceLabel = columnSource.shortLabel() + labelSuffix,
                    paddle = false,
                    text = line.text,
                    bounds = Rect(line.bounds),
                    confidence = null,
                    outcome = OcrCandidateOutcome.Accepted,
                    selectedLineIndex = selectedLine,
                ))
            }
        }
    }
}
