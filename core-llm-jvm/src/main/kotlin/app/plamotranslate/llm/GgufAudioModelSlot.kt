package app.plamotranslate.llm

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex

/**
 * GGUF 音声モデルは同時に1つしか載せない。試走の開始から採用した認識器の解放まで保持し、
 * 貸出数に合わせて読み直す間も保持する。同一モデルだけでなく Qwen ↔ Cohere の切替時も排他する。
 *
 * [markOwned] は認識器が保持者であることを記録し、取り消しと競合した場合は [closeCreated] で
 * 解放する（解放時にスロットも手放す）。作成前に失敗した場合はスロットだけを手放す。
 */
internal object GgufAudioModelSlot {
    private val mutex = Mutex()

    suspend fun <R, T> loadExclusive(
        create: suspend () -> Pair<R, T>,
        markOwned: (R) -> Unit,
        closeCreated: (R) -> Unit,
    ): Pair<R, T> {
        mutex.lock()
        var recognizer: R? = null
        try {
            currentCoroutineContext().ensureActive()
            val prepared = create()
            recognizer = prepared.first
            markOwned(recognizer)
            currentCoroutineContext().ensureActive()
            return prepared
        } catch (error: Throwable) {
            if (recognizer == null) mutex.unlock() else closeCreated(recognizer)
            throw error
        }
    }

    fun unlock() {
        mutex.unlock()
    }
}
