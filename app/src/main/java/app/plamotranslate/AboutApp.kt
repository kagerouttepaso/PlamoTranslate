package app.plamotranslate

import app.plamotranslate.pipeline.models.SharedModelCatalog

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.plamotranslate.update.NETWORK_NOTICE
import app.plamotranslate.update.UpdateSection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/*
 * 配布のための表示（docs/判断/2026-11-13_ライセンスの表示を同梱した全文と明記にする.md）。
 * - モデルは端末が入手元から取る。名前・作者・ライセンス名・元のモデルと入手元を明記し、利用条件の全文を同梱する。
 * - アプリに組み込んだソフトウェアは、ライセンス文の全文を assets/licenses/ に同梱し、ここから読めるようにする（MIT・BSD・Apache-2.0 の条件）。
 *   全文の作り方は docs/手順/開発環境.md「ライセンス文を集め直す」。
 * - PLaMo Community License 第4条の「Built with PLaMo」の明示と、契約全文と配布元へのリンク。
 * - ML Kit の規約が求める、Google への利用の指標の送信の説明。
 */

const val BUILT_WITH_PLAMO = "Built with PLaMo"

const val PLAMO_LICENSE_URL = "https://plamo.preferredai.jp/info/plamo-community-license-ja"

internal const val ML_KIT_NOTICE =
    "画面翻訳やカメラ翻訳で文字を認識するとき、GoogleのML Kitは、診断と利用状況の分析のために、" +
        "インストールごとの識別子、端末の機種、OSやアプリのバージョン、処理時間などをGoogleに送ります。画像や認識した文字は送りません。"

/** 同梱したライセンス文（assets/licenses/ の中のファイル名）。 */
enum class LicenseText(val title: String, val asset: String, val software: Boolean) {
    PLAMO("PLaMo Community License（2026-11-17改定）", "plamo-ja.txt", software = false),
    APACHE("Apache License 2.0（全文）", "apache-2.0.txt", software = true),
    NATIVE("組み込んだネイティブのライブラリ", "native.txt", software = true),
    MAVEN("Android のライブラリの一覧", "maven.txt", software = true),
    GOOGLE("ML Kit・Google のライブラリが使う第三者のソフトウェア", "google-third-party.txt", software = true),
    ONNXRUNTIME("ONNX Runtime が使う第三者のソフトウェア", "onnxruntime-third-party-notices.txt", software = true),
    OPENRAIL("BigScience Open RAIL-M License（Supertonic 3）", "supertonic-openrail-m.txt", software = false),
    FUNASR("FunASR Model Open Source License Agreement 1.1（SenseVoice）", "funasr-model-license.txt", software = false),
    SILERO("MIT License（Silero VAD）", "silero-mit.txt", software = false),
}

/**
 * 端末がダウンロードするモデル。[url] は元のモデル（作者のページ）、[source] は端末が実際に取る先（変換した版から取るもの。
 * 元のモデルと同じなら null）。取る先の正本は models/ModelCatalog.kt。
 */
private data class ModelNotice(
    val name: String,
    val role: String,
    val author: String,
    val license: String,
    val url: String,
    val text: LicenseText,
    val source: String? = null,
)

private fun plamoNotice(size: String) = ModelNotice(
    "PLaMo 3 Translate $size（GGUF）", "翻訳", "Preferred Networks",
    "PLaMo Community License", PLAMO_LICENSE_URL, LicenseText.PLAMO,
    source = "https://huggingface.co/pfnet/plamo-3-translate-${size.lowercase()}-GGUF",
)

