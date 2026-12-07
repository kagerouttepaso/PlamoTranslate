package app.plamotranslate.asr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import app.plamotranslate.pipeline.models.SharedModelCatalog
import app.plamotranslate.pipeline.speech.LanguageIdentifier
import java.io.File
import java.nio.FloatBuffer

/** VoxLingua107 で学習した ECAPA-TDNN。16 kHz・モノラルの波形をそのまま渡すと、ONNX グラフが特徴量を計算する。 */
class EcapaLanguageIdentifier private constructor(
    private val environment: OrtEnvironment,
    private val session: OrtSession,
    private val labels: List<String>,
    private val supported: Set<String>?,
) : LanguageIdentifier {
    override fun scores(samples: FloatArray, candidates: Set<String>?): Map<String, Float>? {
        if (samples.isEmpty()) return null
        val indices = labels.indices.filter { (supported == null || labels[it] in supported) && (candidates == null || labels[it] in candidates) }
        if (indices.isEmpty()) return null
        val shape = longArrayOf(1, samples.size.toLong())
        return OnnxTensor.createTensor(environment, FloatBuffer.wrap(samples), shape).use { wave ->
            session.run(mapOf("waveform" to wave), setOf("language_probs")).use { result ->
                val probabilities = (result.get("language_probs").get() as OnnxTensor).floatBuffer
                check(probabilities.remaining() == labels.size)
                val total = indices.sumOf { probabilities[it].toDouble() }
                if (total > 0 && total.isFinite()) {
                    indices.associate { labels[it] to (probabilities[it] / total).toFloat() }
                } else null
            }
        }
    }

    override fun close() = session.close()

    companion object {
        private const val LABEL_COUNT = 107
        private val quotedCode = Regex("\"([a-z]{2,3})\"")

        fun load(asrDir: File, threads: Int, supported: Set<String>? = null): EcapaLanguageIdentifier {
            val labels = parseLabels(asrDir.resolve(SharedModelCatalog.ecapaLabels.path.removePrefix("asr/")).readText())
            val graph = asrDir.resolve(SharedModelCatalog.ecapaGraph.path.removePrefix("asr/"))
            val environment = OrtEnvironment.getEnvironment()
            val session = OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(threads)
                options.setInterOpNumThreads(1)
                options.addConfigEntry("session.intra_op.allow_spinning", "0")
                // 外部重みを同じディレクトリから読めるよう、グラフのファイルパスを渡す。
                environment.createSession(graph.absolutePath, options)
            }
            return EcapaLanguageIdentifier(environment, session, labels, supported)
        }

        private fun parseLabels(json: String): List<String> {
            val array = json.trim()
            require(array.startsWith('[') && array.endsWith(']')) { "ECAPA-TDNN の言語の表が不正です。" }
            val labels = array.substring(1, array.lastIndex).split(',').map { token ->
                val code = requireNotNull(quotedCode.matchEntire(token.trim())) { "ECAPA-TDNN の言語コードが不正です。" }.groupValues[1]
                when (code) {
                    "iw" -> "he"
                    "jw" -> "jv"
                    else -> code
                }
            }
            require(labels.size == LABEL_COUNT && labels.toSet().size == LABEL_COUNT) { "ECAPA-TDNN の言語数が一致しません。" }
            return labels
        }
    }
}
