package com.tsd.czsetcollector

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class MarkingDraftTests {
    private val short = "010460701074008521TESTSERIAL001"
    private val compact = "$short\u001d93A+/="
    private val extended = "$short\u001d91ABCD\u001d92" + "test+/AB".repeat(5) + "xy=="
    private val draft = MarkingDraft(MarkingBatch("7707083893", "production"))

    @Test fun preservesBothTailFormatsAndAsciiSeparatorsThroughStorage() {
        for (code in listOf(compact, extended)) {
            val saved = draft.append("]d2$code\r\n")
            assertEquals(listOf(code), saved.batch.codes)
            assertEquals(saved, Gson().fromJson(Gson().toJson(saved), MarkingDraft::class.java))
            assertEquals(short, Codes.normalize(code))
            assertSame(saved, saved.append(code))
        }
    }

    @Test fun rejectsShortCodesAndConflictAndFreezesPendingBatch() {
        for (code in listOf(short, compact.replace("\u001d", ""), extended.dropLast(1))) {
            assertThrows(IllegalArgumentException::class.java) { draft.append(code) }
        }
        assertThrows(IllegalArgumentException::class.java) { draft.append(compact).append(extended) }
        assertThrows(IllegalStateException::class.java) { draft.copy(pendingPcPin = "test").append(compact) }
    }
}
