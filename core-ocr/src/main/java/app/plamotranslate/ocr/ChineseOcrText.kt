package app.plamotranslate.ocr

import java.lang.Character.UnicodeScript

/** 中国語を明示したときの、漫画用 OCR による漢字と約物の読み違いを直す。 */
internal object ChineseOcrText {
    private val prolongedSounds = Regex("[ーｰ]+")

    fun restore(text: String, language: OcrLanguage, source: Source?): String {
        if (language != OcrLanguage.CHINESE || source != Source.PADDLE_ZH_JA) return text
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
                '・', '･' -> isHan(before) && isHan(after)
                '︙', '︱' -> true
                else -> !isKatakana(before) && !isKatakana(after) && (isHan(before) || isHan(after))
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
            if ((isHan(before) || isHan(after)) &&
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

    private fun isHan(cp: Int): Boolean = cp >= 0 && UnicodeScript.of(cp) == UnicodeScript.HAN && Character.isLetter(cp)

    private fun isVoicingMark(cp: Int): Boolean = cp in 0x3099..0x309C || cp in 0xFF9E..0xFF9F

    private fun isKatakana(cp: Int): Boolean = cp >= 0 && (
        UnicodeScript.of(cp) == UnicodeScript.KATAKANA ||
            cp == 'ー'.code || cp in 'ｦ'.code..'ｰ'.code || isVoicingMark(cp)
        )
}
