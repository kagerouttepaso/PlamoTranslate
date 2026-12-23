package app.plamotranslate.diagnostics

import app.plamotranslate.llm.Language
import app.plamotranslate.log.Logs
import app.plamotranslate.pipeline.conversation.Direction
import app.plamotranslate.pipeline.conversation.Turn
import app.plamotranslate.pipeline.diagnostics.CrashReports
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executor
import java.util.zip.ZipInputStream

class SupportRecordsTest {
    @get:Rule val folder = TemporaryFolder()
    private val root get() = folder.root
    private val records by lazy { SupportRecords(root) { root.resolve("external") } }

    private fun turn(id: Long, value: String) = Turn(
        id, Direction(Language.JA, Language.EN, true), value, "translated-$value", translated = true,
    )

    private fun archive(write: (ByteArrayOutputStream) -> Unit): Map<String, ByteArray> {
        val out = ByteArrayOutputStream()
        write(out)
        return ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            buildMap {
                while (true) {
                    val entry = zip.nextEntry ?: break
                    put(entry.name, zip.readBytes())
                }
            }
        }
    }

    @Test fun recordingAndExportRequireIndependentAudioChoices() {
        assertFalse(records.hasStoredData())
        val first = records.begin(true, -1)
        first.recorder()!!.use { it.write(floatArrayOf(0.1f, -0.1f)) }
        assertTrue(runCatching { records.clear() }.isFailure)
        assertTrue(runCatching { records.begin(false, -1) }.isFailure)
        assertTrue(records.entries().isEmpty())
        records.finish(first, listOf(turn(0, "FIRST")))
        val entry = records.entries().single()
        val text = archive { records.export(entry, false, it) }
        assertEquals(setOf("conversation.md"), text.keys)
        assertTrue(text.getValue("conversation.md").decodeToString().contains("translated-FIRST"))
        val both = archive { records.export(entry, true, it) }
        assertEquals(48, both.getValue("conversation.wav").size)
        val second = records.begin(false, 0)
        assertNull(second.recorder())
        assertTrue(runCatching { records.finish(first, emptyList()) }.isFailure)
        assertTrue(records.busy.value)
        records.finish(second, listOf(turn(0, "FIRST"), turn(1, "SECOND")))
        val next = records.entries().single { it != entry }
        assertFalse(records.preview(next).contains("FIRST"))
        assertTrue(records.preview(next).contains("SECOND"))
        assertFalse(records.preview(entry).contains("SECOND"))
        assertEquals(setOf("conversation.md"), archive { records.export(next, true, it) }.keys)
    }

    @Test fun normalZipExcludesLegacyAndSupportAndDeletionCannotReviveASelection() {
        fun legacy(path: String) = File(root, path).apply { parentFile!!.mkdirs(); writeText("PRIVATE-OLD") }
        val old = listOf("logs/old.log", "diagnostics/old/log", "external/asr-rec/conv_20261215_093244.wav").map(::legacy)
        val unrelated = legacy("external/asr-rec/example.wav")
        val log = ProcessLogFile(File(root, "logs-v2"), "test", 1024L)
        val journal = FileCrashJournal(File(root, "diagnostics-v2"), worker = Executor { it.run() })
        val system = mutableListOf<String>()
        Logs.allowUserText(true) // 起動前の状態にかかわらず無効にする
        Diagnostics.installLogs(log, { _, _, message, _ -> system.add(message) })
        try {
            Logs.i("BEFORE")
            val capture = records.begin(true, -1)
            capture.recorder()!!.use { it.write(floatArrayOf(0.5f)) }
            Logs.text { "PRIVATE-ACTIVE" }
            records.finish(capture, listOf(turn(0, "PRIVATE-ACTIVE")))
            Logs.text { "PRIVATE-AFTER" }
            Logs.i("AFTER")
            assertTrue(system.contains("BEFORE") && system.none { "PRIVATE" in it })
            val ordinary = archive { out ->
                runBlocking { journal.export(mapOf(CrashReports.NOW_LOG to log.read()), out) }
            }
            val contents = ordinary.values.joinToString { it.decodeToString() }
            assertTrue(contents.contains("BEFORE") && contents.contains("AFTER"))
            assertFalse(contents.contains("PRIVATE"))
            assertTrue(ordinary.keys.none { it.endsWith(".wav") })
            val entry = records.entries().single()
            assertTrue(old.all { it.exists() })
            records.clear()
            assertTrue(unrelated.exists())
            assertTrue(old.none { it.exists() })
            assertFalse(records.hasStoredData())
            assertTrue(runCatching { archive { records.export(entry, true, it) } }.isFailure)
            assertTrue(log.read().decodeToString().contains("AFTER"))
        } finally {
            Logs.install(emptyList(), userText = false)
        }
    }
}
