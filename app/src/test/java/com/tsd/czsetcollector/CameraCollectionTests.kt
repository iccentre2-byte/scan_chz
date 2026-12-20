package com.tsd.czsetcollector

import org.junit.Assert.*
import org.junit.Test

class CameraCollectionTests {
    private val boxGtin = "04607010740016"
    private val packGtin = "04607010740023"
    private val box = code(boxGtin, 1)
    private val pack = code(packGtin, 2)
    private val extra = code(packGtin, 3)
    private fun code(gtin: String, serial: Int) = "01${gtin}21${serial.toString().padStart(13, '0')}"

    @Test fun fullPhotoReadsAreKeptForAcceptedMembersOnly() {
        val template=Template(boxGtin,mapOf(packGtin to 1))
        val series=PhotoSeriesCodes()
        val fullBox=box+"\u001d93A+/="
        val fullPack=pack+"\u001d93B+/="
        series.record(listOf(fullPack))
        val last=listOf(fullBox,pack,extra+"\u001d93C+/=")
        val scan=CameraCollection(template,null,emptyList())
        scan.observe(last+series.record(last))
        assertEquals(listOf(box,pack),scan.completeCodes())
        assertEquals(mapOf(box to fullBox,pack to fullPack),scan.fullCodes)
        val restored=CameraCollection(template,null,emptyList())
        restored.restore(scan.pendingCodes(),false,scan.fullCodes.values.toList())
        val profile=OrganizationProfile("7707083893",template=template)
        val started=SessionAccounting.begin(Snapshot(),profile,1700000000000L)
        val result=CollectionScan.completeCameraBatch(started,profile,restored.completeCodes()!!,restored.fullCodes)
        assertEquals(listOf(fullBox,fullPack),result.snapshot.jobs.single().fullCodes)
    }

    @Test fun oneFrameAcceptsBoxAndPacksAndMarksOnlySurplusPacksRed() {
        val collection = CameraCollection(Template(boxGtin, mapOf(packGtin to 1)), null, emptyList())
        val observed = collection.observe(listOf(pack + "\u001d93abc", box, extra, null))
        assertEquals(listOf(CameraCodeState.READ, CameraCodeState.READ, CameraCodeState.REJECTED, CameraCodeState.UNREAD), observed.states)
        assertEquals(1, observed.newPacks)
        assertEquals(1, collection.count)
        assertEquals(listOf(box, pack), collection.completeCodes())
        val repeated = collection.observe(listOf(extra, pack))
        assertEquals(listOf(CameraCodeState.REJECTED, CameraCodeState.READ), repeated.states)
        assertEquals(0, repeated.newPacks)
    }

    @Test fun readsAcrossFramesWithoutCountingTheSameSerialTwice() {
        val collection = CameraCollection(Template(boxGtin, mapOf(packGtin to 2)), null, emptyList())
        assertEquals(0, collection.observe(listOf(pack)).newPacks)
        assertEquals(0, collection.count)
        assertEquals(1, collection.observe(listOf(box, pack, pack)).newPacks)
        assertEquals(1, collection.count)
        assertNull(collection.completeCodes())
        assertEquals(1, collection.rejectedInFrame)
        assertEquals(1, collection.observe(listOf(extra, pack)).newPacks)
        assertEquals(listOf(box, pack, extra), collection.completeCodes())
    }

    @Test fun anotherBoxPreventsSavingAndResetKeepsPreviouslySavedPacks() {
        val collection = CameraCollection(Template(boxGtin, mapOf(packGtin to 2)), box, listOf(pack))
        collection.observe(listOf(extra, code(boxGtin, 4)))
        assertTrue(collection.boxConflict)
        assertNull(collection.completeCodes())
        assertEquals(1, collection.count)
        collection.reset()
        collection.observe(listOf(extra))
        assertEquals(listOf(extra), collection.completeCodes())
    }

    @Test fun photoSeriesCombinesPacksSeenBeforeTheBoxAndDeduplicatesAcrossShots() {
        val series = PhotoSeriesCodes()
        val collection = CameraCollection(Template(boxGtin, mapOf(packGtin to 2)), null, emptyList())
        assertTrue(series.record(listOf("]d2" + pack, "not a code")).isEmpty())
        assertEquals(listOf(pack), series.record(listOf(extra)))
        val last = listOf(box, pack + "\u001d93abc", pack)
        val observed = collection.observe(last + series.record(last))
        assertEquals(listOf(CameraCodeState.READ, CameraCodeState.READ, CameraCodeState.REJECTED),
            observed.states.take(last.size))
        assertEquals(2, observed.newPacks)
        assertEquals(listOf(box, pack, extra), collection.completeCodes())
    }

