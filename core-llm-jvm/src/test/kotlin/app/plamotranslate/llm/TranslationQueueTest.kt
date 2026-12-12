package app.plamotranslate.llm

import app.plamotranslate.pipeline.translation.TranslationTurn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class TranslationQueueTest {
    @Test(timeout = 5_000) fun 別の翻訳が待つと今の組で交代し訳し直しも済ませてからモデルを閉じる() = runBlocking {
        val queue = TranslationQueue()
        val pending = ArrayDeque(listOf("段落1", "段落2", "段落3"))
        val order = mutableListOf<String>()
        val resume = CompletableDeferred<Unit>()
        launch(start = CoroutineStart.UNDISPATCHED) {
            queue.run { hasWaiters ->
                val turn = TranslationTurn(2, hasWaiters)
                while (true) {
                    val item = turn.next { pending.removeFirstOrNull() } ?: break
                    order += item
                    if (item == "段落1") resume.await()
                    if (item == "段落2") pending.addFirst("訳し直し")
                }
                turn.yielded && pending.isNotEmpty()
            }
        }
        launch(start = CoroutineStart.UNDISPATCHED) { queue.run { error("取消済み") } }.cancelAndJoin()
        val short = ArrayDeque(listOf("会話"))
        launch(start = CoroutineStart.UNDISPATCHED) {
            queue.run { hasWaiters ->
                val turn = TranslationTurn(1, hasWaiters)
                while (true) order += turn.next { short.removeFirstOrNull() } ?: break
                turn.yielded && short.isNotEmpty()
            }
            order += "会話の処理完了"
        }
        launch(start = CoroutineStart.UNDISPATCHED) { queue.exclusive { order += "解放" } }
        val later = launch(start = CoroutineStart.UNDISPATCHED) {
            queue.run {
                order += "解放後"
                false
            }
        }
        resume.complete(Unit)
        later.join()
        assertEquals(listOf("段落1", "段落2", "会話", "会話の処理完了", "訳し直し", "段落3", "解放", "解放後"), order)
    }
}
