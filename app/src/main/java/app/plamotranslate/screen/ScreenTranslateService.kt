package app.plamotranslate.screen

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import app.plamotranslate.EngineHolder
import app.plamotranslate.AdvancedPreferences
import app.plamotranslate.R
import app.plamotranslate.log.Logs
import app.plamotranslate.models.ModelCatalog
import app.plamotranslate.models.TranslationModel
import app.plamotranslate.pipeline.translation.ModelState
import app.plamotranslate.AndroidCpuCompute
import app.plamotranslate.ocr.MultiScriptOcr
import app.plamotranslate.ocr.OcrCandidateTrace
import app.plamotranslate.overlay.toBox
import app.plamotranslate.pipeline.compute.ComputeWaitObserver
import app.plamotranslate.pipeline.screen.SceneProfile
import app.plamotranslate.pipeline.screen.ScreenChange
import app.plamotranslate.pipeline.screen.ScreenSession
import app.plamotranslate.pipeline.screen.ScreenSessionLoop
import app.plamotranslate.pipeline.screen.ScreenSession.Effect
import app.plamotranslate.pipeline.screen.ScreenSession.SessionEvent
import app.plamotranslate.pipeline.screen.StartJudge
import app.plamotranslate.pipeline.screen.Thumb
import app.plamotranslate.pipeline.screen.Validity
import app.plamotranslate.pipeline.screen.ValidityJudge
import app.plamotranslate.pipeline.translation.MemoryCache
import app.plamotranslate.pipeline.translation.Segment
import app.plamotranslate.pipeline.translation.SegmentUpdate
import app.plamotranslate.pipeline.translation.TranslationStream
import app.plamotranslate.translation.SqlitePersistentCache
import app.plamotranslate.translation.Translations
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 画面翻訳のフォアグラウンドサービス（docs/設計/画面翻訳.md）。
 *
 * このサービスは部品をつなぐだけで、何をするかは決めない。
 * - 制御：画面翻訳の状態遷移（中核の [ScreenSession]）が、出来事を受け取って次の状態と作業を決める（[dispatch]）。
 * - 作業の実行：状態遷移が返した作業（[Effect]）を、端末の部品（撮影・文字認識・翻訳のストリーム・訳の枠）で行い、結果をセッション番号つきの
 *   出来事として状態遷移へ返す（[perform]）。
 * - 監視：届いた画面を、待ちの間は開始の判定A（[StartJudge]）へ、訳している間と表示している間は有効性の判定B（[ValidityJudge]）へ渡す（[watch]）。
 * - イベント：フローティングボタン・メニュー・ほかのアプリに触れた・ユーザー補助の画面の切り替わり・画面の回転を、出来事にして状態遷移へ渡す。
 *
 * 状態・判定器・作業の材料は、すべてメインスレッドで触る。
 */
