package com.menis10tec.w2t

import org.junit.Assert.*
import org.junit.Test

class SampleDriveTest {
    @Test fun namesAreScopedAndSafe() {
        val d = SampleDrive()
        assertFalse(d.save("../escape"))
        assertTrue(d.save("  Test  "))
        assertFalse(d.save("test"))
        d.open("trip")
        assertTrue(d.save("Test"))
    }

    @Test fun moveRejectsCyclesAndPreservesClipboard() {
        val d = SampleDrive()
        d.toggleFolderSelection("trip")
        d.cutSelected()
        d.open("trip")
        d.open("maps")
        d.paste()
        assertTrue(d.invalid)
        assertEquals(setOf("trip"), d.clipboard)
        assertNull(d.entries.first { it.id == "trip" }.parent)
    }

    @Test fun batchMoveIsAtomicOnNameCollision() {
        val d = SampleDrive()
        d.open("trip")
        d.selectRange(listOf("route","notes"), emptyList())
        d.cutSelected()
        d.open("maps")
        assertTrue(d.save("Notes.md"))
        d.paste()
        assertEquals(2, d.entries.count { it.id in d.clipboard && it.parent == "trip" })
    }

    @Test fun renameAndMoveKeepContentsAndIdentity() {
        val d = SampleDrive()
        d.open("trip")
        val original = d.children.first { it.id == "route" }
        d.requestRename("route", null)
        assertTrue(d.save("דרך.txt"))
        d.toggleSelection("route")
        d.cutSelected()
        d.open("maps")
        d.paste()
        assertEquals(original.copy(name="דרך.txt", parent="maps"), d.children.first { it.id == "route" })
        assertTrue(d.clipboard.isEmpty())
    }
}
