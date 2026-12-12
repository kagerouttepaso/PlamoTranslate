package app.plamotranslate.pipeline.speech

import app.plamotranslate.pipeline.compute.ThreadTrialBoard
import app.plamotranslate.pipeline.compute.ThreadBenchmark
import app.plamotranslate.pipeline.compute.ThreadTrials
import app.plamotranslate.pipeline.compute.CpuTopology
import app.plamotranslate.pipeline.diagnostics.InferenceTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class TranscriptionPreference {
    AUTO, CPU, GPU;

    /** OS は実行環境の事実だけを渡す。CPU 指定や GPU 非対応時には GPU の準備・退避判定を始めない。 */
    fun target(base: InferenceTarget, permitGpu: () -> Boolean): InferenceTarget =
        base.copy(requestGpu = base.useGpu && this != CPU && permitGpu())

    fun description(choice: TranscriptionChoice, gpuName: String, fallback: String?): String {
        val c = choice.candidate
        val reason = when {
            c.gpu || this == CPU -> choice.reason
            fallback != null -> fallback
            this == GPU -> "GPU を使用できません"
            else -> choice.reason
        }
        return "${if (c.gpu) gpuName else "CPU"}（${c.threads}スレッド、試走 ${choice.medianNanos / 1_000_000} ms）：$reason"
    }
}
data class TranscriptionCandidate(val gpu: Boolean, val threads: Int)
data class TranscriptionChoice(val candidate: TranscriptionCandidate, val medianNanos: Long, val reason: String) {
    fun encode() = listOf(candidate.gpu, candidate.threads, medianNanos, reason).joinToString("|")

    companion object {
        fun decode(value: String?): TranscriptionChoice? {
            val fields = value?.split('|', limit = 4) ?: return null
            if (fields.size != 4) return null
            val candidate = TranscriptionCandidate(fields[0].toBooleanStrictOrNull() ?: return null,
                fields[1].toIntOrNull()?.takeIf { it > 0 } ?: return null)
            return TranscriptionChoice(candidate, fields[2].toLongOrNull() ?: return null, fields[3])
        }
    }
}

object TranscriptionTuner {
    private const val GPU_RATIO = 0.8

    data class Environment(val weights: String, val projector: String, val runtime: String, val platform: String,
        val cpu: String, val device: String, val fixture: String) {
        fun cacheKey(candidates: List<TranscriptionCandidate>, gpu: Boolean): String =
            listOf(weights, projector, runtime, platform, cpu, if (gpu) device else "", fixture, candidates,
                ThreadBenchmark.SEARCH_VERSION, if (gpu) "gpu:6:$GPU_RATIO" else "cpu:6")
                .joinToString { "${it.toString().length}:$it" }
    }

