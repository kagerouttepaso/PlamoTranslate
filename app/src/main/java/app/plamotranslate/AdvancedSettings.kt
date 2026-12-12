package app.plamotranslate

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.plamotranslate.log.Logs
import app.plamotranslate.ocr.MultiScriptOcr

/**
 * 詳細設定の保存先（SharedPreferences の `advanced`）。ふつうは触らない調整と、不具合や遅さを調べるための記録の選択。
 * 正式版でも、設定の画面の下の「詳細設定を表示」で出せる（2026-11-15、作者の要望。調整の値をデバッグ版だけにせず、
 * 正式の署名の版で出先でも測れるようにする）。
 */
class AdvancedPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("advanced", Context.MODE_PRIVATE)
    private val debuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    /** 設定のトップに「詳細設定」のページを出すか。 */
    var shown: Boolean
        get() = prefs.getBoolean("shown", false)
        set(value) = prefs.edit().putBoolean("shown", value).apply()

    /**
     * 詳しい記録を残すか：ログに利用者の文（話した言葉・原文・訳）を書き、会話翻訳で聞いた音声を WAV に書く。
     * 書き出した不具合の記録に入る。デバッグ版の既定はオン、正式版はオフ。
     */
    var detailedRecords: Boolean
        get() = prefs.getBoolean("detailedRecords", debuggable)
        set(value) = prefs.edit().putBoolean("detailedRecords", value).apply()

    /** 会話・カメラ・画面翻訳に、CPU と GPU の貸出の様子を重ねて出すか。既定はオフ。 */
    var computeMonitor: Boolean
        get() = prefs.getBoolean("computeMonitor", false)
        set(value) = prefs.edit().putBoolean("computeMonitor", value).apply()

    /** 画面翻訳で、文字認識の候補・グルーピング・採否・描画エリアを画面上に重ねて出すか（メモリ上のみ、保存しない）。既定はオフ。 */
    var screenDebugOverlay: Boolean
        get() = prefs.getBoolean("screenDebugOverlay", false)
        set(value) = prefs.edit().putBoolean("screenDebugOverlay", value).apply()

    /** 画面翻訳で PP-OCR 韓国語の行を候補に残す確信度の下限。 */
    var paddleKoMinConfidence: Float
        get() = prefs.getFloat("paddleKoMinConfidence", MultiScriptOcr.DEFAULT_PADDLE_KO_MIN_CONFIDENCE)
        set(value) = prefs.edit().putFloat("paddleKoMinConfidence", value).apply()
}

/** 設定のトップの「詳細設定」の行に添える一言。 */
@Composable
fun advancedSummary(): String {
    val context = LocalContext.current
    val detailed = remember { AdvancedPreferences(context).detailedRecords }
    return if (detailed) "画面翻訳・音声認識の調整、詳しい記録を残している" else "画面翻訳・音声認識の調整、詳しい記録"
}

/** 「詳細設定」のページ。 */
@Composable
fun AdvancedPage() {
    DetailedRecordsCard()
    ComputeMonitorCard()
    ScreenDebugOverlayCard()
    ScreenOcrTuningCard()
    RecognitionTuningCard()
}

@Composable
private fun ScreenOcrTuningCard() {
    val context = LocalContext.current
    val preferences = remember { AdvancedPreferences(context) }
    val default = MultiScriptOcr.DEFAULT_PADDLE_KO_MIN_CONFIDENCE
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("画面翻訳の文字認識", style = MaterialTheme.typography.titleMedium)
            Text(
                "下限を下げると、読み取りの確信度が低い行も翻訳候補に入ります。次の画面翻訳から反映されます。",
                style = MaterialTheme.typography.bodySmall,
            )
            TuningChips(
                "PP-OCR（韓国語）の確信度下限",
                listOf(0.5f, default, 0.7f, 0.8f),
                preferences.paddleKoMinConfidence,
                { if (it == default) "$it（既定）" else "$it" },
            ) { preferences.paddleKoMinConfidence = it }
        }
    }
}

