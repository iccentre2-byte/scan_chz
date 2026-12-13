package com.tsd.czsetcollector

import android.util.AtomicFile
import com.google.gson.Gson
import java.io.File

data class CatalogEntry(
    val id: String,
    val environment: String,
    val inn: String,
    val status: String,
    val setCode: String,
    val children: List<String>,
    val documentId: String?,
    val sources: List<String>? = null,
    val statusRu: String? = null,
    val matchedCodes: List<String>? = null,
) {
    constructor(job: Job) : this(job.id, job.environment, job.inn, job.status, job.setCode, job.children.toList(), job.documentId)

    fun summary() = "${statusRu ?: Labels.status(status)} · ${sources.orEmpty().joinToString()}"
}

data class CatalogSource(val id: String, val label: String, val updated: Double, val count: Int)

data class CatalogPage(
    val items: List<CatalogEntry>, val cursor: String?, val searched: List<String>,
    val revision: String? = null, val total: Int? = null, val devices: List<CatalogSource>? = null,
    val unchanged: Boolean = false, val changed: Boolean = false,
)

internal data class CatalogSnapshot(
    val helperPin: String,
    val revision: String,
    val downloadedAt: Long,
    val devices: List<CatalogSource>,
    val entries: List<CatalogEntry>,
    val format: Int = 1,
) {
    fun markingCodes(): Set<String> = buildSet {
        for (entry in entries) {
            add(entry.setCode)
            addAll(entry.children)
        }
    }

    fun page(raw: List<String>, cursor: String?): CatalogPage {
        val codes = raw.mapNotNull { input ->
            input.trim().replace('␝', '\u001d').takeIf { it.isNotBlank() }?.let {
                if (it.matches(SERIAL)) it else Codes.normalize(it)
            }
        }.distinct()
        val found = entries.asSequence().filter { cursor == null || it.id > cursor }.mapNotNull { entry ->
            if (codes.isEmpty()) return@mapNotNull entry
            val members = sequenceOf(entry.setCode) + entry.children.asSequence()
            val matches = members.flatMap { sequenceOf(it, it.drop(18)) }.filter { it in codes }.toSet()
            if (matches.isEmpty()) null else entry.copy(matchedCodes = codes.filter { it in matches })
        }.take(26).toList()
        return CatalogPage(found.take(25), found.getOrNull(24)?.id?.takeIf { found.size > 25 }, codes)
    }

    companion object { private val SERIAL = Regex("[!-~]{13}") }
}

internal class CatalogFile(path: File) {
    private val file = AtomicFile(path)
    private val json = Gson()

    fun load(): CatalogSnapshot? = synchronized(lock) {
        runCatching {
            file.openRead().bufferedReader().use { json.fromJson(it, CatalogSnapshot::class.java) }
                ?.takeIf { it.format == 1 && it.revision.matches(REVISION) && ordered(it.entries, null) }
        }.getOrNull()
    }

    fun save(snapshot: CatalogSnapshot) = synchronized(lock) {
        val stream = file.startWrite()
        try {
            val writer = stream.bufferedWriter()
            json.toJson(snapshot, writer)
            writer.flush()
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    private companion object { val lock = Any() }
}

private val REVISION = Regex("[a-f0-9]{32}")

private fun ordered(entries: List<CatalogEntry>, cursor: String?): Boolean =
    (cursor == null || entries.firstOrNull()?.id?.let { it > cursor } == true) &&
        entries.zipWithNext().all { (first, second) -> first.id < second.id }

internal fun downloadCatalog(pin: String, previous: CatalogSnapshot?,
                             page: (String?, String?, String?) -> CatalogPage): CatalogSnapshot {
    val before = previous?.takeIf { it.helperPin.equals(pin, true) }
    val first = page(null, null, before?.revision)
    val revision = first.revision?.takeIf { it.matches(REVISION) }
        ?: error("Для локальной копии обновите помощник до версии 1.3.7.")
    val devices = first.devices ?: error("Помощник не прислал список источников.")
    if (first.unchanged) {
        check(before?.revision == revision) { "ПК вернул неизвестную версию общей базы." }
        return checkNotNull(before).copy(devices = devices)
    }
    val count = first.total ?: error("Помощник не прислал размер общей базы.")
    require(count in 0..100_000) { "Размер общей базы превышает лимит устройства." }
    val entries = ArrayList<CatalogEntry>(count)
    var cursor: String? = null
    var current = first
    while (true) {
        check(!current.changed && current.revision == revision) { "База на ПК изменилась во время загрузки. Повторю синхронизацию." }
        check(ordered(current.items, cursor) && entries.size + current.items.size <= count) { "Порядок записей общей базы нарушен." }
        entries.addAll(current.items)
        cursor = current.cursor ?: break
        check(cursor == current.items.lastOrNull()?.id && entries.size < count) { "Не удалось прочитать все страницы базы." }
        current = page(cursor, revision, null)
    }
    check(entries.size == count) { "Полная копия не получена. Сохранена прежняя база." }
    return CatalogSnapshot(pin.lowercase(), revision, System.currentTimeMillis(), devices, entries)
}
