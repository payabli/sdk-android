package com.payabli.example.app.demo.ui.taptopay

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.payabli.example.app.demo.config.DemoConfiguration
import com.payabli.example.app.demo.config.TokenHostSource
import com.payabli.example.app.demo.config.TokenServerTarget
import com.payabli.example.app.demo.terminal.TerminalAction
import com.payabli.example.app.demo.terminal.TerminalSessionState
import com.payabli.example.app.demo.ui.theme.PayabliDemoTheme
import com.payabli.example.app.sdk.DemoEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** What the Tap to Pay screen and its activation sheet draw, read from the rendered screen. */
@RunWith(AndroidJUnit4::class)
class TapToPayActivationScreenInstrumentedTest {
    @get:Rule
    val compose = createComposeRule()

    private var state by mutableStateOf(
        TapToPayUiState(
            configuration =
                DemoConfiguration(
                    entryPoint = "test6",
                    appId = "com.payabli.example.app",
                    signingCertificate = "",
                    environment = DemoEnvironment.SANDBOX,
                    diagnosticsEnabled = false,
                ),
            tokenServer = TokenServerTarget("http://127.0.0.1:1", TokenHostSource.Emulator),
        ),
    )

    private fun show(shown: TapToPayUiState) {
        state = shown
        compose.waitForIdle()
    }

    private fun render() {
        compose.setContent { PayabliDemoTheme { TapToPayScreen(state = state, actions = TapToPayActions.none()) } }
    }

    @Test
    fun theStepThreePathLineShowsInEverySessionStateAndOnceActivated() {
        render()
        val cases =
            TerminalSessionState.entries.map { session -> state.copy(session = session) } +
                state.copy(session = TerminalSessionState.Ready, isReady = true, activated = true) +
                state.copy(session = TerminalSessionState.PendingActivation, setupAskedAgain = true)
        for (case in cases) {
            show(case.copy(activationPath = PATH))

            compose.onNodeWithText(PATH).performScrollTo()
            assertEquals("${case.session}", 1, compose.onAllNodesWithText(PATH).fetchSemanticsNodes().size)
        }
    }

    @Test
    fun everyStateTheScreenRestsInOffersAControlThatMovesItOn() {
        render()
        val working =
            setOf(
                TerminalSessionState.AttestingDevice,
                TerminalSessionState.FetchingConfig,
                TerminalSessionState.InitializingReader,
                TerminalSessionState.Reinitializing,
            )
        val resting = TerminalSessionState.entries.filterNot { it.isCharging || it in working }
        for (session in resting) {
            for (activated in listOf(false, true)) {
                for (setupAskedAgain in listOf(false, true)) {
                    for (failure in listOf(null, SETUP_LINE)) {
                        val case = "$session activated=$activated setupAskedAgain=$setupAskedAgain failure=$failure"
                        show(
                            state.copy(
                                session = session,
                                isReady = session == TerminalSessionState.Ready,
                                activated = activated,
                                setupAskedAgain = setupAskedAgain,
                                activationFailure = failure,
                            ),
                        )

                        val controls =
                            MOVING_ON.sumOf { text ->
                                compose
                                    .onAllNodes(hasText(text) and hasClickAction() and isEnabled())
                                    .fetchSemanticsNodes()
                                    .size
                            }
                        assertTrue("no enabled control moves on from $case", controls > 0)
                    }
                }
            }
        }
    }

    @Test
    fun theStepThreeNoteShowsWhileTheDeviceWaitsForActivation() {
        render()
        show(state.copy(session = TerminalSessionState.PendingActivation, activationNote = NOTE))

        compose.onNodeWithText(NOTE).performScrollTo()
        compose.onNodeWithText("Activate this device").performScrollTo().assertIsEnabled()
    }

    @Test
    fun theSheetOffersGetActivationCodeWhileItsBoxesAreEmpty() {
        render()
        show(sheet(code = ""))

        compose.onNodeWithText("Get activation code").assertIsEnabled()
        assertEquals(0, compose.onAllNodesWithText("Activate").fetchSemanticsNodes().size)
    }

