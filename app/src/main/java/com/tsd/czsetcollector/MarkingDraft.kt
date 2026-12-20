package com.tsd.czsetcollector

import java.util.UUID

/** Original grocery Data Matrix retained only for an outstanding application report. */
internal object MarkingCode {
    const val MAX_CODES = 1000
    private val format = Regex("01[0-9]{14}21[!-~]{13}\u001d(?:93[!-~]{4}|91[!-~]{4}\u001d92[!-~]{44})")

    fun read(raw: String): String {
        val code = Codes.withoutPrefix(raw)
        require(format.matches(code)) {
            "Нужен полный Data Matrix бакалеи. Проверьте передачу разделителя GS в настройках сканера."
        }
        require(Codes.gtin(code.substring(2, 16))) { "Ошибочная контрольная цифра GTIN." }
        return code
    }

    fun captured(raw: String): String? = Codes.withoutPrefix(raw).takeIf {
        format.matches(it) && Codes.gtin(it.substring(2, 16))
    }
}

internal fun Job.withFullCode(full: String?): Job {
    if (full == null || fullCodes.orEmpty().any { it.regionMatches(0, full, 0, 31) }) return this
    return copy(fullCodes = fullCodes.orEmpty() + full, fullCodesOnPc = null)
}

internal data class MarkingBatch(
    val inn: String,
    val environment: String,
    val id: String = UUID.randomUUID().toString(),
    val codes: List<String> = emptyList()
)

internal data class MarkingDraft(val batch: MarkingBatch, val pendingPcPin: String? = null) {
    fun append(raw: String): MarkingDraft {
        check(pendingPcPin == null) { "Завершите передачу черновика на ПК." }
        val full = MarkingCode.read(raw)
        val previous = batch.codes.find { it.regionMatches(0, full, 0, 31) }
        if (previous == full) return this
        require(previous == null) { "Для этого КИ уже сохранён другой полный код. Повторно проверьте этикетку." }
        require(batch.codes.size < MarkingCode.MAX_CODES) { "Достигнут предел черновика. Передайте его на ПК." }
        return copy(batch = batch.copy(codes = batch.codes + full))
    }
}
