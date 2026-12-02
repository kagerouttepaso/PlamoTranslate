package app.plamotranslate.screen

import android.graphics.Rect
import app.plamotranslate.ocr.OcrCandidateOutcome
import app.plamotranslate.ocr.OcrCandidateTrace
import app.plamotranslate.ocr.OcrLine

internal sealed interface DebugSelection {
    data class UnitAt(val index: Int) : DebugSelection
    data class CandidateAt(val index: Int) : DebugSelection
}

/** 採用行と候補を照合する。認識器によって同じ行でも枠の大きさが違う。 */
internal fun matchDebugCandidates(lines: List<OcrLine>, candidates: List<OcrCandidateTrace>): List<Int?> {
    val lineBounds = lines.map { it.bounds }
    return candidates.map { candidate ->
        val exact = lines.indexOfFirst { it.bounds == candidate.bounds && it.text == candidate.text }
        if (exact >= 0) exact else bestDebugMatch(candidate.bounds, lineBounds)
    }
}

internal fun bestDebugMatch(bounds: Rect, others: List<Rect>): Int? {
    var best = 0f
    var result: Int? = null
    for ((index, other) in others.withIndex()) {
        val overlap = lineOverlap(bounds, other)
        // 短い候補が別の長い行にすっぽり入るだけでは、同じ行とみなさない。
        if (overlap < 0.4f || overlap <= best) continue
        best = overlap
        result = index
    }
    return result
}

private fun lineOverlap(a: Rect, b: Rect): Float {
    val w = minOf(a.right, b.right) - maxOf(a.left, b.left)
    val h = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
    if (w <= 0 || h <= 0) return 0f
    val shared = w.toFloat() * h
    val union = a.width().toFloat() * a.height() + b.width().toFloat() * b.height() - shared
    return shared / union
}

internal fun ScreenDebugData.selectionForCandidate(index: Int): DebugSelection {
    val line = candidateLines[index]
    val unit = units.indexOfFirst { line != null && line in it.lineIndices }
    return if (unit >= 0) DebugSelection.UnitAt(unit) else DebugSelection.CandidateAt(index)
}

internal fun ScreenDebugData.visibleCandidates() =
    candidates.withIndex().filter { it.value.outcome != OcrCandidateOutcome.NotSelected }

internal data class DebugHit(val bounds: Rect, val selection: DebugSelection, val outlineOnly: Boolean = false)

/** 枠の内側を優先し、重なるときは小さい枠を選ぶ。余白では近い枠を選ぶ。 */
internal fun List<DebugHit>.at(x: Float, y: Float, padding: Float): DebugHit? {
    var hit: DebugHit? = null
    var bestDistance = Float.POSITIVE_INFINITY
    var bestArea = Long.MAX_VALUE
    for (item in this) {
        val b = item.bounds
        val dx = maxOf(b.left - x, x - b.right, 0f)
        val dy = maxOf(b.top - y, y - b.bottom, 0f)
        val distance = if (item.outlineOnly && dx == 0f && dy == 0f) {
            // room の内側は余白。境界に触れたときだけその枠を選ぶ。
            val edge = minOf(x - b.left, b.right - x, y - b.top, b.bottom - y)
            edge * edge
        } else dx * dx + dy * dy
        if (distance > padding * padding) continue
        val area = b.width().toLong() * b.height()
        if (distance > bestDistance || (distance == bestDistance && area >= bestArea)) continue
        hit = item
        bestDistance = distance
        bestArea = area
    }
    return hit
}
