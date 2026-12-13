package app.plamotranslate.ocr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class OcrPlanTest {
    @Test fun 認識器の組と白縁の読み比べから必要な同時実行数を決める() {
        assertEquals(OcrLoad(1, false), OcrPlan(OcrLanguage.LATIN, true, false).load)
        assertEquals(OcrLoad(4, false), OcrPlan(OcrLanguage.AUTO, false, false).load)
        val auto = OcrPlan(OcrLanguage.AUTO, true, true)
        assertEquals(OcrLoad(8, true), auto.load)
        assertEquals(setOf(Source.PADDLE_ZH_JA), auto.primary - auto.light)
        val korean = OcrPlan(OcrLanguage.KOREAN, true, true)
        assertEquals(setOf(Source.MLKIT_KO), korean.light)
        assertEquals(setOf(Source.PADDLE_KO), korean.primary - korean.light)
        assertEquals(OcrLoad(2, true), korean.load)
    }

    @Test fun 予算が少ないときは検出と行の認識に必要な本数を残す() = runBlocking {
        for (budget in listOf(1, 2, 4, 8)) {
            val threads = PaddleModels.threads(budget)
            val slots = OcrSlots(budget, threads)
            val gate = CompletableDeferred<Unit>()
            var started = 0
            val tasks = List(8) {
                launch(start = CoroutineStart.UNDISPATCHED) {
                    slots.run(false) { started++; gate.await() }
                }
            }
            assertEquals(budget - threads, started)
            slots.run(true) { assertEquals(budget - threads, started) }
            gate.complete(Unit)
            tasks.forEach { it.join() }
            assertEquals(8, started)
        }
    }

    @Test fun 途中で閉じたら実行中の読取だけを待ち一度だけ解放する() = runBlocking {
        var released = 0
        val session = ReaderSession { released++ }
        val done = CompletableDeferred<Unit>()
        val active = launch(start = CoroutineStart.UNDISPATCHED) {
            session.read { withContext(NonCancellable) { done.await() } }
        }
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            assertTrue(runCatching { session.read { fail("次の読取を実行した") } }.exceptionOrNull() is IllegalStateException)
        }
        session.close()
        active.cancel()
        session.close()
        assertEquals(0, released)
        done.complete(Unit)
        active.cancelAndJoin()
        waiting.join()
        session.close()
        assertEquals(1, released)
    }

    @Test fun 行の再利用には直前の画面と画素と漢字候補の条件が一致する必要がある() {
        val cache = LineCache()
        val pixels = intArrayOf(0, 255, 121, 94)
        val text = PaddleReading("文字", 0.93f)
        val other = PaddleReading("変更", 0.98f)
        cache.newPage(false).read(pixels) { text }
        val second = cache.newPage(false)
        assertSame(text, second.read(pixels.copyOf()) { error("再計算") })
        val changed = pixels.copyOf().apply { this[0]++ }
        assertSame(other, second.read(changed) { other })
        assertSame(other, cache.newPage(true).read(pixels) { other })
        assertSame(text, cache.newPage(true).read(changed) { text })
        assertSame(text, cache.newPage(true).read(pixels) { text })
    }
}
