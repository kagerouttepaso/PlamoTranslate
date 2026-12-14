package app.plamotranslate.pipeline.translation

import app.plamotranslate.llm.JapaneseForm
import app.plamotranslate.llm.Language
import app.plamotranslate.llm.TranslationRequest
import app.plamotranslate.pipeline.compute.ComputeWaitObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 翻訳の契約（docs/設計/翻訳コア.md「翻訳の契約」）。テキスト・会話・画面・カメラの翻訳は、
 * すべてこのストリームを通る。
 *
 * - 命令：[submit]（文を頼む）・[cancel]（一部の文をやめる）・[clear]（全部やめる）・[close]（ストリームを閉じる）。どれも返り値を持たず、すぐ戻る。
 * - 購読：[updates] で文ごとの途中の訳・確定の訳・失敗を受け取る（購読するのは1か所だけ）。
 *
 * 文は、エンジンの「同時に訳す数」に合うコア（[coreFor]）でチャンクに分けて訳し、チャンクの訳をつないで文の訳に戻す。同じチャンクは1回だけ訳す。
 * キャッシュは2層で、キーはどちらも「範囲（[Options.cacheScope]）＋チャンクの原文」（docs/設計/翻訳コア.md「キャッシュ」）。
 * メモリのキャッシュ（[cache]。ストリームどうしで共有できる）を引き、外れたチャンクは渡されていれば永続キャッシュ（[Backend.persistent]）を引く。
 * 訳している間に頼まれた文も、空いたシーケンスですぐ訳す（永続キャッシュを引くのは、訳し始める前に頼まれた文だけ）。
 *
 * 状態は [lock] で守る。命令はどのスレッドから呼んでもよい。エンジンからの呼び出し（[source]）は推論のスレッドで来る。
 */
