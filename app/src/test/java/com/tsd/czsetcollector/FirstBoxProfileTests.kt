package com.tsd.czsetcollector

import org.junit.Assert.*
import org.junit.Test

class FirstBoxProfileTests {
    private val box = "04607010740016"
    private val otherBox = "04607010740023"
    private val pack = "04607010740030"
    private val current = OrganizationProfile("7707083893", title = "Первый",
        template = Template(box, mapOf(pack to 1)))
    private val other = current.copy(title = "Другой", template = Template(otherBox, mapOf(pack to 1)))
    private fun code(gtin: String) = "01${gtin}210000000000001"

    @Test fun offersProfileOnlyWhenTheSelectedBoxDoesNotMatch() {
        val profiles = listOf(current, other)
        assertNull(FirstBoxProfile.find(listOf(code(box), code(otherBox)), current, profiles, true))
        assertNull(FirstBoxProfile.find(listOf(code(pack)), current, profiles, true))
        val match = FirstBoxProfile.find(listOf(null, code(otherBox), code(pack)), current, profiles, true)
        assertEquals(FirstBoxProfile(otherBox, listOf(other)), match)
    }

    @Test fun labelsFromAnotherOrganizationWithTheSameTargetGtinRemainAChoice() {
        val sandbox = other.copy(inn = "1234567894", title = "Песочница", environment = "sandbox")
        val match = FirstBoxProfile.find(listOf(code(otherBox)), current, listOf(current, other, sandbox), false)
        assertEquals(listOf(other, sandbox), match?.candidates)
    }

    @Test fun confirmingChangesOnlyTheEmptySessionAndRetainsItsId() {
        val oldJob = Job(inn = current.inn, template = current.template, setCode = code(box),
            children = mutableListOf(code(pack)), status = "LOCAL_READY")
        val initial = SessionAccounting.begin(Snapshot(jobs = mutableListOf(oldJob)), current, 10)
        val oldSession = checkNotNull(SessionAccounting.active(initial))
        val changed = SessionAccounting.changeProfileBeforeFirstBox(initial, oldSession.id, other)
        assertEquals(oldSession.copy(profile = other), SessionAccounting.active(changed))
        assertEquals(initial.jobs, changed.jobs)
        assertEquals(initial.sessions?.jobSessions, changed.sessions?.jobSessions)
        assertEquals(current, SessionAccounting.active(initial)?.profile)
        val opened = CollectionScan.accept(changed, other, code(otherBox)) { true }!!.snapshot
        assertFalse(SessionAccounting.awaitingFirstBox(opened))
        assertThrows(IllegalArgumentException::class.java) {
            SessionAccounting.changeProfileBeforeFirstBox(opened, oldSession.id, current)
        }
    }
}
