package app.plamotranslate.camera

import app.plamotranslate.pipeline.translation.ModelState
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import app.plamotranslate.EngineHolder
import app.plamotranslate.llm.Language
import app.plamotranslate.log.Logs
import app.plamotranslate.AndroidCpuCompute
import app.plamotranslate.ocr.MultiScriptOcr
import app.plamotranslate.ocr.OcrEngine
import app.plamotranslate.ocr.OcrLanguage
import app.plamotranslate.overlay.BoxColors
import app.plamotranslate.overlay.TextBlock
import app.plamotranslate.overlay.recognizers
import app.plamotranslate.overlay.selectTargets
import app.plamotranslate.overlay.textLine
import app.plamotranslate.overlay.toBox
import app.plamotranslate.overlay.toRect
import app.plamotranslate.pipeline.EventLoop
import app.plamotranslate.pipeline.camera.CameraSession
import app.plamotranslate.pipeline.camera.CameraSession.Effect
import app.plamotranslate.pipeline.camera.CameraSession.Event
import app.plamotranslate.pipeline.camera.CameraSession.Settings
import app.plamotranslate.pipeline.camera.Reading
import app.plamotranslate.pipeline.camera.Sharpness
import app.plamotranslate.pipeline.compute.ComputeWaitObserver
import app.plamotranslate.pipeline.screen.Box
import app.plamotranslate.pipeline.translation.SegmentUpdate
import app.plamotranslate.pipeline.translation.TranslationStream
import app.plamotranslate.pipeline.translation.intakeFor
import app.plamotranslate.translation.Translations
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * カメラの1コマの訳の枠。[rect] は正立した画像（[LiveFrame.rotation]、[CameraGeometry]）の座標。
 * [translation] が null ならまだ訳していない。
 */
data class LiveBox(
    val rect: Rect,
    val source: String,
    val colors: BoxColors,
    val translation: String?,
    /** 画面に見えている範囲に入っているか（文字認識の画像は4:3で、縦長の画面からは左右がはみ出す）。 */
    val onScreen: Boolean = true,
)

/**
 * 表示する1コマ：縦持ちの向きの画像（一時停止のときにそのまま出す）と、その上の訳の枠。
 * [rotation] は端末の傾き（時計回り、0・90・180・270）。文字認識と枠の座標は、[bitmap] をこの角度だけ回した正立した画像のもの
 * （2026-11-06、作者の要望「横向きでも読みたい」）。
 */
data class LiveFrame(
    val bitmap: Bitmap,
    val boxes: List<LiveBox>,
    val ocrMillis: Long,
    val rotation: Int = 0,
    /** 表・メニューのモードか（訳の枠を広げずに描く）。 */
    val table: Boolean = false,
) {
    fun with(boxes: List<LiveBox>, table: Boolean = this.table) = LiveFrame(bitmap, boxes, ocrMillis, rotation, table)

    /** 正立した画像の幅と高さ。 */
    val uprightWidth: Int get() = if (rotation % 180 == 0) bitmap.width else bitmap.height
    val uprightHeight: Int get() = if (rotation % 180 == 0) bitmap.height else bitmap.width
}

/**
 * カメラ翻訳のアダプター（docs/設計/カメラ翻訳.md）。コマを読み、端末の出来事を中核の制御（[CameraSession]）へ渡し、
 * 返ってきた作業（翻訳のストリームを開く・文を渡す・止めた画像を読み直す）を行い、描く中身（[frame]）を作り直す。
 * いつ何を訳すか・何を捨てるか・ストリームを開き直すかは [CameraSession] が決める。
 *
 * 状態はすべてメインスレッドで触る。
 */
