package com.the412banner.bfe.unpack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnpackScheduleTest {
    private fun job(src: String, dest: String?, alone: Boolean = false) = Claim(listOf("/s/$src"), dest?.let { "/s/$it" }, alone)

    @Test fun `different archives into different folders run together`() {
        assertFalse(UnpackSchedule.conflicts(job("a.zip", "a"), job("b.zip", "b")))
        // A name that only starts the same is another folder.
        assertFalse(UnpackSchedule.conflicts(job("a.zip", "game"), job("b.zip", "game 2")))
    }

    @Test fun `the same archive or folder never runs twice`() {
        assertTrue(UnpackSchedule.conflicts(job("a.zip", "a"), job("a.zip", "b")))
        assertTrue(UnpackSchedule.conflicts(job("a.zip", "x"), job("b.zip", "x")))
        assertTrue(UnpackSchedule.conflicts(job("a.zip", "x"), job("b.zip", "x/sub")))
        assertTrue(UnpackSchedule.conflicts(job("a.zip", "x/sub"), job("b.zip", "x")))
    }

    @Test fun `an archive inside another job's folder waits`() {
        assertTrue(UnpackSchedule.conflicts(job("out/inner.zip", "elsewhere"), job("a.zip", "out")))
        assertTrue(UnpackSchedule.conflicts(job("a.zip", "out"), job("out/inner.zip", "elsewhere")))
        assertFalse(UnpackSchedule.conflicts(job("out/inner.zip", null), job("a.zip", null)))
    }

    @Test fun `the limit holds and the order is kept`() {
        val w = listOf(job("a", "1"), job("b", "2"), job("c", "3"))
        assertEquals(listOf(0, 1), UnpackSchedule.startable(emptyList(), w, 2))
        assertEquals(listOf(0), UnpackSchedule.startable(listOf(job("z", "9")), w, 2))
        assertEquals(emptyList<Int>(), UnpackSchedule.startable(listOf(job("z", "9"), job("y", "8")), w, 2))
        assertEquals(listOf(0), UnpackSchedule.startable(emptyList(), w, 1))
    }

    @Test fun `a blocked job lets unrelated ones pass but not its own kind`() {
        val running = listOf(job("a", "x"))
        val w = listOf(job("b", "x"), job("c", "x"), job("d", "y"))
        assertEquals(listOf(2), UnpackSchedule.startable(running, w, 4))
        assertEquals(listOf(0, 2), UnpackSchedule.startable(emptyList(), w, 4))
    }

    @Test fun `a space-saving unpack runs alone and still gets its turn`() {
        val saver = job("big.7z", "big", alone = true)
        assertEquals(listOf(0), UnpackSchedule.startable(emptyList(), listOf(saver, job("b", "2")), 4))
        // Later jobs don't slip in front of it while it waits.
        assertEquals(emptyList<Int>(), UnpackSchedule.startable(listOf(job("a", "1")), listOf(saver, job("b", "2")), 4))
    }
}