    data class Sample(val result: Recognition, val nanos: Long)
    class Reference(val text: String, val language: String) {
        private fun normalized(value: String) = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)
            .lowercase(java.util.Locale.ROOT).filter { it.isLetterOrDigit() }
        fun matches(result: Recognition) = result.source == LanguageSource.JUDGED && result.lang == language &&
            normalized(result.text) == normalized(text)
    }
    interface Store {
        fun read(key: String): TranscriptionChoice?
        fun write(key: String, choice: TranscriptionChoice)
    }

    suspend fun <T : AutoCloseable> prepare(cpus: List<TranscriptionCandidate>, allowedGpu: Boolean, preference: TranscriptionPreference,
        environment: Environment, board: ThreadTrialBoard, reference: Reference, store: Store,
        withGpuPreparation: suspend (suspend () -> Unit) -> Unit, beginGpu: () -> Boolean, endGpu: (String?) -> Unit,
        load: suspend (TranscriptionCandidate) -> T, trial: suspend (T) -> Sample, log: (String) -> Unit = {},
        directory: java.io.File? = null, range: IntRange = 1..cpus.maxOf { it.threads }, valid: suspend () -> Boolean = { true },
        gpuThreads: Int = cpus.first().threads, configureCpu: (T, Int) -> Unit): Pair<T, TranscriptionChoice> {
        val gpu = TranscriptionCandidate(true, gpuThreads)
        val cpuKey = environment.cacheKey(cpus, false) + "/$range"
        val key = if (allowedGpu && preference != TranscriptionPreference.CPU) environment.cacheKey(cpus, true) + "/$range/$gpuThreads" else cpuKey
        fun cpu(count: Int) = TranscriptionCandidate(false, count)
        fun isCpu(candidate: TranscriptionCandidate) = !candidate.gpu && candidate.threads in range
        val cpuReason = "CPU の試走結果を採用"

        // 本数を変えるたびに重みを読み直さない。実行先を替える場合は、先に前の認識器を解放する。
        var engine: T? = null
        var current: TranscriptionCandidate? = null
        fun release() {
            val previous = engine
            engine = null
            current = null
            previous?.close()
        }
        suspend fun use(candidate: TranscriptionCandidate): T {
            currentCoroutineContext().ensureActive()
            if (candidate.gpu != current?.gpu) {
                release()
                engine = load(candidate)
            } else if (current != candidate) {
                configureCpu(checkNotNull(engine), candidate.threads)
            }
            current = candidate
            currentCoroutineContext().ensureActive()
            return checkNotNull(engine)
        }

        suspend fun sample(candidate: TranscriptionCandidate): Long {
            val measured = trial(use(candidate))
            currentCoroutineContext().ensureActive()
            if (!candidate.gpu && !valid()) throw CpuTopology.Changed()
            check(reference.matches(measured.result)) { "試走の本文または言語が正解と一致しません" }
            return measured.nanos
        }

        suspend fun ready(choice: TranscriptionChoice): TranscriptionChoice {
            // 計測済みの CPU が残っていれば本数を戻すだけでよい。保存値や GPU からの復帰では出力を照合する。
            if (current?.gpu == false && !choice.candidate.gpu) use(choice.candidate) else sample(choice.candidate)
            return choice
        }

        suspend fun measure(candidate: TranscriptionCandidate, trials: ThreadTrials) =
            trials.measure(candidate.threads, { sample(candidate) }) { log("書き起こし $candidate $it") }

        var cpuTrials = ThreadTrials()
        suspend fun fastestCpu(compareGpu: Boolean = false): TranscriptionChoice {
            if (range.first == range.last) {
                val candidate = cpu(range.first)
                val time = if (compareGpu) checkNotNull(measure(candidate, cpuTrials)) else sample(candidate)
                return TranscriptionChoice(candidate, time, cpuReason)
            }
            val benchmark = ThreadBenchmark(ThreadBenchmark.Purpose.Transcription, "Qwen3-ASR", cpuKey, directory) { sample(cpu(it)) }
            cpuTrials = benchmark.select(board, environment.cpu, cpus.map { it.threads }, valid, range) { trials, count ->
                trials.measure(count, { benchmark.sample(count) }) { log("Qwen3-ASR CPU $it") }
            }
            val count = cpuTrials.preferred()
            val choice = TranscriptionChoice(cpu(count), cpuTrials.median(count), cpuReason)
            return if (compareGpu) choice else ready(choice)
        }

        suspend fun save(choice: TranscriptionChoice) = choice.also {
            if (!valid()) throw CpuTopology.Changed()
            store.write(key, it)
        }

        suspend fun tryGpu(attempt: suspend () -> TranscriptionChoice?): TranscriptionChoice? {
            if (!allowedGpu) return null
            var prepared: TranscriptionChoice? = null
            withGpuPreparation {
                if (!beginGpu()) return@withGpuPreparation
                var failure: String? = null
                try {
                    prepared = attempt()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (changed: CpuTopology.Changed) {
                    throw changed
                } catch (error: Exception) {
                    failure = error.message ?: "GPU の準備に失敗しました"
                    release()
                } finally {
                    endGpu(failure)
                }
            }
            return prepared
        }

        suspend fun automatic(): TranscriptionChoice {
            val cached = store.read(key)
            if (cached != null) {
                if (isCpu(cached.candidate)) return ready(cached)
                if (cached.candidate == gpu) return tryGpu { ready(cached) } ?: fastestCpu()
            }
            val cpu = fastestCpu(compareGpu = true)
            val measured = tryGpu {
                // CPU の記録を残しつつ、既に遅いと分かった候補の計測は CPU と同じ条件で打ち切る。
                val time = measure(gpu, cpuTrials.comparison()) ?: Long.MAX_VALUE
                TranscriptionChoice(gpu, time, "GPU の試走結果を採用")
            } ?: return ready(cpu)
            if (measured.medianNanos <= cpuTrials.fastestMedian * GPU_RATIO) return save(measured)
            return save(ready(cpu.copy(reason = "GPU は CPU より十分には速くありません")))
        }

        try {
            val choice = when {
                preference == TranscriptionPreference.GPU -> tryGpu {
                    TranscriptionChoice(gpu, sample(gpu), "GPU を指定")
                } ?: fastestCpu()
                !allowedGpu || preference == TranscriptionPreference.CPU -> {
                    val reason = if (preference == TranscriptionPreference.CPU) "CPU を指定" else cpuReason
                    val cached = store.read(key)?.takeIf { isCpu(it.candidate) }
                    if (cached == null) save(fastestCpu().copy(reason = reason)) else ready(cached.copy(reason = reason))
                }
                else -> automatic()
            }
            currentCoroutineContext().ensureActive()
            return checkNotNull(engine) to choice
        } catch (error: Throwable) {
            release()
            throw error
        }
    }
}
