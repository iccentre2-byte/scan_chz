package com.tsd.czsetcollector

internal class PhotoSeriesCodes {
    private val codes = linkedSetOf<String>()

    /** A repeated sighting on different shots is one label; duplicates within a shot are displayed as such. */
    fun record(visible: List<String?>): List<String> {
        val latest = visible.mapNotNull { code ->
            code?.let { runCatching { Codes.normalize(it) }.getOrNull() }
        }.toSet()
        val earlier = codes.filterNot { it in latest }
        codes.addAll(latest)
        return earlier
    }
}
