package app.plamotranslate.screen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import app.plamotranslate.overlay.dp
import kotlin.math.max

/**
 * 画面翻訳のデータフロー全体（OCR候補 → グルーピング・占めてよい範囲 → 採否 → 描画エリア）を
 * 画面上だけで可視化するデバッグ用オーバーレイ（メモリ上のみ、ファイルやログには保存しない）。
 *
 * ウィンドウ数はキャンバス1つ＋切替バー1つの最大2つにとどめる。
 */
internal class ScreenDebugOverlay(private val context: Context, private val windowManager: WindowManager) {
    enum class Layer(val label: String) {
        ALL("全体"),
        OCR("OCR"),
        GROUP("グループ"),
        SLOT("描画枠"),
        HIDE("隠す"),
    }

    private var data: ScreenDebugData? = null
    private var layer: Layer = Layer.ALL
    private var canvasView: DebugCanvasView? = null
    private var canvasHost: WindowManager? = null
    private var barView: LinearLayout? = null
    private val chips = mutableMapOf<Layer, TextView>()

    /** デバッグの枠を画面に出しているか（[Layer.HIDE] のときは枠を描いていない）。 */
    val isDrawing: Boolean get() = canvasView != null && canvasView?.visibility == View.VISIBLE && layer != Layer.HIDE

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
        canvasView?.visibility = if (visible && layer != Layer.HIDE) View.VISIBLE else View.INVISIBLE
        barView?.visibility = v
    }

    /** 画面から外し、メモリ上の途中経過も破棄する。 */
    fun clear() {
        canvasView?.let { v -> runCatching { (canvasHost ?: windowManager).removeView(v) } }
        canvasView = null
        canvasHost = null
        barView?.let { v -> runCatching { windowManager.removeView(v) } }
        barView = null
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
            visibility = if (layer == Layer.HIDE) View.INVISIBLE else View.VISIBLE
        }
        runCatching { host.addView(view, params) }.onSuccess {
            canvasView = view
            canvasHost = host
        }
    }

    @SuppressLint("SetTextI18n", "ClickableViewAccessibility")
    private fun placeBar(debug: ScreenDebugData) {
        val padH = context.dp(8)
        val padV = context.dp(5)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.argb(225, 22, 24, 30))
                cornerRadius = context.dp(10).toFloat()
                setStroke(context.dp(1), Color.argb(120, 255, 255, 255))
            }
            setPadding(padH, padV, padH, padV)
        }

        val accepted = debug.candidates.count { it.accepted }
        val dropped = debug.candidates.size - accepted
        val targets = debug.units.count { it.skipReason == null }
        val det = debug.detSize?.let { "det $it | " }.orEmpty()
        val summary = TextView(context).apply {
            text = "${det}候補${debug.candidates.size}(採$accepted/除$dropped)→行${debug.lineCount}→単位${debug.units.size}→訳$targets"
            setTextColor(Color.rgb(225, 232, 242))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(context.dp(2), 0, context.dp(2), context.dp(4))
        }
        root.addView(summary)

        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        chips.clear()
        for (l in Layer.entries) {
            val chip = TextView(context).apply {
                text = l.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
                setOnTouchListener { _, _ ->
                    OwnTouch.mark()
                    false
                }
                setOnClickListener {
                    OwnTouch.mark()
                    selectLayer(l)
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = context.dp(4) }
            row.addView(chip, lp)
            chips[l] = chip
        }
        root.addView(row)
        styleChips()

        val params = overlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ).apply {
            y = context.statusBarHeight() + context.dp(46)
        }
        runCatching { windowManager.addView(root, params) }.onSuccess { barView = root }
    }

    private fun selectLayer(next: Layer) {
        layer = next
        styleChips()
        val d = data ?: return
        canvasView?.let { v ->
            v.update(d, next)
            v.visibility = if (next == Layer.HIDE) View.INVISIBLE else View.VISIBLE
        }
    }

    private fun styleChips() {
        for ((l, tv) in chips) {
            val selected = l == layer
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
            strokeWidth = 2f * density
        }
        private val dashedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
            pathEffect = DashPathEffect(floatArrayOf(6f * density, 4f * density), 0f)
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 10f * density
            isFakeBoldText = true
        }

        fun update(debug: ScreenDebugData, next: Layer) {
            data = debug
            layer = next
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val d = data ?: return
            if (layer == Layer.HIDE) return
            when (layer) {
                Layer.ALL -> drawAll(canvas, d)
                Layer.OCR -> drawOcr(canvas, d)
                Layer.GROUP -> drawGroups(canvas, d)
                Layer.SLOT -> drawSlots(canvas, d)
                Layer.HIDE -> Unit
            }
        }

        private fun drawAll(canvas: Canvas, d: ScreenDebugData) {
            // 1. OCRで除外された候補（赤細枠）
            strokePaint.strokeWidth = 1.5f * density
            strokePaint.color = Color.argb(210, 240, 65, 65)
            for (c in d.candidates) {
                if (!c.accepted) {
                    canvas.drawRect(c.bounds, strokePaint)
                    val conf = c.confidence?.let { " ${"%.2f".format(it)}" }.orEmpty()
                    drawTag(canvas, c.bounds.left, c.bounds.top, "${c.sourceLabel}$conf ${c.dropReason.orEmpty()}", Color.argb(200, 190, 35, 35))
                }
            }
            // 2. 最終描画エリア（シアン枠＋薄塗り）とグルーピング枠（黄）
            strokePaint.strokeWidth = 2f * density
            for ((i, u) in d.units.withIndex()) {
                if (u.skipReason != null) {
                    dashedPaint.color = Color.argb(230, 255, 80, 200)
                    canvas.drawRect(u.block.bounds, dashedPaint)
                    drawTag(canvas, u.block.bounds.left, u.block.bounds.top, "#${i + 1} 除外:${u.skipReason}", Color.argb(215, 180, 30, 130))
                } else {
                    u.drawnRect?.let { drawn ->
                        fillPaint.color = Color.argb(45, 0, 210, 255)
                        canvas.drawRect(drawn, fillPaint)
                        strokePaint.color = Color.argb(230, 0, 200, 245)
                        canvas.drawRect(drawn, strokePaint)
                    }
                    strokePaint.color = Color.argb(220, 255, 205, 40)
                    canvas.drawRect(u.block.bounds, strokePaint)
                }
            }
        }

        private fun drawOcr(canvas: Canvas, d: ScreenDebugData) {
            strokePaint.strokeWidth = 2f * density
            for (c in d.candidates) {
                val (strokeColor, bgColor) = when {
                    c.paddle && c.accepted -> Color.rgb(30, 210, 80) to Color.argb(210, 15, 140, 50)
                    c.paddle && !c.accepted -> Color.rgb(240, 60, 60) to Color.argb(215, 190, 30, 30)
                    !c.paddle && c.accepted -> Color.rgb(60, 160, 255) to Color.argb(205, 25, 100, 195)
                    else -> Color.rgb(255, 155, 40) to Color.argb(205, 185, 95, 15)
                }
                strokePaint.color = strokeColor
                canvas.drawRect(c.bounds, strokePaint)
                val conf = c.confidence?.let { " ${"%.2f".format(it)}" }.orEmpty()
                val reason = c.dropReason?.let { " [$it]" }.orEmpty()
                val snippet = c.text.replace("\n", " ").take(8)
                drawTag(canvas, c.bounds.left, c.bounds.top, "${c.sourceLabel}$conf$reason $snippet".trim(), bgColor)
            }
        }

        private fun drawGroups(canvas: Canvas, d: ScreenDebugData) {
            // 1. 占めてよい範囲 room（薄い紫の破線）
            dashedPaint.color = Color.argb(170, 185, 120, 255)
            for (u in d.units) {
                u.block.room?.let { room -> canvas.drawRect(room, dashedPaint) }
            }
            // 2. グルーピングされた単位（黄＝訳す、赤破線＝除外）
            strokePaint.strokeWidth = 2.5f * density
            for ((i, u) in d.units.withIndex()) {
                val dir = if (u.block.vertical) "縦" else "横"
                if (u.skipReason == null) {
                    strokePaint.color = Color.rgb(255, 205, 40)
                    canvas.drawRect(u.block.bounds, strokePaint)
                    drawTag(canvas, u.block.bounds.left, u.block.bounds.top, "#${i + 1} $dir 訳す", Color.argb(215, 180, 130, 10))
                } else {
                    dashedPaint.color = Color.rgb(245, 70, 70)
                    canvas.drawRect(u.block.bounds, dashedPaint)
                    drawTag(canvas, u.block.bounds.left, u.block.bounds.top, "#${i + 1} $dir 除外:${u.skipReason}", Color.argb(215, 195, 35, 35))
                }
            }
        }

        private fun drawSlots(canvas: Canvas, d: ScreenDebugData) {
            // 1. 占めてよい範囲 room（薄い紫）
            dashedPaint.color = Color.argb(120, 185, 120, 255)
            for (u in d.units) {
                if (u.skipReason == null) {
                    u.block.room?.let { room -> canvas.drawRect(room, dashedPaint) }
                }
            }
            // 2. 最終描画エリア（シアン塗り・実線）と元の文字範囲（白破線）＋面積比
            strokePaint.strokeWidth = 2.5f * density
            for ((i, u) in d.units.withIndex()) {
                val drawn = u.drawnRect ?: continue
                fillPaint.color = Color.argb(65, 0, 210, 255)
                canvas.drawRect(drawn, fillPaint)
                strokePaint.color = Color.rgb(0, 215, 255)
                canvas.drawRect(drawn, strokePaint)

                dashedPaint.color = Color.argb(230, 255, 255, 255)
                canvas.drawRect(u.block.bounds, dashedPaint)

                val origArea = max(1, u.block.bounds.width() * u.block.bounds.height()).toFloat()
                val drawnArea = max(1, drawn.width() * drawn.height()).toFloat()
                val ratio = drawnArea / origArea
                val kind = if (u.expanded) "広" else "原"
                drawTag(canvas, drawn.left, drawn.top, "#${i + 1} ${"%.1f".format(ratio)}x($kind) ${drawn.width()}x${drawn.height()}", Color.argb(215, 0, 125, 165))
            }
        }

        private fun drawTag(canvas: Canvas, left: Int, top: Int, text: String, bgColor: Int) {
            val padX = 3f * density
            val padY = 2f * density
            val fm = labelPaint.fontMetrics
            val textW = labelPaint.measureText(text)
            val textH = fm.descent - fm.ascent
            val boxW = textW + padX * 2
            val boxH = textH + padY * 2
            val x = left.toFloat().coerceIn(0f, max(0f, width - boxW))
            val y = (top - boxH).coerceIn(0f, max(0f, height - boxH))
            labelBgPaint.color = bgColor
            canvas.drawRect(x, y, x + boxW, y + boxH, labelBgPaint)
            canvas.drawText(text, x + padX, y + padY - fm.ascent, labelPaint)
        }
    }
}
