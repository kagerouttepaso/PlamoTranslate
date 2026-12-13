package app.plamotranslate.pipeline.screen

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenChangeTest {
    private fun thumb(values: IntArray, cols: Int = values.size) = Thumb(100, 100, cols, values.size / cols, values)

    @Test
    fun 変わったセルの割合を数える() {
        val a = thumb(intArrayOf(10, 10, 10, 10))
        val b = thumb(intArrayOf(10, 200, 15, 10))
        // 5の違いは揺れとして数えない
        assertEquals(0.25f, ScreenChange.changedFraction(a, b), 1e-6f)
    }

    @Test
    fun 覆ったセルは数えない() {
        val a = thumb(intArrayOf(10, 10, 10, 10))
        val b = thumb(intArrayOf(10, 200, 10, 10))
        val mask = booleanArrayOf(false, true, false, false)
        assertEquals(0f, ScreenChange.changedFraction(a, b, mask), 1e-6f)
    }

    @Test
    fun 大きさが違えば全部変わった() {
        val a = Thumb(100, 200, 2, 2, IntArray(4))
        val b = Thumb(200, 100, 2, 2, IntArray(4))
        assertEquals(1f, ScreenChange.changedFraction(a, b), 1e-6f)
    }

    @Test
    fun 中央値で動く背景を消す() {
        // セル0は止まった文字（200）、セル1は2回だけ図形が通る背景（20）
        val thumbs = listOf(
            thumb(intArrayOf(200, 20)), thumb(intArrayOf(200, 180)), thumb(intArrayOf(200, 20)),
            thumb(intArrayOf(200, 90)), thumb(intArrayOf(200, 20)),
        )
        assertEquals(listOf(200, 20), ScreenChange.median(thumbs).values.toList())
    }

    @Test
    fun 重なる枠や画面端でもセルごとに広げた外周と一致する() {
        val t = Thumb(211, 317, 23, 35, IntArray(23 * 35))
        val boxes = listOf(Box(-3, 2, 11, 100), Box(21, 48, 90, 140), Box(76, 54, 209, 331))
        val inside = ScreenChange.mask(t, boxes)
        for (margin in 0..3) {
            val expected = BooleanArray(inside.size)
            for (i in inside.indices) {
                if (!inside[i]) continue
                for (dy in -margin..margin) for (dx in -margin..margin) {
                    val x = i % t.cols + dx
                    val y = i / t.cols + dy
                    if (x in 0 until t.cols && y in 0 until t.rows && !inside[y * t.cols + x]) {
                        expected[y * t.cols + x] = true
                    }
                }
            }
            assertArrayEquals(expected, ScreenChange.ring(t, boxes, margin))
        }
    }

    @Test
    fun 縦横が割り切れない画面でも各セル内の九点の位置と平均値を保つ() {
        for ((width, height) in listOf(1280 to 2772, 2772 to 1280, 30 to 41)) {
            fun value(x: Int, y: Int) = (x * 29 + y * 131) and 255
            val t = ScreenChange.thumb(width, height, ::value)
            for (r in 0 until t.rows) for (c in 0 until t.cols) {
                var sum = 0
                for (sy in 0..2) for (sx in 0..2) {
                    val x = ((c + (sx + 0.5f) / 3) * width / t.cols).toInt().coerceIn(0, width - 1)
                    val y = ((r + (sy + 0.5f) / 3) * height / t.rows).toInt().coerceIn(0, height - 1)
                    sum += value(x, y)
                }
                assertEquals(sum / 9, t.values[r * t.cols + c])
            }
        }
    }

    @Test
    fun グリッドに縮める() {
        val t = ScreenChange.thumb(480, 960) { x, _ -> if (x < 240) 0 else 240 }
        assertEquals(ScreenChange.COLS, t.cols)
        assertEquals(96, t.rows)
        assertEquals(0, t.values[0])
        assertEquals(240, t.values[ScreenChange.COLS - 1])
    }
}