class ScreenTranslateService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var projection: MediaProjection? = null
    private var capturer: ScreenCapturer? = null
    private var button: FloatingButton? = null
    private var overlay: TranslationOverlay? = null
    private var debugOverlay: ScreenDebugOverlay? = null
    private var computeOverlay: ScreenComputeOverlay? = null
    private var menu: ScreenMenu? = null
    private var touchWatcher: TouchWatcher? = null
    private val preferences by lazy { ScreenPreferences(this) }
    private val advancedPreferences by lazy { AdvancedPreferences(this) }
    private val ocr by lazy { MultiScriptOcr(ModelCatalog.ocrDir(this), AndroidCpuCompute) }

    /** 翻訳のメモリのキャッシュ。1回の翻訳ごとに開く翻訳のストリームで共有する（モデルを切り替えても捨てず、品質で選ぶ。永続キャッシュを消したら捨てる）。 */
    private val memoryCache = MemoryCache()
    private var debugReceiver: BroadcastReceiver? = null
    private var orientation = Configuration.ORIENTATION_UNDEFINED

    /** 状態遷移の入口（出来事を順に渡す。作業の中で出た出来事は、今の作業を終えてから渡す）。 */
    private val loop = ScreenSessionLoop(ScreenSession.Trigger.TAP, ::perform)
    private val state: ScreenSession.State get() = loop.state

    /** 場面の設定と、それに合わせた判定器。設定を変えたら作り直す（[applyProfile]）。 */
    private var profile = SceneProfile.NORMAL
    private var startJudge = StartJudge(profile.start)
    private var validity = ValidityJudge(profile.validity)

    /** 今の1回の翻訳の作業とデータ（[Work]）。状態遷移は番号だけを持つ。 */
    private var work: Work? = null

    /** 撮る・のぞくために自分の表示を隠している間。監視はこの間の画面を判定器へ渡さない。 */
    private var hiding = false
        set(value) {
            field = value
            placeComputeOverlay()
        }
    private var modelJob: Job? = null

    /** メニューを出している間だけ、翻訳モデルの状態を購読する。 */
    private var menuJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    /** 画面を回したら、前の向きで置いた訳の枠は位置が合わないので消す。フローティングボタンは今の画面の同じ割合の位置へ移す。 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 端末の明暗をフローティングボタンに渡す（塗り直すかはボタンが決める）
        button?.configurationChanged(newConfig)
        if (newConfig.orientation == orientation) return
        orientation = newConfig.orientation
        menu?.dismiss()
        button?.fitToScreen()
        dispatch(SessionEvent.Rotated)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY

        // Android 14以降は、getMediaProjection より前にフォアグラウンドへ上げておく必要がある
        startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA)
        val mp = data?.let { getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, it) }
        if (mp == null) {
            Toast.makeText(this, "画面の撮影を開始できませんでした", Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }
        // Android 14以降は createVirtualDisplay の前にコールバックの登録が必須
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() = stopSelf()
        }, Handler(Looper.getMainLooper()))
        projection = mp
        capturer = ScreenCapturer(this, mp)
        orientation = resources.configuration.orientation

        val wm = getSystemService(WindowManager::class.java)
        if (advancedPreferences.computeMonitor) computeOverlay = ScreenComputeOverlay(this, wm)
        overlay = TranslationOverlay(this, wm).also {
            it.onStatusLayout = ::placeComputeOverlay
            it.onStatusTap = { dispatch(SessionEvent.StatusTapped) }
            it.onBoxesUnplaced = { work?.let { w -> dispatch(SessionEvent.BoxesUnplaced(w.session)) } }
            it.opaqueWithAccessibility = { preferences.opaqueOverlay }
        }
        // ユーザー補助がつながっていれば、ほかのアプリ・画面への切り替わりをイベントにする（docs/資料/端末の能力.md「問い1」）
        OverlayAccessibilityService.onWindowChanged = ::onWindowChanged
        OverlayAccessibilityService.onScrolled = ::onScrolled
        touchWatcher = TouchWatcher(this, wm, ::onScreenTouch).also { it.show() }
        menu = ScreenMenu(this, wm).also {
            it.onDismiss = {
                menuJob?.cancel()
                dispatch(SessionEvent.MenuClosed)
            }
        }
        button = FloatingButton(this, wm, onTap = ::onButtonTap, onLongPress = ::showMenu).also {
            it.onMoved = ::placeComputeOverlay
            it.setMode(preferences.source.buttonBadge(), preferences.trigger == ScreenTrigger.AUTO)
            it.setActive(true)
            it.show()
        }
        EngineHolder.ensureLoaded(this)
        applyProfile()
        loop.start(preferences.trigger.toTrigger())
        placeComputeOverlay()
        scope.launch { watch() }
        scope.launch { watchAccessibility() }
        registerDebugReceiver()
        _running.value = true
        return START_NOT_STICKY
    }

    // ---- 制御：出来事を状態遷移へ渡し、返った作業を行う ----

    private fun dispatch(event: SessionEvent) {
        loop.dispatch(event)
        placeComputeOverlay()
    }

    private fun placeComputeOverlay() {
        computeOverlay?.place(overlay?.windowBounds().orEmpty() + listOfNotNull(button?.bounds), hiding || state.menuOpen)
    }

    private fun showDebugOverlay(data: ScreenDebugData) {
        val translation = overlay ?: return
        val diagnostics = debugOverlay ?: ScreenDebugOverlay(this, getSystemService(WindowManager::class.java), translation) {
            button?.bringToFront()
            translation.bringStatusToFront()
        }.also { debugOverlay = it }
        diagnostics.show(data)
    }

    private fun perform(effect: Effect) {
        when (effect) {
            is Effect.Capture -> capture(effect.session)
            is Effect.BeginValidity -> workOf(effect.session)?.frame?.reference?.let(validity::begin)
            is Effect.Recognize -> recognize(effect.session)
            is Effect.NothingToTranslate -> workOf(effect.session)?.let { w ->
                w.page?.let { page ->
                    overlay?.showStatus(page.error ?: "訳す文字が見つかりませんでした（文字認識 ${page.ocrMillis}ms）")
                    page.debug?.let(::showDebugOverlay)
                    val outcome = if (page.error == null) "、訳す文字なし" else "、文字認識に失敗"
                    logTiming(w, translateMillis = 0, outcome = outcome)
                }
            }
            is Effect.Translate -> translate(effect.session)
            is Effect.Finished -> workOf(effect.session)?.let {
                // 閉じたときにストリームの数（キャッシュ・チャンク）が入るので、閉じてから記録する
                it.run?.close()
                finished(it)
            }
            is Effect.CaptureFailed -> overlay?.showStatus("画面を撮影できませんでした")
            is Effect.BoxesFailed -> {
                val message = "訳の枠を出せませんでした"
                if (overlay?.showStatus(message) != true) Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
            is Effect.Failed -> {
                overlay?.showStatus("翻訳に失敗しました: ${effect.message}")
                workOf(effect.session)?.let { w ->
                    w.run?.close()
                    logTiming(w, w.run?.let { SystemClock.uptimeMillis() - it.startedAt } ?: 0, "、翻訳に失敗")
                }
            }
            is Effect.Peek -> peek(effect.session)
            is Effect.ShowBoxes -> {
                debugOverlay?.setVisible(true)
                overlay?.setBoxesVisible(debugOverlay?.showsTranslation ?: true)
            }
            is Effect.Cancel -> {
                Logs.i("画面翻訳: ${effect.reason}ので${if (effect.working) "取り消した" else "表示を消した"}")
                cancel(effect.session)
            }
            Effect.ClearOverlay -> {
                overlay?.clear()
                debugOverlay?.clear()
            }
            Effect.EndValidity -> validity.end()
            Effect.ResetStart -> startJudge.reset(SystemClock.uptimeMillis())
            Effect.EndStart -> startJudge.end()
            is Effect.ButtonActive -> button?.setActive(effect.active)
            is Effect.Notice -> Toast.makeText(this, effect.text, Toast.LENGTH_SHORT).show()
        }
    }

    private fun workOf(session: Int): Work? = work?.takeIf { it.session == session }

    /** セッションの作業（撮影・文字認識・翻訳・のぞき）を取り消し、材料を捨てる。 */
    private fun cancel(session: Int) {
        val w = workOf(session) ?: return
        w.release()
        work = null
        hiding = false
        button?.setVisible(true)
    }

    // ---- 作業の実行（工程：撮る → 読む・まとめる・選ぶ・枠を決める → 訳す・流し込む） ----

    /**
     * 撮る工程：自分の表示を隠して画面を撮り、1回の翻訳の前提（[ScreenFrame]）を作る。
     * 場面の設定が数枚を重ねるなら、続けて撮って中央値の1枚にする（[FrameStack]）。工程の中身（言語・まとめ方など）もここで決める。
     */
    private fun capture(session: Int) {
        val w = Work(session).also { work = it }
        val capturer = capturer ?: return dispatch(SessionEvent.Captured(session, ok = false))
        val profile = profile
        val choice = LayoutChoice.of(preferences.source, preferences.settings, profile)
        scope.launch(w.job) {
            val hiddenAt = SystemClock.uptimeMillis()
            hiding = true
            val captured = try {
                val hadDebugOverlay = debugOverlay?.isVisible == true
                button?.setVisible(false)
                overlay?.clear()
                debugOverlay?.clear()
                delay(HIDE_SETTLE_MS)
                // 消した後に描かれた画面（1フレーム＝約16ms後以降に届いたもの）を使う
                captureScreen(capturer, since = hiddenAt + 16, profile, requireFresh = computeOverlay != null || hadDebugOverlay)
            } finally {
                if (work === w) {
                    button?.setVisible(true)
                    hiding = false
                }
            }
            val captureMillis = SystemClock.uptimeMillis() - hiddenAt
            if (captured != null) {
                val (image, frames) = captured
                w.captured(
                    image,
                    ScreenFrame(
                        reference = image.toThumb(),
                        frames = frames,
                        captureMillis = captureMillis,
                        width = image.width,
                        height = image.height,
                        statusBar = statusBarHeight(),
                        choice = choice,
                    ),
                )
            } else Logs.i("画面翻訳: 撮影#$session、撮影 ${captureMillis}ms、撮影に失敗")
            dispatch(SessionEvent.Captured(session, ok = captured != null))
        }
    }

    private suspend fun captureScreen(capturer: ScreenCapturer, since: Long, profile: SceneProfile, requireFresh: Boolean): Pair<Bitmap, Int>? {
        if (profile.stackFrames <= 1) return capturer.capture(since, requireFresh = requireFresh)?.let { it to 1 }
        val frames = capturer.captureFrames(since, profile.stackFrames, profile.stackIntervalMs, requireFresh = requireFresh)
        if (frames.isEmpty()) return null
        if (frames.size == 1) return frames[0] to 1
        val stacked = try {
            FrameStack.median(frames)
        } finally {
            frames.forEach { it.recycle() }
        }
        return stacked to frames.size
    }

    /**
     * 読む工程を動かし、続けてまとめる・選ぶ・枠を決める工程（[PageLayout.of]）を行う。前提（[ScreenFrame]）は読むだけ。
     * 撮影画像は [Work.takeImage] で受け取り、この工程が終わったら解放する。
     */
    private fun recognize(session: Int) {
        val w = workOf(session) ?: return
        val frame = w.frame ?: return
        // 撮影画像はここで受け取って持ち主になり、読む工程が終わったら（始まる前に取り消されても、取り消されて止まっても）
        // 解放する。文字認識は戻るまで画像を読む（OcrEngine.recognize の約束）ので、終わった後なら安全
        val image = w.takeImage() ?: return
        val choice = frame.choice
        scope.launch(w.job) {
            overlay?.showStatus("文字を読んでいます…")
            val t0 = SystemClock.uptimeMillis()
            var error: String? = null
            var waitMillis = 0L
            val showDebug = advancedPreferences.screenDebugOverlay
            val paddleKoMinConfidence = advancedPreferences.paddleKoMinConfidence
            var candidates: List<OcrCandidateTrace>? = null
            var detSize: String? = null
            val lines = try {
                // 白縁取り・白抜きの文字にも強い読み方（OutlinedText）は、場面の設定で選ぶ
                withContext(ComputeWaitObserver { queuedAt, grantedAt -> waitMillis = (grantedAt - queuedAt) / 1_000_000 }) {
                    if (showDebug) {
                        val trace = ocr.recognizeWithTrace(
                            image, choice.ocrLanguage, outlined = choice.outlined,
                            paddleKoMinConfidence = paddleKoMinConfidence,
                        )
                        candidates = trace.candidates
                        detSize = trace.detSize
                        trace.lines
                    } else if (choice.outlined) {
                        ocr.recognizeOutlined(image, choice.ocrLanguage, paddleKoMinConfidence)
                    } else {
                        ocr.recognize(image, choice.ocrLanguage, paddleKoMinConfidence)
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                error = "文字を読めませんでした: ${e.message}"
                emptyList()
            }
            // 枠の色も撮影画像から読むので、解放はその後
            val page = PageLayout.of(
                frame,
                image,
                lines,
                SystemClock.uptimeMillis() - t0,
                waitMillis,
                error,
                candidates = candidates,
                detSize = detSize,
                drawnRects = if (showDebug) { t -> OverlayStyle.boxRect(this@ScreenTranslateService, t.slot) } else null,
            )
            w.laidOut(page)
            dispatch(SessionEvent.Recognized(session, page.targets.size))
        }.invokeOnCompletion { image.recycle() }
    }

    /** 訳す・流し込む工程：空の訳の枠を出し、翻訳のストリームを開いて訳を流し込む。 */
    private fun translate(session: Int) {
        val w = workOf(session) ?: return
        val frame = w.frame
        val targets = w.page?.targets
        if (frame == null || targets == null) {
            // 状態遷移は撮れて読めた後にだけ訳させるので、ここへは来ない。来ても翻訳中のまま止めない
            dispatch(SessionEvent.TranslationFailed(session, "訳す文字がありません"))
            return
        }
        overlay?.show(targets.map { it.slot }, "${targets.size}件を翻訳中…")
        if (work !== w) return
        w.page?.debug?.let(::showDebugOverlay)
        val source = frame.choice.source
        scope.launch(w.job) {
            if (EngineHolder.awaitSettled(this@ScreenTranslateService) !is ModelState.Ready) {
                dispatch(SessionEvent.TranslationFailed(session, "翻訳モデルを読めません。アプリを開いて確認してください"))
                return@launch
            }
            // 1回の翻訳ごとに翻訳のストリームを開き、訳し終えた・失敗したら状態遷移の作業（Finished・Failed）で閉じる
            // （docs/設計/翻訳コア.md「翻訳の契約」）。閉じると購読が終わる。取り消したら作業ごと止まる。
            // メモリのキャッシュはサービスが持って翻訳どうしで共有し、永続キャッシュ（端末のデータベース）で次に始めたときも使う
            val persistent = SqlitePersistentCache.get(this@ScreenTranslateService)
            val stream = Translations.open(this, this@ScreenTranslateService, TranslationStream.Options(source, SCREEN_TARGET), memoryCache, persistent)
            val run = TranslationRun(SystemClock.uptimeMillis(), stream).also(w::translating)
            try {
                stream.submit(targets.mapIndexed { i, t -> Segment(i.toLong(), t.sourceText) })
                // 閉じた後もチャンネルに溜まっていた更新は届くので、閉じたら（訳し終えた・失敗した）読むのをやめる
                stream.updates.takeWhile { !run.closed }.collect { u ->
                    when (u) {
                        is SegmentUpdate.Partial -> showTranslation(u.id.toInt(), u.text)
                        is SegmentUpdate.Final -> {
                            showTranslation(u.id.toInt(), u.text)
                            // 最後の確定で状態遷移が Finished を返し、その場で記録する（finished）。それより前にキャッシュのヒット数を渡す
                            run.stats = stream.stats
                            dispatch(SessionEvent.SegmentDone(session))
                        }
                        is SegmentUpdate.Failed -> dispatch(SessionEvent.TranslationFailed(session, u.message))
                    }
                }
            } finally {
                run.close()
            }
        }
    }

    private fun showTranslation(index: Int, text: String) {
        overlay?.setTranslation(index, text)
        debugOverlay?.setTranslation(index, text)
    }

    /** 全部の訳が確定した：上部に件数と時間を出し、記録する。 */
    private fun finished(w: Work) {
        val frame = w.frame ?: return
        val page = w.page ?: return
        val run = w.run ?: return
        val translateMillis = SystemClock.uptimeMillis() - run.startedAt
        // 数枚を撮って重ねるときは、撮る時間も待ち時間なので含める
        val total = page.ocrMillis + translateMillis + if (frame.frames > 1) frame.captureMillis else 0
        val stacked = if (frame.frames > 1) "・${frame.frames}枚重ね" else ""
        overlay?.showStatus("${page.targets.size}件・${"%.1f".format(total / 1000.0)}秒・${run.model}$stacked")
        logTiming(w, translateMillis)
    }

    private fun logTiming(w: Work, translateMillis: Long, outcome: String = "") {
        val frame = w.frame ?: return
        val page = w.page ?: return
        val run = w.run
        val stats = run?.stats
        val translated = stats?.let {
            "、モデル ${run.model}、キャッシュ メモリ${it.memoryHits}・データベース${it.storedHits}、訳した${it.pieces}チャンク（訳し直し${it.retried}、打ち切り${it.stopped}）"
        }.orEmpty()
        Logs.i("画面翻訳: 撮影#${w.session}、${page.lines}行・${page.units}単位中${page.targets.size}件（${frame.choice.grouping}）、" +
            "撮影 ${frame.captureMillis}ms（${frame.frames}枚）、文字認識 ${page.ocrMillis}ms（貸出待ち ${page.ocrWaitMillis}ms）、" +
            "翻訳 ${translateMillis}ms（貸出待ち ${stats?.computeWaitMillis ?: 0}ms）、重要度 ${importance()}、画面 ${frame.size}、" +
            "ステータスバー ${frame.statusBar}px$translated$outcome",
        )
    }

    /**
     * 自動で訳を出しているときに触れたら、触れた操作に画面が応えるのを待ってから、訳の枠を隠して枠の下を撮り、
     * 判定Bで原文が変わったかを見る（ゲームの台詞送り：変わるのは訳の枠の真下だけで、枠の外では気づけない）。
     * 結果は [SessionEvent.Peeked] で状態遷移へ返し、取り消すか枠を戻すかは状態遷移が決める。のぞいている間に表示を
     * やめれば、作業ごと取り消される（[Effect.Cancel]）。
     */
    private fun peek(session: Int) {
        // のぞきの作業は、取り消されたとき（セッションごと止まる）のほかは、必ず Peeked を返す（返らないと、状態遷移は
        // のぞいている間のまま次ののぞきを始めない）
        val w = workOf(session) ?: return dispatch(SessionEvent.Peeked(session, invalid = null))
        val frames = profile.validity.peekFrames
        val interval = profile.validity.peekIntervalMs
        scope.launch(w.job) {
            val invalid = try {
                delay(PEEK_DELAY_MS)
                peekUnderBoxes(w, frames, interval)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Logs.w("自動翻訳: 訳の枠の下をのぞけませんでした", e)
                null
            }
            dispatch(SessionEvent.Peeked(session, invalid))
        }
    }

    /** 重ね表示を隠して撮り、判定Bで原文が変わったかを見る。変わっていれば理由を返す。 */
    private suspend fun peekUnderBoxes(w: Work, frames: Int, interval: Long): String? {
        val capturer = capturer ?: return null
        val overlay = overlay ?: return null
        val boxes = overlay.boxBounds
        if (boxes.isEmpty() && debugOverlay?.isDrawing != true) return null
        hiding = true
        val thumbs = mutableListOf<Thumb>()
        try {
            val hiddenAt = SystemClock.uptimeMillis()
            overlay.setBoxesVisible(false)
            debugOverlay?.setVisible(false)
            delay(HIDE_SETTLE_MS)
            // 枠を隠した後の画面を撮る。枚数と間隔は場面の設定（動く画面は3枚の中央値で背景の動きを消す）
            var after = hiddenAt + 16
            val deadline = SystemClock.uptimeMillis() + PEEK_TIMEOUT_MS
            while (thumbs.size < frames && SystemClock.uptimeMillis() < deadline) {
                capturer.latestThumb(after)?.let { (t, at) ->
                    thumbs += t
                    after = at + interval
                }
                delay(16)
            }
        } finally {
            if (work === w) hiding = false
        }
        if (thumbs.isEmpty()) return null
        val clean = if (thumbs.size >= 3) ScreenChange.median(thumbs) else thumbs.last()
        val verdict = if (boxes.isNotEmpty()) {
            validity.peek(clean, boxes.map { it.toBox() })
        } else {
            // 訳す対象がなくても、診断の枠や一覧で監視中の判定Bは止まる。表示を隠した画像で画面の変化を確かめる。
            val own = (overlay.occupiedRects() + listOfNotNull(button?.bounds, computeOverlay?.bounds)).map { it.toBox() }
            validity.feed(clean, emptyList(), own, watchOutside = state.watchOutside)
        }
        Logs.i("自動翻訳: 触れたので重ね表示を外して画面を見た（$verdict）")
        return (verdict as? Validity.Invalid)?.label
    }

    // ---- 監視：届いた画面を判定器へ ----

    /**
     * [AUTO_POLL_MS] ごとに新しく届いた画面をグリッドに縮め（[ScreenCapturer.latestThumb]）、待ちの間は開始の判定Aへ、
     * 訳している間と表示している間は有効性の判定Bへ渡す。判定の結果は出来事にして状態遷移へ渡す。
     */
    private suspend fun watch() {
        var lastAt = 0L
        while (true) {
            delay(AUTO_POLL_MS)
            val capturer = capturer ?: return
            // 撮る・のぞくために自分の表示を隠している間は判定しない（隠した画面は、比べる基準と違う）
            if (hiding) continue
            val monitorBeforeSample = computeOverlay?.bounds
            val sample = capturer.latestThumb(lastAt)
            val now = SystemClock.uptimeMillis()
            if (sample != null) lastAt = sample.second
            if (hiding) continue
            val thumb = sample?.first
            val ownControls = listOfNotNull(button?.bounds, monitorBeforeSample, computeOverlay?.bounds, debugOverlay?.barBounds)
                .distinct().map { it.toBox() }
            // 判定Aは状態遷移の作業（ResetStart・EndStart）の間だけ、判定Bは BeginValidity・EndValidity の間だけ動く。
            // どちらへ渡すかはそれぞれが動いているかで決め、互いに排他にしない（片方が残っても、もう片方を黙らせない）
            if (startJudge.active) {
                val own = thumb?.let { t -> ScreenChange.mask(t, ownControls) }
                if (startJudge.feed(thumb, now, own)) dispatch(SessionEvent.Settled)
            }
            // 枠・一覧の表示中や切替直後のフレームは、元の画面の変化の判定には使わない。
            val diagnostics = debugOverlay
            val debugVisible = diagnostics != null &&
                (diagnostics.isDrawing || (sample != null && sample.second <= diagnostics.layerChangedAt + HIDE_SETTLE_MS))
            if (validity.active && thumb != null && !debugVisible) {
                val own = overlay?.occupiedRects().orEmpty().map { it.toBox() } + ownControls
                val boxes = overlay?.boxBounds.orEmpty().map { it.toBox() }
                val verdict = validity.feed(thumb, boxes, own, watchOutside = state.watchOutside)
                if (verdict is Validity.Invalid) dispatch(SessionEvent.Invalidated(verdict.label))
            }
        }
    }

    // ---- イベント ----

    /** フローティングボタンのタップ。タップで訳すときは訳す・消す、自動で訳すときは監視を止める・再開する（状態遷移が決める）。 */
    private fun onButtonTap() {
        menu?.dismiss()
        dispatch(SessionEvent.ButtonTapped)
    }

    /** ほかのアプリの画面に触れたとき（[TouchWatcher]。自分のボタン・メニュー・表示への操作は除いてある）。 */
    private fun onScreenTouch() {
        dispatch(SessionEvent.OutsideTouched)
    }

    /** ほかのアプリ・画面への切り替わり（ユーザー補助のイベント。アプリの切り替え・ホーム・最近使ったアプリ・別の画面）。 */
    private fun onWindowChanged() {
        dispatch(SessionEvent.Invalidated("ほかのアプリの画面が切り替わった"))
    }

    /**
     * ほかのアプリの中身がスクロールした（ユーザー補助のイベント）。原文が動いたので、訳している途中の処理と出している訳を取り消す。
     * ユーザー補助のイベントは約0.1秒間引いて届くので、通常のモードでは判定Bの「画面が変わった」が先に取り消すことが多い。
     * 判定Bが遅いとき（動く画面のモードは画面全体の変化を見ず、外周を3回の中央値で比べる）に先に効く予備のシグナル（2026-11-12に実機で確かめた）。
     */
    private fun onScrolled() {
        dispatch(SessionEvent.Invalidated("スクロールした"))
    }

    /**
     * ユーザー補助が「有効なのにつながっていない」（端末に止められて切り離された）ことを見つけて知らせる（docs/設計/画面翻訳.md
     * 「使える能力と組み立て」）。切り離されると、訳の枠は透ける重ね表示に、イベントは画面の監視だけになる。
     * 始めた直後はつながるまで少しかかるので、待ってから見る。その後は、つながりが切れたときに見る。
     */
    private suspend fun watchAccessibility() {
        delay(A11Y_CHECK_DELAY_MS)
        notifyIfDetached()
        // 今の値はすぐ上で見たので、変わったときだけ見る
        OverlayAccessibilityService.connected.drop(1).collect { connected -> if (!connected) notifyIfDetached() }
    }

    private fun notifyIfDetached() {
        if (!preferences.opaqueOverlay || !OverlayAccessibilityService.isDetached(this)) return
        Logs.w("画面翻訳: ユーザー補助が有効なのにつながっていない")
        val text = "ユーザー補助が切れています。ユーザー補助の設定で「${getString(R.string.a11y_overlay_label)}」を一度オフにしてからオンにしてください"
        overlay?.showStatus(text)
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    /** 場面の設定（認識モードと訳の消え方から組み立てる撮り方・読み方・判定器）を今の設定に合わせ、判定器を作り直す。 */
    private fun applyProfile() {
        profile = preferences.settings.scene
        // 作り直した判定器は止まったままにする。動かすのは状態遷移の作業（ResetStart・BeginValidity）だけ。作り直したら
        // SceneChanged を渡す（始めるときは ScreenSessionLoop.start の作業で動き出す）
        startJudge = StartJudge(profile.start)
        validity = ValidityJudge(profile.validity)
    }

    /**
     * 長押しのメニュー：場面、原文の言語、始め方、認識モード、まとめ方、訳の枠、訳の消え方、翻訳モデル、終了。
     * 翻訳モデルはアプリ全体で1つなので、ここで変えると会話・カメラ・テキストの画面のモデルも変わる。
     * 開くと訳を消し、訳している途中なら取り消す（訳の枠がメニューより手前に出て触れなくなるため。状態遷移の MenuOpened）。
     */
    private fun showMenu() {
        val (x, y) = button?.position ?: return
        dispatch(SessionEvent.MenuOpened)
        menu?.show(x, y, menuEntries::build)
        // 翻訳モデルの読み込みが進んだら、モデルの選択肢の表示を描き直す（メニューは選んでも閉じないため）
        menuJob?.cancel()
        menuJob = scope.launch { EngineHolder.state.drop(1).collect { menu?.refresh() } }
    }

    /** メニューの行の組み立て。設定を変えたら、ここで状態遷移と判定器へ伝える。 */
    private val menuEntries by lazy {
        ScreenMenuEntries(this, preferences, object : ScreenMenuEntries.Actions {
            override fun labelChanged() {
                button?.setMode(preferences.source.buttonBadge(), preferences.trigger == ScreenTrigger.AUTO)
            }

            override fun triggerChanged(trigger: ScreenTrigger) = dispatch(SessionEvent.TriggerChanged(trigger.toTrigger()))

            /** 工程の中身の組を変えたら判定器を作り直す。次の翻訳から効く（メニューを開いた時点で今の翻訳は取り消してある）。 */
            override fun settingsChanged() {
                applyProfile()
                dispatch(SessionEvent.SceneChanged)
            }

            override fun switchModel(model: TranslationModel) = this@ScreenTranslateService.switchModel(model)

            override fun stop() = stopSelf()
        })
    }

    /** 翻訳モデルを切り替え、読み込みの進み具合をステータス表示に出す。訳している途中なら取り消す（古いエンジンは閉じられる）。 */
    private fun switchModel(model: TranslationModel) {
        dispatch(SessionEvent.ModelChanged)
        EngineHolder.select(this, model)
        modelJob?.cancel()
        modelJob = scope.launch {
            overlay?.showStatus("${model.label}を読み込んでいます…")
            val ready = EngineHolder.awaitSettled(this@ScreenTranslateService) as? ModelState.Ready
            overlay?.showStatus(if (ready != null) "翻訳モデルを${ready.model.label}にしました" else "翻訳モデルを読めませんでした")
        }
    }

    /**
     * デバッグビルドだけ、PCから adb で撮影と設定変更をできるようにする（速度の計測用）。
     * adb shell am broadcast -a app.plamotranslate.DEBUG_TRANSLATE
     * adb shell am broadcast -a app.plamotranslate.DEBUG_CONFIG --ez boost false --ei threads 6
     */
    private fun registerDebugReceiver() {
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    DEBUG_TRANSLATE -> dispatch(SessionEvent.ButtonTapped)
                    DEBUG_CONFIG -> scope.launch {
                        EngineHolder.awaitEngine(this@ScreenTranslateService)?.first?.configure(
                            boost = intent.getBooleanExtra("boost", true),
                            threads = intent.getIntExtra("threads", 0),
                        )
                    }
                }
            }
        }
        registerReceiver(receiver, IntentFilter().apply {
            addAction(DEBUG_TRANSLATE)
            addAction(DEBUG_CONFIG)
        }, RECEIVER_EXPORTED)
        debugReceiver = receiver
    }

    override fun onDestroy() {
        debugReceiver?.let { unregisterReceiver(it) }
        OverlayAccessibilityService.onWindowChanged = null
        OverlayAccessibilityService.onScrolled = null
        work?.let { cancel(it.session) }
        scope.cancel()
        computeOverlay?.remove()
        computeOverlay = null
        button?.remove()
        touchWatcher?.remove()
        overlay?.clear()
        debugOverlay?.clear()
        debugOverlay = null
        menu?.onDismiss = null
        menu?.dismiss()
        capturer?.release()
        projection?.stop()
        // 撮影を始められなかったときは認識器を作っていないので、閉じない（lazy を初めて触ると作ってしまう）
        if (projection != null) ocr.close()
        projection = null
        _running.value = false
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "画面翻訳", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 0, Intent(this, ScreenTranslateService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("画面翻訳中")
            .setContentText("フローティングボタンで翻訳。長押しで言語の選択と終了")
            .addAction(Notification.Action.Builder(null, "終了", stop).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "screen_translate"
        private const val NOTIFICATION_ID = 1

        /** 自分の表示を隠してから、隠れた画面が描かれるのを待つ時間。 */
        private const val HIDE_SETTLE_MS = 50L

        /** 画面を見る間隔。縮めたグリッドを比べるだけなので軽い。 */
        private const val AUTO_POLL_MS = 200L

        /** 触れてから訳の枠の下をのぞくまでの待ち（台詞送りなど、触れた操作に画面が応えて描き終わるのを待つ）。 */
        private const val PEEK_DELAY_MS = 350L

        /** 訳の枠を隠してから、のぞく画面が届くのを待つ上限。 */
        private const val PEEK_TIMEOUT_MS = 600L

        /** 始めてから、ユーザー補助が切り離されていないかを見るまでの待ち（始めた直後はつながるまで少しかかる）。 */
        private const val A11Y_CHECK_DELAY_MS = 3000L

        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "app.plamotranslate.STOP_SCREEN_TRANSLATE"
        private const val DEBUG_TRANSLATE = "app.plamotranslate.DEBUG_TRANSLATE"
        private const val DEBUG_CONFIG = "app.plamotranslate.DEBUG_CONFIG"

        private val _running = MutableStateFlow(false)
        val running: StateFlow<Boolean> = _running.asStateFlow()

        fun start(context: Context, resultCode: Int, data: Intent) {
            context.startForegroundService(
                Intent(context, ScreenTranslateService::class.java)
                    .putExtra(EXTRA_RESULT_CODE, resultCode)
                    .putExtra(EXTRA_DATA, data),
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, ScreenTranslateService::class.java).setAction(ACTION_STOP))
        }
    }
}

/** 設定の始め方を、状態遷移の始め方にする。 */
private fun ScreenTrigger.toTrigger() = when (this) {
    ScreenTrigger.TAP -> ScreenSession.Trigger.TAP
    ScreenTrigger.AUTO -> ScreenSession.Trigger.AUTO
}

/** 診断用：自分のプロセスの重要度（100=前面、125=フォアグラウンドサービス）。 */
private fun importance(): Int =
    ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }.importance
