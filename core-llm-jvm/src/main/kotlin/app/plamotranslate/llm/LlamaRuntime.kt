package app.plamotranslate.llm

import app.plamotranslate.pipeline.diagnostics.InferenceTarget
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlin.concurrent.read
import kotlin.concurrent.write

class LlamaRuntime internal constructor(
    private val initCpu: (String, String) -> Unit,
    private val registerGpu: (String) -> Boolean,
) {
    private val registry = ReentrantReadWriteLock(true)
    private var gpuAllowed: Boolean? = null
    private var gpuRegistered: Boolean? = null
    private val preparation = Mutex()

    internal fun initialize(directory: String, variant: String, target: InferenceTarget): Boolean {
        registry.read {
            if (gpuAllowed != null && (!target.useGpu || gpuAllowed == false || gpuRegistered != null)) {
                return target.useGpu && gpuRegistered == true
            }
        }
        return registry.write {
            if (gpuAllowed == null) {
                initCpu(directory, variant)
                gpuAllowed = target.gpuAllowed
            }
            if (!target.useGpu || gpuAllowed != true) false
            else gpuRegistered ?: registerGpu(directory).also { gpuRegistered = it }
        }
    }

    internal fun <T> native(action: () -> T): T = registry.read(action)

    suspend fun <T> prepare(gpuCandidate: Boolean, action: suspend () -> T): T =
        if (gpuCandidate) preparation.withLock { action() } else action()

    private val versions = java.util.concurrent.ConcurrentHashMap<String, String>()
    fun runtimeVersion(nativeDir: String): String = versions.computeIfAbsent(nativeDir, ::fingerprint)

    /** 画面やアプリの版だけが変わった場合は再試走しない。ネイティブ実装を識別できなければ結果を流用しない。 */
    private fun fingerprint(nativeDir: String): String = try {
        val libraries = File(nativeDir).listFiles().orEmpty().filter {
            val name = it.nameWithoutExtension.removePrefix("lib")
            it.extension in setOf("dll", "so") && (name.startsWith("ggml") || name in setOf("plamo-llm", "mtmd", "llama"))
        }.sortedBy { it.name }
        check(libraries.any { it.name.contains("mtmd") } && libraries.any { it.name.contains("plamo-llm") })
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        for (file in libraries) {
            digest.update(file.name.toByteArray())
            file.inputStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    } catch (_: Exception) {
        UUID.randomUUID().toString()
    }

    companion object {
        val process = LlamaRuntime({ directory, variant -> LlamaNative.nativeInitCpu(directory, variant) },
            { directory -> LlamaNative.nativeRegisterGpu(directory) })
    }
}
