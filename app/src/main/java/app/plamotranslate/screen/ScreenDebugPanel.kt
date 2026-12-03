package app.plamotranslate.screen

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.plamotranslate.ocr.OcrCandidateOutcome
import app.plamotranslate.ocr.OcrCandidateTrace
import app.plamotranslate.overlay.dp
import app.plamotranslate.overlay.joinedText
import java.util.Locale

/** 一覧は切替バーの中に置き、バーと同じタイミングで撮影から外す。 */
internal fun screenDebugPanel(context: Context, windowManager: WindowManager, debug: ScreenDebugData): ScrollView {
    val rows = DebugRows(context).apply {
        heading("翻訳単位（${debug.units.size}件）")
        for ((index, unit) in debug.units.withIndex()) {
            unitHeading(unit, index)
            detail(unit.block.text, ScreenDebugColors.YELLOW)
            detail(unit.drawnSize(), ScreenDebugColors.CYAN)
        }
        val filtered = debug.candidates.filter { it.outcome is OcrCandidateOutcome.Filtered }
        heading("OCRで除外した候補（${filtered.size}件）")
        debug.detSize?.let { detail("検出器の入力 $it px") }
        filtered.forEach { candidate(it) }
    }
    return debugScroll(context, windowManager, rows, heightDivisor = 2)
}

internal class ScreenDebugCard(
    context: Context,
    windowManager: WindowManager,
    debug: ScreenDebugData,
    selection: DebugSelection,
) {
    private val rows = DebugRows(context)
    private val selectionUnit = (selection as? DebugSelection.UnitAt)?.let { debug.units[it.index] }
    val segmentIndex: Int? get() = selectionUnit?.segmentIndex
    private var translationView: TextView? = null

    init {
        when (selection) {
            is DebugSelection.UnitAt -> {
                val unit = debug.units[selection.index]
                rows.heading("OCR候補")
                for ((number, lineIndex) in unit.lineIndices.withIndex()) {
                    rows.heading("${number + 1}行目")
                    debug.candidates.forEachIndexed { index, candidate ->
                        if (debug.candidateLines[index] == lineIndex) rows.candidate(candidate)
                    }
                }
                rows.unitHeading(unit, selection.index)
                rows.detail("結合原文  ${unit.block.joinedText()}", ScreenDebugColors.YELLOW)
                if (unit.segmentIndex != null) translationView = rows.detail("", Color.WHITE)
                rows.heading("描画枠", ScreenDebugColors.CYAN)
                rows.detail(unit.drawnSize(), ScreenDebugColors.CYAN)
                rows.detail("占めてよい範囲  ${unit.block.room?.let { "${it.sizeText()} px" } ?: "—"}", ScreenDebugColors.ROOM)
            }
            is DebugSelection.CandidateAt -> {
                val selected = debug.candidates[selection.index]
                rows.heading("OCR候補")
                rows.candidate(selected)
                debug.candidates.forEachIndexed { index, candidate ->
                    if (index != selection.index && debug.candidateLines[index] == null &&
                        sameDebugLine(selected.bounds, candidate.bounds)
                    ) rows.candidate(candidate)
                }
                rows.heading("翻訳単位・描画枠なし")
                rows.detail("候補の範囲  ${selected.bounds.sizeText()} px", ScreenDebugColors.candidate(selected))
            }
        }
    }

    val view = debugScroll(context, windowManager, rows, heightDivisor = 3)

    fun setTranslation(text: String?) {
        translationView?.text = "訳文  ${text?.takeIf { it.isNotBlank() } ?: "—"}"
    }
}

private class DebugRows(context: Context) : LinearLayout(context) {
    init {
        orientation = VERTICAL
        setPadding(context.dp(4), context.dp(4), context.dp(8), 0)
    }

    fun unitHeading(unit: ScreenDebugUnit, index: Int) =
        heading(unit.title(index), if (unit.skipReason == null) ScreenDebugColors.YELLOW else ScreenDebugColors.RED)

    fun candidate(candidate: OcrCandidateTrace) =
        detail(candidate.description(), ScreenDebugColors.candidate(candidate))

    fun heading(text: String, color: Int = Color.WHITE) = addView(TextView(context).apply {
        this.text = text
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(color)
        setPadding(0, context.dp(6), 0, context.dp(2))
    })

    fun detail(text: String, color: Int = Color.rgb(225, 232, 242)): TextView = TextView(context).apply {
        this.text = text
        textSize = 13f
        setTextColor(color)
        setPadding(0, 0, 0, context.dp(5))
        this@DebugRows.addView(this)
    }
}

private fun debugScroll(context: Context, windowManager: WindowManager, rows: View, heightDivisor: Int) =
    object : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = windowManager.currentWindowMetrics.bounds.height() / heightDivisor
            val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) limit
                else minOf(limit, MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            OwnTouch.mark()
            super.dispatchTouchEvent(ev)
            return true
        }

        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_SCROLL) OwnTouch.mark()
            return super.dispatchGenericMotionEvent(event)
        }
    }.apply {
        addView(rows)
        isVerticalScrollBarEnabled = true
    }

private fun OcrCandidateTrace.description(): String {
    val decision = when (val result = outcome) {
        OcrCandidateOutcome.Accepted -> "採用"
        OcrCandidateOutcome.NotSelected -> "不採用"
        is OcrCandidateOutcome.Filtered -> "除外 ${result.reason}"
    }
    val score = confidence?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "—"
    val correction = correctedText?.let { "\n補正後  $it" }.orEmpty()
    return "$sourceLabel  ·  確信度 $score  ·  $decision\n${text.ifBlank { "（空）" }}$correction"
}

private fun ScreenDebugUnit.title(index: Int): String {
    val status = skipReason?.let { "除外 $it" } ?: "訳す"
    val direction = if (block.vertical) "縦" else "横"
    return "#${index + 1}  $status  ·  $direction"
}

private fun ScreenDebugUnit.drawnSize(): String {
    val drawn = drawnRect?.let { "${it.sizeText()} px  (${drawScale(it)})" } ?: "描画なし"
    return "${block.bounds.sizeText()} px → $drawn"
}

private fun ScreenDebugUnit.drawScale(drawn: Rect): String {
    val original = block.bounds
    val originalArea = (original.width().toDouble() * original.height()).coerceAtLeast(1.0)
    val drawnArea = drawn.width().toDouble() * drawn.height()
    val kind = if (expanded) "広" else "原"
    return String.format(Locale.ROOT, "%.1fx%s", drawnArea / originalArea, kind)
}

private fun Rect.sizeText(): String = "${width()}×${height()}"
