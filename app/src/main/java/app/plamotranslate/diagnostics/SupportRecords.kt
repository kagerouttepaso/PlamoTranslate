package app.plamotranslate.diagnostics

import app.plamotranslate.asr.WavFile
import app.plamotranslate.conversation.ConversationLog
import app.plamotranslate.pipeline.conversation.Turn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.OutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 1回の聞き取りごとに内部領域に保存。通常のログと不具合の記録からは参照しない。 */
internal class SupportRecords(private val files: File, private val external: () -> File?) {
    private val root = File(files, "support")
    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
    private val legacyWav = Regex("conv_[0-9]{8}_[0-9]{6}\\.wav")

    data class Entry(val id: String, val audioBytes: Long)

    /** 開始前の会話や、次の開始後に届いた別の会話は含めない。 */
    class Capture(private val dir: File, val audio: Boolean, private val lastId: Long) {
        fun recorder(): WavFile.Writer? = if (audio) WavFile.Writer(File(dir, AUDIO)) else null

        fun save(turns: List<Turn>) {
            val selected = turns.filter { it.id > lastId }
            val text = if (selected.isEmpty()) "確定した発話はありません。" else
                ConversationLog.format(selected) + "\n処理時間（発話順）\n" + selected.mapIndexed { i, turn ->
                    "${i + 1}. 発話 ${turn.durationMs} ms、認識 ${turn.recognizeMs} ms、翻訳 ${turn.translateMs ?: "未確定"} ms"
                }.joinToString("\n")
            File(dir, TEXT).writeText(text)
        }
    }

    private var active: Capture? = null
    private val recording = MutableStateFlow(false)
    val busy = recording.asStateFlow()

    @Synchronized fun begin(audio: Boolean, lastId: Long): Capture {
        check(!busy.value) { "前の記録を保存中です" }
        val dir = File(root, LocalDateTime.now().format(stamp) + "-" + UUID.randomUUID())
        check(dir.mkdirs()) { "記録を作成できません" }
        return Capture(dir, audio, lastId).also {
            active = it
            recording.value = true
        }
    }

    @Synchronized fun finish(capture: Capture, turns: List<Turn>) {
        check(active === capture)
        try {
            capture.save(turns)
        } finally {
            active = null
            recording.value = false
        }
    }

    /** 表示用の一覧。書き込み中に部分的な内容を書き出さない。 */
    @Synchronized fun entries(): List<Entry> = if (busy.value) emptyList() else
        root.listFiles().orEmpty()
            .filter { it.isDirectory && it.name.matches(ID) && File(it, TEXT).isFile }
            .sortedByDescending { it.name }.map { Entry(it.name, File(it, AUDIO).length()) }

    private fun directory(entry: Entry): File {
        check(entry in entries()) { "記録が見つかりません" }
        return File(root, entry.id)
    }

    @Synchronized fun preview(entry: Entry): String = File(directory(entry), TEXT).readText()

    @Synchronized fun export(entry: Entry, audio: Boolean, out: OutputStream) {
        val dir = directory(entry)
        ZipOutputStream(out).use { zip ->
            fun put(name: String) {
                zip.putNextEntry(ZipEntry(name))
                File(dir, name).inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
            put(TEXT)
            if (audio && entry.audioBytes > 0) put(AUDIO)
        }
    }

    // 旧版では発話と訳が不具合記録・プロセスログに混在。削除は利用者の操作時だけ行う。
    private fun legacy() = listOf(File(files, "logs"), File(files, "diagnostics")) +
        legacyRecordings()

    private fun legacyRecordings(): List<File> {
        val dir = external()?.resolve("asr-rec") ?: return emptyList()
        if (!dir.exists()) return emptyList()
        return checkNotNull(dir.listFiles()) { "旧版の録音を確認できません" }
            .filter { it.isFile && legacyWav.matches(it.name) }
    }

    @Synchronized fun hasStoredData() = external() == null || root.exists() || runCatching { legacy().any { it.exists() } }.getOrDefault(true)

    @Synchronized fun clear() {
        check(!busy.value) { "記録中です。停止してから消してください" }
        val targets = legacy() + root
        for (file in targets) {
            check(!file.exists() || file.deleteRecursively()) { "消せなかった記録があります" }
        }
        check(external() != null) { "旧版の録音フォルダーを確認できません。ストレージを接続して再度お試しください" }
    }

    private companion object {
        val ID = Regex("[0-9]{8}-[0-9]{6}-[0-9]{3}-[0-9a-f-]{36}")
        const val TEXT = "conversation.md"
        const val AUDIO = "conversation.wav"
    }
}
