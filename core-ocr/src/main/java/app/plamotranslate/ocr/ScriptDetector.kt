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

    fun hasHan(text: String) = text.any { it in '一'..'鿿' || it in '㐀'..'䶿' }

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
