package app.plamotranslate.screen

import app.plamotranslate.pipeline.screen.ScreenChange
import java.nio.ByteBuffer
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class FrameStackTest {
    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    @Test
    fun 止まっている文字は残り半分未満のコマの動きは消える() {
        val text = rgb(255, 255, 255)
        val background = rgb(20, 30, 40)
        val character = rgb(200, 50, 50)
        // 画素0は文字（5枚とも白）。画素1は背景で、2枚だけキャラクターが通る
        val frames = listOf(
            intArrayOf(text, background),
            intArrayOf(text, character),
            intArrayOf(text, background),
            intArrayOf(text, character),
            intArrayOf(text, background),
        )
        val out = IntArray(2)
        FrameStack.medianInto(frames, out, 0, 2)
        assertEquals(text, out[0])
        assertEquals(background, out[1])
    }

    @Test
    fun 色の成分ごとに中央値を取る() {
        val frames = listOf(
            intArrayOf(rgb(10, 200, 0)),
            intArrayOf(rgb(30, 100, 255)),
            intArrayOf(rgb(20, 150, 128)),
        )
        val out = IntArray(1)
        FrameStack.medianInto(frames, out, 0, 1)
        assertEquals(rgb(20, 150, 128), out[0])
    }

    @Test
    fun 偶数枚なら小さい方の中央値() {
        val frames = listOf(intArrayOf(rgb(0, 0, 0)), intArrayOf(rgb(100, 100, 100)), intArrayOf(rgb(50, 50, 50)), intArrayOf(rgb(200, 200, 200)))
        val out = IntArray(1)
        FrameStack.medianInto(frames, out, 0, 1)
        assertEquals(rgb(50, 50, 50), out[0])
    }
    @Test
    fun 画面を帯に分けても端の行まで画素ごとの中央値と一致する() = runBlocking(Dispatchers.Default) {
        // 1帯の画素数と割り切れない幅・高さで、複数のワーカーと最後の短い帯の両方を通す。
        val width = 331
        val height = 233
        val random = Random(78)
        val frames = List(5) { IntArray(width * height) { random.nextInt() } }
        val expected = IntArray(width * height)
        for (i in expected.indices) {
            fun median(shift: Int) = frames.map { (it[i] ushr shift) and 255 }.sorted()[2]
            expected[i] = rgb(median(16), median(8), median(0))
        }
        val actual = FrameStack.stack(width, height, frames.size) { index, y, rows, into ->
            frames[index].copyInto(into, 0, y * width, (y + rows) * width)
        }
        assertArrayEquals(expected, actual)
    }

    @Test
    fun 画面の行末の詰め物を飛ばして基準と監視で同じ明るさを得る() {
        val width = 421
        val height = 816
        val stride = (width + 27) * 4
        val pixels = ByteBuffer.allocateDirect(stride * height)
        fun color(x: Int, y: Int) = rgb(x and 255, (y * 7) and 255, (x + y) and 255)
        for (y in 0 until height) for (x in 0 until width) {
            val i = y * stride + x * 4
            val c = color(x, y)
            pixels.put(i, (c ushr 16).toByte())
            pixels.put(i + 1, (c ushr 8).toByte())
            pixels.put(i + 2, c.toByte())
            pixels.put(i + 3, 255.toByte())
        }
        val expected = ScreenChange.thumb(width, height) { x, y -> ScreenChange.luminanceOf(color(x, y)) }
        val read = rgbaThumb(width, height, pixels, stride, 4)
        assertArrayEquals(expected.values, read.values)
        assertEquals(0, pixels.position())
    }
}
