package app.plamotranslate.screen

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.plamotranslate.ocr.OcrCandidateOutcome
import app.plamotranslate.overlay.dp
import java.util.Locale

/** 一覧は切替バーの中に置き、バーと同じタイミングで撮影から外す。 */
internal fun screenDebugPanel(context: Context, windowManager: WindowManager, debug: ScreenDebugData): ScrollView {
    val rows = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(4), context.dp(4), context.dp(8), 0)
    }
    fun heading(text: String) {
        rows.addView(TextView(context).apply {
            this.text = text
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, context.dp(8), 0, context.dp(2))
        })
    }
    fun detail(text: String) {
        rows.addView(TextView(context).apply {
            this.text = text
            textSize = 13f
            setTextColor(Color.rgb(225, 232, 242))
            setPadding(0, 0, 0, context.dp(6))
        })
    }

    heading("翻訳単位（${debug.units.size}件）")
    for ((index, unit) in debug.units.withIndex()) {
        val status = unit.skipReason?.let { "除外 $it" } ?: "訳す"
        heading("#${index + 1}  $status  ·  ${unit.direction}")
        val original = unit.block.bounds.sizeText()
        val drawn = unit.drawnRect?.let { "${it.sizeText()} px  (${unit.drawScale(it)})" } ?: "描画なし"
        detail("$original px → $drawn\n${unit.block.text}")
    }

    val filtered = debug.candidates.filter { it.outcome is OcrCandidateOutcome.Filtered }
    heading("OCRで除外した候補（${filtered.size}件）")
    debug.detSize?.let { detail("検出器の入力 $it px") }
    for (candidate in filtered) {
        val rejection = candidate.outcome as OcrCandidateOutcome.Filtered
        val confidence = candidate.confidence?.toString() ?: "—"
        heading("${candidate.sourceLabel}  ·  確信度 $confidence  ·  ${rejection.reason}")
        detail(candidate.text.ifBlank { "（空）" })
    }

    return object : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = windowManager.currentWindowMetrics.bounds.height() / 2
            val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) limit
                else minOf(limit, MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
        }
    }.apply {
        addView(rows)
        isVerticalScrollBarEnabled = true
    }
}

internal val ScreenDebugUnit.direction: String get() = if (block.vertical) "縦" else "横"

internal fun ScreenDebugUnit.drawScale(drawn: Rect): String {
    val original = block.bounds
    val originalArea = (original.width().toDouble() * original.height()).coerceAtLeast(1.0)
    val drawnArea = drawn.width().toDouble() * drawn.height()
    val kind = if (expanded) "広" else "原"
    return String.format(Locale.ROOT, "%.1fx%s", drawnArea / originalArea, kind)
}

internal fun formatConfidence(value: Float): String = String.format(Locale.ROOT, "%.2f", value).removePrefix("0")

private fun Rect.sizeText(): String = "${width()}×${height()}"
