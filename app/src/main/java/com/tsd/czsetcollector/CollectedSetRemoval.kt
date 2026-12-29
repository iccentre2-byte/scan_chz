package com.tsd.czsetcollector

internal object CollectedSetRemoval {
    fun matchingBoxes(before: Snapshot, rawCodes: List<String>): List<Job> {
        val boxes = rawCodes.mapNotNull { runCatching { Codes.normalize(it) }.getOrNull() }.toSet()
        return before.jobs.filter { it.setCode in boxes }
    }

    fun canRemove(job: Job): Boolean =
        job.status == "LOCAL_READY" && !job.uploaded && job.documentId == null

    fun requiresPcCheck(job: Job, helperConfigured: Boolean): Boolean =
        job.transferStarted == true || job.transferStarted == null && helperConfigured

    fun remove(before: Snapshot, selected: Job, helperConfigured: Boolean, absentOnPc: Boolean): Snapshot {
        val actual = before.jobs.singleOrNull { it.id == selected.id }
        require(actual == selected && canRemove(selected)) { "Набор изменился или уже передан на ПК." }
        require(!requiresPcCheck(selected, helperConfigured) || absentOnPc) { "Нужно подтвердить отсутствие набора на ПК." }
        return before.copy(jobs = before.jobs.filterNot { it.id == selected.id }.toMutableList(),
            sessions = before.sessions?.let { it.copy(jobSessions = it.jobSessions - selected.id) })
    }

    fun replaceBox(before: Snapshot, selected: Job, raw: String, helperConfigured: Boolean, absentOnPc: Boolean): Snapshot {
        val actual = before.jobs.singleOrNull { it.id == selected.id }
        require(actual == selected && canRemove(selected) && selected.transferStarted != true) {
            "Для замены нужен набор, передача которого на ПК ещё не начиналась."
        }
        require(!requiresPcCheck(selected, helperConfigured) || absentOnPc) { "Нужно подтвердить отсутствие набора на ПК." }
        val code = validateNewBox(before, selected, raw)
        val full = selected.fullCodes.orEmpty().filterNot { it.startsWith(selected.setCode) } +
            listOfNotNull(MarkingCode.captured(raw))
        val changed = selected.copy(setCode = code, fullCodes = full.takeIf { it.isNotEmpty() }, fullCodesOnPc = null,
            transferStarted = false)
        return before.copy(jobs = before.jobs.map { if (it.id == selected.id) changed else it }.toMutableList())
    }

    fun validateNewBox(before: Snapshot, selected: Job, raw: String): String {
        val code = Codes.normalize(raw)
        require(code != selected.setCode) { "Считайте новую этикетку коробки." }
        require(code.substring(2, 16) == selected.template.setGtin) { "GTIN новой этикетки должен совпадать с GTIN набора." }
        require(code !in CollectionScan.reservedCodes(before, selected.environment)) { "Новый код уже используется на ТСД." }
        val current = before.current
        require(current == null || current.environment != selected.environment ||
            code != current.setCode && code !in current.children) { "Код уже используется в открытом наборе." }
        return code
    }
}
