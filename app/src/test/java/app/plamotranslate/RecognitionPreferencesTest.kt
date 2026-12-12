package app.plamotranslate

import android.content.SharedPreferences
import app.plamotranslate.asr.AsrTuning
import app.plamotranslate.pipeline.speech.SpeechModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.lang.reflect.Proxy

class RecognitionPreferencesTest {
    @Test
    fun 旧版の明示指定を選択中のモデルだけに引き継ぎ別モデルの初期化でも失わない() {
        val qwen = SpeechModel.QWEN3_ASR
        val cohere = SpeechModel.COHERE_NANO
        val prefs = preferences(mutableMapOf("model" to qwen.name, "transcribeThreads" to 6, "identifyThreads" to 2))
        val first = RecognitionPreferences(prefs)
        first.model = cohere
        assertFalse(prefs.contains("transcribeThreads"))
        assertFalse(prefs.contains("identifyThreads"))
        assertEquals(AsrTuning(), first.asrTuning(cohere))
        first.setTranscribeThreads(cohere, 4)
        first.setIdentifyThreads(cohere, 1)
        first.vadThreshold = 0.4f
        val reopened = RecognitionPreferences(prefs)
        assertEquals(cohere, reopened.model)
        assertEquals(AsrTuning(4, 1, 0.4f), reopened.asrTuning(cohere))
        assertEquals(AsrTuning(6, 2, 0.4f), reopened.asrTuning(qwen))
        reopened.resetTuning(cohere)
        assertEquals(AsrTuning(), reopened.asrTuning(cohere))
        reopened.model = qwen
        assertEquals(AsrTuning(6, 2), RecognitionPreferences(prefs).asrTuning(qwen))
        assertEquals(AsrTuning(), reopened.asrTuning(SpeechModel.SENSE_VOICE))
    }

    /** Android を起動せず、設定の読み書きに使うメソッドだけをメモリ上で動かす。 */
    private fun preferences(values: MutableMap<String, Any>): SharedPreferences =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java, SharedPreferences.Editor::class.java)) { proxy, method, args ->
            val key = args?.firstOrNull() as? String
            when (method.name) {
                "getString", "getInt", "getFloat" -> values[key] ?: args!![1]
                "contains" -> key in values
                "edit" -> proxy
                "putString", "putInt", "putFloat" -> proxy.also { values[key!!] = args[1] }
                "remove" -> proxy.also { values.remove(key) }
                "apply" -> null
                else -> error(method.name)
            }
        } as SharedPreferences
}
