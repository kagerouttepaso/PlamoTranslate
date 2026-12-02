package app.plamotranslate.ocr

import java.lang.Character.UnicodeScript

/** 中国語を明示したときの、日中共用の文字表による形の似た字の読み違いを直す。 */
internal object ChineseOcrText {
    fun restore(text: String, language: OcrLanguage, source: Source?): String {
        if (language != OcrLanguage.CHINESE || source != Source.PADDLE_ZH_JA) return text
        var corrected: StringBuilder? = null
        for ((index, char) in text.withIndex()) {
            val han = when (char) {
                'オ' -> '才'
                'ニ' -> '二'
                'カ' -> '力'
                'エ' -> '工'
                'ロ' -> '口'
                'タ' -> '夕'
                else -> continue
            }
            val before = if (index > 0) text.codePointBefore(index) else -1
            val after = if (index + 1 < text.length) text.codePointAt(index + 1) else -1
            if (isKatakana(before) || isKatakana(after)) continue
            if (!isHan(before) && !isHan(after)) continue
            val result = corrected ?: StringBuilder(text).also { corrected = it }
            result.setCharAt(index, han)
        }
        return corrected?.toString() ?: text
    }

    private fun isHan(cp: Int): Boolean = cp >= 0 && UnicodeScript.of(cp) == UnicodeScript.HAN && Character.isLetter(cp)

    private fun isKatakana(cp: Int): Boolean = cp >= 0 && (
        UnicodeScript.of(cp) == UnicodeScript.KATAKANA ||
            cp == 'ー'.code || cp in 'ｦ'.code..'ﾟ'.code || cp in '\u3099'.code..'\u309C'.code
        )
}
