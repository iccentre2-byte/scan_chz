package com.tsd.czsetcollector

/** Saved in the same atomic queue and backup as the collected sets. */
data class DeferredBoxRelabel(
    val oldCode: String,
    val newScan: String,
    val inn: String? = null,
    val environment: String? = null,
    val helperPin: String? = null
) {
    val newCode: String get() = Codes.normalize(newScan)

    internal fun validate() {
        require(Codes.normalize(oldCode) == oldCode && newCode != oldCode &&
            newCode.substring(2, 16) == oldCode.substring(2, 16)) { "Коды коробок должны отличаться и иметь одинаковый GTIN." }
        require(newScan == newCode || MarkingCode.captured(newScan) == newScan) { "Повреждён полный код новой этикетки." }
        require((inn == null && environment == null) ||
            (inn != null && Codes.inn(inn) && environment in setOf("production", "sandbox"))) { "Неверная организация в заявке на замену." }
        require(helperPin == null || helperPin.matches(Regex("[a-fA-F0-9]{64}"))) { "Неверный отпечаток помощника в заявке." }
    }

    internal fun matches(job: Job) = job.setCode == oldCode &&
        (inn == null || (job.inn == inn && job.environment == environment))

    internal fun reserves(environment: String) = this.environment == null || this.environment == environment

    internal fun conflicts(other: DeferredBoxRelabel): Boolean =
        (environment == null || other.environment == null || environment == other.environment) &&
            (oldCode in listOf(other.oldCode, other.newCode) || newCode in listOf(other.oldCode, other.newCode))
}
