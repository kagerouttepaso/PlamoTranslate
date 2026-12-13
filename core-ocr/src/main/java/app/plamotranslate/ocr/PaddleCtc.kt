package app.plamotranslate.ocr

import java.nio.FloatBuffer

internal data class PaddleReading(
    val text: String,
    val confidence: Float,
    val hanAlternatives: Map<Int, List<Int>>? = null,
)

/** CTC の貪欲復号。空白と連続する同じラベルを除き、採った字の値を平均する。 */
internal object PaddleCtc {
    private const val TOP_CLASSES = 10

    fun decode(
        logits: FloatBuffer,
        steps: Int,
        classes: Int,
        vocab: List<String>,
        collectHanAlternatives: Boolean,
    ): PaddleReading {
        val text = StringBuilder()
        var probSum = 0f
        var count = 0
        var prev = -1
        var alternatives: MutableMap<Int, List<Int>>? = null
        // Android の直接バッファをラベルごとに参照せず、1時刻分を一括で読む。
        val row = FloatArray(classes)
        val input = logits.duplicate().apply { position(0) }
        repeat(steps) {
            input.get(row)
            var best = 0
            var bestValue = Float.NEGATIVE_INFINITY
            for (v in 0 until classes) {
                val value = row[v]
                if (value > bestValue) { bestValue = value; best = v }
            }
            if (best != prev && best != 0 && best < vocab.size) {
                val token = vocab[best]
                if (collectHanAlternatives && ScriptDetector.singleCodePoint(token)?.let(ScriptDetector::isKanaLetter) == true) {
                    val han = topHan(row, vocab)
                    if (han.isNotEmpty()) {
                        val byOffset = alternatives ?: mutableMapOf<Int, List<Int>>().also { alternatives = it }
                        byOffset[text.length] = han
                    }
                }
                text.append(token)
                probSum += bestValue
                count++
            }
            prev = best
        }
        return PaddleReading(text.toString(), if (count > 0) probSum / count else 0f, alternatives)
    }

    /** 漢字だけで順位を付け直すと、低い候補も照合に使われる。全ラベルの上位から漢字を拾う。 */
    private fun topHan(row: FloatArray, vocab: List<String>): List<Int> {
        val classes = row.size
        val top = IntArray(minOf(TOP_CLASSES, classes))
        var size = 0
        for (v in 0 until classes) {
            val value = row[v]
            if (size == top.size && value <= row[top.last()]) continue
            var index = minOf(size, top.lastIndex)
            while (index > 0 && value > row[top[index - 1]]) {
                top[index] = top[index - 1]
                index--
            }
            top[index] = v
            if (size < top.size) size++
        }
        return buildList {
            for (index in 0 until size) {
                val token = vocab.getOrNull(top[index]) ?: continue
                val cp = ScriptDetector.singleCodePoint(token) ?: continue
                if (ScriptDetector.isHanLetter(cp)) add(cp)
            }
        }
    }
}
