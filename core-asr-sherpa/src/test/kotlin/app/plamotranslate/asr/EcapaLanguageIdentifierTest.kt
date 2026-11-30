package app.plamotranslate.asr

import app.plamotranslate.pipeline.speech.SpeechEngine.Companion.SAMPLE_RATE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.io.File

class EcapaLanguageIdentifierTest {
    @Test
    fun 配布モデルは波形から言語ごとの確率を返し指定した候補内で正規化する() {
        val asrDir = System.getenv("PLAMO_ECAPA_TEST_ASR")
        assumeNotNull(asrDir)
        EcapaLanguageIdentifier.load(File(asrDir!!), 2).use { identifier ->
            val samples = FloatArray(SAMPLE_RATE * 3 / 2)
            val all = checkNotNull(identifier.scores(samples, null))
            assertEquals(107, all.size)
            assertEquals(1f, all.values.sum(), 0.00001f)

            val candidates = setOf("ja", "en", "ko", "he", "jv")
            val scores = checkNotNull(identifier.scores(samples, candidates + "unknown"))
            assertEquals(candidates, scores.keys)
            assertEquals(1f, scores.values.sum(), 0.00001f)
            val total = candidates.sumOf { all.getValue(it).toDouble() }
            for ((language, probability) in scores) {
                assertEquals((all.getValue(language) / total).toFloat(), probability, 0.00001f)
            }
            assertNull(identifier.scores(samples, setOf("unknown")))
            assertNull(identifier.scores(floatArrayOf(), null))
        }
    }
}
