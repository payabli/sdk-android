package com.payabli.example.app.demo.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The "Activate automatically" switch: on unless turned off, and every change saved. */
class AutomaticActivationSettingTest {
    @Test
    fun `it starts on`() {
        assertTrue(AutomaticActivationSetting().enabled.value)
    }

    @Test
    fun `it starts from the saved choice`() {
        assertFalse(AutomaticActivationSetting(initial = false).enabled.value)
    }

    @Test
    fun `each change is published and saved`() {
        val saved = mutableListOf<Boolean>()
        val setting = AutomaticActivationSetting(initial = true, save = { saved += it })

        setting.setEnabled(false)
        assertFalse(setting.enabled.value)
        setting.setEnabled(true)

        assertTrue(setting.enabled.value)
        assertEquals(listOf(false, true), saved)
    }
}