private val MODELS = listOf(
    plamoNotice("0.8B"),
    plamoNotice("2B"),
    ModelNotice(
        "SenseVoice Small（sherpa-onnx 用の int8 版）", "音声認識", "Alibaba Group（FunAudioLLM）",
        "FunASR Model Open Source License Agreement 1.1", "https://huggingface.co/FunAudioLLM/SenseVoiceSmall", LicenseText.FUNASR,
        source = "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17",
    ),
    ModelNotice(
        "Qwen3-ASR 0.6B（GGUF Q8_0）", "音声認識（設定で選んだときだけ）", "Alibaba Cloud（Qwen チーム）",
        "Apache License 2.0", "https://huggingface.co/Qwen/Qwen3-ASR-0.6B", LicenseText.APACHE,
        source = "https://huggingface.co/ggml-org/Qwen3-ASR-0.6B-GGUF",
    ),
    ModelNotice(
        "Cohere Transcribe 2 Nano（GGUF Q8_0）", "音声認識", "Cohere",
        "Apache License 2.0", "https://huggingface.co/CohereLabs/cohere-transcribe-2.0-nano", LicenseText.APACHE,
        source = "https://huggingface.co/cstr/cohere-transcribe-2.0-nano-GGUF",
    ),
    ModelNotice(
        "ECAPA-TDNN（VoxLingua107、ONNX 版）", "話している言語の識別（Qwen3-ASR・Cohere と一緒に使う）",
        "SpeechBrain（ONNX への変換は drakulavich）",
        "Apache License 2.0", SharedModelCatalog.ECAPA_ORIGINAL, LicenseText.APACHE,
        source = "${SharedModelCatalog.ECAPA_SOURCE}/tree/${SharedModelCatalog.ECAPA_REVISION}",
    ),
    ModelNotice(
        "Silero VAD", "話しているかの判定", "Silero Team（Copyright (c) 2020-present Silero Team）",
        "MIT License", "https://github.com/snakers4/silero-vad", LicenseText.SILERO,
        source = "https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models",
    ),
    ModelNotice(
        "Supertonic 3（sherpa-onnx 用の int8 版）", "読み上げ（選んだときだけ）", "Supertone Inc.（Copyright (c) 2026 Supertone Inc.）",
        "BigScience Open RAIL-M License", "https://huggingface.co/Supertone/supertonic-3", LicenseText.OPENRAIL,
        source = "https://huggingface.co/csukuangfj2/sherpa-onnx-supertonic-3-tts-int8-2026-05-11",
    ),
    ModelNotice(
        "PP-OCRv6 manga", "漫画の文字の検出と認識", "Kellenok（元は PaddlePaddle の PaddleOCR。Manga109-s で学習）",
        "Apache License 2.0", "https://huggingface.co/Kellenok/PP-OCRv6_manga", LicenseText.APACHE,
    ),
    ModelNotice(
        "PP-OCRv5 korean（korean_PP-OCRv5_mobile_rec の ONNX 版）", "韓国語の文字の認識",
        "PaddlePaddle（PaddleOCR）。ONNX への変換は Wycliffe Associates（DocScanner）",
        "Apache License 2.0", "https://huggingface.co/PaddlePaddle/korean_PP-OCRv5_mobile_rec", LicenseText.APACHE,
        source = "https://huggingface.co/wycliffeassociates/docscanner-ocr",
    ),
)

/** アプリに組み込んだソフトウェア。全文は [text]（同梱）にある。 */
private data class SoftwareNotice(val name: String, val license: String, val text: LicenseText)

private val SOFTWARE = listOf(
    SoftwareNotice("CrispASR（Cohere の音声認識）", "MIT License", LicenseText.NATIVE),
    SoftwareNotice("llama.cpp・ggml（翻訳モデルの実行）", "MIT License", LicenseText.NATIVE),
    SoftwareNotice("Arm KleidiAI（計算の高速化）", "Apache License 2.0", LicenseText.NATIVE),
    SoftwareNotice("ONNX Runtime（文字認識・言語識別の実行）", "MIT License", LicenseText.NATIVE),
    SoftwareNotice("sherpa-onnx（音声認識・読み上げの実行）と、組み込まれた第三者のコード", "Apache License 2.0、MIT License、BSD License ほか", LicenseText.NATIVE),
    SoftwareNotice("LLVM libc++", "Apache License 2.0 with LLVM Exceptions", LicenseText.NATIVE),
    SoftwareNotice("ML Kit Text Recognition（文字の認識、Google）", "ML Kit Terms of Service", LicenseText.GOOGLE),
    SoftwareNotice("Android Jetpack・Compose・CameraX・Kotlin・kotlinx.coroutines", "Apache License 2.0", LicenseText.MAVEN),
)

fun openUrl(context: Context, url: String) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
}

/** 初回のモデルの準備の画面などに小さく出す表示（PLaMo Community License 第4条）。 */
@Composable
fun BuiltWithPlamoLabel(modifier: Modifier = Modifier) {
    Text(
        BUILT_WITH_PLAMO,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

/** モデルを取得する前と、取得後の設定から同じ利用条件を読めるようにする。 */
@Composable
fun LicenseAgreementNote() {
    var showLicense by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        BuiltWithPlamoLabel()
        Text(
            "翻訳モデルはPreferred Networksの公式配布元から取得します。趣味や学習などの私的利用は無料で、登録は不要です。" +
                "事業や組織内で使う場合は、利用者または組織による事前登録か別途契約が必要です。18歳未満の方は保護者の同意を得てください。",
            style = MaterialTheme.typography.bodySmall,
        )
        TextButton(onClick = { showLicense = true }) { Text("PLaMoの利用条件を読む") }
    }
    if (showLicense) LicenseTextDialog(LicenseText.PLAMO) { showLicense = false }
}

/** 設定の「このアプリについて」のページ。版と更新、非公式であること、通信とプライバシー。 */
@Composable
fun AboutCard(version: String) {
    val context = LocalContext.current
    var showPrivacy by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("${stringResource(R.string.app_name)} $version", style = MaterialTheme.typography.titleMedium)
            UpdateSection()
            Text(BUILT_WITH_PLAMO, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
            Text(
                "個人が作った非公式のアプリです。Preferred Networks とは関係ありません。PLaMo™ は Preferred Networks の商標です。" +
                    "訳は機械翻訳で、誤りを含むことがあります。大事な判断には使わないでください。",
                style = MaterialTheme.typography.bodySmall,
            )

            Text("通信とプライバシー", style = MaterialTheme.typography.titleSmall)
            Text(
                "翻訳・音声認識・文字認識は端末内で行います。端末の読み上げには、通信不要と確認できた音声だけを使います。" +
                    NETWORK_NOTICE,
                style = MaterialTheme.typography.bodySmall,
            )
            Text(ML_KIT_NOTICE, style = MaterialTheme.typography.bodySmall)
            Row {
                TextButton(onClick = { showPrivacy = true }, contentPadding = PaddingValues(0.dp)) {
                    Text("プライバシーポリシー", style = MaterialTheme.typography.labelMedium)
                }
                TextButton(
                    onClick = { openUrl(context, "https://developers.google.com/ml-kit/android-data-disclosure") },
                    contentPadding = PaddingValues(start = 16.dp),
                ) { Text("ML Kit が送るもの", style = MaterialTheme.typography.labelMedium) }
            }

        }
    }
    if (showPrivacy) DocumentDialog("プライバシーポリシー", "PRIVACY.md") { showPrivacy = false }
}

