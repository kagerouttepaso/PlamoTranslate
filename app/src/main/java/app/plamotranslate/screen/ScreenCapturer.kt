package app.plamotranslate.screen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.WindowManager
import app.plamotranslate.pipeline.screen.SceneProfile
import app.plamotranslate.pipeline.screen.ScreenChange
import app.plamotranslate.pipeline.screen.Thumb
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import kotlin.coroutines.resumeWithException

/** 画面と、同じ画素から得た判定用の基準。撮り直したコマを混ぜない。 */
internal class CapturedScreen(val image: Bitmap, val reference: Thumb, val frames: Int)

/**
 * MediaProjectionの画面を常にImageReaderで受け、最新の1枚だけを持っておく（docs/設計/画面翻訳.md）。
 * Android 14以降は1つの許可で仮想ディスプレイを1回しか作れないため、サービスの間ずっと使い続ける。
 *
 * 画面を回したら、仮想ディスプレイと受け取る画像の大きさを今の画面に合わせる（[matchScreenSize]）。
 * 合わせないと、横長の画面が始めたときの縦長の枠に縮めて映り（上下に余白）、撮った画像の座標と画面の座標がずれて、
 * 訳の枠が違う場所に出る（2026-11-09、作者の指摘「横画面になっているときレンダリングがバグる」）。
 */
