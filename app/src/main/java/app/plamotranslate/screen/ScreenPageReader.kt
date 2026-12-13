package app.plamotranslate.screen

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import app.plamotranslate.AndroidCpuCompute
import app.plamotranslate.models.ModelCatalog
import app.plamotranslate.ocr.MultiScriptOcr
import app.plamotranslate.ocr.OcrEngine
import app.plamotranslate.pipeline.compute.ComputeWaitObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 画面の1枚を読み、訳す範囲と色まで決める。途中で画面が切り替わっても、前の結果を次の画面へ渡さない。
 * 読み取りの終了（取消を含む）までは呼び出し元が [Bitmap] を保持する。
 */
internal class ScreenPageReader(
    private val context: Context,
    private val ocr: OcrEngine = MultiScriptOcr(ModelCatalog.ocrDir(context), AndroidCpuCompute),
) : AutoCloseable {

    suspend fun read(
        frame: ScreenFrame, image: Bitmap, showDebug: Boolean, paddleKoMinConfidence: Float,
    ): PageLayout = withContext(Dispatchers.Default) {
        val choice = frame.choice
        val t0 = SystemClock.uptimeMillis()
        var error: String? = null
        var waitMillis = 0L
        val reading = try {
            withContext(ComputeWaitObserver { queuedAt, grantedAt -> waitMillis = (grantedAt - queuedAt) / 1_000_000 }) {
                ocr.readPage(image, choice.ocrLanguage, choice.outlined, paddleKoMinConfidence, trace = showDebug)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            error = "文字を読めませんでした: ${e.message}"
            null
        }
        ensureActive()
        PageLayout.of(
            frame, image, reading?.lines.orEmpty(), SystemClock.uptimeMillis() - t0, waitMillis, error,
            candidates = reading?.candidates?.takeIf { showDebug },
            detSize = reading?.detSize,
            drawnRects = if (showDebug) { t -> OverlayStyle.boxRect(context, t.slot) } else null,
        )
    }

    override fun close() = ocr.close()
}
