package com.payabli.example.app.demo.ui.taptopay

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteractionCollection
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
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
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What each step offers and says: beside Recovery, steps 2 and 3 offer neither the setup button nor Activate, and a
 * finished step keeps its ✓ line. Each case sits beside its pair, so the pair shows what decided it.
 * A control is matched by its text and its click action, because the steps' titles share those texts.
 */
@RunWith(AndroidJUnit4::class)
class TapToPayScreenInstrumentedTest {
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
        // A diagnostic rather than a way forward, and an errored session is when the token server is worth asking.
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
    fun aSessionErroredForAnyReasonOffersTheFullSetupAndNotTheSetupButton() {
        // A refused reader included: its setup step reads done and its charge step cannot charge, so without
        // Recovery nothing on screen starts a setup.
        var shown by mutableStateOf(state())
        compose.setContent {
            PayabliDemoTheme {
                TapToPayScreen(state = shown, actions = TapToPayActions.none())
            }
        }
        (TerminalFailureReason.entries + null).forEach { reason ->
            shown = state().copy(session = TerminalSessionState.Error, failureReason = reason)
            compose.waitForIdle()

            assertEquals("$reason", 1, compose.onAllNodes(control(RUN_FULL_SETUP) and isEnabled()).count())
            assertEquals("$reason", 0, compose.onAllNodes(control(SET_UP)).count())
            // Nor does step 4 send anyone to the setup button it hides.
            assertEquals("$reason", 0, compose.onAllNodes(hasText(SET_UP_FIRST, substring = true)).count())
        }
    }

