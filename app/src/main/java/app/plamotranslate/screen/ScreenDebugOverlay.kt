package app.plamotranslate.screen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.plamotranslate.ocr.OcrCandidateOutcome
import app.plamotranslate.overlay.dp
import kotlin.math.max

/**
 * 画面翻訳のデータフロー全体（OCR候補 → グルーピング・占めてよい範囲 → 採否 → 描画エリア）を
 * 画面上だけで可視化するデバッグ用オーバーレイ（メモリ上のみ、ファイルやログには保存しない）。
 *
 * キャンバスと、一覧を開ける切替バーの2ウィンドウで表示する。
 */
internal class ScreenDebugOverlay(private val context: Context, private val windowManager: WindowManager) {
    private enum class Layer(val label: String, val drawsOnCanvas: Boolean = false) {
        ALL("全体", true),
        OCR("OCR", true),
        GROUP("グループ", true),
        SLOT("描画枠", true),
        LIST("一覧"),
        HIDE("隠す"),
    }

    private var data: ScreenDebugData? = null
    private var layer: Layer = Layer.ALL
    private var canvasView: DebugCanvasView? = null
    private var canvasHost: WindowManager? = null
    private var barView: LinearLayout? = null
    private var detailsView: ScrollView? = null
    private val chips = mutableMapOf<Layer, TextView>()

    /** 切替直前の枠や一覧が写った画像を、画面変化の判定に使わないための時刻。 */
    var layerChangedAt = 0L
        private set

    val isDrawing: Boolean
        get() = canvasView?.visibility == View.VISIBLE ||
            (barView?.visibility == View.VISIBLE && detailsView?.visibility == View.VISIBLE)

    val barBounds: Rect?
        get() = barView?.takeIf { it.isLaidOut && it.visibility == View.VISIBLE }?.let { view ->
            val xy = IntArray(2).also(view::getLocationOnScreen)
            Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
        }

    /** 最新の認識結果を画面に重ねて表示する。 */
    fun show(debug: ScreenDebugData) {
        clear()
        data = debug
        placeCanvas(debug)
        if (canvasView != null) placeBar(debug)
        if (barView == null) clear()
    }

    /** 撮影やのぞきの間だけ一時的に隠す・戻す。 */
    fun setVisible(visible: Boolean) {
        val v = if (visible) View.VISIBLE else View.INVISIBLE
        canvasView?.visibility = if (visible && layer.drawsOnCanvas) View.VISIBLE else View.INVISIBLE
        barView?.visibility = v
    }

    /** 画面から外し、メモリ上の途中経過も破棄する。 */
    fun clear() {
        canvasView?.let { v -> runCatching { (canvasHost ?: windowManager).removeView(v) } }
        canvasView = null
        canvasHost = null
        barView?.let { v -> runCatching { windowManager.removeView(v) } }
        barView = null
        detailsView = null
        chips.clear()
        data = null
    }

