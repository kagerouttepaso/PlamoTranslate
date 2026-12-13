package app.plamotranslate

import app.plamotranslate.models.ModelBundle
import app.plamotranslate.models.TranslationModel
import app.plamotranslate.pipeline.models.SharedModelCatalog
import app.plamotranslate.pipeline.speech.SpeechModel
import org.junit.Assert.*
import org.junit.Test

class SetupModelsTest {
    @Test fun 初回は小さい翻訳モデルとCohereと言語識別を取得し端末で読み上げる() {
        val models = SetupModels.initial(TranslationModel.SMALL, null, null)
        assertEquals(TranslationModel.SMALL, models.translation)
        assertEquals(SpeechModel.COHERE_NANO, models.recognition)
        assertEquals(SpeechEngine.SYSTEM, models.speech)
        assertEquals(listOf(ModelBundle.BASE, ModelBundle.SMALL_TRANSLATION, ModelBundle.COHERE_NANO), models.bundles)
        val files = models.bundles.flatMap { it.files }
        assertTrue(files.containsAll(SharedModelCatalog.ecapaLanguageId + SharedModelCatalog.cohereNano))
        assertEquals(files.size, files.distinctBy { it.path }.size)
    }

    @Test fun 初回の選択を変更すると選んだモデルだけが対象になる() {
        val other = SetupModels.initial(TranslationModel.LARGE, SpeechModel.SENSE_VOICE, SpeechEngine.SUPERTONIC)
        assertEquals(listOf(ModelBundle.BASE, ModelBundle.LARGE_TRANSLATION, ModelBundle.SENSE_VOICE, ModelBundle.SPEECH), other.bundles)
        assertEquals(ModelBundle.QWEN3_ASR, other.copy(recognition = SpeechModel.QWEN3_ASR).bundles[2])
    }

    @Test fun 取得を再開するときは未設定の項目だけに初期値を使う() {
        val retry = SetupModels.initial(TranslationModel.LARGE, SpeechModel.SENSE_VOICE, null)
        assertEquals(SetupModels(TranslationModel.LARGE, SpeechModel.SENSE_VOICE, SpeechEngine.SYSTEM), retry)
        assertEquals(SpeechEngine.SUPERTONIC,
            SetupModels.initial(TranslationModel.SMALL, null, SpeechEngine.SUPERTONIC).speech)
    }
}
