package app.plamotranslate.overlay

import android.graphics.Bitmap
import android.graphics.Rect
import app.plamotranslate.llm.Language
import app.plamotranslate.ocr.EnglishText
import app.plamotranslate.ocr.Script
import app.plamotranslate.ocr.TextQuality

/**
 * 訳の枠1つ：撮影画像の座標での位置、縦書きか、元の画面から読み取った背景色と文字色。
 * [bubble] が true なら、[rect] は背景いっぱいまで広げた範囲（[BubbleFit]）で、さらには広げない（余白も足さない）。
 * [room] は占めてよい範囲で、描く枠は余白を足してもここを出ない。無ければ切らない（カメラ翻訳）。
 */
data class OverlaySlot(
    val rect: Rect,
    val vertical: Boolean,
    val colors: BoxColors = BoxColors.DEFAULT,
    val bubble: Boolean = false,
    val room: Rect? = null,
)

/** 訳す1件：認識したブロック、訳の枠（位置・縦書き・色）、翻訳に渡す原文。 */
internal class TranslationTarget(val block: TextBlock, val slot: OverlaySlot) {
    val sourceText: String = block.joinedText()
}

/**
 * 選ぶ工程と枠を決める工程を続けて行い、訳す対象を返す。
 * 画面翻訳（ScreenTranslateService）とカメラ翻訳（LiveTranslator）が使い、評価（BenchActivity）もここを通して同じ処理を測る。
 * [target] は訳す先。仮名やハングルを訳すかは訳す先で変わるので、呼ぶ側が自分の訳す先を渡す。
 * 色を読み取るので、撮影画像を捨てる前に呼ぶ。
 */
internal fun selectTargets(
    blocks: List<TextBlock>,
    bitmap: Bitmap,
    statusBarHeight: Int,
    target: Language,
    /** 訳の枠を広げるか（画面翻訳の長押しのメニュー。広げ方は単位の種類で決まる。[SlotLayout]）。 */
    fitBubbles: Boolean = false,
): List<TranslationTarget> =
    chooseTargets(blocks, statusBarHeight, target).map { TranslationTarget(it, SlotLayout.slot(it, bitmap, fitBubbles)) }

/**
 * 選ぶ工程：ステータスバー（時刻・通信速度など）にかかる単位と、訳す必要のない単位（[needsTranslation]）を除く。単位は作り変えない。
 */
internal fun chooseTargets(blocks: List<TextBlock>, statusBarHeight: Int, target: Language): List<TextBlock> =
    blocks.filter { it.bounds.top >= statusBarHeight && it.needsTranslation(target) }

/**
 * 訳す必要がある文字か。訳先が日本語なら、仮名を含む（日本語の）ブロックと、
 * 文字を含まないブロック（数字・記号だけ）は飛ばす。欧文は1文字だけのブロックも飛ばすが、
 * 漢字・ハングルは1文字でも意味を持つので訳す（漫画の「咦」「嘟」、2026-11-05評価）。
 * 崩れた認識結果（[TextQuality]）も訳さない。訳しても意味がなく、生成の時間だけを使う。
 */
internal fun TextBlock.needsTranslation(target: Language): Boolean = skipReason(statusBarHeight = Int.MIN_VALUE, target = target) == null

/** 選ぶ工程でこの単位を訳さない理由。訳す対象なら null（画面上のデバッグ表示にも使う）。 */
internal fun TextBlock.skipReason(statusBarHeight: Int, target: Language): String? {
    if (bounds.top < statusBarHeight) return "ステータスバー上"
    val letters = text.count { it.isLetter() }
    val minLetters = if (script == Script.HAN || script == Script.HANGUL) 1 else 2
    if (letters < minLetters) return "文字数不足"
    if (TextQuality.looksGarbled(text)) return "崩れ判定"
    return when (script) {
        Script.OTHER -> "記号・数字"
        Script.KANA -> if (target == Language.JA) "日本語" else null
        Script.HANGUL -> if (target == Language.KO) "韓国語" else null
        else -> null
    }
}

/**
 * 翻訳に渡す原文。行の折り返しをつなぐ。韓国語・欧文は単語の間で折り返すので空白、
 * 日本語・中国語は詰めてつなぐ。英文は大文字だけの文やハイフンの折り返しを整える（[EnglishText]）。
 */
internal fun TextBlock.joinedText(): String {
    if (script == Script.LATIN) return EnglishText.normalize(text.lines())
    val separator = if (script == Script.KANA || script == Script.HAN) "" else " "
    return text.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(separator)
}
