package app.plamotranslate.diagnostics

import android.content.Context
import android.os.Process
import app.plamotranslate.log.Logs
import app.plamotranslate.log.LogSink
import app.plamotranslate.pipeline.diagnostics.CrashJournal
import app.plamotranslate.pipeline.diagnostics.CrashReports
import app.plamotranslate.pipeline.diagnostics.ProcessExit
import java.io.File
import java.io.OutputStream

/**
 * ログと不具合の記録の組み立て（docs/設計/アーキテクチャ.md「ログ」「不具合の記録」）。ログと記録は端末の中にだけ置き、
 * 本人が設定から書き出す。どこにも送らない。
 *
 * 部品は、プロセスのマーク（[ProcessMarks]）、ログの出力先（[LogcatSink]・[ProcessLogFile]。ロガーは core-log の [Logs]）、
 * 記録の保存（[FileCrashJournal]。インターフェースは中核の [CrashJournal]）、例外のハンドラー（[CrashRecorder]）、
 * OS の終了理由の取り込み（[ExitIntake]）に分かれ、ここでつなぐ。
 */
object Diagnostics {
    // 旧版のログと終了記録は会話を含む場合がある。新しい記録には一切取り込まない。
    private const val RECORDS_DIR = "diagnostics-v2"
    private const val LOGS_DIR = "logs-v2"

    private var supportRecords: SupportRecords? = null

    @Synchronized internal fun support(context: Context): SupportRecords =
        supportRecords ?: context.applicationContext.let { app ->
            SupportRecords(app.filesDir) { app.getExternalFilesDir(null) }.also { supportRecords = it }
        }

    @Volatile
    private var journal: CrashJournal? = null

    @Volatile
    private var processLog: ProcessLogFile? = null

    /** Android の出力先にはサポート中も本文を渡さない。 */
    internal fun installLogs(vararg sinks: LogSink) {
        Logs.install(sinks.toList(), userText = false)
    }

    /** 記録の保存先。アプリ全体で1つ。 */
    fun journal(context: Context): CrashJournal = journal ?: synchronized(this) {
        journal ?: FileCrashJournal(File(context.applicationContext.filesDir, RECORDS_DIR)).also { journal = it }
    }

    /**
     * プロセスが始まるときに1度呼ぶ（`App.onCreate`）。プロセスのマークを預け、ログの出力先を差し込み、例外のハンドラーを置き、
     * 前回までの終了理由を取り込む。調べるための仕組みがアプリを止めないよう、ここでの失敗はアプリを止めない。
     */
    fun install(context: Context) {
        val app = context.applicationContext
        // まず logcat を差す。プロセスのマーク（ProcessMark）を預けるときのログも残すため。ファイルは、プロセスの鍵が決まってから足す
        installLogs(LogcatSink)
        ProcessMarks.begin(app)
        val key = ProcessExit.keyOf(ProcessMarks.current, Process.myPid())
        val logDir = File(app.filesDir, LOGS_DIR)
        runCatching {
            val file = ProcessLogFile(logDir, key).also { processLog = it }
            installLogs(LogcatSink, file)
        }.onFailure { Logs.w("ログのファイルを用意できませんでした", it) }
        // 記録の部品の失敗では、ログの出力先を外さない
        runCatching {
            val journal = journal(app)
            CrashRecorder(journal, DeviceInfo.describe(app)).install()
            ExitIntake(app, journal, DiagnosticsPreferences(app), logDir, key).collect()
        }.onFailure { Logs.w("不具合の記録を用意できませんでした", it) }
    }

    /** 記録を全部と、書き出した時点の端末の情報と今のプロセスのログを、zip にして [out] へ書く。 */
    suspend fun export(context: Context, out: OutputStream) {
        val now = mapOf(
            CrashReports.NOW_DEVICE to DeviceInfo.describe(context).toByteArray(),
            CrashReports.NOW_LOG to (processLog?.read() ?: ByteArray(0)),
        )
        journal(context).export(now, out)
    }
}