    @Test fun differentBoxesInOnePhotoSeriesBlockCompletion() {
        val series = PhotoSeriesCodes()
        series.record(listOf(code(boxGtin, 4)))
        val last = listOf(box, pack)
        val collection = CameraCollection(Template(boxGtin, mapOf(packGtin to 1)), null, emptyList())
        collection.observe(last + series.record(last))
        assertTrue(collection.boxConflict)
        assertNull(collection.completeCodes())
    }

    @Test fun combinesPacksScatteredAcrossFiveShotsAndCountsEachSerialOnce() {
        val second = code(packGtin, 5)
        val third = code(packGtin, 6)
        val fourth = code(packGtin, 7)
        val fifth = code(packGtin, 8)
        val series = PhotoSeriesCodes()
        series.record(listOf(pack))
        series.record(listOf(pack, second))
        series.record(listOf(third))
        series.record(listOf(fourth, second))
        val last = listOf(box, fifth, pack)
        val collection = CameraCollection(Template(boxGtin, mapOf(packGtin to 5)), null, emptyList())
        val result = collection.observe(last + series.record(last))
        assertEquals(5, result.newPacks)
        assertEquals(setOf(box, pack, second, third, fourth, fifth), collection.completeCodes()?.toSet())
    }

    @Test fun completeBatchProducesOneJobAndLeavesExistingQueueUntouchedOnFailure() {
        val profile = OrganizationProfile("7707083893", template = Template(boxGtin, mapOf(packGtin to 1)))
        val before = SessionAccounting.begin(Snapshot(), profile, 1700000000000L)
        val result = CollectionScan.completeCameraBatch(before, profile, listOf(box, pack))
        assertEquals(listOf(pack), result.snapshot.jobs.single().children)
        assertTrue(SessionAccounting.belongs(result.snapshot, result.snapshot.jobs.single(), SessionAccounting.active(before)!!.id))
        assertTrue(before.jobs.isEmpty())
        assertNull(before.current)

        try {
            CollectionScan.completeCameraBatch(result.snapshot, profile, listOf(code(boxGtin, 5), pack))
            fail("Duplicate pack was accepted")
        } catch (exception: IllegalArgumentException) {
            assertTrue(exception.message.orEmpty().contains("Дубль"))
        }
        assertNull(result.snapshot.current)
        assertEquals(box, result.snapshot.jobs.single().setCode)
    }

    @Test fun previousBoxCannotOpenAgainWhileNextBoxAndPacksAreAccepted() {
        val nextBox = code(boxGtin, 7)
        val collection = CameraCollection(Template(boxGtin, mapOf(packGtin to 1)), null, emptyList(), setOf(box, pack))
        val repeated = collection.observe(listOf(box, pack))
        assertEquals(listOf(CameraCodeState.REJECTED, CameraCodeState.REJECTED), repeated.states)
        assertEquals(0, repeated.newPacks)
        assertNull(collection.box)
        collection.observe(listOf(box, nextBox, pack, extra))
        assertFalse(collection.boxConflict)
        assertEquals(listOf(nextBox, extra), collection.completeCodes())
    }

    @Test fun previouslyCollectedCodesStaySilentInWorkMode() {
        val profile = OrganizationProfile("7707083893", template = Template(boxGtin, mapOf(packGtin to 1)))
        val old = Job(environment = "production", setCode = box, children = mutableListOf(pack), status = "LOCAL_READY")
        val cancelled = old.copy(setCode = code(boxGtin, 9), status = "CANCELLED_LOCAL")
        val sandbox = old.copy(environment = "sandbox", setCode = code(boxGtin, 8))
        val used = CollectionScan.reservedCodes(Snapshot(jobs = mutableListOf(old, cancelled, sandbox)), profile.environment)
        assertEquals(setOf(box, pack), used)
        val current = CameraCollection(profile.template, null, emptyList(), used)
        val nextBox = code(boxGtin, 5)
        val observation = current.observe(listOf(nextBox, pack, extra))
        assertEquals(listOf(CameraCodeState.READ, CameraCodeState.REJECTED, CameraCodeState.READ), observation.states)
        assertEquals(1, observation.newPacks)
        assertEquals(listOf(nextBox, extra), current.completeCodes())
    }

    @Test fun overlappingCropCoordinatesMapToTheRotatedPreviewAtEveryOrientation() {
        fun offset(rotation: Int) = rotatedCropOffset(10, 20, 410, 320, 40, 70, 310, 290, rotation)
        assertEquals(30 to 50, offset(0))
        assertEquals(30 to 30, offset(90))
        assertEquals(100 to 30, offset(180))
        assertEquals(50 to 100, offset(270))
    }
}