    @Test
    fun theSheetOffersActivateOnceItHoldsDigits() {
        render()
        show(sheet(code = "0123"))
        compose.onNodeWithText("Activate").assertIsNotEnabled()
        assertEquals(0, compose.onAllNodesWithText("Get activation code").fetchSemanticsNodes().size)

        show(sheet(code = "012345"))
        compose.onNodeWithText("Activate").assertIsEnabled()
    }

    @Test
    fun theSheetShowsItsLineUnderTheBoxes() {
        render()
        show(sheet(code = "").copy(sheetMessage = SHEET_LINE))

        compose.onNodeWithText(SHEET_LINE).assertExists()
    }

    @Test
    fun theSheetsControlsWaitWhileWorkRuns() {
        render()
        show(sheet(code = "").copy(isFetchingCode = true))
        compose.onNodeWithText("Get activation code").assertIsNotEnabled()

        show(sheet(code = "012345").copy(workingAction = TerminalAction.Activate))
        compose.onNodeWithText("Activate").assertIsNotEnabled()
    }

    @Test
    fun theCodeFieldTakesNoTypingWhileWorkRuns() {
        render()
        show(sheet(code = "").copy(isFetchingCode = true))
        compose.onNodeWithContentDescription(CODE_FIELD).assertIsNotEnabled()

        show(sheet(code = "012345").copy(workingAction = TerminalAction.Activate))
        compose.onNodeWithContentDescription(CODE_FIELD).assertIsNotEnabled()

        show(sheet(code = "").copy(isFetchingCode = false, workingAction = null))
        compose.onNodeWithContentDescription(CODE_FIELD).assertIsEnabled()
    }

    @Test
    fun theCodeFieldTakesFocusAgainWhenWorkEnds() {
        render()
        show(sheet(code = "").copy(isFetchingCode = true))
        compose.onNodeWithContentDescription(CODE_FIELD).assertIsNotFocused()

        show(sheet(code = "").copy(isFetchingCode = false, workingAction = null))

        compose.onNodeWithContentDescription(CODE_FIELD).assertIsFocused()
    }

    @Test
    fun theScreenSaysWhenItLeavesAndWhenItComesBack() {
        var appeared = 0
        var disappeared = 0
        var onScreen by mutableStateOf(true)
        val counting =
            TapToPayActions.none().copy(onAppear = { appeared++ }, onDisappear = { disappeared++ })
        // A tab switch takes the screen out of the composition and keeps its view model, as this does.
        compose.setContent {
            PayabliDemoTheme { if (onScreen) TapToPayScreen(state = state, actions = counting) }
        }
        compose.waitForIdle()
        assertEquals(1, appeared)
        assertEquals(0, disappeared)

        onScreen = false
        compose.waitForIdle()
        assertEquals("leaving did not stop the screen's work", 1, disappeared)

        onScreen = true
        compose.waitForIdle()
        assertEquals("coming back did not restart it", 2, appeared)
        assertEquals(1, disappeared)
    }

    @Test
    fun aRefusalForSetupLeavesSetUpTheTerminalToPress() {
        render()
        show(
            state.copy(
                session = TerminalSessionState.PendingActivation,
                setupAskedAgain = true,
                activationFailure = SETUP_LINE,
            ),
        )

        compose.onNodeWithText(SETUP_LINE).performScrollTo()
        compose.onNodeWithText("Set up the terminal").performScrollTo().assertIsEnabled()
    }

    private fun sheet(code: String): TapToPayUiState =
        state.copy(
            session = TerminalSessionState.PendingActivation,
            isActivationOpen = true,
            activationId = "pending-1",
            codeEntry = ActivationCodeEntry.of(code),
        )

    private companion object {
        const val PATH = "Activated automatically from the token server"
        const val NOTE = "✓ Activation ID reported to the token server"
        const val SHEET_LINE = "✗ The token server issued no code: HTTP 404"
        const val SETUP_LINE = "✗ Set the terminal up again"
        const val CODE_FIELD = "Activation code"
        val MOVING_ON = listOf("Set up the terminal", "Activate this device", "Charge", "Run full setup")
    }
}
