package app.plamotranslate.pipeline.translation

import app.plamotranslate.llm.JapaneseForm
import app.plamotranslate.llm.Language
import app.plamotranslate.llm.TranslationRequest
import app.plamotranslate.pipeline.compute.ComputeWaitObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 翻訳の契約（[TranslationStream]）の振る舞い。偽のエンジン（[FakeEngine]）で、チャンクへの分け方・同時に訳す・訳し直し・キャッシュ・取り消しを確かめる。
 */
class TranslationStreamTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() = scope.cancel()

    /**
     * 偽のエンジン。依頼の原文を行ごとに [translate] で訳し、1文字ずつ流す。最大 [slots] 本を1文字ずつ交互に進め、
     * 空いたシーケンスにはすぐ次の依頼を入れる（本物の nativeTranslateJobs と同じ順番）。
     */
    private class FakeEngine(
        override val parallel: Int,
        val translate: (String) -> String = { "訳「$it」" },
    ) : JobEngine {
        val requests = mutableListOf<String>()

        /** 依頼を受け取るたびに呼ぶ（訳している途中に命令を出す試験で使う）。 */
        var onRequest: (Int) -> Unit = {}

        override suspend fun run(slots: Int, source: JobSource, maxTokens: Int): Int {
            class Active(val id: Int, val output: String) {
                var pos = 0
            }
            val active = mutableListOf<Active>()
            var total = 0
            while (true) {
                while (active.size < slots) {
                    val (id, request) = source.next() ?: break
                    synchronized(requests) { requests += request.text }
                    onRequest(requests.size)
                    active += Active(id, outputFor(request))
                }
                if (active.isEmpty()) return total
                for (a in active.toList()) {
                    if (a.pos >= a.output.length) {
                        active.remove(a)
                        source.onFinished(a.id)
                        continue
                    }
                    total++
                    val stop = source.onText(a.id, a.output[a.pos++].toString())
                    if (stop) {
                        active.remove(a)
                        source.onFinished(a.id)
                    }
                }
            }
        }

        private fun outputFor(request: TranslationRequest) = request.text.split('\n').joinToString("\n") { translate(it) }
    }

    /**
     * 偽の永続キャッシュ。[saved] は「範囲の id|原文」→ 訳と品質。書いた呼び出しは [stores] に残す。
     * [io] なら本物と同じく IO のスレッドへ移って書く（取り消されていれば止まる）。
     */
    private class FakePersistent(val io: Boolean = false) : PersistentCache {
        class Store(val scope: CacheScope, val origin: ModelOrigin, val generation: Int, val translations: Map<String, String>)

        val saved = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Int>>()
        val stores = java.util.concurrent.CopyOnWriteArrayList<Store>()
        val lookups = java.util.concurrent.CopyOnWriteArrayList<Pair<CacheScope, Int>>()

        @Volatile
        override var generation = 0

        override suspend fun lookup(scope: CacheScope, minQuality: Int, texts: Collection<String>): Map<String, CachedTranslation> {
            lookups += scope to minQuality
            return texts.mapNotNull { t -> saved["${scope.id}|$t"]?.takeIf { it.second >= minQuality }?.let { t to CachedTranslation(it.first, it.second) } }.toMap()
        }

        override suspend fun store(scope: CacheScope, origin: ModelOrigin, generation: Int, translations: Map<String, String>) {
            if (io) withContext(Dispatchers.IO) { stores += Store(scope, origin, generation, translations) } else stores += Store(scope, origin, generation, translations)
        }

        fun awaitStores(n: Int) = runBlocking { withTimeout(2_000) { while (stores.size < n) kotlinx.coroutines.delay(10) } }
    }

    private fun stream(
        engine: JobEngine,
        cache: MemoryCache = MemoryCache(),
        persistent: PersistentCache? = null,
        options: TranslationStream.Options = TranslationStream.Options(Language.EN, Language.JA),
        origin: ModelOrigin = SMALL,
        scope: CoroutineScope = this.scope,
    ) = TranslationStream(scope, { TranslationStream.Backend(engine, origin, persistent) }, options, cache)

    /** [ids] の文が全部確定（または失敗）するまで結果を集める。 */
    private fun TranslationStream.collectUntilDone(ids: Set<Long>): List<SegmentUpdate> = runBlocking {
        val done = HashSet<Long>()
        withTimeout(5_000) {
            updates.transformWhile { u ->
                emit(u)
                if (u is SegmentUpdate.Final || u is SegmentUpdate.Failed) done += u.id
                !done.containsAll(ids)
            }.toList()
        }
    }

    private fun finals(updates: List<SegmentUpdate>) =
        updates.filterIsInstance<SegmentUpdate.Final>().associate { it.id to it.text }

    @Test
    fun 音声認識に残すCPU本数をエンジンに渡し既存の訳を再利用する() {
        val fake = FakeEngine(1)
        val reservations = mutableListOf<Int>()
        val engine = object : JobEngine by fake {
            override suspend fun run(slots: Int, source: JobSource, maxTokens: Int): Int {
                reservations += source.reservedCpu
                return fake.run(slots, source, maxTokens)
            }
        }
        val cache = MemoryCache()
        val options = TranslationStream.Options(Language.EN, Language.JA, reservedCpu = 4)
        for (n in listOf(4, 0)) {
            val stream = stream(engine, cache, options = options.copy(reservedCpu = n))
            stream.submit(listOf(Segment(1, "Hello")))
            assertEquals(1, finals(stream.collectUntilDone(setOf(1))).size)
            stream.close()
        }
        assertEquals(listOf(4), reservations)
    }

    @Test
    fun 並列の文は貸出待ちを共有しストリーム全体では一度だけ数える() {
        val fake = FakeEngine(4)
        val engine = object : JobEngine by fake {
            override suspend fun run(slots: Int, source: JobSource, maxTokens: Int): Int {
                val now = System.nanoTime()
                val observer = checkNotNull(currentCoroutineContext()[ComputeWaitObserver])
                observer.onGranted(now, now + 7_000_000)
                observer.onGranted(now + 10_000_000, now + 15_000_000)
                return fake.run(slots, source, maxTokens)
            }
        }
        val stream = stream(engine)
        stream.submit(listOf(Segment(1, "Input"), Segment(2, "Output")))
        val results = stream.collectUntilDone(setOf(1, 2)).filterIsInstance<SegmentUpdate.Final>()
        assertEquals(listOf(12L, 12L), results.map { it.computeWaitMillis })
        assertEquals(12L, stream.stats.computeWaitMillis)
    }

    @Test
    fun 計画済みのバッチは並列時にも一緒に訳し隣のバッチとは混ぜない() {
        for (parallel in listOf(1, 4)) {
            val engine = FakeEngine(parallel)
            val stream = stream(engine)
            stream.submitBatch(listOf(Segment(1, "Input"), Segment(2, "Output")))
            stream.submitBatch(listOf(Segment(3, "Voltage"), Segment(4, "Current")))
            val updates = stream.collectUntilDone(setOf(1, 2, 3, 4))
            assertEquals(listOf("Input\nOutput", "Voltage\nCurrent"), engine.requests)
            assertEquals(mapOf(1L to "訳「Input」", 2L to "訳「Output」", 3L to "訳「Voltage」", 4L to "訳「Current」"), finals(updates))
            assertTrue(updates.filterIsInstance<SegmentUpdate.Partial>().any { it.id == 1L && it.lineComplete })
        }
    }

    @Test
    fun 計画済みのバッチで行対応が崩れたら途中訳を取り消して単独でやり直す() {
        val requests = mutableListOf<String>()
        val engine = object : JobEngine {
            override val parallel = 4
            override suspend fun run(slots: Int, source: JobSource, maxTokens: Int): Int {
                while (true) {
                    val (id, request) = source.next() ?: return 0
                    requests += request.text
                    source.onText(id, if ('\n' in request.text) "ずれた行。" else "訳「${request.text}」")
                    source.onFinished(id)
                }
            }
        }
        val stream = stream(engine)
        stream.submitBatch(listOf(Segment(1, "Power Supply"), Segment(2, "Test Result")))
        val updates = stream.collectUntilDone(setOf(1, 2))
        assertEquals(listOf("Power Supply\nTest Result", "Power Supply", "Test Result"), requests)
        assertTrue(updates.filterIsInstance<SegmentUpdate.Partial>().any { it.id == 1L && it.text.isEmpty() })
        assertEquals(mapOf(1L to "訳「Power Supply」", 2L to "訳「Test Result」"), finals(updates))
    }

    @Test
    fun キャッシュのあるバッチを訳し直しても古い生成の行を別の段落へ表示しない() {
        val texts = listOf("Alpha paragraph.", "Beta has three sentences. One. Two.", "Gamma paragraph.", "Delta paragraph.")
        val want = listOf("アルファの段落。", "ベータは3文ある。\nその1。\nその2。", "ガンマの段落。", "デルタの段落。")
        val engine = object : JobEngine {
            override val parallel = 4
            override suspend fun run(slots: Int, source: JobSource, maxTokens: Int): Int {
                val (old, batch) = source.next() ?: return 0
                assertEquals(listOf(texts[0], texts[1], texts[3]), batch.text.lines())
                source.onText(old, "アルファの段落。\nずれた行。")
                source.onFinished(old)
                while (true) {
                    val (id, request) = source.next() ?: return 0
                    assertTrue(source.onText(old, "以前の生成。"))
                    source.onText(id, want[texts.indexOf(request.text)])
                    source.onFinished(id)
                }
            }
        }
        val cache = MemoryCache()
        cache.put(TranslationStream.Options(Language.EN, Language.JA).cacheScope, texts[2], want[2], SMALL.quality)
        val stream = stream(engine, cache)
        stream.submitBatch(texts.mapIndexed { index, text -> Segment(index.toLong(), text) })
        val updates = stream.collectUntilDone(setOf(0, 1, 2, 3))
        val partials = updates.filterIsInstance<SegmentUpdate.Partial>()
        assertTrue(partials.none { it.id == 2L || "以前の生成。" in it.text })
        assertEquals(setOf(0L, 1L, 3L), partials.filter { it.text.isEmpty() }.map { it.id }.toSet())
        assertEquals(want, (0L..3L).map { finals(updates)[it] })
    }

    @Test
    fun 長い段落の先頭のチャンクが終わっても段落の残りの原文を消さない() {
        val first = "A".repeat(900) + ". "
        val second = "B".repeat(600) + "."
        val engine = FakeEngine(2) { if (it.startsWith("A")) "先頭。" else "最後まで続く長い訳文。" }
        val stream = stream(engine)
        stream.submitBatch(listOf(Segment(1, first + second)))
        val updates = stream.collectUntilDone(setOf(1))
        val partials = updates.filterIsInstance<SegmentUpdate.Partial>()
        assertTrue(partials.any { it.text == "先頭。" })
        assertTrue(partials.all { !it.lineComplete && "先頭。".startsWith(it.text) })
        assertEquals("先頭。 最後まで続く長い訳文。", finals(updates)[1L])
    }

    @Test
    fun 複数行の文は全部の行を訳し改行を残す() {
        // テキスト翻訳は入力の全体を1つの文として頼む。チャンクは1行に限るので、行ごとに分けてから訳し、元の改行へ戻す
        for (parallel in listOf(1, 4)) {
            val engine = FakeEngine(parallel = parallel)
            val s = stream(engine)
            s.submit(listOf(Segment(1, "one\ntwo\n\nfour\r\nfive")))
            assertEquals("parallel=$parallel", "訳「one」\n訳「two」\n\n訳「four」\n訳「five」", finals(s.collectUntilDone(setOf(1)))[1])
            assertTrue("parallel=$parallel：チャンクに改行を入れない", engine.requests.all { r -> r.split('\n').none { it.isBlank() } })
        }
    }

    @Test
    fun 長い行を分けて訳しても行の区切りは残る() {
        val engine = FakeEngine(parallel = 4)
        val s = stream(engine)
        val long = (1..20).joinToString(" ") { "Sentence number $it is here." }
        s.submit(listOf(Segment(1, "$long\nlast")))
        val text = finals(s.collectUntilDone(setOf(1)))[1].orEmpty()
        assertEquals(2, text.split('\n').size)
        assertTrue(text.endsWith("\n訳「last」"))
    }

    @Test
    fun 同時に訳すときは文ごとに1回ずつ訳す() {
        val engine = FakeEngine(parallel = 4)
        val s = stream(engine)
        s.submit(listOf(Segment(1, "Hello"), Segment(2, "Good night"), Segment(3, "See you")))
        val updates = s.collectUntilDone(setOf(1, 2, 3))
        assertEquals(mapOf(1L to "訳「Hello」", 2L to "訳「Good night」", 3L to "訳「See you」"), finals(updates))
        assertEquals(3, engine.requests.size)
        // 確定の前に途中の訳が流れる
        assertTrue(updates.any { it is SegmentUpdate.Partial && it.id == 1L })
    }

    @Test
    fun 一件ずつ訳すときは行をつないで1回で訳す() {
        val engine = FakeEngine(parallel = 1)
        val s = stream(engine)
        s.submit(listOf(Segment(1, "Hello"), Segment(2, "Good night"), Segment(3, "See you")))
        val updates = s.collectUntilDone(setOf(1, 2, 3))
        assertEquals(mapOf(1L to "訳「Hello」", 2L to "訳「Good night」", 3L to "訳「See you」"), finals(updates))
        assertEquals(listOf("Hello\nGood night\nSee you"), engine.requests)
    }

    @Test
    fun 行がずれたら一件ずつ訳し直す() {
        // つないだ依頼では2行を1行にまとめて返し、1行だけの依頼は正しく訳す
        var first = true
        val fake = FakeEngine(parallel = 1) { line -> "訳「$line」" }
        val merging = object : JobEngine {
            override val parallel = 1
            override suspend fun run(slots: Int, source: JobSource, maxTokens: Int): Int {
                val wrapped = object : JobSource by source {
                    override fun next(): Pair<Int, TranslationRequest>? = source.next()?.let { (id, r) ->
                        if (first && r.text.contains('\n')) {
                            first = false
                            id to r.copy(text = r.text.replace('\n', ' '))
                        } else id to r
                    }
                }
                return fake.run(slots, wrapped, maxTokens)
            }
        }
        val s = stream(merging)
        s.submit(listOf(Segment(1, "Hello"), Segment(2, "Bye")))
        val updates = s.collectUntilDone(setOf(1, 2))
        assertEquals(mapOf(1L to "訳「Hello」", 2L to "訳「Bye」"), finals(updates))
        // つないだ2チャンクとも、1チャンクずつ訳し直した
        assertEquals(2, s.stats.retried)
        assertEquals(listOf("Hello Bye", "Hello", "Bye"), fake.requests)
    }

    @Test
    fun 同じチャンクは一回だけ訳す() {
        val engine = FakeEngine(parallel = 4)
        val s = stream(engine)
        s.submit(listOf(Segment(1, "OK"), Segment(2, "OK"), Segment(3, "Cancel")))
        val updates = s.collectUntilDone(setOf(1, 2, 3))
        assertEquals("訳「OK」", finals(updates)[2])
        assertEquals(2, engine.requests.size)
    }

    @Test
    fun 長い文は同時に訳すときだけ文で分けてつなぐ() {
        val long = "This is the first sentence of a long message. ".repeat(4) + "And this is the end of it."
        val parallel = FakeEngine(parallel = 4)
        val updates = stream(parallel).also { it.submit(listOf(Segment(1, long))) }.collectUntilDone(setOf(1))
        // 文の切れ目で分けたチャンクごとに依頼し、訳をつないで1つの文の訳にする
        val pieces = TranslationChecks.splitLong(long, TranslationChecks.PARALLEL_SPLIT)
        assertTrue(pieces.size > 1)
        assertEquals(pieces.size, parallel.requests.size)
        assertEquals(TranslationChecks.joinPieces(pieces.map { "訳「$it」" }), finals(updates).getValue(1))
        val sequential = FakeEngine(parallel = 1)
        stream(sequential).also { it.submit(listOf(Segment(1, long))) }.collectUntilDone(setOf(1))
        assertEquals(1, sequential.requests.size)
    }

    @Test
    fun 生成上限で切れた途中訳を同じ原文の確定訳に使わない() {
        val cache = MemoryCache()
        val limited = object : JobEngine {
            override val parallel = 1
            override suspend fun run(slots: Int, source: JobSource, maxTokens: Int): Int {
                val (id, _) = checkNotNull(source.next())
                source.onText(id, "途中")
                source.onTruncated(id)
                return maxTokens
            }
        }
        val first = stream(limited, cache, options = TranslationStream.Options(Language.EN, Language.JA, maxTokens = 1))
        first.submit(listOf(Segment(1, "Hello")))
        first.collectUntilDone(setOf(1))
        first.submit(listOf(Segment(3, "Hello")))
        assertFalse(first.collectUntilDone(setOf(3)).filterIsInstance<SegmentUpdate.Final>().single().cached)
        val next = stream(FakeEngine(parallel = 1), cache)
        next.submit(listOf(Segment(2, "Hello")))
        val final = next.collectUntilDone(setOf(2)).filterIsInstance<SegmentUpdate.Final>().single()
        assertEquals("訳「Hello」", final.text)
        assertFalse(final.cached)
    }

    @Test
    fun メモリのキャッシュはストリームどうしで共有する() {
        val engine = FakeEngine(parallel = 4)
        val cache = MemoryCache()
        stream(engine, cache).also { it.submit(listOf(Segment(1, "Hello"))) }.collectUntilDone(setOf(1))
        val second = stream(engine, cache)
        second.submit(listOf(Segment(7, "Hello")))
        val updates = second.collectUntilDone(setOf(7))
        val final = updates.filterIsInstance<SegmentUpdate.Final>().single()
        assertEquals("訳「Hello」", final.text)
        assertTrue(final.cached)
        assertEquals(1, engine.requests.size)
    }

    @Test
    fun 永続キャッシュを引き_写しは残さない() {
        val persistent = FakePersistent()
        val scope = TranslationStream.Options(Language.EN, Language.JA).cacheScope
        persistent.saved["${scope.id}|Saved"] = "保存済み" to SMALL.quality
        // 「Sounds good」は原文のまま返す（写し）
        val engine = FakeEngine(parallel = 4) { if (it == "Sounds good") it else "訳「$it」" }
        val s = stream(engine, persistent = persistent)
        s.submit(listOf(Segment(1, "Saved"), Segment(2, "Hello"), Segment(3, "Sounds good")))
        val updates = s.collectUntilDone(setOf(1, 2, 3))
        assertEquals("保存済み", finals(updates)[1])
        assertEquals(listOf("Hello", "Sounds good"), engine.requests.sorted())
        persistent.awaitStores(1)
        assertEquals(mapOf("Hello" to "訳「Hello」"), persistent.stores.single().translations)
    }

    @Test
    fun 永続キャッシュで当たったチャンクはメモリのキャッシュにも入れる() {
        val persistent = FakePersistent()
        persistent.saved["${TranslationStream.Options(Language.EN, Language.JA).cacheScope.id}|Saved"] = "保存済み" to SMALL.quality
        val cache = MemoryCache()
        val engine = FakeEngine(parallel = 1)
        stream(engine, cache, persistent).also { it.submit(listOf(Segment(1, "Saved"))) }.collectUntilDone(setOf(1))
        val second = stream(engine, cache, persistent)
        second.submit(listOf(Segment(2, "Saved")))
        assertEquals("保存済み", finals(second.collectUntilDone(setOf(2)))[2])
        assertEquals(1, second.stats.memoryHits)
        assertEquals(1, persistent.lookups.size)
        assertTrue(engine.requests.isEmpty())
    }

    @Test
    fun 永続キャッシュの訳は品質を保ってメモリのキャッシュに入れる() {
        // 小さいモデルのストリームが大きいモデルの訳を永続キャッシュから引いたら、大きいモデルに替えた後もメモリのキャッシュで当たる
        val persistent = FakePersistent()
        persistent.saved["${TranslationStream.Options(Language.EN, Language.JA).cacheScope.id}|Hello"] = "大「Hello」" to LARGE.quality
        val cache = MemoryCache()
        val engine = FakeEngine(parallel = 1)
        stream(engine, cache, persistent, origin = SMALL).also { it.submit(listOf(Segment(1, "Hello"))) }.collectUntilDone(setOf(1))
        val up = stream(engine, cache, persistent, origin = LARGE)
        up.submit(listOf(Segment(2, "Hello")))
        assertEquals("大「Hello」", finals(up.collectUntilDone(setOf(2)))[2])
        assertEquals(1, up.stats.memoryHits)
        assertTrue(engine.requests.isEmpty())
    }

    @Test
    fun 永続キャッシュを持つストリームと持たないストリームでメモリのキャッシュを共有しても捨て合わない() {
        val persistent = FakePersistent()
        persistent.generation = 3
        val cache = MemoryCache()
        val engine = FakeEngine(parallel = 1)
        stream(engine, cache, persistent).also { it.submit(listOf(Segment(1, "Hello"))) }.collectUntilDone(setOf(1))
        val plain = stream(engine, cache)
        plain.submit(listOf(Segment(2, "Hello")))
        plain.collectUntilDone(setOf(2))
        val again = stream(engine, cache, persistent)
        again.submit(listOf(Segment(3, "Hello")))
        again.collectUntilDone(setOf(3))
        assertEquals(1, plain.stats.memoryHits)
        assertEquals(1, again.stats.memoryHits)
        assertEquals(1, engine.requests.size)
    }

    @Test
    fun キャッシュの範囲は契約が依頼の条件から作る() {
        // 機能も層の実装も範囲を組まない。訳を変える条件（言語・訳す先・言い方・背景）が全部入る
        val persistent = FakePersistent()
        val options = TranslationStream.Options(null, Language.JA, JapaneseForm.PLAIN, context = "ボタン")
        val s = stream(FakeEngine(parallel = 1), persistent = persistent, options = options, origin = LARGE)
        s.submit(listOf(Segment(1, "Stop")))
        s.collectUntilDone(setOf(1))
        persistent.awaitStores(1)
        val expected = CacheScope(null, Language.JA, JapaneseForm.PLAIN, "ボタン")
        assertEquals(listOf(expected to LARGE.quality), persistent.lookups.toList())
        assertEquals(expected, persistent.stores.single().scope)
        assertEquals(LARGE, persistent.stores.single().origin)
        // 原文の言語の自動と明示、言い方の違いは別の範囲
        assertTrue(expected.id != CacheScope(Language.EN, Language.JA, JapaneseForm.PLAIN, "ボタン").id)
        assertTrue(expected.id != CacheScope(null, Language.JA, JapaneseForm.POLITE, "ボタン").id)
    }

    @Test
    fun 範囲の違うストリームどうしでメモリのキャッシュを共有しても混ざらない() {
        val engine = FakeEngine(parallel = 1)
        val cache = MemoryCache()
        stream(engine, cache).also { it.submit(listOf(Segment(1, "Hello"))) }.collectUntilDone(setOf(1))
        val table = stream(engine, cache, options = TranslationStream.Options(Language.EN, Language.JA, context = "表"))
        table.submit(listOf(Segment(2, "Hello")))
        table.collectUntilDone(setOf(2))
        assertEquals(0, table.stats.memoryHits)
        assertEquals(listOf("Hello", "Hello"), engine.requests)
    }

    @Test
    fun メモリのキャッシュは今のモデル以上の品質の訳だけを使う() {
        // モデルを切り替えてもキャッシュは捨てない。小さいモデルの訳は大きいモデルでは使わず、大きいモデルの訳は小さいモデルでも使う
        val small = FakeEngine(parallel = 1) { "小「$it」" }
        val large = FakeEngine(parallel = 1) { "大「$it」" }
        val cache = MemoryCache()
        stream(small, cache, origin = SMALL).also { it.submit(listOf(Segment(1, "Hello"))) }.collectUntilDone(setOf(1))
        val up = stream(large, cache, origin = LARGE)
        up.submit(listOf(Segment(2, "Hello")))
        assertEquals("大「Hello」", finals(up.collectUntilDone(setOf(2)))[2])
        val down = stream(small, cache, origin = SMALL)
        down.submit(listOf(Segment(3, "Hello")))
        assertEquals("大「Hello」", finals(down.collectUntilDone(setOf(3)))[3])
        assertEquals(1, small.requests.size)
        assertEquals(1, large.requests.size)
    }

    @Test
    fun 永続キャッシュを消したらメモリのキャッシュも捨て_消す前の世代で書く() {
        val persistent = FakePersistent()
        val cache = MemoryCache()
        val engine = FakeEngine(parallel = 1)
        stream(engine, cache, persistent).also { it.submit(listOf(Segment(1, "Hello"))) }.collectUntilDone(setOf(1))
        // 設定の画面で消した。消す前に訳したメモリのキャッシュは使わない
        persistent.generation = 1
        // 訳している途中にもう一度消す。この実行の訳は、訳し始める前の世代（1）で書く（実装はそれが今と違えば書かない）
        engine.onRequest = { persistent.generation = 2 }
        val second = stream(engine, cache, persistent)
        second.submit(listOf(Segment(2, "Hello")))
        second.collectUntilDone(setOf(2))
        assertEquals(0, second.stats.memoryHits)
        assertEquals(2, engine.requests.size)
        persistent.awaitStores(2)
        assertEquals(listOf(0, 1), persistent.stores.map { it.generation }.sorted())
    }

    @Test
    fun 最後の確定の直後に閉じても訳をキャッシュに残す() {
        // 確定はエンジンが戻る前に流れるので、購読する側が最後の確定を受け取ってすぐ閉じると、閉じたあとにキャッシュへ書く段が来る（画面翻訳）。
        // 本物のエンジンは戻るときに取り消しを確かめ（ensureActive）、本物のキャッシュは IO のスレッドへ移る（withContext）ので、どちらも取り消しで止まる
        val persistent = FakePersistent(io = true)
        val s = stream(UntilCancelled(), persistent = persistent)
        s.submit(listOf(Segment(1, "Hello")))
        assertEquals("訳「Hello」", finals(s.collectUntilDone(setOf(1)))[1])
        s.close()
        persistent.awaitStores(1)
        assertEquals(mapOf("Hello" to "訳「Hello」"), persistent.stores.single().translations)
    }

    @Test
    fun ストリームを開いたスコープを取り消しても訳をキャッシュに残す() {
        val persistent = FakePersistent(io = true)
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val s = stream(UntilCancelled(), persistent = persistent, scope = owner)
        s.submit(listOf(Segment(1, "Hello")))
        assertEquals("訳「Hello」", finals(s.collectUntilDone(setOf(1)))[1])
        owner.cancel()
        persistent.awaitStores(1)
        assertEquals(mapOf("Hello" to "訳「Hello」"), persistent.stores.single().translations)
    }

    /** 訳し終えても、取り消されるまで戻らないエンジン（本物は戻るときに取り消しを確かめる）。 */
    private class UntilCancelled : JobEngine {
        private val fake = FakeEngine(parallel = 1)
        override val parallel = 1
        override suspend fun run(slots: Int, source: JobSource, maxTokens: Int): Int {
            fake.run(slots, source, maxTokens)
            awaitCancellation()
        }
    }

    @Test
    fun 全部やめたら確定を流さない() = runBlocking {
        val engine = FakeEngine(parallel = 1)
        val s = stream(engine)
        engine.onRequest = { s.clear() }
        s.submit(listOf(Segment(1, "Hello")))
        // やめた後に頼んだ文だけが確定する
        kotlinx.coroutines.delay(200)
        engine.onRequest = {}
        s.submit(listOf(Segment(2, "Again")))
        val first = withTimeout(5_000) { s.updates.first { it is SegmentUpdate.Final } }
        assertEquals(2L, first.id)
    }

    @Test
    fun 一部をやめた文は訳さない() {
        // 1チャンクずつ訳すコア（同時に2本）で、1件目を訳し始めたところで、まだ並んでいる2件目をやめる
        val engine = FakeEngine(parallel = 2)
        val s = stream(engine)
        engine.onRequest = { n -> if (n == 1) s.cancel(listOf(2L)) }
        // 1回で頼む（2回に分けると、2回目が1件目を訳し始めた後に届いたときに、やめる命令が空振りする）
        s.submit(listOf(Segment(1, "One"), Segment(2, "Two"), Segment(3, "Three")))
        val updates = s.collectUntilDone(setOf(1, 3))
        assertEquals(setOf(1L, 3L), finals(updates).keys)
        assertTrue(engine.requests.none { it.contains("Two") })
    }

    @Test
    fun 訳している間に頼んだ文も続けて訳す() {
        val engine = FakeEngine(parallel = 2)
        val s = stream(engine)
        engine.onRequest = { n -> if (n == 1) s.submit(listOf(Segment(9, "Late"))) }
        s.submit(listOf(Segment(1, "Early")))
        val updates = s.collectUntilDone(setOf(1, 9))
        assertEquals(mapOf(1L to "訳「Early」", 9L to "訳「Late」"), finals(updates))
    }

    @Test
    fun 翻訳モデルが無ければ失敗を流す() {
        val s = TranslationStream(scope, { null }, TranslationStream.Options(Language.EN, Language.JA))
        s.submit(listOf(Segment(1, "Hello")))
        val updates = s.collectUntilDone(setOf(1))
        assertTrue(updates.single() is SegmentUpdate.Failed)
    }

    private companion object {
        val SMALL = ModelOrigin("small", 0)
        val LARGE = ModelOrigin("large", 1)
    }
}
