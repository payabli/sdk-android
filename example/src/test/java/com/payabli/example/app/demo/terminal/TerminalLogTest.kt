package com.payabli.example.app.demo.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalLogTest {
    @Test
    fun `the log starts empty`() {
        assertTrue(TerminalLog().isEmpty)
    }

    @Test
    fun `lines are newest first`() {
        val log = TerminalLog().add("AttestingDevice").add("Ready")

        assertEquals(listOf("Ready", "AttestingDevice"), log.entries)
    }

    @Test
    fun `the log holds exactly its limit without dropping`() {
        var log = TerminalLog()
        repeat(TerminalLog.LIMIT) { log = log.add("line $it") }

        assertEquals(100, log.entries.size)
        assertEquals("line 0", log.entries.last())
    }

    @Test
    fun `past the limit the oldest line is the one dropped`() {
        var log = TerminalLog()
        repeat(101) { log = log.add("line $it") }

        assertEquals(100, log.entries.size)
        assertEquals("line 100", log.entries.first())
        assertEquals("line 1", log.entries.last())
    }

    @Test
    fun `clearing empties the log`() {
        assertTrue(
            TerminalLog()
                .add("Ready")
                .cleared()
                .isEmpty,
        )
    }
}
