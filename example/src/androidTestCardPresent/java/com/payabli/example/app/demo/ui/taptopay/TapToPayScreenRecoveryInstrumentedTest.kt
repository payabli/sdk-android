package com.payabli.example.app.demo.ui.taptopay

import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.payabli.example.app.demo.config.DemoConfiguration
import com.payabli.example.app.demo.config.TokenHostDefaults
import com.payabli.example.app.demo.config.TokenHostResolver
import com.payabli.example.app.demo.terminal.TerminalAction
import com.payabli.example.app.demo.terminal.TerminalFailureReason
import com.payabli.example.app.demo.terminal.TerminalSessionState
import com.payabli.example.app.demo.ui.theme.PayabliDemoTheme
import com.payabli.example.app.sdk.DemoEnvironment
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What steps 2 and 3 offer while the screen offers Recovery.
 *
 * Whether Recovery applies is a pure function, covered on the JVM. What is covered here is what the screen does
 * with it: the full setup is the way forward, so neither the setup button nor Activate is offered beside it, and
 * the token check, which is a diagnostic, stays.
 * Each case is asserted beside the one where the same step does offer its control, since only the pair shows the
 * control was hidden by Recovery and not by the step's status.
 *
 * "Set up the terminal" and "Activate this device" are also the steps' titles, so a control is matched by its
 * text and its click action, which a title does not have.
 */
@RunWith(AndroidJUnit4::class)
class TapToPayScreenRecoveryInstrumentedTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun anExpiredSessionOffersTheFullSetupAndNotTheSetupButton() {
        show(state().copy(session = TerminalSessionState.SessionExpired))

        compose.onAllNodes(control(RUN_FULL_SETUP)).assertCountEquals(1)
        compose.onAllNodes(control(SET_UP)).assertCountEquals(0)
    }

    @Test
    fun recoveryKeepsTheTokenCheck() {
        // A diagnostic, not a way forward: an errored session is when the token server is worth asking about, and
        // the iOS sample keeps it in step 2 whatever the next action is.
        show(
            state().copy(
                session = TerminalSessionState.Error,
                failureReason = TerminalFailureReason.ServiceUnavailable,
            ),
        )

        compose.onAllNodes(control(RUN_FULL_SETUP)).assertCountEquals(1)
        compose.onAllNodes(control(CHECK_TOKEN)).assertCountEquals(1)
    }

    @Test
    fun aRefusedSessionOffersTheSetupButtonAndNoRecovery() {
        // The same failed step 2, for a reason no setup repairs, so Recovery does not apply.
        show(
            state().copy(
                session = TerminalSessionState.Error,
                failureReason = TerminalFailureReason.ConfigurationRejected,
            ),
        )

        compose.onAllNodes(control(SET_UP)).assertCountEquals(1)
        compose.onAllNodes(control(RUN_FULL_SETUP)).assertCountEquals(0)
    }

    @Test
    fun anActivationWhoseSetupErroredDoesNotOfferActivateBesideRecovery() {
        // The setup an accepted code runs fails while the activation still holds the screen: step 3 is working,
        // which shows its content, and the errored session is one Recovery repairs.
        show(
            state().copy(
                session = TerminalSessionState.Error,
                failureReason = TerminalFailureReason.ServiceUnavailable,
                workingAction = TerminalAction.Activate,
            ),
        )

        compose.onAllNodes(control(RUN_FULL_SETUP)).assertCountEquals(1)
        compose.onAllNodes(control(ACTIVATE)).assertCountEquals(0)
    }

    @Test
    fun aDeviceAwaitingActivationOffersActivateAndNoRecovery() {
        show(state().copy(session = TerminalSessionState.PendingActivation))

        compose.onAllNodes(control(ACTIVATE)).assertCountEquals(1)
        compose.onAllNodes(control(RUN_FULL_SETUP)).assertCountEquals(0)
    }

    @Test
    fun aChargeThatMayHaveGoneThroughStillSaysSoWhileTheSessionIsRecovered() {
        // A charge that fails can also stop the session. Step 4 is then blocked, which hides its controls, and
        // the warning about the payment it names must not go with them.
        show(
            state().copy(
                session = TerminalSessionState.SessionExpired,
                chargeFailure = "✗ $WARNING",
                chargeWarns = true,
            ),
        )

        compose.onAllNodes(control(RUN_FULL_SETUP)).assertCountEquals(1)
        compose.onAllNodes(hasText(WARNING, substring = true)).assertCountEquals(1)
    }

    @Test
    fun aPlainChargeFailureIsNotShownUnderABlockedStep() {
        // The pair to the warning: a declined charge says nothing a blocked step needs, so it stays hidden.
        show(
            state().copy(
                session = TerminalSessionState.SessionExpired,
                chargeFailure = "✗ $DECLINED",
                chargeWarns = false,
            ),
        )

        compose.onAllNodes(hasText(DECLINED, substring = true)).assertCountEquals(0)
    }

    private fun control(text: String): SemanticsMatcher = hasText(text) and hasClickAction()

    private fun show(state: TapToPayUiState) {
        compose.setContent {
            PayabliDemoTheme {
                TapToPayScreen(state = state, actions = TapToPayActions.none())
            }
        }
    }

    /** A device whose check passed, as the screen's preview builds it. */
    private fun state(): TapToPayUiState =
        TapToPayUiState(
            configuration = DemoConfiguration("test6", "com.payabli.example.app", "", DemoEnvironment.SANDBOX, true),
            tokenServer =
                TokenHostResolver.resolve(
                    launchOverride = null,
                    buildSettingHost = "",
                    isEmulator = true,
                    defaults = TokenHostDefaults.fromBuildConfig(),
                ),
        )

    private companion object {
        const val SET_UP = "Set up the terminal"
        const val ACTIVATE = "Activate this device"
        const val RUN_FULL_SETUP = "Run full setup"
        const val CHECK_TOKEN = "Check token endpoint"
        const val WARNING = "This payment may have gone through. Check before charging again."
        const val DECLINED = "The payment was declined."
    }
}