    private fun placeCanvas(debug: ScreenDebugData) {
        // ユーザー補助の枠は、別アプリへのタッチを通すときの不透明度の合算に入らない。
        val a11y = OverlayAccessibilityService.instance
        val host = a11y?.getSystemService(WindowManager::class.java) ?: windowManager
        val viewContext: Context = a11y ?: context
        val type = if (a11y != null) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            fitInsetsTypes = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            if (a11y == null) alpha = context.getSystemService(InputManager::class.java)?.maximumObscuringOpacityForTouch ?: 0.8f
        }
        val view = DebugCanvasView(viewContext).apply {
            update(debug, layer)
            visibility = if (layer.drawsOnCanvas) View.VISIBLE else View.INVISIBLE
        }
        runCatching { host.addView(view, params) }.onSuccess {
            canvasView = view
            canvasHost = host
        }
    }

    @SuppressLint("SetTextI18n")
    private fun placeBar(debug: ScreenDebugData) {
        val padH = context.dp(8)
        val padV = context.dp(5)
        val root = object : LinearLayout(context) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                OwnTouch.mark()
                return super.dispatchTouchEvent(ev)
            }

            override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_SCROLL) OwnTouch.mark()
                return super.dispatchGenericMotionEvent(event)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.argb(225, 22, 24, 30))
                cornerRadius = context.dp(10).toFloat()
                setStroke(context.dp(1), Color.argb(120, 255, 255, 255))
            }
            setPadding(padH, padV, padH, padV)
        }

        val filtered = debug.candidates.count { it.outcome is OcrCandidateOutcome.Filtered }
        val targets = debug.units.count { it.skipReason == null }
        root.addView(TextView(context).apply {
            text = "OCR ${debug.lineCount}行・除外${filtered}件  /  訳す $targets/${debug.units.size}単位"
            setTextColor(Color.rgb(225, 232, 242))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(context.dp(2), 0, context.dp(2), context.dp(4))
        })

        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        chips.clear()
        for (l in Layer.entries) {
            val chip = TextView(context).apply {
                text = l.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                gravity = Gravity.CENTER
                minHeight = context.dp(32)
                setOnClickListener { selectLayer(l) }
            }
            val lp = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { if (l != Layer.HIDE) marginEnd = context.dp(3) }
            row.addView(chip, lp)
            chips[l] = chip
        }
        root.addView(row)
        styleChips()

        val availableWidth = windowManager.currentWindowMetrics.bounds.width() - context.dp(16)
        val params = overlayParams(
            minOf(context.dp(380), availableWidth).coerceAtLeast(1),
            WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ).apply {
            y = context.statusBarHeight() + context.dp(46)
        }
        runCatching { windowManager.addView(root, params) }.onSuccess {
            barView = root
            showDetailsIfSelected(debug)
        }
    }

    private fun selectLayer(next: Layer) {
        if (next == layer) return
        layerChangedAt = SystemClock.uptimeMillis()
        layer = next
        styleChips()
        val d = data ?: return
        canvasView?.let { v ->
            v.update(d, next)
            v.visibility = if (next.drawsOnCanvas) View.VISIBLE else View.INVISIBLE
        }
        showDetailsIfSelected(d)
    }

    private fun showDetailsIfSelected(debug: ScreenDebugData) {
        val root = barView ?: return
        if (layer != Layer.LIST) {
            detailsView?.visibility = View.GONE
            return
        }
        val panel = detailsView ?: screenDebugPanel(context, windowManager, debug).also {
            root.addView(it)
            detailsView = it
        }
        panel.visibility = View.VISIBLE
    }

    private fun styleChips() {
        for ((l, tv) in chips) {
            val selected = l == layer
            tv.isSelected = selected
            tv.setTextColor(if (selected) Color.WHITE else Color.rgb(195, 204, 218))
            tv.background = GradientDrawable().apply {
                setColor(if (selected) Color.rgb(34, 139, 230) else Color.argb(90, 255, 255, 255))
                cornerRadius = context.dp(6).toFloat()
            }
        }
    }

    /** 画面座標そのままにデータフローの各段を描画するカスタム View。 */
    private class DebugCanvasView(context: Context) : View(context) {
        private var data: ScreenDebugData? = null
        private var layer: Layer = Layer.ALL
        private val density = context.resources.displayMetrics.density

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * density
        }
        private val dashedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.25f * density
            pathEffect = DashPathEffect(floatArrayOf(5f * density, 3f * density), 0f)
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 8.5f, resources.displayMetrics)
        }
        private val badges = mutableListOf<RectF>()

        fun update(debug: ScreenDebugData, next: Layer) {
            data = debug
            layer = next
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val d = data ?: return
            badges.clear()
            when (layer) {
                Layer.ALL -> drawAll(canvas, d)
                Layer.OCR -> drawOcr(canvas, d)
                Layer.GROUP -> drawGroups(canvas, d)
                Layer.SLOT -> drawSlots(canvas, d)
                Layer.LIST, Layer.HIDE -> Unit
            }
        }

        private fun drawAll(canvas: Canvas, d: ScreenDebugData) {
            d.units.forEach { it.drawnRect?.let { drawn -> drawSlot(canvas, drawn) } }
            strokePaint.color = RED
            strokePaint.strokeWidth = density
            for (candidate in d.candidates) {
                if (candidate.outcome is OcrCandidateOutcome.Filtered) canvas.drawRect(candidate.bounds, strokePaint)
            }
            strokePaint.strokeWidth = 1.4f * density
            drawUnits(canvas, d, showDirection = false)
        }

        private fun drawOcr(canvas: Canvas, d: ScreenDebugData) {
            for (candidate in d.candidates) {
                val color = when (candidate.outcome) {
                    OcrCandidateOutcome.Accepted -> if (candidate.paddle) GREEN else BLUE
                    is OcrCandidateOutcome.Filtered -> RED
                    OcrCandidateOutcome.NotSelected -> continue
                }
                strokePaint.color = color
                canvas.drawRect(candidate.bounds, strokePaint)
                val badge = when {
                    candidate.text.isBlank() -> "空"
                    candidate.paddle -> "PP" + candidate.confidence?.let { " ${formatConfidence(it)}" }.orEmpty()
                    else -> "ML"
                }
                drawBadge(canvas, candidate.bounds, badge, color)
            }
        }

        private fun drawGroups(canvas: Canvas, d: ScreenDebugData) {
            dashedPaint.color = Color.argb(140, 185, 120, 255)
            for (u in d.units) {
                u.block.room?.let { room -> canvas.drawRect(room, dashedPaint) }
            }
            drawUnits(canvas, d, showDirection = true)
        }

        private fun drawUnits(canvas: Canvas, d: ScreenDebugData, showDirection: Boolean) {
            for ((i, u) in d.units.withIndex()) {
                val bounds = u.block.bounds
                val id = "#${i + 1}"
                val reason = u.skipReason
                if (reason == null) {
                    strokePaint.color = YELLOW
                    canvas.drawRect(bounds, strokePaint)
                    val badge = if (showDirection) "$id ${u.direction}" else id
                    drawBadge(canvas, bounds, badge, YELLOW)
                } else {
                    dashedPaint.color = RED
                    canvas.drawRect(bounds, dashedPaint)
                    val prefix = if (showDirection) "除:" else ""
                    val shortReason = when (reason) {
                        "崩れ判定" -> "崩れ"
                        "文字数不足" -> "短い"
                        "ステータスバー上" -> "画面上端"
                        else -> reason
                    }
                    drawBadge(canvas, bounds, "$id $prefix$shortReason", RED)
                }
            }
        }

        private fun drawSlots(canvas: Canvas, d: ScreenDebugData) {
            dashedPaint.color = Color.WHITE
            for ((i, u) in d.units.withIndex()) {
                val drawn = u.drawnRect ?: continue
                drawSlot(canvas, drawn)
                canvas.drawRect(u.block.bounds, dashedPaint)
                drawBadge(canvas, drawn, "#${i + 1} ${u.drawScale(drawn)}", CYAN)
            }
        }

        private fun drawSlot(canvas: Canvas, bounds: Rect) {
            fillPaint.color = Color.argb(32, 0, 210, 255)
            canvas.drawRect(bounds, fillPaint)
            strokePaint.color = CYAN
            canvas.drawRect(bounds, strokePaint)
        }

        private fun drawBadge(canvas: Canvas, bounds: Rect, text: String, color: Int) {
            val padX = 2f * density
            val fm = labelPaint.fontMetrics
            val boxW = labelPaint.measureText(text) + padX * 2
            val boxH = fm.descent - fm.ascent
            val x = bounds.left.toFloat().coerceIn(0f, max(0f, width - boxW))
            // 狭い行間でバッジが重なる場合も、枠と訳文は読めるようにする。
            for (top in floatArrayOf(bounds.top - boxH, bounds.bottom.toFloat())) {
                val y = top.coerceIn(0f, max(0f, height - boxH))
                val box = RectF(x, y, x + boxW, y + boxH)
                if (badges.any { RectF.intersects(it, box) }) continue
                badges += box
                labelBgPaint.color = Color.argb(210, 15, 18, 22)
                labelPaint.color = color
                canvas.drawRect(box, labelBgPaint)
                canvas.drawText(text, x + padX, y - fm.ascent, labelPaint)
                return
            }
        }

        private companion object {
            val RED = Color.rgb(255, 100, 100)
            val GREEN = Color.rgb(70, 230, 120)
            val BLUE = Color.rgb(100, 185, 255)
            val YELLOW = Color.rgb(255, 218, 65)
            val CYAN = Color.rgb(65, 220, 255)
        }
    }
}
