package app.plamotranslate.ocr

import java.lang.Character.UnicodeScript

/** 文字列に含まれる文字種を判定する。 */
object ScriptDetector {
    fun hasHangul(text: String) = text.any { it in '가'..'힣' || it in 'ᄀ'..'ᇿ' || it in '㄰'..'㆏' }

    fun hasKana(text: String) = text.codePoints().anyMatch(::isKanaLetter)

    // 繰り返し記号は Unicode では修飾文字なので、仮名本体と区別する。
    internal fun isKanaLetter(cp: Int): Boolean {
        if (cp < 0 || Character.getType(cp) != Character.OTHER_LETTER.toInt()) return false
        return when (UnicodeScript.of(cp)) {
            UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA -> true
            else -> false
        }
    }

    fun hasHan(text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val cp = text.codePointAt(index)
            if (isHanLetter(cp)) return true
            index += Character.charCount(cp)
        }
        return false
    }

    internal fun isHanLetter(cp: Int): Boolean =
        cp >= 0 && Character.isLetter(cp) && UnicodeScript.of(cp) == UnicodeScript.HAN

    internal fun singleCodePoint(text: String): Int? {
        if (text.isEmpty()) return null
        val cp = text.codePointAt(0)
        return cp.takeIf { Character.charCount(it) == text.length }
    }

    fun hasLatin(text: String) = text.any { it in 'A'..'Z' || it in 'a'..'z' }

    /** 代表の文字種。ハングル→仮名→漢字→ラテン文字の順に優先する。 */
    fun detect(text: String): Script = when {
        hasHangul(text) -> Script.HANGUL
        hasKana(text) -> Script.KANA
        hasHan(text) -> Script.HAN
        hasLatin(text) -> Script.LATIN
        else -> Script.OTHER
    }
}
