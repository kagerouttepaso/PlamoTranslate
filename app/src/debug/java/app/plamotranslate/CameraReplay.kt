package app.plamotranslate

import android.graphics.BitmapFactory
import android.os.SystemClock
import app.plamotranslate.camera.LiveTranslator
import app.plamotranslate.llm.Language
import app.plamotranslate.pipeline.camera.CameraSession
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 同じ画像を繰り返し渡して、撮影や描画を含めずに文字認識と翻訳の競合を測る。 */
internal suspend fun BenchActivity.replayCamera(file: File, source: Language?, out: File, say: (String) -> Unit) = coroutineScope {
    val bitmap = withContext(Dispatchers.IO) { checkNotNull(BitmapFactory.decodeFile(file.path)) }
    val live = LiveTranslator(this@replayCamera, this)
    live.settings = CameraSession.Settings.of(source, Language.JA, table = false)
    live.viewWidth = bitmap.width
    live.viewHeight = bitmap.height
    live.logFrames = true
    val samples = mutableListOf<Long>()
    var first = -1L
    val start = SystemClock.uptimeMillis()
    fun elapsed() = SystemClock.uptimeMillis() - start
    launch {
        live.frame.collect { frame ->
            if (first < 0 && frame?.boxes?.any { !it.translation.isNullOrEmpty() } == true) first = elapsed()
        }
    }
    try {
        repeat(12) {
            val before = elapsed()
            live.process(bitmap)
            samples += elapsed() - before
            delay(16)
        }
        val duration = elapsed()
        live.setPaused(true)
        delay(1000)
        val boxes = live.frame.value?.boxes.orEmpty()
        val result = "初訳=${first}ms 12コマ=${duration}ms 読取=$samples 訳あり=${boxes.count { !it.translation.isNullOrEmpty() }}/${boxes.size}"
        withContext(Dispatchers.IO) {
            out.resolve("camera.txt").writeText(result + "\n" + boxes.joinToString("\n") { it.source + "\t" + it.translation })
        }
        say("ベンチ: 完了 $result")
    } finally {
        live.close()
        coroutineContext.cancelChildren()
        bitmap.recycle()
    }
}
