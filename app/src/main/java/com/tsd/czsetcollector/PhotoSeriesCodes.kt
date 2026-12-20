package com.tsd.czsetcollector

internal class PhotoSeriesCodes {
    private val codes = linkedMapOf<String, String>()

    /** A repeated sighting on different shots is one label; duplicates within a shot are displayed as such. */
    fun record(visible: List<String?>): List<String> {
        val latest = linkedMapOf<String, String>()
        for (raw in visible.filterNotNull()) {
            val code = runCatching { Codes.normalize(raw) }.getOrNull() ?: continue
            val full = MarkingCode.captured(raw)
            if (full != null) latest[code] = full else latest.putIfAbsent(code, code)
        }
        val earlier = codes.filter { (code, value) ->
            code !in latest || (value != code && latest[code] == code)
        }.values.toList()
        for ((code, value) in latest) {
            if (value != code) codes[code] = value else codes.putIfAbsent(code, code)
        }
        return earlier
    }
}
