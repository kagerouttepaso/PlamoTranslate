package app.plamotranslate.diagnostics

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class SupportExport(val entry: SupportRecords.Entry, val audio: Boolean)

@Composable
internal fun SupportSettings() {
    val context = LocalContext.current
    val records = remember { Diagnostics.support(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf(emptyList<SupportRecords.Entry>()) }
    var stored by remember { mutableStateOf(false) }
    val saving by records.busy.collectAsStateWithLifecycle()
    var working by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Pair<SupportRecords.Entry, String>?>(null) }
    // 保存先の選択中に画面が作り直されたら再選択を求める。別の回や音声を勝手に選び直さない。
    var pending by remember { mutableStateOf<SupportExport?>(null) }
    fun message(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    fun perform(success: String? = null, action: () -> Unit) {
        working = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(action) }
            working = false
            if (result.isFailure) message(result.exceptionOrNull()?.message ?: "記録を処理できませんでした")
            else if (success != null) message(success)
        }
    }
    LaunchedEffect(working, saving) {
        if (working || saving) return@LaunchedEffect
        entries = withContext(Dispatchers.IO) { records.entries() }
        stored = withContext(Dispatchers.IO) { records.hasStoredData() }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val selected = pending
        pending = null
        if (uri == null) return@rememberLauncherForActivityResult
        if (selected == null) {
            message("保存する記録をもう一度選んでください")
            return@rememberLauncherForActivityResult
        }
        perform("サポート用のZIPを保存しました") {
            checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use {
                records.export(selected.entry, selected.audio, it)
            }
        }
    }
    val enabled = !working && !saving && pending == null
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("サポート用の記録", style = MaterialTheme.typography.titleMedium)
            Text("会話翻訳で「停止」→「ログ」→「サポート用に記録」を選ぶと、その1回だけ記録します。通常のZIPには入りません。")
            if (saving) Text("記録中または保存中です")
            if (working) Text("処理中…")
            for (entry in entries) {
                val date = entry.id.take(4) + "-" + entry.id.substring(4, 6) + "-" + entry.id.substring(6, 8)
                val time = entry.id.substring(9, 15).chunked(2).joinToString(":")
                val audio = if (entry.audioBytes > 0) "音声あり" else "音声なし"
                OutlinedButton(enabled = enabled, onClick = {
                    working = true
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { runCatching { records.preview(entry) } }
                        working = false
                        result.onSuccess { preview = entry to it }.onFailure { message("記録を開けませんでした") }
                    }
                }) { Text("$date $time　$audio・内容を確認") }
            }
            if (stored) {
                OutlinedButton(enabled = enabled, onClick = { confirmClear = true }) {
                    Text("サポート用と旧版の記録をすべて消す")
                }
            }
        }
    }
    preview?.let { (entry, text) ->
        var audio by remember(entry) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text("この会話をZIPに書き出す") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("保存先によってはクラウドに同期されます。渡す前に個人情報がないか確認してください。")
                    if (entry.audioBytes > 0) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = audio, onCheckedChange = { audio = it })
                            Text("録音も含める（周囲の音を含みます）")
                        }
                    }
                    Text(text, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                Button(onClick = {
                    pending = SupportExport(entry, audio)
                    preview = null
                    save.launch("support-${entry.id.take(19)}.zip")
                }) { Text(if (audio) "音声付きで保存" else "文章だけ保存") }
            },
            dismissButton = { TextButton(onClick = { preview = null }) { Text("やめる") } },
        )
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("サポート用と旧版の記録を消しますか？") },
            text = { Text("すべてのサポート記録と録音、旧版の動作ログ・不具合の記録・会話録音を削除します。書き出したファイルは残ります。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    perform("サポート用と旧版の記録を消しました") { records.clear() }
                }) { Text("すべて消す") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("やめる") } },
        )
    }
}
