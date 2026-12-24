package com.payabli.example.app.sdk

import com.payabli.example.app.demo.terminal.sdkCaseName
import com.payabli.sdk.taptopay.session.TapToPayChargeActivity
import com.payabli.sdk.taptopay.session.TapToPayFailureReason
import com.payabli.sdk.taptopay.session.TapToPaySessionState
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The demo controller names its states as the SDK names the states they stand in for, which it writes by hand
 * because `main` sees no SDK type. Each copy was checked only against its own literals, so a case the SDK renamed
 * left the demo's Log saying the old name with every test green. This compares the two.
 */
class DemoStateNamesMatchTheSdkTest {
    @Test
    fun `every SDK state reads the same name in the demo as in the real terminal`() {
        val states =
            listOf(
                TapToPaySessionState.Idle,
                TapToPaySessionState.AttestingDevice,
                TapToPaySessionState.FetchingConfig,
                TapToPaySessionState.InitializingReader,
                TapToPaySessionState.Ready,
                TapToPaySessionState.SessionExpired,
                TapToPaySessionState.Reinitializing,
                TapToPaySessionState.PendingActivation("activation-0001"),
            ) + TapToPayChargeActivity.entries.map { TapToPaySessionState.Charging(it) } +
                TapToPayFailureReason.entries.map { TapToPaySessionState.Failed(it) }

        states.forEach { state ->
            assertEquals(state.toString(), state.caseName(), state.asTerminalState().sdkCaseName)
        }
    }
}