class ScreenCapturer(context: Context, projection: MediaProjection) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val dpi = context.resources.displayMetrics.densityDpi
    private val thread = HandlerThread("ScreenCapturer").apply { start() }
    private val handler = Handler(thread.looper)
    private val display: VirtualDisplay

    // 作るときを除き、handler のスレッドだけが触る
    private var reader: ImageReader
    private var latest: Image? = null
    // 画像には触れず、到着した時刻だけを待ち手に知らせる。
    private val latestAt = MutableStateFlow(0L)

    init {
        val bounds = windowManager.maximumWindowMetrics.bounds
        reader = newReader(bounds.width(), bounds.height())
        display = projection.createVirtualDisplay(
            "PlamoTranslate", bounds.width(), bounds.height(), dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, handler,
        ) ?: error("仮想ディスプレイを作れませんでした")
    }

    private fun newReader(width: Int, height: Int): ImageReader =
        ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3).apply {
            setOnImageAvailableListener({ r ->
                // 大きさを変える前の受け取り口から遅れて届いた通知は捨てる（閉じた後に読むと例外になる）
                if (r !== reader) return@setOnImageAvailableListener
                val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                latest?.close()
                latest = image
                latestAt.value = SystemClock.uptimeMillis()
            }, handler)
        }

    /**
     * [since]（uptimeMillis）より後に届いた画面を1枚返す。自分の表示を消してから呼ぶと、消えた後の画面が取れる。
     * 画面が止まっていて新しい1枚が来ない場合は、待ち時間の上限で手元の最新を使う。[requireFresh] が true なら待ち切っても古い画像を使わない。
     * 画面を回した後は、大きさを合わせてから届いた1枚を待つ。
     */
    internal suspend fun capture(since: Long, profile: SceneProfile, requireFresh: Boolean): CapturedScreen? {
        val resizedAt = matchScreenSize()
        val after = maxOf(since, resizedAt ?: 0L)
        awaitArrival(after, if (resizedAt != null) RESIZE_TIMEOUT_MS else CAPTURE_TIMEOUT_MS)
        val first = readFrame(after, allowOlder = !requireFresh, withReference = true) ?: return null
        val frames = mutableListOf(first.image)
        try {
            var takenAt = first.at
            while (frames.size < profile.stackFrames) {
                delay(profile.stackIntervalMs)
                // 間隔の間に1枚も届かなければ、同じ画面を重ねずに打ち切る。
                val next = readFrame(takenAt, allowOlder = false, withReference = false) ?: break
                if (next.image.width != first.image.width || next.image.height != first.image.height) {
                    next.image.recycle()
                    break
                }
                takenAt = next.at
                frames += next.image
            }
            if (frames.size == 1) return CapturedScreen(frames.removeAt(0), checkNotNull(first.reference), 1)
            return FrameStack.median(frames)
        } finally {
            frames.forEach { it.recycle() }
        }
    }

    private class Frame(val image: Bitmap, val at: Long, val reference: Thumb?)

    /** 1枚目の基準と時刻も同じ受け取りの中で読む。待ち手が取り消されていればコピーを解放する。 */
    private suspend fun readFrame(after: Long, allowOlder: Boolean, withReference: Boolean): Frame? =
        onHandler<Frame?>(discard = { it?.image?.recycle() }) {
            val image = latest ?: return@onHandler null
            val at = latestAt.value
            if (!allowOlder && at <= after) return@onHandler null
            val reference = if (withReference) image.thumb() else null
            Frame(image.toBitmap(), at, reference)
        }

    private suspend fun awaitArrival(after: Long, timeoutMillis: Long) {
        if (latestAt.value <= after) withTimeoutOrNull(timeoutMillis) { latestAt.first { it > after } }
    }

    /** 監視なら新しい1枚があるときだけ、のぞきなら次の1枚が届くまで指定時間だけ待って読む。 */
    internal suspend fun latestThumb(after: Long, timeoutMillis: Long = 0): Pair<Thumb, Long>? {
        if (timeoutMillis > 0) awaitArrival(after, timeoutMillis)
        if (latestAt.value <= after) return null
        return onHandler {
            val image = latest ?: return@onHandler null
            image.thumb() to latestAt.value
        }
    }

    private fun Image.thumb(): Thumb {
        val plane = planes[0]
        return rgbaThumb(width, height, plane.buffer, plane.rowStride, plane.pixelStride)
    }

    /**
     * 仮想ディスプレイの大きさが今の画面（回した後の向き）と違えば合わせ、その時刻を返す。同じなら null。
     * 仮想ディスプレイは作り直せないので、大きさだけ変え、受け取り口（ImageReader）を新しい大きさのものに差し替える。
     * 前の大きさの画像は座標が合わないので捨てる。
     */
    private suspend fun matchScreenSize(): Long? {
        val bounds = windowManager.maximumWindowMetrics.bounds
        val width = bounds.width()
        val height = bounds.height()
        return onHandler {
            if (width == reader.width && height == reader.height) return@onHandler null
            val old = reader
            reader = newReader(width, height)
            display.resize(width, height, dpi)
            display.surface = reader.surface
            latest?.close()
            latest = null
            latestAt.value = 0L
            old.close()
            SystemClock.uptimeMillis()
        }
    }

    fun release() {
        handler.post {
            reader.setOnImageAvailableListener(null, null)
            display.release()
            latest?.close()
            latest = null
            reader.close()
            thread.quitSafely()
        }
    }

    private suspend fun <T> onHandler(discard: (T) -> Unit = {}, block: () -> T): T =
        suspendCancellableCoroutine { cont ->
            val accepted = handler.post {
                if (!cont.isActive) return@post
                val value = try { block() } catch (error: Throwable) {
                    cont.resumeWithException(error)
                    return@post
                }
                cont.resume(value) { _, result, _ -> discard(result) }
            }
            if (!accepted) cont.cancel()
        }

    private companion object {
        const val CAPTURE_TIMEOUT_MS = 500L
        /** 大きさを変えた後、新しい大きさの最初の1枚を待つ上限。 */
        const val RESIZE_TIMEOUT_MS = 1500L
    }

    private fun Image.toBitmap(): Bitmap {
        val plane = planes[0]
        // 行の末尾に詰め物があるので、行幅で作ってから切り出す
        val rowWidth = plane.rowStride / plane.pixelStride
        val padded = Bitmap.createBitmap(rowWidth, height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(plane.buffer.rewind())
        return if (rowWidth == width) padded else Bitmap.createBitmap(padded, 0, 0, width, height).also { padded.recycle() }
    }
}

/** ImageReader の RGBA を直接読む。Bitmap への変換や1画素ずつの JNI 呼び出しは要らない。 */
internal fun rgbaThumb(width: Int, height: Int, buffer: ByteBuffer, rowStride: Int, pixelStride: Int): Thumb =
    ScreenChange.thumb(width, height) { x, y ->
        val i = y * rowStride + x * pixelStride
        val r = buffer.get(i).toInt() and 0xFF
        val g = buffer.get(i + 1).toInt() and 0xFF
        val b = buffer.get(i + 2).toInt() and 0xFF
        (r * 3 + g * 6 + b) / 10
    }
