package com.tsd.czsetcollector

enum class ScanSignal(val spoken:String) {
    OPENED("Набор открыт"), COMPLETED("Набор собран"), DUPLICATE("Дубль")
}

data class CollectionResult(val snapshot:Snapshot,val signal:ScanSignal?,val message:String)

/** Hardware often reports one read through both keyboard and broadcast. Sliding silence prevents a burst of echoes. */
class ScanEchoGuard {
    private val recent=linkedMapOf<String,Long>()
    fun accept(code:String,now:Long):Boolean {
        if(recent.values.any{now<it})recent.clear()
        val previous=recent.remove(code)
        val echo=previous!=null && now-previous<700
        recent[code]=now
        recent.entries.removeAll{now-it.value>=700}
        while(recent.size>64)recent.remove(recent.keys.first())
        return !echo
    }
}

/** No input mutation. A state-changing result is returned only after its complete snapshot has been saved. */
object CollectionScan {
    fun accept(before:Snapshot,profile:OrganizationProfile,code:String,full:String?=null,save:(Snapshot)->Boolean):CollectionResult? {
        require(Codes.normalize(code)==code){"Некорректный код маркировки"}
        require(full == null || MarkingCode.captured(full) == full && full.startsWith(code))
        val used=before.jobs.firstOrNull {
            it.reservesCodes(profile.environment) && (it.setCode==code || code in it.children)
        }
        return accept(before, profile, code, full, used, save)
    }

    fun reservedCodes(before: Snapshot, environment: String): Set<String> = buildSet {
        for (request in before.deferredRelabels.orEmpty()) {
            if (request.reserves(environment)) add(request.newCode)
        }
        for (job in before.jobs) {
            if (!job.reservesCodes(environment)) continue
            add(job.setCode)
            addAll(job.children)
        }
    }

    private fun Job.reservesCodes(environment: String) = status != "CANCELLED_LOCAL" && this.environment == environment

    fun completeCameraBatch(before: Snapshot, profile: OrganizationProfile, codes: List<String>,
        fullCodes: Map<String, String> = emptyMap()): CollectionResult {
        val current = before.current
        val remaining = profile.template.expected.values.sum() - (current?.children?.size ?: 0)
        val expected = remaining + if (current == null) 1 else 0
        val requested = codes.toSet()
        require(remaining > 0 && codes.size == expected && requested.size == expected) {
            "Сканируйте коробку и все оставшиеся пачки одного набора."
        }
        val used = mutableMapOf<String, Job>()
        for (job in before.jobs) {
            if (!job.reservesCodes(profile.environment)) continue
            if (job.setCode in requested) used.putIfAbsent(job.setCode, job)
            for (child in job.children) {
                if (child in requested) used.putIfAbsent(child, job)
            }
        }
        val enriched = current?.let { job ->
            (listOf(job.setCode) + job.children).fold(job) { item, code -> item.withFullCode(fullCodes[code]) }
        }
        var staged = before.copy(current = enriched)
        var result: CollectionResult? = null
        for (code in codes) {
            require(Codes.normalize(code) == code) { "Некорректный код маркировки" }
            val step = checkNotNull(accept(staged, profile, code, fullCodes[code], used[code]) { true })
            require(step.signal != ScanSignal.DUPLICATE) { step.message }
            staged = step.snapshot
            result = step
        }
        require(result?.signal == ScanSignal.COMPLETED && staged.jobs.size == before.jobs.size + 1) {
            "Проверьте количество пачек каждого вида."
        }
        return checkNotNull(result)
    }

    private fun accept(
        before: Snapshot,
        profile: OrganizationProfile,
        code: String,
        full: String?,
        used: Job?,
        save: (Snapshot) -> Boolean,
    ): CollectionResult? {
        val current=before.current
        require(current==null || WorkSession.matches(profile,current)){"Состав незавершённого набора не соответствует рабочему профилю"}
        if (before.deferredRelabels.orEmpty().any { it.reserves(profile.environment) && code == it.newCode }) {
            return CollectionResult(before, ScanSignal.DUPLICATE, "Этот код коробки уже указан в отложенной замене.")
        }
        val duplicate=when {
            used?.setCode==code -> "Дубль: этот набор уже собран. Повторно не добавлен."
            used!=null -> "Дубль: эта пачка уже в собранном наборе. Повторно не добавлена."
            current?.setCode==code -> "Дубль: этот набор уже открыт. Продолжайте сканировать пачки."
            current!=null && code in current.children -> "Дубль: эта пачка уже в текущем наборе. Повторно не добавлена."
            else -> null
        }
        if (duplicate != null) {
            val target = used ?: current
            val enriched = target?.takeIf { !it.uploaded && it.transferStarted != true }?.withFullCode(full)
            if (enriched == null || enriched === target) return CollectionResult(before, ScanSignal.DUPLICATE, duplicate)
            val next = if (used == null) before.copy(current = enriched)
                else before.copy(jobs = before.jobs.map { if (it.id == enriched.id) enriched else it }.toMutableList())
            return if (save(next)) CollectionResult(next, ScanSignal.DUPLICATE, duplicate) else null
        }
        require(SessionAccounting.ready(before)){"Сначала нажмите «Начать новую сессию»"}
        val next:Snapshot
        val signal:ScanSignal?
        val message:String
        if(current==null) {
            require(code.substring(2,16)==profile.template.setGtin){"Сначала сканируйте код НАБОРА с GTIN ${profile.template.setGtin}"}
            next=SessionAccounting.attachCurrent(before.copy(current=Job(environment=profile.environment,inn=profile.inn,pg=profile.pg,
                template=profile.template,setCode=code).withFullCode(full),jobs=before.jobs.toMutableList()))
            signal=ScanSignal.OPENED
            message="Набор открыт. Сканируйте пачки."
        } else {
            val gtin=code.substring(2,16);val expected=current.template.expected[gtin]?:0
            require(expected>0){"Этого GTIN нет в составе шаблона: $gtin"}
            require(current.children.count{it.substring(2,16)==gtin}<expected){"По GTIN $gtin уже набрано нужное количество"}
            val changed=current.copy(children=(current.children+code).toMutableList(), transferStarted=false).withFullCode(full)
            if(changed.children.size==changed.template.expected.values.sum()) {
                changed.status="LOCAL_READY"
                next=before.copy(current=null,jobs=(before.jobs+changed).toMutableList())
                signal=ScanSignal.COMPLETED
                message="Набор собран и сохранён на ТСД. Сканируйте следующий набор."
            } else {
                next=before.copy(current=changed,jobs=before.jobs.toMutableList())
                signal=null
                message="Пачка сохранена: ${changed.children.size} / ${changed.template.expected.values.sum()}."
            }
        }
        return if(save(next))CollectionResult(next,signal,message)else null
    }
}
