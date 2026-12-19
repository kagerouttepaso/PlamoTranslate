package app.plamotranslate.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.plamotranslate.translation.SqlitePersistentCache
import kotlinx.coroutines.launch

/** 設定の「画面翻訳」のページ（docs/設計/アーキテクチャ.md「設定の画面」）。 */
@Composable
fun ScreenTranslateSettings() {
    TranslationCacheCard()
}

/**
 * 画面翻訳で使う翻訳のキャッシュ（2026-11-12、作者の要望「設定から削除もできるように」）。件数を出し、確かめてから全部消す。
 * キャッシュは端末のデータベースにあり（SqlitePersistentCache）、画面翻訳を終えても次に使う。誤訳が残ったときや場所を空けたいときに消す。
 */
@Composable
private fun TranslationCacheCard() {
    val context = LocalContext.current
    val cache = remember { SqlitePersistentCache.get(context) }
    val entries by cache.entries.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { cache.refreshCount() }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("翻訳のキャッシュ", style = MaterialTheme.typography.titleMedium)
            Text(
                "一度訳した文を端末に残し、同じ文はすぐ出します。2Bの訳があれば0.8Bでもそれを使い、" +
                    "2Bで訳すと0.8Bの訳を上書きします。${SqlitePersistentCache.MAX_ENTRIES}件を超えると古いものから消します。",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(if (entries < 0) "数えています…" else "${entries}件", style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(enabled = entries > 0, onClick = { confirm = true }) { Text("翻訳のキャッシュを消す") }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("翻訳のキャッシュを消しますか") },
            text = { Text("${entries}件の訳をすべて消します。次からは訳し直すので、そのぶん時間がかかります。") },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    scope.launch { cache.clear() }
                }) { Text("消す") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("やめる") } },
        )
    }
}
