package com.tsd.czsetcollector

internal enum class CameraCodeState { UNREAD, READ, REJECTED }
internal data class CameraObservation(val states: List<CameraCodeState>, val newPacks: Int)

internal data class CameraSession(val template: Template, val environment: String, val sessionId: String?, val currentId: String?,
    val box: String?, val packs: List<String>)

/** Holds one camera batch in memory until the user confirms the complete set. */
internal class CameraCollection(
    private val template: Template,
    private val existingBox: String?,
    existingPacks: List<String>,
    private val previousSetCodes: Set<String> = emptySet(),
) {
    private val originalPacks = existingPacks.toSet()
    private val packs = linkedSetOf<String>().apply { addAll(originalPacks) }
    val fullCodes = linkedMapOf<String, String>()
    var box = existingBox
        private set
    var boxConflict = false
        private set
    var rejectedInFrame = 0
        private set
    val total = template.expected.values.sum()
    val count get() = packs.size
    val hasPendingCodes get() = box != existingBox || packs.size > originalPacks.size
    val isComplete get() = box != null && count == total && !boxConflict

    init {
        require(template.setGtin !in template.expected) {
            "GTIN коробки и пачек совпадают. Используйте поочерёдное сканирование."
        }
    }

    fun observe(rawCodes: List<String?>): CameraObservation {
        val before = count
        val codes = rawCodes.map { raw ->
            raw?.let { try { Codes.normalize(it) } catch (_: IllegalArgumentException) { null } }
        }
        val boxes = codes.filterNotNull().filter { it !in previousSetCodes && it.substring(2, 16) == template.setGtin }.toSet()
        if (box == null && !boxConflict) box = boxes.singleOrNull()
        if (boxes.size > 1 || box != null && boxes.any { it != box }) boxConflict = true

        val counts = packs.groupingBy { it.substring(2, 16) }.eachCount().toMutableMap()
        val seenInFrame = hashSetOf<String>()
        val states = rawCodes.indices.map { index ->
            val code = codes[index]
            when {
                rawCodes[index] == null -> CameraCodeState.UNREAD
                code == null || code in previousSetCodes || !seenInFrame.add(code) -> CameraCodeState.REJECTED
                code == box -> CameraCodeState.READ
                else -> {
                    val gtin = code.substring(2, 16)
                    val max = template.expected[gtin]
                    val alreadyCounted = counts[gtin] ?: 0
                    when {
                        max == null -> CameraCodeState.REJECTED
                        code in packs -> CameraCodeState.READ
                        alreadyCounted >= max -> CameraCodeState.REJECTED
                        box == null || boxConflict -> CameraCodeState.READ
                        else -> {
                            packs.add(code)
                            counts[gtin] = alreadyCounted + 1
                            CameraCodeState.READ
                        }
                    }
                }
            }
        }
        rejectedInFrame = states.count { it == CameraCodeState.REJECTED }
        for (index in codes.indices) {
            val code = codes[index] ?: continue
            if (code !in previousSetCodes && (code == box || code in packs)) {
                rawCodes[index]?.let(MarkingCode::captured)?.let { fullCodes.putIfAbsent(code, it) }
            }
        }
        return CameraObservation(states, count - before)
    }

    fun reset() {
        box = existingBox
        packs.clear()
        packs.addAll(originalPacks)
        fullCodes.clear()
        boxConflict = false
        rejectedInFrame = 0
    }

    fun pendingCodes(): List<String> = listOfNotNull(box.takeIf { existingBox == null }) + (packs - originalPacks)

    fun restore(codes: List<String>, hadBoxConflict: Boolean, full: List<String> = emptyList()) {
        observe(codes + full)
        boxConflict = boxConflict || hadBoxConflict
    }

    fun completeCodes(): List<String>? = if (isComplete) pendingCodes() else null
}
