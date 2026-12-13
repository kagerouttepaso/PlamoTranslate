package app.plamotranslate.ocr

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** コマを順番に読む。画面を閉じても、途中で止められない認識器が画像を手放すまで解放を待つ。 */
internal class ReaderSession(private val release: () -> Unit) : AutoCloseable {
    private val gate = Mutex()
    private var closed = false
    private var active = false

    suspend fun <T> read(block: suspend () -> T): T = gate.withLock {
        synchronized(this) {
            check(!closed) { "解放済みの認識器です" }
            active = true
        }
        try {
            block()
        } finally {
            if (synchronized(this) { active = false; closed }) release()
        }
    }

    override fun close() {
        val now = synchronized(this) {
            if (closed) return
            closed = true
            !active
        }
        if (now) release()
    }
}
