package app.plamotranslate.pipeline.camera

/**
 * カメラのコマごとに揺れる読み取りを、同じ文として扱うための比べ方（docs/設計/カメラ翻訳.md「追跡と多数決」）。
 * 行の多数決（[LineTracker]）と訳の対応表（[CameraSession]）で共通に使う。
 */
object TextSimilarity {
    /** 正規化した文字列だけで一致を判定する。2文字の組は別の文と比較するときに一度だけ作る。 */
    data class Key(val value: String) {
        // 連続する UTF-16 の2文字を1個の整数に詰め、重複を残して並べる。比較のたびに文字列や辞書を作らない。
        internal val pairs by lazy(LazyThreadSafetyMode.NONE) {
            IntArray((value.length - 1).coerceAtLeast(0)) { i ->
                (value[i].code shl 16) or value[i + 1].code
            }.apply { sort() }
        }
    }

    /** 文字と数字だけを残して小文字にする（コマごとの空白・記号の読み揺れを吸収する）。 */
    fun key(text: String) = Key(text.filter { it.isLetterOrDigit() }.lowercase())

    /** 2文字ずつの組の重なり（Dice係数、0〜1）。同じ組は両方にある回数だけ数える。 */
    fun dice(a: Key, b: Key): Double {
        if (a == b) return 1.0
        if (a.value.length < 2 || b.value.length < 2) return 0.0
        val left = a.pairs
        val right = b.pairs
        var i = 0
        var j = 0
        var common = 0
        while (i < left.size && j < right.size) {
            when {
                left[i] < right[j] -> i++
                left[i] > right[j] -> j++
                else -> {
                    common++
                    i++
                    j++
                }
            }
        }
        return common * 2.0 / (left.size + right.size)
    }

    /** Dice係数が8割以上で、短い方の長さが長い方の7割以上。1〜2文字の文は完全一致だけ。 */
    fun similar(a: Key, b: Key): Boolean {
        if (a == b) return true
        val short = minOf(a.value.length, b.value.length)
        val long = maxOf(a.value.length, b.value.length)
        if (short < 3 || short * 10 < long * 7) return false
        return dice(a, b) >= 0.8
    }
}
