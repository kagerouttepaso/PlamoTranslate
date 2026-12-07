package app.plamotranslate.desktop

import app.plamotranslate.pipeline.models.ModelFile
import app.plamotranslate.pipeline.models.SharedModelCatalog
import app.plamotranslate.pipeline.speech.SpeechModel
import java.nio.file.Files
import java.nio.file.Path

internal object DesktopSpeechModels {
    val supported = listOf(SpeechModel.SENSE_VOICE, SpeechModel.QWEN3_ASR)

    fun requiredFiles(model: SpeechModel): List<ModelFile> =
        listOf(SharedModelCatalog.sileroVad) + SharedModelCatalog.recognition(model)

    fun downloadFiles(model: SpeechModel): List<ModelFile> =
        if (model.identifiesLanguage) requiredFiles(model) else SharedModelCatalog.ecapaLanguageId + requiredFiles(model)

    val files = supported.flatMap(::downloadFiles).distinct()

    // 画面の状態を更新する間はファイルの属性と前回の照合結果を使う。読み込む前には照合する。
    fun isInstalled(directory: Path, model: ModelFile, verify: Boolean = true): Boolean {
        val path = directory.resolve(model.path)
        return if (SharedModelCatalog.requiresVerificationOnLoad(model)) VerifiedSpeechFiles.matches(path, model, verify)
        else Files.isRegularFile(path) && Files.isReadable(path)
    }
}
