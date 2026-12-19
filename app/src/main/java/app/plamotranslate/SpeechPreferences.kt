package app.plamotranslate

import android.content.Context
import app.plamotranslate.tts.SupertonicSpeaker

/** 読み上げに使うもの（設定の画面で選ぶ）。 */
enum class SpeechEngine(val label: String, val note: String) {
    SUPERTONIC("Supertonic 3", "端末内のモデルで読む。自然な声。31言語（中国語は無いので、端末の読み上げで読む）"),
    SYSTEM("端末の読み上げ", "端末に入っているオフライン音声で読みます。音声がない場合はAndroidの読み上げ設定で追加してください。");

    /** 声の一覧を取るときにも試験音声を合成するため、読み上げと同じ条件で判定する。 */
    fun canUseSupertonic(agreed: Boolean, present: Boolean): Boolean =
        this == SUPERTONIC && agreed && present
}

/**
 * 読み上げの設定（読むもの・声・速さ・ステップ数）。設定の画面（[SpeechCard]）が書き、[ReadAloud] が読むたびに読む
 * （`docs/判断/2026-11-09_設定の保存は機能ごとのPreferencesにまとめDataStoreへ移さない.md`）。
 */
class SpeechPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("speech", Context.MODE_PRIVATE)

    internal val savedEngine: SpeechEngine?
        get() = prefs.getString("engine", null)?.let { name -> SpeechEngine.entries.firstOrNull { it.name == name } }

    var engine: SpeechEngine
        get() = savedEngine ?: SpeechEngine.SUPERTONIC
        set(value) = prefs.edit().putString("engine", value.name).apply()

    /** Supertonic 3の声（voice.bin の何番目の声か）。 */
    var voice: Int
        get() = prefs.getInt("voice", 0)
        set(value) = prefs.edit().putInt("voice", value).apply()

    var speed: Float
        get() = prefs.getFloat("speed", 1f)
        set(value) = prefs.edit().putFloat("speed", value).apply()

    /**
     * Supertonic 3 の利用条件（BigScience Open RAIL-M の用途の制限）に同意したか。同意するまで Supertonic 3 では読まない
     * （第5項が、使う人に守らせるよう求める。0.8.0 までにモデルを取った人も、ここで同意を取る）。
     */
    var supertonicAgreed: Boolean
        get() = prefs.getBoolean("supertonic_agreed", false)
        set(value) = prefs.edit().putBoolean("supertonic_agreed", value).apply()

    /** Supertonic 3の音を作るステップ数（設定の画面のスライダー）。 */
    var steps: Int
        get() = prefs.getInt("steps", SupertonicSpeaker.DEFAULT_STEPS)
        set(value) = prefs.edit().putInt("steps", value).apply()
}
