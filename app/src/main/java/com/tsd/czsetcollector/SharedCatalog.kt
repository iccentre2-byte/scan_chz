package com.tsd.czsetcollector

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

data class CatalogPage(val items: List<CatalogEntry>, val cursor: String?, val searched: List<String>)
