package app.plamotranslate.update

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable

@Composable
fun UpdateSection() {
    Text("アプリの更新はGoogle Playから受け取れます。", style = MaterialTheme.typography.bodySmall)
}

internal const val NETWORK_NOTICE = "モデルのダウンロードには通信が必要です。"
