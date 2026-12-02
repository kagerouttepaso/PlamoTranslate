package app.plamotranslate.screen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.plamotranslate.ocr.OcrCandidateOutcome
import app.plamotranslate.overlay.dp

/**
 * 画面翻訳のデータフロー全体（OCR候補 → グルーピング・占めてよい範囲 → 採否 → 描画エリア）を
 * 画面上だけで可視化するデバッグ用オーバーレイ（メモリ上のみ、ファイルやログには保存しない）。
 *
 * 個別タブでは操作用のキャンバスを置き、選んだ箇所の情報は下部のカードに出す。
 */
internal class ScreenDebugOverlay(
    private val context: Context,
    private val windowManager: WindowManager,
    private val translation: TranslationOverlay,
    private val raiseControls: () -> Unit,
) {
    private var data: ScreenDebugData? = null
    private var layer = DebugLayer.ALL
    private var visible = true
    private var touchCanvas: ScreenDebugCanvas? = null
    private var overviewCanvas: ScreenDebugCanvas? = null
    private var overviewIsShared = false
    private var overviewHost: WindowManager? = null
    private var barView: LinearLayout? = null
    private var listView: ScrollView? = null
    private var card: ScreenDebugCard? = null
    private val translations = mutableMapOf<Int, String>()
    private val chips = mutableMapOf<DebugLayer, TextView>()

    val showsTranslation: Boolean
        get() = barView == null || layer == DebugLayer.ALL || layer == DebugLayer.HIDE

    val isVisible: Boolean get() = visible && barView != null

    /** 切替直前の枠や一覧が写った画像を、画面変化の判定に使わないための時刻。 */
    var layerChangedAt = 0L
        private set

    val isDrawing: Boolean
        get() = isVisible && (
            touchCanvas?.visibility == View.VISIBLE || overviewIsShared || overviewHost != null ||
                listView?.visibility == View.VISIBLE
        )

    val barBounds: Rect?
        get() = barView?.takeIf { it.isLaidOut && it.visibility == View.VISIBLE }?.let { view ->
            val xy = IntArray(2).also(view::getLocationOnScreen)
            Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
        }

    /** 最新の認識結果を画面に重ねて表示する。 */
    fun show(debug: ScreenDebugData) {
        clear()
        data = debug
        val canvas = ScreenDebugCanvas(context, debug, ::select)
        if (placeCanvas(canvas)) {
            touchCanvas = canvas
            overviewCanvas = ScreenDebugCanvas(context, debug) {}
            raiseControls()
            placeBar(debug)
        }
        if (barView == null) clear() else applyLayer()
    }

    /** 撮影やのぞきに詳細カードが写らないよう、選択を破棄して残りの表示を隠す。 */
    fun setVisible(visible: Boolean) {
        this.visible = visible
        if (!visible) dismissCard()
        updateCanvasVisibility()
        if (overviewHost != null) {
            overviewCanvas?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        }
        barView?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
    }

    fun setTranslation(index: Int, text: String) {
        if (data == null) return
        translations[index] = text
        card?.takeIf { it.segmentIndex == index }?.setTranslation(text)
    }

    /** 画面から外し、メモリ上の途中経過も破棄する。 */
    fun clear() {
        dismissCard()
        touchCanvas?.let { v -> runCatching { windowManager.removeView(v) } }
        touchCanvas = null
        removeOverview()
        overviewCanvas = null
        barView?.let { v -> runCatching { windowManager.removeView(v) } }
        barView = null
        listView = null
        chips.clear()
        translations.clear()
        data = null
        visible = true
        translation.setBoxesVisible(true)
    }

    private fun placeCanvas(view: ScreenDebugCanvas): Boolean {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            fitInsetsTypes = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        view.visibility = View.INVISIBLE
        return runCatching { windowManager.addView(view, params) }.isSuccess
    }

    private fun applyLayer() {
        if (layer == DebugLayer.ALL) {
            overviewCanvas?.let { view -> view.overviewBounds?.let { placeOverview(view, it) } }
        } else {
            removeOverview()
        }
        touchCanvas?.let { view ->
            view.setLayer(layer)
            val params = view.layoutParams as WindowManager.LayoutParams
            val noTouch = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            params.flags = if (layer.inspects) params.flags and noTouch.inv() else params.flags or noTouch
            windowManager.updateViewLayout(view, params)
        }
        updateCanvasVisibility()
        translation.setBoxesVisible(showsTranslation)
    }

    private fun placeOverview(view: ScreenDebugCanvas, bounds: Rect) {
        // ユーザー補助のウィンドウなら、背後のアプリのタッチに「覆われている」が付かない。
        val trustedHost = OverlayAccessibilityService.instance?.getSystemService(WindowManager::class.java)
        if (trustedHost != null && placePassiveOverview(view, bounds, trustedHost, trusted = true)) return
        overviewIsShared = translation.setDebugDrawing(view, bounds)
        if (!overviewIsShared && translation.boxBounds.isEmpty()) {
            placePassiveOverview(view, bounds, windowManager, trusted = false)
        }
    }

    private fun placePassiveOverview(view: View, bounds: Rect, host: WindowManager, trusted: Boolean): Boolean {
        val type = if (trusted) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val params = absoluteParams(bounds, WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, type).apply {
            if (!trusted) {
                alpha = context.getSystemService(InputManager::class.java)?.maximumObscuringOpacityForTouch ?: 0.8f
            }
        }
        view.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        return runCatching { host.addView(view, params) }.onSuccess { overviewHost = host }.isSuccess
    }

    private fun removeOverview() {
        overviewHost?.let { host -> overviewCanvas?.let { runCatching { host.removeViewImmediate(it) } } }
        overviewHost = null
        if (overviewIsShared) translation.setDebugDrawing(null)
        overviewIsShared = false
    }

    private fun updateCanvasVisibility() {
        touchCanvas?.visibility = if (visible && layer.inspects) View.VISIBLE else View.INVISIBLE
    }

    private fun select(hit: DebugHit?) {
        dismissCard()
        val debug = data ?: return
        if (hit == null || !visible || !layer.inspects) return
        val detail = ScreenDebugCard(context, windowManager, debug, hit.selection)
        detail.setTranslation(detail.segmentIndex?.let(translations::get))
        val view = detail.view
        val pad = context.dp(8)
        view.setPadding(pad, pad, pad, pad)
        view.background = panelBackground()
        val metrics = windowManager.currentWindowMetrics
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout(),
        )
        val params = overlayParams(
            panelWidth(), WindowManager.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply {
            fitInsetsTypes = 0
            y = insets.bottom + pad
        }
        runCatching { windowManager.addView(view, params) }.onSuccess {
            card = detail
            touchCanvas?.highlight = hit
        }
    }

    private fun dismissCard() {
        card?.let { runCatching { windowManager.removeView(it.view) } }
        card = null
        touchCanvas?.highlight = null
    }

    private fun panelWidth(): Int =
        minOf(context.dp(380), windowManager.currentWindowMetrics.bounds.width() - context.dp(16)).coerceAtLeast(1)

    private fun panelBackground() = GradientDrawable().apply {
        setColor(Color.argb(238, 22, 24, 30))
        cornerRadius = context.dp(10).toFloat()
        setStroke(context.dp(1), Color.argb(120, 255, 255, 255))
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
            background = panelBackground()
            setPadding(padH, padV, padH, padV)
        }

        val filtered = debug.candidates.count { it.outcome is OcrCandidateOutcome.Filtered }
        val targets = debug.units.count { it.skipReason == null }
        root.addView(TextView(context).apply {
            text = "OCR ${debug.lines.size}行・除外${filtered}件  /  訳す $targets/${debug.units.size}単位"
            setTextColor(Color.rgb(225, 232, 242))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(context.dp(2), 0, context.dp(2), context.dp(4))
        })

        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        chips.clear()
        for (l in DebugLayer.entries) {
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
            ).apply { if (l != DebugLayer.HIDE) marginEnd = context.dp(3) }
            row.addView(chip, lp)
            chips[l] = chip
        }
        root.addView(row)
        styleChips()

        val params = overlayParams(
            panelWidth(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ).apply {
            y = context.statusBarHeight() + context.dp(46)
        }
        runCatching { windowManager.addView(root, params) }.onSuccess {
            barView = root
            showListIfSelected(debug)
        }
    }

    private fun selectLayer(next: DebugLayer) {
        if (next == layer) return
        val debug = data ?: return
        layerChangedAt = SystemClock.uptimeMillis()
        dismissCard()
        layer = next
        styleChips()
        applyLayer()
        showListIfSelected(debug)
    }

    private fun showListIfSelected(debug: ScreenDebugData) {
        val root = barView ?: return
        if (layer != DebugLayer.LIST) {
            listView?.visibility = View.GONE
            return
        }
        val panel = listView ?: screenDebugPanel(context, windowManager, debug).also {
            root.addView(it)
            listView = it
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

}
