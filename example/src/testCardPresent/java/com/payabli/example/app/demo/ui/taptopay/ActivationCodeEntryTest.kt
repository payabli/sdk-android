package com.payabli.example.app.demo.ui.taptopay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The six digits the activation sheet's one field holds, however they arrive. */
class ActivationCodeEntryTest {
    @Test
    fun `only digits are kept`() {
        assertEquals("123456", ActivationCodeEntry.of("12 3-456").digits)
    }

    @Test
    fun `leading zeros are kept`() {
        assertEquals("000001", ActivationCodeEntry.of("000001").digits)
    }

    @Test
    fun `a paste longer than six keeps the first six`() {
        assertEquals("123456", ActivationCodeEntry.of("1234567").digits)
    }

    @Test
    fun `digits from other scripts are not kept`() {
        assertEquals("456", ActivationCodeEntry.of("١٢٣456").digits)
    }

    @Test
    fun `the entry is complete only at six digits`() {
        assertFalse(ActivationCodeEntry.of("").isComplete)
        assertFalse(ActivationCodeEntry.of("12345").isComplete)
        assertTrue(ActivationCodeEntry.of("123456").isComplete)
    }

    @Test
    fun `each box shows its digit and the rest are empty`() {
        val entry = ActivationCodeEntry.of("012")

        assertEquals(listOf('0', '1', '2', null, null, null), (0 until ActivationCodeEntry.LENGTH).map(entry::digitAt))
    }

    @Test
    fun `only six digits and nothing else is a code`() {
        assertTrue(ActivationCodeEntry.isCode("012345"))
        assertFalse(ActivationCodeEntry.isCode("12345"))
        assertFalse(ActivationCodeEntry.isCode("1234567"))
        assertFalse(ActivationCodeEntry.isCode("12-3456"))
        assertFalse(ActivationCodeEntry.isCode(" 123456"))
        assertFalse(ActivationCodeEntry.isCode("١٢٣٤٥٦"))
    }

    @Test
    fun `a code from elsewhere is taken only as it stands`() {
        assertEquals("012345", ActivationCodeEntry.exactly("012345")?.digits)
        assertNull(ActivationCodeEntry.exactly("1234567"))
        assertNull(ActivationCodeEntry.exactly("12-3456"))
        assertNull(ActivationCodeEntry.exactly(" 123456"))
        assertNull(ActivationCodeEntry.exactly("12345"))
    }

    @Test
    fun `the description never carries the digits`() {
        assertFalse(ActivationCodeEntry.of("987654").toString().contains("987654"))
    }
}
