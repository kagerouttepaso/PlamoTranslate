package app.plamotranslate.llm

import app.plamotranslate.pipeline.compute.ThreadTrialBoard
import app.plamotranslate.pipeline.compute.ThreadBenchmark
import app.plamotranslate.log.Logs
import app.plamotranslate.pipeline.compute.ComputeResources
import app.plamotranslate.pipeline.compute.ComputeScheduler
import app.plamotranslate.pipeline.compute.ComputeWork
import app.plamotranslate.pipeline.compute.CpuTopology
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import java.io.File

object ProcessCompute : ComputeResources {
    internal val trialBoard = ThreadTrialBoard()
    val trialProgress = trialBoard.progress

    private val scheduler = ComputeScheduler { Logs.i(it) }

    /** 貸出の様子（詳細設定で選ぶと、翻訳中に図で出す）。 */
    val activity get() = scheduler.activity

    private val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    // 貸出中に中断して別のスレッドで再開した場合も、そのスレッドで CPU の指定を広げる。
    private object Affinity : ThreadContextElement<Unit>, AbstractCoroutineContextElement(Key) {
        object Key : CoroutineContext.Key<Affinity>
        override fun updateThreadContext(context: CoroutineContext) {
            if (!windows) LlamaNative.nativeResetCpuAffinity()
        }
        override fun restoreThreadContext(context: CoroutineContext, oldState: Unit) {}
    }

    suspend fun availableTopology(): CpuTopology = withContext(Affinity) { topology() }

    private fun topology(): CpuTopology {
        if (windows) {
            val cores = LlamaNative.nativeWindowsCoreClasses()?.asList()?.chunked(3)?.associate { (cpu, efficiency, physical) ->
                cpu to CpuTopology.Core(efficiency, efficiency.toLong(), physical)
            }.orEmpty()
            return CpuTopology(cores.ifEmpty { mapOf(0 to null) })
        }
        val allowed = runCatching {
            File("/proc/thread-self/status").useLines { lines -> lines.first { it.startsWith("Cpus_allowed_list:") }.substringAfter(':').trim() }
                .split(',').flatMap { range ->
                    val ends = range.split('-')
                    (ends.first().toInt()..ends.last().toInt()).toList()
                }
        }.getOrDefault(listOf(0))
        // 許可リストは貸出ごとに読む。コアの所属と最大周波数だけを共有し、読めなかった情報は次回再取得する。
        return CpuTopology(allowed.associateWith { cpu -> coreInfo[cpu] ?: readCore(cpu)?.also { coreInfo[cpu] = it } })
    }

    private val coreInfo = java.util.concurrent.ConcurrentHashMap<Int, CpuTopology.Core>()
    private fun readCore(cpu: Int): CpuTopology.Core? = runCatching {
        val policy = File("/sys/devices/system/cpu/cpu$cpu/cpufreq")
        val related = File(policy, "related_cpus").readText().trim().split(Regex("\\s+")).map(String::toInt)
        require(cpu in related)
        val maxFrequency = File(policy, "cpuinfo_max_freq").readText().trim().toLong()
        CpuTopology.Core(related.min(), maxFrequency)
    }.getOrNull()

    internal suspend fun <T> withStableTopology(select: suspend (CpuTopology) -> T): T {
        while (true) {
            try {
                return select(availableTopology())
            } catch (_: CpuTopology.Changed) {
                Logs.i("試走中に CPU 構成が変わったため候補を選び直します")
            }
        }
    }

    override suspend fun selectThreads(benchmark: ThreadBenchmark, requested: Int, gpu: Boolean, capacity: Int, reserved: Int): Int =
        withStableTopology { cpu ->
            val candidates = cpu.candidates(requested, capacity, reserved)
            if (requested > 0 || candidates.last() == 1) return@withStableTopology candidates.last()
            val curve = benchmark.select(trialBoard, cpu.key, candidates, { availableTopology().key == cpu.key }) { trials, n ->
                borrow(gpu, n, ComputeWork(name = "${benchmark.component} 試走", exclusiveCpu = true)) { available, _ ->
                    if (n != available || topology().key != cpu.key) throw CpuTopology.Changed()
                    trials.measure(n, { benchmark.sample(n) }) { Logs.i("${benchmark.component} CPU=${cpu.key} $it") }
                }
            }
            if (availableTopology().key != cpu.key) throw CpuTopology.Changed()
            curve.preferred()
        }

    override suspend fun <T> borrow(gpu: Boolean, threads: Int, work: ComputeWork,
        action: suspend (Int, () -> Boolean) -> T): T =
        withContext(Affinity) {
            val requested = work.benchmark?.let { selectThreads(it, threads, gpu) } ?: threads
            scheduler.borrow(topology(), gpu, requested, work, action)
        }
}
