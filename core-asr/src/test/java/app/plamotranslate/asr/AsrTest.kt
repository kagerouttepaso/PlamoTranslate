package app.plamotranslate.asr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AsrTest {
    @Test
    fun WAVの音声を読む() {
        val samples = shortArrayOf(0, 16384, -32768)
        val wav = wav(samples)
        assertArrayEquals(floatArrayOf(0f, 0.5f, -1f), WavFile.parse(wav), 1e-6f)
    }

    @Test
    fun 書いたWAVを読み戻す() {
        val file = File.createTempFile("rec", ".wav").apply { deleteOnExit() }
        WavFile.Writer(file).use { w ->
            w.write(floatArrayOf(0f, 0.5f))
            w.write(floatArrayOf(-0.5f))
        }
        assertArrayEquals(floatArrayOf(0f, 0.5f, -0.5f), WavFile.read(file), 1e-4f)
    }

    @Test
    fun 書いている途中で長さが0のままのWAVも末尾まで読む() {
        val bytes = WavFile.header(0) + wav(shortArrayOf(16384, -16384)).copyOfRange(44, 48)
        assertArrayEquals(floatArrayOf(0.5f, -0.5f), WavFile.parse(bytes), 1e-6f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun 形式が違うWAVは読まない() {
        WavFile.parse(wav(shortArrayOf(0), rate = 44_100))
    }

    private fun wav(samples: ShortArray, rate: Int = 16_000): ByteArray {
        val data = samples.size * 2
        return ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + data); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(rate); putInt(rate * 2)
            putShort(2); putShort(16)
            put("data".toByteArray()); putInt(data)
            samples.forEach { putShort(it) }
        }.array()
    }

    @Test
    fun qwen3が聞く言語はどれも文字の種類が決まっている() {
        // 決まっていない言語は、話し手の判定の根拠（LanguageEvidence）から外れる
        val unknown = app.plamotranslate.pipeline.speech.QwenTranscript.names.keys.filter { app.plamotranslate.pipeline.speech.Script.ofLanguage(it) == app.plamotranslate.pipeline.speech.Script.OTHER }
        assertEquals(emptyList<String>(), unknown)
    }
}