class LiveTranslator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val ocr: OcrEngine = MultiScriptOcr(null, AndroidCpuCompute),
) {
    private val _frame = MutableStateFlow<LiveFrame?>(null)
    val frame: StateFlow<LiveFrame?> = _frame.asStateFlow()

    private val session = CameraSession<BoxColors>(lineOf = { text, box -> textLine(text, box.toRect()) })

    // 再入したときも、読み取りの出来事と画像を同じ順で取り出す。採ったコマだけを枠と一緒に公開する。
    private class Input(val event: Event<BoxColors>, val frame: LiveFrame?, val timing: ReadTiming?)
    private class Update(val input: Input, val effects: List<Effect>)
    private var nextReadId = 0L
    private var lastReadTiming: ReadTiming? = null
    private val submittedRead = mutableMapOf<Long, ReadTiming>()
    internal var logFrames = false

    private data class ReadTiming(val id: Long, val captureMillis: Long, val ocrMillis: Long, val ocrWaitMillis: Long) {
        fun logFields() = "コマ#$id、撮影 ${captureMillis}ms、文字認識 ${ocrMillis}ms（貸出待ち ${ocrWaitMillis}ms）"
    }

    private data class ReadResult(
        val readings: List<Reading<BoxColors>>,
        val ocrMillis: Long,
        val waitMillis: Long,
        val totalMillis: Long,
    )

    /** 中核の制御の入口（作業の中で出た出来事は、今の作業を終えてから渡す。[EventLoop]）。init より前に置く。 */
    private val loop = EventLoop<Input, Update>(
        handle = { input -> listOf(Update(input, session.handle(input.event))) },
        perform = ::perform,
    )

    /** 訳すストリームと、その結果の購読。 */
    private var stream: TranslationStream? = null
    private var streamCollector: Job? = null

    /**
     * 訳し方（原文の言語・訳す先・モード）。作るときは [Settings.of] で。変えると中核の制御に渡す（ストリームを開き直すかは
     * [CameraSession] が決める）。原文の言語は動かす認識器も決め（overlay/SourceLanguages.kt）、訳す先は訳す必要があるかの判定
     * （selectTargets）にも使う。
     */
    var settings: Settings = Settings.of(null, Language.JA, table = false)
        set(value) {
            // 中核の制御と同じ規則で正した値を持つ（認識器と訳す必要があるかの判定も、正した値で決める）
            val normalized = Settings.of(value.source, value.target, value.table)
            if (field != normalized) {
                field = normalized
                settingsChanged()
            }
        }

    /** 一時停止中か（正本は [CameraSession.paused]。中核の制御が状態を変えるたびに写す）。画面の表示とコマを読むかに使う。 */
    private val _paused = MutableStateFlow(false)
    val paused: StateFlow<Boolean> = _paused.asStateFlow()

    /** 一時停止する・再開する。一時停止は読むのを止めて見えている段落を固定するだけで、訳し方は変えない（[CameraSession]）。 */
    fun setPaused(value: Boolean) {
        if (value && !session.paused) {
            pausedAt = SystemClock.uptimeMillis()
            val s = session.stats()
            Logs.i("カメラ翻訳: 一時停止（見えている訳待ち ${s.waitingOnScreen}件、訳している途中 ${s.inFlight}件、" +
                "ここまでに渡した ${s.submitted}件・うち訳し直し ${s.resubmitted}件、読めた行 ${s.read}件・うちぶれて軽くした ${s.blurred}件）")
        }
        if (!value) pausedAt = null
        dispatch(if (value) Event.Paused else Event.Resumed)
    }

    /** 一時停止した時刻（見えている訳がそろうまでの時間をログに出すため）。 */
    private var pausedAt: Long? = null

    /** 画面（映像の表示）の大きさ。画面に見えている範囲の計算に使う。呼ぶ側が表示の大きさが決まったら入れる。 */
    @Volatile var viewWidth = 0
    @Volatile var viewHeight = 0


    init {
        settingsChanged()
        // 翻訳モデルの読み込み・切り替えと、同時に訳す数の変化を、エンジンの世代と一緒にそのまま出来事にする（ストリームを
        // 開き直すかは CameraSession が世代で決める）。ストリームに一度に渡しておく数は、同時に訳す数から `intakeFor` で決まる
        scope.launch {
            EngineHolder.ensureLoaded(context)
            EngineHolder.state.map { it as? ModelState.Ready }
                .filterNotNull()
                .map { Event.EngineReady(it.generation, intakeFor(it.parallel), it.model.origin.quality) }
                .distinctUntilChanged()
                .collect(::dispatch)
        }
    }

    private fun settingsChanged() {
        dispatch(Event.SettingsChanged(settings))
    }

    /**
     * 1コマを読む。終わるまで次のコマは渡さないこと（呼ぶ側で間引く）。
     * [bitmap] は縦持ちの向きの画像、[rotation] は端末の傾き（時計回り、0・90・180・270）。
     */
    suspend fun process(bitmap: Bitmap, rotation: Int = 0, captureMillis: Long = 0) {
        if (session.paused) return
        val epoch = session.readEpoch
        val result = read(bitmap, rotation) ?: return
        val timing = recordRead(result, captureMillis)
        val screen = CameraGeometry.visibleRect(bitmap.width, bitmap.height, rotation, viewWidth.toFloat(), viewHeight.toFloat())
            ?.let { Box(floor(it.left).toInt(), floor(it.top).toInt(), ceil(it.right).toInt(), ceil(it.bottom).toInt()) }
        val image = LiveFrame(bitmap, emptyList(), result.totalMillis, rotation, table = settings.table)
        loop.dispatch(Input(Event.Read(result.readings, screen, rotation = rotation, epoch = epoch), image, timing))
    }

    private fun recordRead(result: ReadResult, captureMillis: Long): ReadTiming =
        ReadTiming(++nextReadId, captureMillis, result.ocrMillis, result.waitMillis).also {
            if (logFrames) Logs.i("カメラ翻訳: ${it.logFields()}、翻訳は段落ごとに記録")
        }

    /** 縦持ちの画像を正立させて読み、訳す行の読み取りと、かかった時間を返す。読めなければ null。 */
    private suspend fun read(bitmap: Bitmap, rotation: Int): ReadResult? {
        val selected = settings
        return try {
            // 回転、訳す対象の選択、背景色・鋭さの測定は画素を読むため、画面のスレッドに戻さず続けて行う。
            withContext(Dispatchers.Default) {
                val upright = if (rotation == 0) bitmap else Bitmap.createBitmap(
                    bitmap, 0, 0, bitmap.width, bitmap.height, CameraGeometry.portraitToUpright(bitmap.width, bitmap.height, rotation), false,
                )
                try {
                    recognize(upright, selected.source.recognizers, selected.target)
                } finally {
                    if (upright !== bitmap) upright.recycle()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w("カメラ翻訳: 文字認識に失敗", e)
            null
        }
    }

    private suspend fun recognize(image: Bitmap, language: OcrLanguage, target: Language): ReadResult {
        val t0 = SystemClock.uptimeMillis()
        var waitMillis = 0L
        val lines = withContext(ComputeWaitObserver { queuedAt, grantedAt -> waitMillis = (grantedAt - queuedAt) / 1_000_000 }) {
            ocr.recognize(image, language)
        }
        val ocrMillis = SystemClock.uptimeMillis() - t0
        val targets = selectTargets(lines.map(TextBlock::of), image, statusBarHeight = 0, target = target)
        val sharpness = LineSharpness(image)
        val readings = targets.mapNotNull {
            // 1文字だけの読み取りは誤読が多い。韓国語のラベルを中国語の「太」「我」と読むなど。
            if (it.sourceText.count { c -> c.isLetter() } < 2) null
            else Reading(it.block.bounds.toBox(), it.sourceText, it.slot.colors, sharpness.measure(it.block.bounds))
        }
        return ReadResult(readings, ocrMillis, waitMillis, SystemClock.uptimeMillis() - t0)
    }

    /** 行の範囲の画像の鋭さ（[Sharpness]。手ぶれ・ピンぼけのコマの読み取りを、多数決で軽くするため）。 */
    private class LineSharpness(private val image: Bitmap) {
        // 同じコマの行では作業領域を再利用する。停止画像の読み直しとは共有しない。
        private var pixels = IntArray(0)
        private val area = Rect()

        fun measure(bounds: Rect): Double? {
            area.set(bounds)
            if (!area.intersect(0, 0, image.width, image.height)) return null
            val w = area.width()
            val h = area.height()
            if (pixels.size < w * h) pixels = IntArray(w * h)
            image.getPixels(pixels, 0, w, area.left, area.top, w, h)
            return Sharpness.of(pixels, w, h)
        }
    }

    /** 止めた画像を読み直す（一時停止中に原文の言語を変えたとき）。 */
    private suspend fun readStill() {
        val f = _frame.value ?: return
        val epoch = session.readEpoch
        val result = read(f.bitmap, f.rotation) ?: return
        val event = Event.Read(result.readings, screen = null, still = true, epoch = epoch)
        loop.dispatch(Input(event, null, recordRead(result, captureMillis = 0)))
    }

    fun close() {
        stream?.close()
        streamCollector?.cancel()
        ocr.close()
    }

    private fun boxes(): List<LiveBox> = session.boxes().map {
        LiveBox(it.box.toRect(), it.source, it.look ?: BoxColors.DEFAULT, it.translation, it.onScreen)
    }

    private fun dispatch(event: Event<BoxColors>) = loop.dispatch(Input(event, null, null))

    /** 同じ出来事の作業をすべて行ってから、採用した画像とその時点の枠を一度に公開する。 */
    private fun perform(update: Update) {
        val input = update.input
        val event = input.event
        var image = _frame.value
        if (event is Event.Read && event.still && event.epoch == session.readEpoch) lastReadTiming = input.timing
        for (effect in update.effects) when (effect) {
            is Effect.OpenStream -> openStream(effect.options)
            is Effect.Submit -> {
                lastReadTiming?.let { timing -> effect.segments.forEach { submittedRead[it.id] = timing } }
                stream?.submit(effect.segments)
            }
            Effect.ReadStill -> scope.launch { readStill() }
            Effect.VisibleComplete -> pausedAt?.let {
                Logs.i("カメラ翻訳: 一時停止から見えている訳がそろうまで ${SystemClock.uptimeMillis() - it}ms")
                pausedAt = null
            }
            Effect.ShowFrame -> {
                image = checkNotNull(input.frame)
                lastReadTiming = input.timing
            }
        }
        _paused.value = session.paused
        if (image != null) _frame.value = image.with(boxes(), table = settings.table)
    }

    /** 前のストリームを閉じ、[options] で翻訳のストリームを開き直す。渡していた文はストリームと一緒に消える。 */
    private fun openStream(options: TranslationStream.Options) {
        stream?.close()
        streamCollector?.cancel()
        submittedRead.clear()
        val s = Translations.open(scope, context, options)
        stream = s
        streamCollector = scope.launch { s.updates.collect(::onUpdate) }
        dispatch(Event.StreamOpened)
    }

    private fun onUpdate(u: SegmentUpdate) {
        val event = when (u) {
            is SegmentUpdate.Partial -> Event.Partial(u.id, u.text)
            is SegmentUpdate.Final -> {
                val read = submittedRead.remove(u.id)?.let { "${it.logFields()}、" }.orEmpty()
                Logs.i("カメラ翻訳: ${read}段落#${u.id}、翻訳 ${u.millis}ms（貸出待ち ${u.computeWaitMillis}ms）${if (u.cached) "、キャッシュ" else ""}")
                Event.Final(u.id, u.text)
            }
            is SegmentUpdate.Failed -> {
                submittedRead.remove(u.id)
                Logs.w("カメラ翻訳: 翻訳に失敗 ${u.message}")
                Event.Failed(u.id)
            }
        }
        dispatch(event)
    }
}
