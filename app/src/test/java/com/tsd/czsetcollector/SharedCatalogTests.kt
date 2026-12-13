package com.tsd.czsetcollector

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SharedCatalogTests {
    private val revision = "a".repeat(32)
    private val box = "010460701074001621ABCDEFGHIJKLM"
    private val pack = "010460701074001621NOPQRSTUVWXYZ"
    private fun entry(id: String, children: List<String> = emptyList()) =
        CatalogEntry(id, "production", "7707083893", "LOCAL_READY", box, children, null)

    @Test fun searchCanFindPacksFromOtherDevicesWithoutARequest() {
        val foreign = entry("b", listOf(pack)).copy(sources = listOf("Другой ТСД"))
        val copy = CatalogSnapshot("pin", revision, 1L, emptyList(), listOf(entry("a"), foreign))
        val found = copy.page(listOf("]d2$pack\u001d93TAG", "NOPQRSTUVWXYZ"), null)
        assertEquals(listOf("b"), found.items.map { it.id })
        assertEquals(listOf(pack, "NOPQRSTUVWXYZ"), found.items.single().matchedCodes)
        assertEquals(listOf("Другой ТСД"), found.items.single().sources)
        val index = copy.markingCodes()
        assertEquals(CameraCodeState.REJECTED, catalogCameraColor(pack, index))
        assertEquals(CameraCodeState.READ, catalogCameraColor("010460701074001621ZZZZZZZZZZZZZ", index))
        assertEquals(CameraCodeState.UNREAD, catalogCameraColor(pack, null))
        assertEquals(CameraCodeState.UNREAD, catalogCameraColor(null, index))
    }

    @Test fun downloadsEveryPageAndRequiresTheSameRevision() {
        val first = CatalogPage(listOf(entry("a")), "a", emptyList(), revision, 2, emptyList())
        val result = downloadCatalog("pin", null) { after, expected, _ ->
            if (after == null) first else {
                assertEquals(revision, expected)
                CatalogPage(listOf(entry("b")), null, emptyList(), revision)
            }
        }
        assertEquals(listOf("a", "b"), result.entries.map { it.id })
        assertThrows(IllegalStateException::class.java) {
            downloadCatalog("pin", result) { after, _, known ->
                if (after == null) {
                    assertEquals(result.revision, known)
                    first
                } else CatalogPage(emptyList(), null, emptyList(), "b".repeat(32), changed = true)
            }
        }
        assertEquals(2, result.entries.size)
    }
}
