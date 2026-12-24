package com.payabli.example.app

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The "Activate automatically" switch starts on, and a saved choice outlives the container that made it. */
@RunWith(AndroidJUnit4::class)
class AutomaticActivationSettingPersistenceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun startWithNothingSaved() = forgetTheSavedSwitch()

    @After
    fun leaveNothingSaved() = forgetTheSavedSwitch()

    private fun forgetTheSavedSwitch() {
        val removed =
            context
                .getSharedPreferences("demo-settings", Context.MODE_PRIVATE)
                .edit()
                .remove("activates-automatically")
                .commit()
        assertTrue("the saved switch was not cleared", removed)
    }

    @Test
    fun withNothingSavedAFreshContainerStartsOn() {
        assertTrue(AppContainer(context).automaticActivation.enabled.value)
    }

    @Test
    fun aFreshContainerRestoresTheSavedSwitch() {
        AppContainer(context).automaticActivation.setEnabled(false)
        assertFalse(AppContainer(context).automaticActivation.enabled.value)

        AppContainer(context).automaticActivation.setEnabled(true)
        assertTrue(AppContainer(context).automaticActivation.enabled.value)
    }
}