/** 画面翻訳の途中経過（OCR・グルーピング・描画エリア）を画面上だけで重ねて出すかの選択。 */
@Composable
private fun ScreenDebugOverlayCard() {
    val context = LocalContext.current
    val preferences = remember { AdvancedPreferences(context) }
    var shown by remember { mutableStateOf(preferences.screenDebugOverlay) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("画面翻訳の認識の様子を重ねて出す", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Switch(checked = shown, onCheckedChange = {
                    shown = it
                    preferences.screenDebugOverlay = it
                })
            }
            Text(
                "画面翻訳で、文字認識の候補（採用・除外）・グルーピング・占めてよい範囲・訳の描画エリアを画面上に重ねて表示します。" +
                    "画面上の表示のみで、画像や文字は端末に保存しません。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** 翻訳中に計算資源の貸出の図を出すかの選択。 */
@Composable
private fun ComputeMonitorCard() {
    val context = LocalContext.current
    val preferences = remember { AdvancedPreferences(context) }
    var shown by remember { mutableStateOf(preferences.computeMonitor) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("翻訳中に CPU の使われ方を出す", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Switch(checked = shown, onCheckedChange = {
                    shown = it
                    preferences.computeMonitor = it
                })
            }
            Text(
                "会話翻訳・カメラ翻訳・画面翻訳で、文字認識や翻訳などが直近12秒に借りた CPU と GPU を帯グラフで出します。" +
                    "白い線は、優先する処理に止められた所です。遅さを調べるときに使ってください。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** 詳しい記録の選択。切り替えはその場で効く。 */
@Composable
private fun DetailedRecordsCard() {
    val context = LocalContext.current
    val preferences = remember { AdvancedPreferences(context) }
    var detailed by remember { mutableStateOf(preferences.detailedRecords) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("詳しい記録を残す", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Switch(checked = detailed, onCheckedChange = {
                    detailed = it
                    preferences.detailedRecords = it
                    Logs.allowUserText(it)
                })
            }
            Text(
                "遅さや誤りを調べるために、ログに話した言葉・読み取った文字・訳を書き、会話翻訳で聞いた音声を端末に残します。" +
                    "「不具合の記録」で書き出すと、これらが入ります。どこにも送りません。調べ終えたらオフにしてください。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/**
 * 音声認識の調整。書き起こしの遅れを端末で切り分けるための値。次に会話翻訳・音声入力を開いたときに効く。
 * ジョブごとの待ち時間と処理時間は、ログの「会話の認識: 認識 …」の行に出る。
 */
@Composable
private fun RecognitionTuningCard() {
    val context = LocalContext.current
    val preferences = remember { RecognitionPreferences(context) }
    val model = preferences.model
    // 既定に戻したときに選択の表示を読み直す
    var generation by remember { mutableIntStateOf(0) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("音声認識の調整", style = MaterialTheme.typography.titleMedium)
            Text(
                "スレッド数は音声認識モデルごとに保存します。次に会話翻訳・音声入力を開いたときに反映されます。",
                style = MaterialTheme.typography.bodySmall,
            )
            key(model, generation) {
                val tuning = preferences.asrTuning(model)
                Text(model.label, style = MaterialTheme.typography.titleSmall)
                TuningChips("書き起こしのスレッド数", listOf(0, 1, 2, 4, 6, 8), tuning.transcribeThreads, { if (it == 0) "自動" else "$it" }) {
                    preferences.setTranscribeThreads(model, it)
                }
                if (!model.identifiesLanguage) {
                    TuningChips("言語識別のスレッド数", listOf(0, 1, 2, 4), tuning.identifyThreads, { if (it == 0) "自動" else "$it" }) {
                        preferences.setIdentifyThreads(model, it)
                    }
                }
                Text("全モデル共通", style = MaterialTheme.typography.titleSmall)
                TuningChips("カードの言語を決める長さ", listOf(0.8f, 1.0f, 1.5f, 2.0f), preferences.cardLanguageSeconds, { "${it}秒" }) {
                    preferences.cardLanguageSeconds = it
                }
                TuningChips("話し声とみなすしきい値（VAD）", listOf(0.3f, 0.4f, 0.5f), preferences.vadThreshold, { "$it" }) {
                    preferences.vadThreshold = it
                }
                TuningChips("話し始めとみなす最短の長さ（VAD）", listOf(0.1f, 0.25f), preferences.vadMinSpeechSeconds, { "${it}秒" }) {
                    preferences.vadMinSpeechSeconds = it
                }
            }
            Text("このモデルのスレッド数と全モデル共通の調整を既定に戻します。", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = {
                preferences.resetTuning(model)
                generation++
            }) { Text("既定に戻す") }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> TuningChips(label: String, options: List<T>, initial: T, text: (T) -> String, save: (T) -> Unit) {
    var selected by remember { mutableStateOf(initial) }
    Text(label, style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { option ->
            FilterChip(
                selected = selected == option,
                onClick = {
                    selected = option
                    save(option)
                },
                label = { Text(text(option)) },
            )
        }
    }
}
