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
}
