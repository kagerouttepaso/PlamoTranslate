package app.plamotranslate.overlay

import android.graphics.Bitmap
import android.graphics.Rect
import kotlin.math.max
import kotlin.math.min

/** 訳の枠に使う背景色と文字色。 */
data class BoxColors(val background: Int, val text: Int) {
    companion object {
        /** 読み取れなかったときの既定（今までの暗い枠と白い文字）。 */
        val DEFAULT = BoxColors(0xff1c1c22.toInt(), -1)
    }
}

/**
 * 撮影した画面から、訳の枠の背景色と文字色を読み取る（2026-11-05、作者の要望「吹き出しの置き換えの背景と文字色を元の画面とそろえたい」）。
 *
 * - 背景色：枠を少し広げた外周の画素を、各色32段階にまとめて最も多い色にする。文字が外周にかかっても多数決で背景が残る。
 * - 文字色：枠の中で背景色から十分に離れた画素の中央値にする。
 * - 文字色は、読みやすさのために灰色なら黒か白に、色付きならコントラスト比7まで濃くする（[readable]）。
 */
object ColorSampler {
    private const val RING = 3
    private const val TEXT_DISTANCE = 90

    /** 訳の文字に求めるコントラスト比（WCAG 2.xのAAA、本文7:1）。以前は3未満だけ直していた。 */
    private const val MIN_CONTRAST = 7.0

    /** これ未満の彩度の文字色は、灰色とみなして黒か白にする。 */
    private const val GRAY_SATURATION = 0.25

    fun sample(bitmap: Bitmap, rect: Rect): BoxColors {
        val outer = Rect(rect).apply { inset(-RING * 2, -RING * 2) }
        if (!outer.intersect(0, 0, bitmap.width, bitmap.height) || outer.width() < 4 || outer.height() < 4) {
            return BoxColors.DEFAULT
        }
        val pixels = IntArray(outer.width() * outer.height())
        bitmap.getPixels(pixels, 0, outer.width(), outer.left, outer.top, outer.width(), outer.height())
        val inner = Rect(rect)
        if (!inner.intersect(outer)) return BoxColors.DEFAULT
        return colors(pixels, outer.width(), outer.height(), inner.left - outer.left, inner.top - outer.top,
            inner.right - outer.left, inner.bottom - outer.top)
    }

    /** 背景は外周だけを行順に数え、同数のときも従来の色を選ぶ。 */
    internal fun colors(pixels: IntArray, width: Int, height: Int, left: Int, top: Int, right: Int, bottom: Int): BoxColors {
        val bins = HashMap<Int, ColorBin>()
        for (y in 0 until height) {
            val row = y * width
            fun count(from: Int, to: Int) {
                for (x in from until to) {
                    val c = pixels[row + x]
                    val key = (r(c) shr 3 shl 10) or (g(c) shr 3 shl 5) or (b(c) shr 3)
                    bins.getOrPut(key) { ColorBin() }.add(c)
                }
            }
            if (y < RING || y >= height - RING || width <= RING * 2) count(0, width)
            else {
                count(0, RING)
                count(width - RING, width)
            }
        }
        val background = bins.values.maxBy { it.count }.mean()
        val red = IntArray(256)
        val green = IntArray(256)
        val blue = IntArray(256)
        val br = r(background)
        val bg = g(background)
        val bb = b(background)
        var count = 0
        for (y in top until bottom) {
            for (i in y * width + left until y * width + right) {
                val c = pixels[i]
                val dr = r(c) - br
                val dg = g(c) - bg
                val db = b(c) - bb
                if (dr * dr + dg * dg + db * db >= TEXT_DISTANCE * TEXT_DISTANCE) {
                    red[r(c)]++
                    green[g(c)]++
                    blue[b(c)]++
                    count++
                }
            }
        }
        // 値は 0〜255 なので、全画素を並べ替えず、従来の sorted()[size / 2] と同じ値を選ぶ。
        fun median(channel: IntArray): Int {
            var rank = count / 2
            for (i in channel.indices) {
                rank -= channel[i]
                if (rank < 0) return i
            }
            error("色の度数が一致しません")
        }
        val text = if (count >= 8) rgb(median(red), median(green), median(blue)) else fallbackText(background)
        return BoxColors(background, readable(text, background))
    }

    private class ColorBin {
        var count = 0
        private var red = 0L
        private var green = 0L
        private var blue = 0L

        fun add(c: Int) {
            count++
            red += r(c)
            green += g(c)
            blue += b(c)
        }

        fun mean() = rgb((red / count).toInt(), (green / count).toInt(), (blue / count).toInt())
    }

    /**
     * 訳の文字色を読みやすくする（2026-11-12、作者の指摘「漫画の白背景に黒い小さな文字で、訳が読みにくい。特に文字色が灰色っぽいとき」）。
     * 小さい文字は縁のぼけた画素が多く、中央値が灰色になる。灰色の訳文は、枠から透ける元の文字と同じくらいの濃さになって読みにくかった。
     * - 灰色っぽい文字（彩度が [GRAY_SATURATION] 未満）は、背景に合わせて黒か白にする。
     * - 色の付いた文字は色味を残し、コントラスト比が [MIN_CONTRAST]（WCAGのAAA）に届くまで黒か白へ寄せる。
     */
    fun readable(text: Int, background: Int): Int {
        if (saturation(text) < GRAY_SATURATION) return fallbackText(background)
        if (contrast(text, background) >= MIN_CONTRAST) return text
        val target = fallbackText(background)
        for (step in 1..10) {
            val c = blend(text, target, step / 10.0)
            if (contrast(c, background) >= MIN_CONTRAST) return c
        }
        return target
    }

    /** 背景に対して黒と白のどちらがはっきり見えるか（コントラスト比が等しくなる相対輝度0.179で分ける）。 */
    private fun fallbackText(background: Int) = if (luminance(background) > 0.179) BLACK else WHITE

    private fun r(c: Int) = (c shr 16) and 0xFF
    private fun g(c: Int) = (c shr 8) and 0xFF
    private fun b(c: Int) = c and 0xFF
    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private fun blend(x: Int, y: Int, t: Double): Int = rgb(
        (r(x) + (r(y) - r(x)) * t).toInt(),
        (g(x) + (g(y) - g(x)) * t).toInt(),
        (b(x) + (b(y) - b(x)) * t).toInt(),
    )

    /** HSVの彩度（0〜1）。 */
    private fun saturation(c: Int): Double {
        val hi = maxOf(r(c), g(c), b(c))
        val lo = minOf(r(c), g(c), b(c))
        return if (hi == 0) 0.0 else (hi - lo).toDouble() / hi
    }

    /** WCAGの相対輝度。 */
    private fun luminance(c: Int): Double {
        fun ch(v: Int): Double { val x = v / 255.0; return if (x <= 0.03928) x / 12.92 else Math.pow((x + 0.055) / 1.055, 2.4) }
        return 0.2126 * ch(r(c)) + 0.7152 * ch(g(c)) + 0.0722 * ch(b(c))
    }

    /** WCAGのコントラスト比（1〜21）。 */
    fun contrast(x: Int, y: Int): Double {
        val la = luminance(x); val lb = luminance(y)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    private val BLACK = rgb(0, 0, 0)
    private val WHITE = rgb(255, 255, 255)
}