class TranslationStream(
    scope: CoroutineScope,
    private val backend: suspend () -> Backend?,
    val options: Options,
    private val cache: MemoryCache = MemoryCache(),
) {
    data class Options(
        val source: Language?,
        val target: Language,
        val form: JapaneseForm = JapaneseForm.POLITE,
        /** 原文の背景（PFML3の context）。カメラの表・メニューのモードで、短い語の意味を決める手がかりに渡す。 */
        val context: String? = null,
        /** 1回の依頼で生成するトークンの上限。 */
        val maxTokens: Int = DEFAULT_MAX_TOKENS,
        /** 翻訳と並行して動く処理のために残す CPU の本数。訳のキャッシュには影響しない。 */
        val reservedCpu: Int = 0,
    ) {
        /** 翻訳のキャッシュの範囲。訳を変える条件だけを入れる（[maxTokens] は入れない）。 */
        val cacheScope: CacheScope get() = CacheScope(source, target, form, context)
    }

    /** 訳すのに使う部品。[origin] は訳すモデルで、キャッシュはその品質以上の訳だけを使う。[persistent] は永続キャッシュ（無ければ使わない）。 */
    class Backend(val engine: JobEngine, val origin: ModelOrigin, val persistent: PersistentCache? = null)

    /** 訳した結果の数（ログ用）。[model] は訳し始めたときのモデル（まだ訳し始めていなければ null）。 */
    data class Stats(val pieces: Int, val memoryHits: Int, val storedHits: Int, val retried: Int, val stopped: Int, val model: ModelOrigin?,
        val computeWaitMillis: Long)

    private val out = Channel<SegmentUpdate>(Channel.UNLIMITED)

    /** 文ごとの結果。購読するのは1か所だけにする。 */
    val updates: Flow<SegmentUpdate> = out.receiveAsFlow()

    private val lock = Any()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** [clear] のたびに増やす。古い番号の依頼の結果は捨てる。 */
    private var generation = 0

    private class Pending(val segment: Segment, val at: Long, val batch: Long? = null, var computeWaitNanos: Long = 0)

    /**
     * 頼まれた文。[lines] は元の行ごとのチャンク（空の行はチャンクが0個）。チャンクは改行を含まない。
     * 依頼の行と訳の行を対応させる（逐次のコアのつなぎ方、打ち切りの行数、途中の訳の行送り）ので、改行はチャンクの中に入れず、ここで行に分けて持つ。
     */
    private class Seg(val lines: List<List<String>>, val at: Long, val batched: Boolean, var computeWaitNanos: Long) {
        val pieces = lines.flatten()
        var fromEngine = false
    }

    private class Job(val pieces: List<Piece>, val generation: Int) {
        val output = StringBuilder()
        var line = 0
        var cut = 0
        var tokens = 0
    }

    private val inbox = ArrayDeque<Pending>()
    private val segments = LinkedHashMap<Long, Seg>()

    /** チャンクの原文 → それを待っている文。 */
    private val waiting = HashMap<String, MutableSet<Long>>()

    /** チャンクの原文 → 訳している途中の訳。 */
    private val current = HashMap<String, StringBuilder>()

    /** チャンクの原文 → 文の組み立てに使う訳。最後の文が確定するか取り消されたら外す。 */
    private val finals = HashMap<String, String>()
    private val pieceTokens = HashMap<String, Int>()
    private val queue = ArrayDeque<Piece>()

    /** 並べたチャンク（訳し終えるまで）。同じチャンクを2回並べないため。 */
    private val queued = HashSet<String>()
    private val jobs = HashMap<Int, Job>()
    private var nextJobId = 0
    private val tooLong = ArrayList<Piece>()
    private var nextBatch = 0L
    private val toStore = LinkedHashMap<String, String>()
    private var core: TranslationCore = SequentialCore()
    private val cacheScope = options.cacheScope

    /** 今の実行の部品（[work] が実行のたびに入れ替える）。 */
    private var origin = ModelOrigin("", 0)

    /** 訳し始めたときのモデル（[Stats.model]）。まだ訳し始めていなければ null。 */
    private var translatedWith: ModelOrigin? = null
    private var persistent: PersistentCache? = null

    private var piecesTranslated = 0
    private var memoryHits = 0
    private var storedHits = 0
    private var retried = 0
    private var stopped = 0
    private var computeWaitNanos = 0L
    private val computeWait = ComputeWaitObserver { queuedAt, grantedAt ->
        synchronized(lock) {
            computeWaitNanos += grantedAt - queuedAt
            // 並列の文で共有する貸出の待ちは、文ごとに、その文を頼んだ後の分だけ含める。
            fun since(at: Long) = (grantedAt - maxOf(at, queuedAt)).coerceAtLeast(0L)
            inbox.forEach { it.computeWaitNanos += since(it.at) }
            segments.values.forEach { it.computeWaitNanos += since(it.at) }
        }
    }

    private val worker = scope.launch { work() }

    /** 文を頼む。結果は [updates] で届く。 */
    fun submit(segments: List<Segment>) = submit(segments, batched = false)

    /**
     * 計画済みのバッチを1件頼む。各文は空白だけでない1行。同じバッチのキャッシュにない行を1回の依頼で訳す。
     * 1200字を超える単独行は文の切れ目で分ける。結果は [updates] で文ごとに届く。
     */
    fun submitBatch(segments: List<Segment>) = submit(segments, batched = true)

    private fun submit(segments: List<Segment>, batched: Boolean) {
        if (segments.isEmpty()) return
        if (batched) PlannedBatch.validate(segments)
        val now = System.nanoTime()
        synchronized(lock) {
            val batch = if (batched) ++nextBatch else null
            segments.forEach { inbox.addLast(Pending(it, now, batch)) }
        }
        wake.trySend(Unit)
    }

    /** [ids] の文をやめる。ほかの文が待っていないチャンクは、まだ訳していなければ並びから外す。 */
    fun cancel(ids: Collection<Long>) = synchronized(lock) {
        val set = ids.toHashSet()
        inbox.removeAll { it.segment.id in set }
        for (id in set) removeSegment(id)
    }

    /** 組み立て用の訳は参照中の文だけに持つ。後から来る依頼には、完訳を収めたキャッシュを使う。 */
    private fun removeSegment(id: Long) {
        val seg = segments.remove(id) ?: return
        for (p in seg.pieces.distinct()) {
            val w = waiting[p] ?: continue
            w.remove(id)
            if (w.isEmpty()) {
                waiting.remove(p)
                current.remove(p)
                pieceTokens.remove(p)
                if (finals.remove(p) == null) {
                    queue.removeAll { it.text == p }
                    queued.remove(p)
                }
            }
        }
    }

    /** 頼んだ文を全部やめる。訳している途中の依頼は次のトークンで止まり、その結果は捨てる。 */
    fun clear() = synchronized(lock) {
        generation++
        inbox.clear()
        segments.clear()
        waiting.clear()
        current.clear()
        finals.clear()
        pieceTokens.clear()
        queue.clear()
        queued.clear()
        tooLong.clear()
    }

    /** ストリームを閉じる。訳している途中の依頼も止める。訳し終えたチャンクは、永続キャッシュに書いてから止まる。 */
    fun close() {
        clear()
        worker.cancel()
        out.close()
    }

    val stats: Stats get() = synchronized(lock) {
        Stats(piecesTranslated, memoryHits, storedHits, retried, stopped, translatedWith, computeWaitNanos / 1_000_000)
    }

    private fun emit(update: SegmentUpdate) {
        out.trySend(update)
    }

    private suspend fun work() {
        for (signal in wake) {
            while (true) {
                if (synchronized(lock) { inbox.isEmpty() && queue.isEmpty() }) break
                val b = try {
                    backend()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (b == null) {
                    fail("翻訳モデルを読めません")
                    break
                }
                // 永続キャッシュを消していたら（設定の画面）、メモリのキャッシュも捨てる。書くときは、訳し始める前のこの世代を渡す。
                // 永続キャッシュを持たないストリームは世代に触れない（持つストリームとメモリのキャッシュを共有しても、捨て合わない）
                val stored = b.persistent?.let { it to it.generation }
                stored?.let { cache.sync(it.second) }
                val gen: Int
                val lookup = synchronized(lock) {
                    core = coreFor(b.engine.parallel)
                    origin = b.origin
                    translatedWith = b.origin
                    persistent = b.persistent
                    gen = generation
                    drainInbox()
                }
                val hits = if (lookup.isNotEmpty() && b.persistent != null) {
                    try {
                        b.persistent.lookup(cacheScope, b.origin.quality, lookup.map { it.text })
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        emptyMap()
                    }
                } else emptyMap()
                synchronized(lock) { if (gen == generation) enqueue(lookup, hits) }
                val c = synchronized(lock) { core.takeIf { queue.isNotEmpty() } }
                if (c != null) {
                    try {
                        withContext(computeWait) { b.engine.run(c.slots, source, options.maxTokens) }
                        // 同時に訳すとシーケンス1本分のコンテキストに入らなかったチャンクは、1本でコンテキストを全部使って訳す
                        if (c.slots > 1 && synchronized(lock) { requeueTooLong() }) {
                            withContext(computeWait) { b.engine.run(1, source, options.maxTokens) }
                        }
                        synchronized(lock) { giveUpTooLong() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        fail(e.message ?: e.toString())
                    } finally {
                        // 確定はエンジンが戻る前に流れるので、購読する側は最後の確定を受け取ってすぐ閉じてよい。
                        // 閉じられても（取り消されても）、訳し終えたチャンクは永続キャッシュに書き終える
                        withContext(NonCancellable) { flushStore(stored, b.origin) }
                    }
                }
            }
        }
    }

    /** 頼まれた文をチャンクに分け、キャッシュ（メモリ）で決まるチャンクを確定し、永続キャッシュを引くチャンクを返す。[lock] の中で呼ぶ。 */
    private fun drainInbox(): List<Piece> {
        val lookup = mutableListOf<Piece>()
        while (inbox.isNotEmpty()) {
            val pending = inbox.removeFirst()
            val id = pending.segment.id
            if (pending.segment.text.isBlank()) {
                emit(SegmentUpdate.Final(id, "", cached = true, computeWaitMillis = pending.computeWaitNanos / 1_000_000))
                continue
            }
            // 行に分けてからチャンクにする（チャンクは改行を含まない。テキスト翻訳は複数行の入力を1つの文として頼む）
            val batched = pending.batch != null
            val splitAt = if (batched) TranslationChecks.LONG_TEXT else core.splitAt
            val lines = pending.segment.text.lines().map { if (it.isBlank()) emptyList() else TranslationChecks.splitLong(it, splitAt) }
            val seg = Seg(lines, pending.at, batched, pending.computeWaitNanos)
            segments[id] = seg
            for (p in seg.pieces.distinct()) {
                waiting.getOrPut(p) { LinkedHashSet() }.add(id)
                when {
                    p in finals || p in queued -> Unit
                    else -> {
                        val hit = cache.get(cacheScope, p, origin.quality)
                        if (hit != null) {
                            memoryHits++
                            finals[p] = hit
                        } else {
                            queued += p
                            lookup += Piece(p, single = batched && seg.pieces.size > 1, batch = pending.batch)
                        }
                    }
                }
            }
            completeIfDone(id)
        }
        return lookup
    }

    /** 永続キャッシュを引いた結果で、チャンクを確定するか並べる。[lock] の中で呼ぶ。 */
    private fun enqueue(pieces: List<Piece>, hits: Map<String, CachedTranslation>) {
        for (piece in pieces) {
            val p = piece.text
            if (waiting[p] == null) {
                // 引いている間にやめた
                queued.remove(p)
                continue
            }
            val hit = hits[p]
            if (hit != null) {
                storedHits++
                // 永続キャッシュの品質のまま入れる（低く入れると、モデルを上げたときに途中で頼まれたチャンクが1次で外れる）
                cache.put(cacheScope, p, hit.translation, hit.quality)
                pieceFinal(p, hit.translation, fromEngine = false)
            } else {
                queue.addLast(piece)
            }
        }
    }

    /** チャンク [p] の訳が確定した。待っている文へ知らせる。[lock] の中で呼ぶ。 */
    private fun pieceFinal(p: String, text: String, fromEngine: Boolean) {
        queued.remove(p)
        current.remove(p)
        val ids = waiting[p]?.toList() ?: run {
            pieceTokens.remove(p)
            return
        }
        finals[p] = text
        for (id in ids) {
            val seg = segments[id] ?: continue
            if (fromEngine) seg.fromEngine = true
            if (!completeIfDone(id) && (!seg.batched || p == seg.pieces.first())) {
                // 長い段落の先頭のチャンクが確定しても、段落の残りは生成中。
                emit(SegmentUpdate.Partial(id, joined(seg)))
            }
        }
    }

    /** 文 [id] のチャンクが全部確定していれば、確定の訳を流して片付ける。[lock] の中で呼ぶ。 */
    private fun completeIfDone(id: Long): Boolean {
        val seg = segments[id] ?: return false
        if (!seg.pieces.all { it in finals }) return false
        emit(
            SegmentUpdate.Final(
                id,
                assemble(seg) { finals.getValue(it) },
                cached = !seg.fromEngine,
                millis = (System.nanoTime() - seg.at) / 1_000_000,
                tokens = seg.pieces.distinct().sumOf { pieceTokens[it] ?: 0 },
                computeWaitMillis = seg.computeWaitNanos / 1_000_000,
            ),
        )
        removeSegment(id)
        return true
    }

    private fun joined(seg: Seg): String {
        if (!seg.batched) return assemble(seg) { finals[it] ?: current[it]?.toString().orEmpty() }
        val first = seg.pieces.first()
        return finals[first] ?: current[first]?.toString().orEmpty()
    }

    /** チャンクの訳を、行の中では [TranslationChecks.joinPieces] でつなぎ、行どうしは元の改行でつなぐ。 */
    private fun assemble(seg: Seg, textOf: (String) -> String): String =
        seg.lines.joinToString("\n") { line ->
            val texts = line.map(textOf)
            if (seg.batched) texts.joinToString(" ") else TranslationChecks.joinPieces(texts)
        }

    private fun partialFor(p: String, lineComplete: Boolean = false) {
        for (id in waiting[p].orEmpty()) {
            val seg = segments[id] ?: continue
            if ((!seg.batched && !lineComplete) || (seg.batched && p == seg.pieces.first())) {
                emit(SegmentUpdate.Partial(id, joined(seg), lineComplete))
            }
        }
    }

    /** シーケンス1本分に入らなかったチャンクを並べ直す。並べたものがあれば true。[lock] の中で呼ぶ。 */
    private fun requeueTooLong(): Boolean {
        if (tooLong.isEmpty()) return false
        tooLong.filter { waiting[it.text] != null }.forEach { queue.addLast(it.copy(single = true)) }
        tooLong.clear()
        return queue.isNotEmpty()
    }

    /** コンテキストを全部使っても入らなかったチャンクは、空の訳にする。[lock] の中で呼ぶ。 */
    private fun giveUpTooLong() {
        val rest = tooLong.toList()
        tooLong.clear()
        rest.forEach { pieceFinal(it.text, "", fromEngine = true) }
    }

    /** 頼まれていた文を全部失敗にする。 */
    private fun fail(message: String) = synchronized(lock) {
        (segments.keys + inbox.map { it.segment.id }).distinct().forEach { emit(SegmentUpdate.Failed(it, message)) }
        clear()
    }

    /** 実行で訳し終えたチャンクを、永続キャッシュ [stored]（キャッシュと、訳し始める前の世代）へまとめて書く。 */
    private suspend fun flushStore(stored: Pair<PersistentCache, Int>?, origin: ModelOrigin) {
        val batch = synchronized(lock) {
            if (toStore.isEmpty()) return
            LinkedHashMap(toStore).also { toStore.clear() }
        }
        val (persistent, generation) = stored ?: return
        try {
            persistent.store(cacheScope, origin, generation, batch)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // キャッシュに残せなくても訳は出ている
        }
    }

    /** エンジンへ依頼を出す口。推論のスレッドから呼ばれる。 */
    private val source = object : JobSource {
        override val reservedCpu get() = options.reservedCpu
        override fun hasPending() = synchronized(lock) { inbox.isNotEmpty() || queue.isNotEmpty() }

        override fun next(): Pair<Int, TranslationRequest>? = synchronized(lock) {
            // 訳している間に頼まれた文：メモリのキャッシュだけ見て並べる
            if (inbox.isNotEmpty()) enqueue(drainInbox(), emptyMap())
            if (queue.isEmpty()) return null
            val pieces = if (queue.first().batch == null) core.plan(queue) else PlannedBatch.take(queue)
            val id = nextJobId++
            jobs[id] = Job(pieces, generation)
            pieces.forEach { current[it.text] = StringBuilder() }
            id to TranslationRequest(pieces.joinToString("\n") { it.text }, options.source, options.target, options.form, options.context)
        }

        override fun onText(id: Int, text: String): Boolean = synchronized(lock) {
            val job = jobs[id] ?: return true
            if (job.generation != generation || job.cut > 0) return true
            job.output.append(text)
            job.tokens++
            // 改行のたびに次の行（チャンク）へ移る
            text.split('\n').forEachIndexed { k, part ->
                if (k > 0) {
                    job.pieces.getOrNull(job.line)?.takeIf { it.batch != null }?.let { partialFor(it.text, lineComplete = true) }
                    job.line++
                }
                if (part.isNotEmpty() && job.line < job.pieces.size) {
                    val p = job.pieces[job.line].text
                    if (waiting[p] != null && p !in finals) {
                        current.getOrPut(p) { StringBuilder() }.append(part)
                        partialFor(p)
                    }
                }
            }
            val sourceChars = job.pieces.sumOf { it.text.length } + job.pieces.size - 1
            val lines = if (job.pieces.size == 1 && job.pieces[0].batch != null) 0 else job.pieces.size
            job.cut = TranslationChecks.runaway(job.output.toString(), lines, sourceChars)
            if (job.cut > 0) stopped++
            job.cut > 0
        }

        override fun onFinished(id: Int) = finish(id, complete = true)
        override fun onTruncated(id: Int) = finish(id, complete = false)

        private fun finish(id: Int, complete: Boolean): Unit = synchronized(lock) {
            val job = jobs.remove(id) ?: return
            if (job.generation != generation) return
            val output = if (job.cut > 0) job.output.substring(0, job.cut) else job.output.toString()
            val outcome = if (job.pieces[0].batch == null) core.finish(job.pieces, output, options.target)
                else PlannedBatch.finish(job.pieces, output, options.target, !complete || job.cut > 0)
            job.pieces.forEach { pieceTokens[it.text] = (pieceTokens[it.text] ?: 0) + job.tokens / job.pieces.size }
            for (p in outcome.retry.asReversed()) {
                if (waiting[p] == null) {
                    queued.remove(p)
                    continue
                }
                retried++
                current[p] = StringBuilder()
                partialFor(p)
                val piece = job.pieces.first { it.text == p }
                queue.addFirst(piece.copy(single = true))
            }
            for ((p, t) in outcome.finals) {
                piecesTranslated++
                if (complete && job.cut == 0 && t.isNotEmpty()) {
                    cache.put(cacheScope, p, t, origin.quality)
                    if (persistent != null && !TranslationChecks.copied(p, t)) toStore[p] = t
                }
                pieceFinal(p, t, fromEngine = true)
            }
        }

        override fun onTooLong(id: Int): Unit = synchronized(lock) {
            val job = jobs.remove(id) ?: return
            if (job.generation == generation) tooLong += job.pieces
        }
    }

    companion object {
        const val DEFAULT_MAX_TOKENS = 1024
    }
}

/**
 * 1つの文だけを訳す便利な関数（テキスト翻訳・会話翻訳）。命令（submit）と購読（updates）の上に薄く作ったもので、
 * 別の入口ではない。途中の訳を [onPartial] に渡し、確定（[SegmentUpdate.Final]）か失敗（[SegmentUpdate.Failed]）を返す。
 * ストリームの [TranslationStream.updates] を購読するので、同じストリームをほかで購読しないこと。
 */
suspend fun TranslationStream.translateOne(text: String, onPartial: (String) -> Unit = {}): SegmentUpdate {
    val id = 1L
    submit(listOf(Segment(id, text)))
    var result: SegmentUpdate? = null
    updates.transformWhile { u ->
        if (u.id == id) {
            when (u) {
                is SegmentUpdate.Partial -> onPartial(u.text)
                is SegmentUpdate.Final, is SegmentUpdate.Failed -> result = u
            }
        }
        emit(u)
        result == null
    }.collect { }
    return result ?: SegmentUpdate.Failed(id, "翻訳が終わりませんでした")
}