    @Test
    fun everyStoppedSessionOffersAControlThatMovesItOn() {
        // With the device check passed and no action running, something has to be pressable. A charge under way
        // is left out, since it disables Charge until the session leaves it.
        var shown by mutableStateOf(state())
        compose.setContent {
            PayabliDemoTheme {
                TapToPayScreen(state = shown, actions = TapToPayActions.none())
            }
        }
        val wrong = mutableListOf<String>()
        TerminalSessionState.entries.filterNot { it.isCharging }.forEach { session ->
            val reasons =
                if (session ==
                    TerminalSessionState.Error
                ) {
                    TerminalFailureReason.entries + null
                } else {
                    listOf(null)
                }
            reasons.forEach { reason ->
                (0 until (1 shl outcomes.size)).forEach { bits ->
                    val base =
                        state().copy(
                            session = session,
                            isReady = session == TerminalSessionState.Ready,
                            failureReason = reason,
                        )
                    shown =
                        outcomes.withIndex().fold(base) { it, (bit, record) ->
                            if (bits shr bit and 1 == 1) record(it) else it
                        }
                    compose.waitForIdle()

                    val cell = "$session $reason outcomes=$bits"
                    // Shows the state reached the screen: Recovery is there exactly while the session is stopped.
                    val recovers = compose.onAllNodes(control(RUN_FULL_SETUP)).count() == 1
                    if (recovers != (session in STOPPED)) wrong += "$cell recovery=$recovers"
                    val pressable = FORWARD.sumOf { compose.onAllNodes(control(it) and isEnabled()).count() }
                    if (pressable == 0) wrong += "$cell nothing to press"
                }
            }
        }

        assertEquals(emptyList<String>(), wrong)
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
    fun aDeviceAskedForACodeAgainOffersActivateAndDoesNotSayItIsActivated() {
        // An earlier activation succeeded, and the device is now waiting for a code again.
        show(
            state().copy(
                session = TerminalSessionState.PendingActivation,
                activated = true,
                activationLine = DEVICE_ACTIVATED,
            ),
        )

        compose.onAllNodes(control(ACTIVATE)).assertCountEquals(1)
        compose.onAllNodes(hasText(DEVICE_ACTIVATED)).assertCountEquals(0)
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

    @Test
    fun aReadyReaderSaysSoUnderTheFinishedSetupStep() {
        show(state().copy(session = TerminalSessionState.Ready, setupLine = READER_READY))

        compose.onAllNodes(hasText(READER_READY)).assertCountEquals(1)
    }

    @Test
    fun aDeviceAwaitingActivationDoesNotSayItsReaderIsReady() {
        // The pair to the ready reader: the same finished step 2 and line, while the session still owes a code.
        show(state().copy(session = TerminalSessionState.PendingActivation, setupLine = READER_READY))

        compose.onAllNodes(hasText(READER_READY)).assertCountEquals(0)
    }

    @Test
    fun aRefusedReaderDoesNotSayItWasReadyAfterAGoodSetup() {
        // Step 2 reads done for a refused reader, and the line the setup left before the refusal is no longer true.
        show(
            state().copy(
                session = TerminalSessionState.Error,
                failureReason = TerminalFailureReason.DeviceIneligible,
                setupLine = READER_READY,
            ),
        )

        compose.onAllNodes(hasText(READER_READY)).assertCountEquals(0)
    }

    @Test
    fun anActivationWhoseSetupErroredDoesNotSayTheReaderIsReady() {
        // Step 2 reads done while the activation runs, and the setup it chains has already left the session errored.
        show(
            state().copy(
                session = TerminalSessionState.Error,
                failureReason = TerminalFailureReason.ServiceUnavailable,
                workingAction = TerminalAction.Activate,
                setupLine = READER_READY,
            ),
        )

        compose.onAllNodes(hasText(READER_READY)).assertCountEquals(0)
    }

    @Test
    fun anActivatedDeviceSaysSoUnderTheFinishedActivationStep() {
        show(
            state().copy(
                session = TerminalSessionState.Ready,
                setupLine = READER_READY,
                activated = true,
                activationLine = DEVICE_ACTIVATED,
            ),
        )

        compose.onAllNodes(hasText(DEVICE_ACTIVATED)).assertCountEquals(1)
    }

    @Test
    fun aSetupFailureShowsUnderTheFailedSetupStep() {
        // The pair to the refused reader below: the same line, under a step that did fail.
        show(
            state().copy(
                session = TerminalSessionState.Error,
                failureReason = TerminalFailureReason.ServiceUnavailable,
                setupLine = "✗ $SETUP_FAILED",
            ),
        )

        compose.onAllNodes(hasText("✗ $SETUP_FAILED")).assertCountEquals(1)
    }

    @Test
    fun aRefusedReaderIsNotReportedUnderTheFinishedSetupStep() {
        // Every call the setup makes succeeds, so step 2 reads done, and the refusal is step 4's to report.
        show(
            state().copy(
                session = TerminalSessionState.Error,
                failureReason = TerminalFailureReason.DeviceIneligible,
                setupLine = "✗ $SETUP_FAILED",
            ),
        )

        compose.onAllNodes(hasText("✗ $SETUP_FAILED")).assertCountEquals(0)
    }

    @Test
    fun aRefusedActivationSaysSoUnderTheActivationStep() {
        show(
            state().copy(
                session = TerminalSessionState.PendingActivation,
                activationFailure = ACTIVATION_REFUSED,
                activationLine = "✗ $ACTIVATION_REFUSED",
            ),
        )

        compose.onAllNodes(hasText("✗ $ACTIVATION_REFUSED")).assertCountEquals(1)
    }

    @Test
    fun aChargeSaysWhatItTookUnderTheChargeStep() {
        show(state().copy(session = TerminalSessionState.Ready, charged = true, chargeLine = CHARGED))

        compose.onAllNodes(hasText(CHARGED)).assertCountEquals(1)
    }

    @Test
    fun aPlainChargeFailureShowsUnderTheFailedChargeStep() {
        // The pair to the blocked step above: the same failure, while the session is still ready.
        show(
            state().copy(
                session = TerminalSessionState.Ready,
                chargeFailure = "✗ $DECLINED",
            ),
        )

        compose.onAllNodes(hasText("✗ $DECLINED")).assertCountEquals(1)
    }

    @Test
    fun aCloseSaysWhatItClosedUnderTheCloseSection() {
        show(state().copy(session = TerminalSessionState.Ready, closeLine = CLOSED))

        compose.onAllNodes(hasText(CLOSED)).assertCountEquals(1)
    }

    private fun control(text: String): SemanticsMatcher = hasText(text) and hasClickAction()

    private fun SemanticsNodeInteractionCollection.count(): Int = fetchSemanticsNodes().size

    private fun show(state: TapToPayUiState) {
        compose.setContent {
            PayabliDemoTheme {
                TapToPayScreen(state = state, actions = TapToPayActions.none())
            }
        }
    }

    /** The outcomes the steps read, each recorded on its own, so the sweep can show every combination. */
    private val outcomes: List<(TapToPayUiState) -> TapToPayUiState> =
        listOf(
            { it.copy(activated = true) },
            { it.copy(charged = true) },
            { it.copy(chargeFailure = "✗ $DECLINED") },
            { it.copy(activationFailure = "✗ $ACTIVATION_REFUSED") },
            { it.copy(setupAskedAgain = true) },
        )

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
        const val READER_READY = "✓ Reader ready"
        const val DEVICE_ACTIVATED = "✓ Device activated"
        const val SETUP_FAILED = "Setup could not finish."
        const val ACTIVATION_REFUSED = "The activation code was refused."
        const val CHARGED = "✓ Charged · txn demo-txn-0001"
        const val CLOSED = "✓ Closed · txn demo-txn-0001"
        val STOPPED = setOf(TerminalSessionState.SessionExpired, TerminalSessionState.Error)
        const val SET_UP_FIRST = "Set up the terminal first"
        val FORWARD = listOf(SET_UP, ACTIVATE, "Charge", RUN_FULL_SETUP)
    }
}
