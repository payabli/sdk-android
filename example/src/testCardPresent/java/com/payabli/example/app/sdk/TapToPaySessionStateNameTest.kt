package com.payabli.example.app.sdk

import com.payabli.sdk.taptopay.session.TapToPayChargeActivity
import com.payabli.sdk.taptopay.session.TapToPayFailureReason
import com.payabli.sdk.taptopay.session.TapToPaySessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The Log names each SDK session state as the SDK declares it, without its payload. */
class TapToPaySessionStateNameTest {
    @Test
    fun `each session state is named as the SDK declares its case`() {
        val named =
            listOf(
                TapToPaySessionState.Idle,
                TapToPaySessionState.AttestingDevice,
                TapToPaySessionState.FetchingConfig,
                TapToPaySessionState.InitializingReader,
                TapToPaySessionState.Ready,
                TapToPaySessionState.Charging(TapToPayChargeActivity.OPENING),
                TapToPaySessionState.SessionExpired,
                TapToPaySessionState.Reinitializing,
                TapToPaySessionState.PendingActivation("activation-0001"),
                TapToPaySessionState.Failed(TapToPayFailureReason.SERVICE_UNAVAILABLE),
            ).map { it.caseName() }

        assertEquals(
            listOf(
                "Idle",
                "AttestingDevice",
                "FetchingConfig",
                "InitializingReader",
                "Ready",
                "Charging",
                "SessionExpired",
                "Reinitializing",
                "PendingActivation",
                "Failed",
            ),
            named,
        )
    }

    @Test
    fun `a payload does not change the name`() {
        assertEquals(
            listOf("Charging"),
            TapToPayChargeActivity.entries.map { TapToPaySessionState.Charging(it).caseName() }.distinct(),
        )
        assertEquals(
            listOf("Failed"),
            TapToPayFailureReason.entries.map { TapToPaySessionState.Failed(it).caseName() }.distinct(),
        )
    }

    @Test
    fun `a state is logged when its name changes, Ready after a charge included`() {
        assertEquals("Ready", stateNameChange("Charging", TapToPaySessionState.Ready))
        assertEquals("FetchingConfig", stateNameChange("AttestingDevice", TapToPaySessionState.FetchingConfig))
    }

    @Test
    fun `a state whose name is unchanged is not logged again`() {
        assertNull(
            stateNameChange("Charging", TapToPaySessionState.Charging(TapToPayChargeActivity.WAITING_FOR_CARD)),
        )
        assertNull(stateNameChange("Failed", TapToPaySessionState.Failed(TapToPayFailureReason.SESSION_ENDED)))
    }
}
