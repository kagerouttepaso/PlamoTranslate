package app.plamotranslate.pipeline.speech

import app.plamotranslate.pipeline.compute.CpuTopology
import app.plamotranslate.pipeline.compute.CpuAllocation

/**
 * 同時に走る書き起こしと言語識別の要求。0 は自動、識別なしは null。
 * 言語指定の再生音や、書き起こしと同時に言語が分かるモデルでは識別器の分を引かない。
 */
class SpeechThreads(val transcription: Int = 0, val identification: Int? = null) {
    val reservedForIdentification: Int get() = identification?.coerceAtLeast(1) ?: 0

    fun transcriptionCandidates(topology: CpuTopology) =
        topology.candidates(transcription, reserved = reservedForIdentification)

    /** 手動値は準備した瞬間の CPU 数で切り詰めず、実行ごとに上限を適用する。 */
    fun requested(selected: Int): Int = if (transcription > 0) transcription else selected

    /** 境目を測った後に隣の本数を試すときも、同じ予算に収める。 */
    fun searchRange(candidates: List<Int>) =
        if (transcription > 0) candidates.single()..candidates.single() else 1..candidates.last()

    // 試走は書き起こし→識別の順。両方決まってからワーカーを起動し、以後は読み取りだけ。
    private var partial = RecognitionPriority.PARTIAL.work

    fun bindIdentifier(identifier: LanguageIdentifier?) {
        if (transcription == 0 && identifier != null) {
            partial = partial.copy(allocation = CpuAllocation.Flexible, reservedCpu = identifier.identificationThreads,
                reservedFor = RecognitionPriority.LANGUAGE.work.priority)
        }
    }

    fun work(priority: RecognitionPriority) =
        if (priority == RecognitionPriority.PARTIAL) partial else priority.work
}
