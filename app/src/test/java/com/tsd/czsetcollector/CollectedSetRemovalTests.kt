package com.tsd.czsetcollector

import org.junit.Assert.*
import org.junit.Test

class CollectedSetRemovalTests {
    private val boxes = "04607010740016"
    private val packs = "04607010740023"
    private val profile = OrganizationProfile("7707083893", title = "Пробный профиль",
        template = Template(boxes, mapOf(packs to 1)))

    private fun code(gtin: String, number: Int) = "01$gtin" + "21" + number.toString().padStart(13, '0')

    private fun queue(): Snapshot {
        val empty = SessionAccounting.begin(Snapshot(), profile, 100)
        val first = CollectionScan.completeCameraBatch(empty, profile, listOf(code(boxes, 1), code(packs, 2))).snapshot
        return CollectionScan.completeCameraBatch(first, profile, listOf(code(boxes, 3), code(packs, 4))).snapshot
    }

    @Test fun deletesTheExactBoxAndDecrementsBothCountsWithoutChangingCurrentSet() {
        val before = CollectionScan.accept(queue(), profile, code(boxes, 5)) { true }!!.snapshot
        val sessionId = SessionAccounting.active(before)!!.id
        val first = before.jobs.first()
        assertEquals(listOf(first), CollectedSetRemoval.matchingBoxes(before, listOf("]d2" + first.setCode + "\u001d93X")))
        assertTrue(CollectedSetRemoval.matchingBoxes(before, first.children).isEmpty())
        assertTrue(CollectedSetRemoval.matchingBoxes(before, listOf(code(boxes, 5))).isEmpty())

        val after = CollectedSetRemoval.remove(before, first, helperConfigured = true, absentOnPc = false)
        assertEquals(listOf(before.jobs.last()), after.jobs)
        assertEquals(2, before.jobs.size)
        assertEquals(1, QueueViews.select(after, QueueView.ALL).jobs.size)
        assertEquals(1, QueueViews.select(after, QueueView.HISTORY, sessionId).jobs.size)
        assertEquals(before.current, after.current)
        assertFalse(after.sessions!!.jobSessions.containsKey(first.id))
        assertEquals(after, QueueBackup.decode(QueueBackup.encode(after)))
    }

    @Test fun anOldOrUnconfirmedTransferNeedsAPcCheckAndSentSetsCannotBeRemoved() {
        val initial = queue()
        val job = initial.jobs.first()
        for (candidate in listOf(job.copy(transferStarted = null), job.copy(transferStarted = true))) {
            val before = initial.copy(jobs = mutableListOf(candidate, initial.jobs.last()))
            assertThrows(IllegalArgumentException::class.java) {
                CollectedSetRemoval.remove(before, candidate, helperConfigured = true, absentOnPc = false)
            }
            assertEquals(1, CollectedSetRemoval.remove(before, candidate, helperConfigured = true, absentOnPc = true).jobs.size)
        }
        val sent = job.copy(uploaded = true, status = "WAITING_SIGNATURE")
        val changed = initial.copy(jobs = mutableListOf(sent, initial.jobs.last()))
        assertThrows(IllegalArgumentException::class.java) {
            CollectedSetRemoval.remove(changed, sent, helperConfigured = true, absentOnPc = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CollectedSetRemoval.remove(changed, job, helperConfigured = false, absentOnPc = true)
        }
    }

    @Test fun relabelKeepsPacksFullCodesAndSessionAndRejectsDuplicates() {
        val before = queue()
        val original = before.jobs.first()
        val packFull = original.children.single() + "\u001d93P+/="
        val source = original.copy(fullCodes = listOf(original.setCode + "\u001d93A+/=", packFull))
        before.jobs[0] = source
        val newFull = code(boxes, 15) + "\u001d93B+/="
        for (invalid in listOf(original.setCode, before.jobs.last().setCode, code(packs, 15))) {
            assertThrows(IllegalArgumentException::class.java) {
                CollectedSetRemoval.replaceBox(before, source, invalid, true, false)
            }
        }
        val changed = CollectedSetRemoval.replaceBox(before, source, newFull, true, false)
        val corrected = changed.jobs.first()
        assertEquals(source.id, corrected.id)
        assertEquals(source.children, corrected.children)
        assertEquals(listOf(packFull, newFull), corrected.fullCodes)
        assertEquals(before.sessions, changed.sessions)
        assertEquals(2, changed.jobs.size)
        assertEquals(changed, QueueBackup.decode(QueueBackup.encode(changed)))

        before.jobs[0] = source.copy(transferStarted = true)
        assertThrows(IllegalArgumentException::class.java) {
            CollectedSetRemoval.replaceBox(before, before.jobs.first(), newFull, true, true)
        }
    }
}
