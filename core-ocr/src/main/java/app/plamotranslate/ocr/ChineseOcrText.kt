package app.plamotranslate.ocr

import app.plamotranslate.ocr.ScriptDetector.isHanLetter
import java.lang.Character.UnicodeScript

/** 中国語を明示したときの、漫画用 OCR による漢字と約物の読み違いを直す。 */
internal object ChineseOcrText {
    private val prolongedSounds = Regex("[ーｰ]+")

    fun applies(language: OcrLanguage, source: Source?): Boolean =
        language == OcrLanguage.CHINESE && source == Source.PADDLE_ZH_JA

    fun restore(
        text: String,
        language: OcrLanguage,
        source: Source?,
        mlKitRows: List<String> = emptyList(),
        hanAlternatives: Map<Int, List<Int>>? = null,
    ): String {
        if (!applies(language, source)) return text
        val checked = if (hanAlternatives != null) {
            mlKitRows.firstNotNullOfOrNull { reconcile(text, it, hanAlternatives) }
        } else null
        return restoreLookalikesAndPunctuation(checked ?: text, restoreLookalikes = mlKitRows.isEmpty())
    }

    private fun reconcile(text: String, mlKitText: String, hanAlternatives: Map<Int, List<Int>>): String? {
        val matching = mlKitText.codePoints().filter(::aligns).iterator()
        var result: StringBuilder? = null
        var copiedThrough = 0
        var index = 0
        while (index < text.length) {
            val cp = text.codePointAt(index)
            val next = index + Character.charCount(cp)
            if (aligns(cp)) {
                if (!matching.hasNext()) return null
                val other = matching.nextInt()
                if (cp != other) {
                    // 別の列や部分的な読みで語を変えないように、行全体の対応を確かめる。
                    if (!ScriptDetector.isKanaLetter(cp) || !isHanLetter(other) ||
                        hanAlternatives[index]?.contains(other) != true
                    ) return null
                    val corrected = result ?: StringBuilder(text.length).also { result = it }
                    corrected.append(text, copiedThrough, index).appendCodePoint(other)
                    copiedThrough = next
                }
            }
            index = next
        }
        if (matching.hasNext()) return null
        return result?.append(text, copiedThrough, text.length)?.toString()
    }

    /** 約物の読み違いや省略で、文字の対応がずれないようにする。 */
    private fun aligns(cp: Int): Boolean {
        if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == 'ー'.code || cp == 'ｰ'.code) return false
        return when (Character.getType(cp)) {
            Character.CONNECTOR_PUNCTUATION.toInt(),
            Character.DASH_PUNCTUATION.toInt(),
            Character.START_PUNCTUATION.toInt(),
            Character.END_PUNCTUATION.toInt(),
            Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
            Character.FINAL_QUOTE_PUNCTUATION.toInt(),
            Character.OTHER_PUNCTUATION.toInt() -> false
            else -> true
        }
    }

    private fun restoreLookalikesAndPunctuation(text: String, restoreLookalikes: Boolean): String {
        var corrected: StringBuilder? = null
        for ((index, char) in text.withIndex()) {
            val replacement = when (char) {
                'オ' -> '才'
                'ニ' -> '二'
                'カ' -> '力'
                'エ' -> '工'
                'ロ' -> '口'
                'タ' -> '夕'
                '・', '･' -> '·'
                '︙' -> '…'
                '︱' -> '—'
                else -> continue
            }
            val before = text.previousCodePoint(index)
            val after = text.nextCodePoint(index + 1)
            val shouldReplace = when (char) {
                '・', '･' -> isHanLetter(before) && isHanLetter(after)
                '︙', '︱' -> true
                else -> restoreLookalikes && !isKatakana(before) && !isKatakana(after) &&
                    (isHanLetter(before) || isHanLetter(after))
            }
            if (shouldReplace) {
                val result = corrected ?: StringBuilder(text).also { corrected = it }
                result.setCharAt(index, replacement)
            }
        }

        return prolongedSounds.replace(corrected?.toString() ?: text) { match ->
            val start = match.range.first
            val before = text.previousCodePoint(start)
            val after = text.nextCodePoint(match.range.last + 1)
            // 濁点が別の字になっていても、仮名に続く長音符は残す。
            val beforeKana = if (isVoicingMark(before)) text.previousCodePoint(start - 1) else before
            if ((isHanLetter(before) || isHanLetter(after)) &&
                !ScriptDetector.isKanaLetter(beforeKana) && !ScriptDetector.isKanaLetter(after)
            ) {
                "—".repeat(match.value.length)
            } else {
                match.value
            }
        }
    }

    private fun String.previousCodePoint(index: Int): Int = if (index > 0) codePointBefore(index) else -1

    private fun String.nextCodePoint(index: Int): Int = if (index < length) codePointAt(index) else -1

    private fun isVoicingMark(cp: Int): Boolean = cp in 0x3099..0x309C || cp in 0xFF9E..0xFF9F

    private fun isKatakana(cp: Int): Boolean = cp >= 0 && (
        UnicodeScript.of(cp) == UnicodeScript.KATAKANA ||
            cp == 'ー'.code || cp in 'ｦ'.code..'ｰ'.code || isVoicingMark(cp)
        )
}
