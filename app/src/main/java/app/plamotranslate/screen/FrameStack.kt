package app.plamotranslate.screen

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import app.plamotranslate.pipeline.screen.ScreenChange
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 続けて撮った数枚の画面を、画素ごとの中央値で1枚に重ねる（動く画面のモード。2026-11-12、作者の要望
 * 「ゲームで、文字の奥のキャラクターが動いて文字の認識が難しくなる。そういうのに負けない文字認識」。docs/設計/画面翻訳.md）。
 *
 * ゲームの台詞や操作の案内は、数百ミリ秒の間は同じ場所に止まっている。奥で動くキャラクターや光の演出は、
 * 同じ画素に同じ色で居続けない。画素ごとに色の中央値を取ると、止まっている文字は残り、半分未満のコマにしか
 * 写らなかった動きは消える。半透明の台詞の枠の奥で動くものも、枠の色に近い値へならされる。
 * 文字認識は重ねた1枚に1回だけかけるので、コマごとに読んで多数決するより速い（自動の文字認識は1回0.5〜3秒）。
 *
 * 文字そのものが動く（1字ずつ出る台詞、流れる字幕）ときは、中央値に出きっていない字が残る。そうした画面は通常のモードで読む。
 */
internal object FrameStack {

    // 全画面の色の配列を枚数分持たず、各ワーカーで最大32K画素ずつ読む。
    private const val STRIP_PIXELS = 32 * 1024

    /** [frames] は呼び出し元が保持し、全ワーカーが読み終わってから解放する。 */
    suspend fun median(frames: List<Bitmap>): CapturedScreen {
        val width = frames.first().width
        val height = frames.first().height
        var created: Bitmap? = null
        try {
            return withContext(Dispatchers.Default) {
                val out = stack(width, height, frames.size) { index, y, rows, pixels ->
                    frames[index].getPixels(pixels, 0, width, 0, y, width, rows)
                }
                val reference = ScreenChange.thumb(width, height) { x, y -> ScreenChange.luminanceOf(out[y * width + x]) }
                val bitmap = Bitmap.createBitmap(out, width, height, Bitmap.Config.ARGB_8888)
                created = bitmap
                CapturedScreen(bitmap, reference, frames.size)
            }
        } catch (error: Throwable) {
            // 計算を終えてからメインスレッドへ結果を渡すまでに取り消された場合も解放する。
            created?.recycle()
            throw error
        }
    }

    /** 読み取りは帯ごと、出力は1枚。各ワーカーが担当する行は重ならない。 */
    internal suspend fun stack(width: Int, height: Int, count: Int, read: (Int, Int, Int, IntArray) -> Unit): IntArray {
        val out = IntArray(width * height)
        val rows = (STRIP_PIXELS / width).coerceIn(1, height)
        val strips = (height + rows - 1) / rows
        val workers = minOf(strips, Runtime.getRuntime().availableProcessors().coerceIn(1, 8))
        coroutineScope {
            repeat(workers) { worker ->
                launch {
                    val inputs = List(count) { IntArray(width * rows) }
                    for (strip in worker until strips step workers) {
                        ensureActive()
                        val y = strip * rows
                        val lines = minOf(rows, height - y)
                        for (i in inputs.indices) read(i, y, lines, inputs[i])
                        medianInto(inputs, out, 0, width * lines, offset = width * y)
                    }
                }
            }
        }
        return out
    }

    /**
     * 画素 [from]〜[to] の中央値を色の成分（赤・緑・青）ごとに求めて [out] へ書く。枚数が偶数なら小さい方の中央値。
     * 撮影画像は不透明なので、アルファは不透明にする。
     */
    fun medianInto(frames: List<IntArray>, out: IntArray, from: Int, to: Int, offset: Int = 0) {
        val n = frames.size
        if (n == 5) {
            // 動く画面の標準枚数。色ごとの一時配列と挿入ソートを省く。
            val (a, b, c, d, e) = frames
            for (i in from until to) {
                val v = a[i]
                out[offset + i] = if (v == b[i] && v == c[i] && v == d[i] && v == e[i]) v or OPAQUE else
                    OPAQUE or (median5(v, b[i], c[i], d[i], e[i], 16) shl 16) or
                        (median5(v, b[i], c[i], d[i], e[i], 8) shl 8) or median5(v, b[i], c[i], d[i], e[i], 0)
            }
            return
        }
        val r = IntArray(n)
        val g = IntArray(n)
        val b = IntArray(n)
        val mid = (n - 1) / 2
        for (i in from until to) {
            for (k in 0 until n) {
                val c = frames[k][i]
                r[k] = (c shr 16) and 0xFF
                g[k] = (c shr 8) and 0xFF
                b[k] = c and 0xFF
            }
            out[offset + i] = OPAQUE or (select(r, mid) shl 16) or (select(g, mid) shl 8) or select(b, mid)
        }
    }

    private const val OPAQUE = 0xFF shl 24

    /** 最初の4個から最小と最大を外し、残った2個と5個目の真ん中を取る。 */
    private fun median5(a: Int, b: Int, c: Int, d: Int, e: Int, shift: Int): Int {
        val u = (a ushr shift) and 255
        val v = (b ushr shift) and 255
        val w = (c ushr shift) and 255
        val x = (d ushr shift) and 255
        val y = (e ushr shift) and 255
        val first = maxOf(minOf(u, v), minOf(w, x))
        val second = minOf(maxOf(u, v), maxOf(w, x))
        return maxOf(minOf(first, second), minOf(y, maxOf(first, second)))
    }

    /** [values] を小さい順に並べた [k] 番目（枚数は数枚なので挿入ソートで十分速い）。[values] は並べ替わる。 */
    private fun select(values: IntArray, k: Int): Int {
        for (i in 1 until values.size) {
            val v = values[i]
            var j = i - 1
            while (j >= 0 && values[j] > v) {
                values[j + 1] = values[j]
                j--
            }
            values[j + 1] = v
        }
        return values[k]
    }
}
