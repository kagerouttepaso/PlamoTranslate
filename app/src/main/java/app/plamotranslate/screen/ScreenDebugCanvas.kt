package app.plamotranslate.screen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import app.plamotranslate.ocr.OcrCandidateOutcome
import app.plamotranslate.ocr.OcrCandidateTrace

internal object ScreenDebugColors {
    val RED = Color.rgb(255, 100, 100)
    val GREEN = Color.rgb(70, 230, 120)
    val BLUE = Color.rgb(100, 185, 255)
    val YELLOW = Color.rgb(255, 218, 65)
    val ROOM = Color.rgb(202, 164, 255)
    val CYAN = Color.rgb(65, 220, 255)
    val GRAY = Color.LTGRAY

    fun candidate(candidate: OcrCandidateTrace): Int = when (candidate.outcome) {
        OcrCandidateOutcome.Accepted -> if (candidate.paddle) GREEN else BLUE
        is OcrCandidateOutcome.Filtered -> RED
        OcrCandidateOutcome.NotSelected -> GRAY
    }
}

internal enum class DebugLayer(val label: String, val inspects: Boolean = false) {
    ALL("全体"),
    OCR("OCR", true),
    GROUP("グループ", true),
    SLOT("描画枠", true),
    LIST("一覧"),
    HIDE("隠す"),
}

/** 線を描いた枠と同じ座標で、タップされた範囲を調べる。 */
internal class ScreenDebugCanvas(
    context: Context,
    private val data: ScreenDebugData,
    private val onSelect: (DebugHit?) -> Unit,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val tapSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val origin = IntArray(2)
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var layer = DebugLayer.ALL

    private data class Frame(val hit: DebugHit, val color: Int, val dashed: Boolean = false, val fill: Boolean = false)

    private val ocr by lazy {
        data.visibleCandidates().map { (i, candidate) ->
            Frame(DebugHit(candidate.bounds, data.selectionForCandidate(i)), ScreenDebugColors.candidate(candidate))
        }
    }

    private val all = buildList {
        for ((i, unit) in data.units.withIndex()) {
            unit.drawnRect?.let { add(Frame(DebugHit(it, DebugSelection.UnitAt(i)), ScreenDebugColors.CYAN)) }
            if (unit.skipReason != null) add(Frame(DebugHit(unit.block.bounds, DebugSelection.UnitAt(i)), ScreenDebugColors.RED, dashed = true))
        }
    }

    private val groups = buildList {
        for ((i, unit) in data.units.withIndex()) {
            val selection = DebugSelection.UnitAt(i)
            unit.block.room?.let { add(Frame(DebugHit(it, selection, outlineOnly = true), ScreenDebugColors.ROOM, dashed = true)) }
            val bounds = DebugHit(unit.block.bounds, selection)
            add(if (unit.skipReason == null) Frame(bounds, ScreenDebugColors.YELLOW) else Frame(bounds, ScreenDebugColors.RED, dashed = true))
        }
    }

    private val slots = buildList {
        for ((i, unit) in data.units.withIndex()) {
            val drawn = unit.drawnRect ?: continue
            val selection = DebugSelection.UnitAt(i)
            add(Frame(DebugHit(drawn, selection), ScreenDebugColors.CYAN, fill = true))
            add(Frame(DebugHit(unit.block.bounds, selection), Color.WHITE, dashed = true))
        }
    }

    val overviewBounds: Rect? = all.firstOrNull()?.let { first ->
        Rect(first.hit.bounds).apply {
            all.forEach { union(it.hit.bounds) }
            val padding = (2f * density).toInt()
            inset(-padding, -padding)
        }
    }

    private val frames: List<Frame> get() = when (layer) {
        DebugLayer.ALL -> all
        DebugLayer.OCR -> ocr
        DebugLayer.GROUP -> groups
        DebugLayer.SLOT -> slots
        DebugLayer.LIST, DebugLayer.HIDE -> emptyList()
    }
    private var hits: List<DebugHit> = emptyList()
    var highlight: DebugHit? = null
        set(value) {
            field = value
            invalidate()
        }

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(32, 0, 210, 255) }
    private val dashes = DashPathEffect(floatArrayOf(5f * density, 3f * density), 0f)

    fun setLayer(layer: DebugLayer) {
        this.layer = layer
        hits = if (layer.inspects) frames.map { it.hit } else emptyList()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        getLocationOnScreen(origin)
        canvas.save()
        canvas.translate(-origin[0].toFloat(), -origin[1].toFloat())
        for (frame in frames) {
            if (frame.fill) canvas.drawRect(frame.hit.bounds, fill)
            stroke.color = frame.color
            stroke.strokeWidth = (if (layer == DebugLayer.ALL) 1f else 1.4f) * density
            stroke.pathEffect = if (frame.dashed) dashes else null
            canvas.drawRect(frame.hit.bounds, stroke)
        }
        highlight?.let {
            stroke.pathEffect = null
            stroke.color = Color.WHITE
            stroke.strokeWidth = 4.5f * density
            canvas.drawRect(it.bounds, stroke)
            stroke.color = Color.rgb(35, 127, 245)
            stroke.strokeWidth = 1.5f * density
            canvas.drawRect(it.bounds, stroke)
        }
        canvas.restore()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!layer.inspects) return false
        OwnTouch.mark()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                moved = false
            }
            MotionEvent.ACTION_MOVE -> if (distanceExceeded(event)) moved = true
            MotionEvent.ACTION_POINTER_DOWN -> moved = true
            MotionEvent.ACTION_UP -> if (!moved && !distanceExceeded(event)) {
                onSelect(hits.at(event.rawX, event.rawY, 8f * density))
            }
        }
        return true
    }

    private fun distanceExceeded(event: MotionEvent): Boolean =
        kotlin.math.abs(event.rawX - downX) > tapSlop || kotlin.math.abs(event.rawY - downY) > tapSlop
}