/** 設定の「ライセンス」のページ。使っているモデルとソフトウェアのライセンスと、同梱した全文。 */
@Composable
fun LicensesCard() {
    val context = LocalContext.current
    var shown by remember { mutableStateOf<LicenseText?>(null) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("使っているモデル（端末がダウンロードする）", style = MaterialTheme.typography.titleSmall)
            LicenseAgreementNote()
            TextButton(onClick = { openUrl(context, "https://forms.gle/mTL8tBLrMYXKNZD56") }) {
                Text("PLaMoの商用利用登録（PFN）")
            }
            Text(
                "訳文を第三者に渡すときや公開するときは、訳文で学習したモデルにも契約が適用されることを伝えてください。書籍や論文などの翻訳の公表については第5条をご確認ください。",
                style = MaterialTheme.typography.bodySmall,
            )
            MODELS.forEach { m ->
                Column {
                    Text("${m.name}（${m.role}）", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                    Text("作者：${m.author}", style = MaterialTheme.typography.bodySmall)
                    Text("ライセンス：${m.license}", style = MaterialTheme.typography.bodySmall)
                    Row {
                        TextButton(onClick = { openUrl(context, m.url) }, contentPadding = PaddingValues(0.dp)) {
                            Text(if (m.text == LicenseText.PLAMO) "契約原文" else "元のモデル", style = MaterialTheme.typography.labelSmall)
                        }
                        m.source?.let { src ->
                            TextButton(onClick = { openUrl(context, src) }, contentPadding = PaddingValues(start = 16.dp)) {
                                Text("入手元", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        TextButton(onClick = { shown = m.text }, contentPadding = PaddingValues(start = 16.dp)) {
                            Text("ライセンスの全文", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }

            Text("アプリに含まれるソフトウェア", style = MaterialTheme.typography.titleSmall)
            SOFTWARE.forEach { s ->
                Column {
                    Text(s.name, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                    Text("ライセンス：${s.license}", style = MaterialTheme.typography.bodySmall)
                }
            }
            Text("ライセンスの全文", style = MaterialTheme.typography.titleSmall)
            LicenseText.entries.filter { it.software }.forEach { t ->
                TextButton(onClick = { shown = t }, contentPadding = PaddingValues(0.dp)) {
                    Text(t.title, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
    shown?.let { LicenseTextDialog(it) { shown = null } }
}

/** 同梱したライセンス文を全画面で出す。大きな文（数MB）もあるので、行ごとに並べて見える分だけ描く。 */
@Composable
fun LicenseTextDialog(text: LicenseText, onDismiss: () -> Unit) {
    DocumentDialog(text.title, "licenses/${text.asset}", onDismiss)
}

@Composable
private fun DocumentDialog(title: String, asset: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val lines by produceState<List<String>?>(null, asset) {
        value = withContext(Dispatchers.IO) {
            context.assets.open(asset).bufferedReader(Charsets.UTF_8).readLines()
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(Modifier.padding(16.dp)) {
                Row {
                    Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = onDismiss) { Text("閉じる") }
                }
                val content = lines
                if (content == null) {
                    Text("読み込んでいます…", style = MaterialTheme.typography.bodySmall)
                } else {
                    LazyColumn(Modifier.fillMaxSize()) {
                        items(content) { line ->
                            when {
                                asset != "PRIVACY.md" -> Text(line, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp)
                                line.startsWith("## ") -> Text(line.drop(3), style = MaterialTheme.typography.titleMedium)
                                !line.startsWith("# ") -> Text(line, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}
