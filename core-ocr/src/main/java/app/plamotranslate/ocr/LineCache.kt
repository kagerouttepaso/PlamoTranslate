package app.plamotranslate.ocr

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * 同じ認識器の直前のページにあった行だけ再利用する。検出と枠の位置は毎回取り直す。
 * 入力は高さ48の回転・拡縮済み画素列。幅は列の長さで決まり、画像自体は保持しない。
 */
internal class LineCache {
    private var last: Map<ByteBuffer, PaddleReading> = emptyMap()
    private var withHan = false

    fun newPage(collectHan: Boolean): Page {
        val previous = if (withHan == collectHan) last else emptyMap()
        val current = ConcurrentHashMap<ByteBuffer, PaddleReading>()
        last = current
        withHan = collectHan
        return Page(collectHan, previous, current)
    }

    class Page(
        val collectHan: Boolean,
        private val previous: Map<ByteBuffer, PaddleReading>,
        private val current: MutableMap<ByteBuffer, PaddleReading>,
    ) {
        fun read(pixels: IntArray, recognize: () -> PaddleReading): PaddleReading {
            val bytes = ByteBuffer.allocate(pixels.size * Int.SIZE_BYTES)
            bytes.asIntBuffer().put(pixels)
            val key = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(bytes.array()))
            val reading = previous[key] ?: recognize()
            current[key] = reading
            return reading
        }
    }
}
