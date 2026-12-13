package app.plamotranslate.ocr

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** 白縁と元画像は同じ枠を使う。PP-OCR の分は先に確保し、終了したら ML Kit にも開放する。 */
internal class OcrSlots(limit: Int, private val paddleThreads: Int) {
    private val permits = Semaphore(limit, acquiredPermits = paddleThreads)

    suspend fun <T> run(paddle: Boolean, action: suspend () -> T): T {
        if (!paddle) return permits.withPermit { action() }
        try {
            return action()
        } finally {
            repeat(paddleThreads) { permits.release() }
        }
    }
}

/** 認識器の組と、その組で同時に走る処理を一緒に決める。白縁の画像は ML Kit だけで読む。 */
internal class OcrPlan(language: OcrLanguage, paddleAvailable: Boolean, val outlined: Boolean) {
    private val requested = Recognizers.of(language)
    val light = requested - PaddleModels.recognizers.keys
    val primary = if (paddleAvailable) requested else light
    val load = OcrLoad(light.size * (if (outlined) 2 else 1), primary != light)
}

/** ML Kit は呼び出し数で同時実行を制御する。内部のワーカースレッド数は指定できない。 */
data class OcrLoad(val mlKitCalls: Int, val usesPaddle: Boolean)

/**
 * 原文の言語ごとに動かす認識器の組（docs/設計/画面翻訳.md「原文の言語の指定」）。
 * 言語を決めると要らない認識器を止めるので速い（韓国語の漫画1ページ4.0秒→2.0秒、2026-11-05）。
 *
 * - 中国語：PP-OCR 漫画用（縦書き）＋ML Kit 中国語（横書き・ラテン文字）。
 * - 韓国語：PP-OCR 韓国語＋ML Kit 韓国語（PP-OCR 漫画用は韓国語を読めない）。PP-OCR 韓国語は飾り文字に強く、ML Kit は字の間の空白を保つ。
 *   PP-OCR 韓国語は自動には入れない（中国語・日本語の行の選び方に効くので、評価の画面で前後を比べてから）。
 * - 日本語（カメラ翻訳で訳す先を日本語以外にしたとき）：PP-OCR 漫画用（縦書き）＋ML Kit 日本語（横書き・英数字）。
 * - ラテン文字（英語・フランス語・ベトナム語など）：ML Kit 英字だけ（英語の漫画の手書き風の大文字を、中国語の認識器は読み違えた。2026-11-06評価）。
 * - 自動：PP-OCR 漫画用と ML Kit の4つ。日本語の認識器は、日本語の行を見分けて訳さないために使う。
 */
internal object Recognizers {
    fun of(language: OcrLanguage): Set<Source> = when (language) {
        OcrLanguage.AUTO -> setOf(Source.PADDLE_ZH_JA, Source.MLKIT_ZH, Source.MLKIT_JA, Source.MLKIT_KO, Source.MLKIT_LATIN)
        OcrLanguage.CHINESE -> setOf(Source.PADDLE_ZH_JA, Source.MLKIT_ZH)
        OcrLanguage.KOREAN -> setOf(Source.MLKIT_KO, Source.PADDLE_KO)
        OcrLanguage.LATIN -> setOf(Source.MLKIT_LATIN)
        OcrLanguage.JAPANESE -> setOf(Source.PADDLE_ZH_JA, Source.MLKIT_JA)
    }
}
