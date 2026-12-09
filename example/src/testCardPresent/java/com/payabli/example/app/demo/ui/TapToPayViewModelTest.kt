package com.payabli.example.app.demo.ui

import com.payabli.example.app.demo.config.DemoConfiguration
import com.payabli.example.app.demo.config.TokenHostSource
import com.payabli.example.app.demo.config.TokenServerTarget
import com.payabli.example.app.demo.net.TokenServerClient
import com.payabli.example.app.demo.preflight.DeviceFacts
import com.payabli.example.app.demo.terminal.ChargeReceipt
import com.payabli.example.app.demo.terminal.DemoTerminalController
import com.payabli.example.app.demo.terminal.TerminalController
import com.payabli.example.app.demo.terminal.TerminalFailure
import com.payabli.example.app.demo.terminal.TerminalFailureReason
import com.payabli.example.app.demo.terminal.TerminalSessionState
import com.payabli.example.app.demo.terminal.chargeStepFailure
import com.payabli.example.app.demo.ui.taptopay.TapToPayViewModel
import com.payabli.example.app.sdk.DemoEnvironment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.math.BigDecimal

/**
 * What the view model owns: parsing the amount, turning each action's outcome into its step's line, holding the
 * buttons while an action runs, and keeping the session, the log and the ready flag in step with the terminal.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TapToPayViewModelTest {
    /** `viewModelScope` dispatches on `Dispatchers.Main`, which does not exist on a host JVM. */
    @Before
    fun installMainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun removeMainDispatcher() = Dispatchers.resetMain()

    private val target = TokenServerTarget("http://127.0.0.1:1", TokenHostSource.Emulator)

    private fun TestScope.model(terminal: TerminalController = DemoTerminalController(stepDelayMillis = 0)) =
        TapToPayViewModel(
            terminal = terminal,
            // The client's own IO dispatcher, so the probe finishes before the assertion reads the
            // state. Left on Dispatchers.IO the socket work lands on a real thread and the test sees
            // "Checking…", which is the line the probe starts with.
            tokenClient = TokenServerClient(target, ioDispatcher = UnconfinedTestDispatcher(testScheduler)),
            configuration =
                DemoConfiguration(
                    "test6",
                    "com.payabli.example.app",
                    "AB:CD",
                    DemoEnvironment.SANDBOX,
                    true,
                ),
            readDeviceFacts = { facts },
            tokenServer = target,
        )

    /** A device on which the readiness checks are beside the point; this class is about the rest. */
    private val facts =
        DeviceFacts(
            isEmulator = false,
            model = "Pixel 8",
            apiLevel = 34,
            readerSupported = true,
            hasNfcHardware = true,
            isNfcEnabled = true,
            playServicesInstalled = true,
            playStoreInstalled = true,
            packageName = "com.payabli.example.app",
            signingCertificateDigest = "AB:CD",
        )

    // --- the amount ---

    @Test
    fun `an amount that will not parse says so, and charges nothing`() =
        runTest {
            val viewModel = model()
            viewModel.enableTerminal()
            viewModel.setAmount("twelve pounds")
            viewModel.charge()

            val text = viewModel.uiState.value.chargeLine
            assertTrue("reads as a success: $text", text.startsWith("✗"))
            assertFalse("charged anyway", text.contains("demo-txn"))
        }

    @Test
    fun `a blank amount is not treated as zero`() =
        runTest {
            val viewModel = model()
            viewModel.enableTerminal()
            viewModel.setAmount("   ")
            viewModel.charge()
            assertTrue(
                viewModel.uiState.value.chargeLine
                    .startsWith("✗"),
            )
        }

    @Test
    fun `a failed action's line is the message alone, with no step name`() =
        runTest {
            val viewModel = model()
            viewModel.enableTerminal()
            viewModel.setAmount("twelve pounds")
            viewModel.charge()

            assertEquals("✗ That is not an amount", viewModel.uiState.value.chargeLine)
        }

    /** Started and activated, which is what a charge needs from the demo device. */
    private fun TapToPayViewModel.readyTerminal() {
        enableTerminal()
        setActivationCode("ANY-CODE")
        activate()
    }

    @Test
    fun `a well-formed amount charges and reports the transaction under its step`() =
        runTest {
            val viewModel = model()
            viewModel.readyTerminal()
            viewModel.setAmount("12.34")
            viewModel.charge()

            assertEquals("✓ Charged · txn demo-txn-0001", viewModel.uiState.value.chargeLine)
        }

    @Test
    fun `the screen's state never prints the transaction a charge returned`() =
        runTest {
            val viewModel = model()
            viewModel.readyTerminal()
            viewModel.setAmount("12.34")
            viewModel.charge()

            assertFalse(
                viewModel.uiState.value
                    .toString()
                    .contains("demo-txn"),
            )
        }

    @Test
    fun `charging before the terminal is on reports the failure`() =
        runTest {
            // The button is disabled for this, so the state cannot be reached by tapping. The model
            // still has to answer for it, because nothing here guarantees the button is the only
            // caller.
            val viewModel = model()
            viewModel.setAmount("1.00")
            viewModel.charge()
            assertTrue(
                viewModel.uiState.value.chargeLine
                    .startsWith("✗"),
            )
        }

    // --- actions ---

    @Test
    fun `opening activation shows the id the code is requested under`() =
        runTest {
            val viewModel = model()
            viewModel.enableTerminal()

            viewModel.openActivation()

            assertEquals(DemoTerminalController.DEMO_ACTIVATION_ID, viewModel.uiState.value.activationId)
        }

    @Test
    fun `opening activation before setup shows no id`() =
        runTest {
            val viewModel = model()

            viewModel.openActivation()

            assertNull(viewModel.uiState.value.activationId)
        }

    @Test
    fun `a rejected activation code reports the failure and closes the sheet`() =
        runTest {
            val viewModel = model()
            viewModel.enableTerminal()
            viewModel.openActivation()
            viewModel.setActivationCode(DemoTerminalController.REJECTED_ACTIVATION_CODE)
            viewModel.activate()

            assertFalse("the sheet stayed open", viewModel.uiState.value.isActivationOpen)
            assertTrue(
                viewModel.uiState.value.activationLine
                    .startsWith("✗"),
            )
        }

    @Test
    fun `an accepted activation code reports the success under its step`() =
        runTest {
            val viewModel = model()
            viewModel.enableTerminal()
            viewModel.setActivationCode("ABC123")
            viewModel.activate()

            assertEquals("✓ Device activated", viewModel.uiState.value.activationLine)
        }

    @Test
    fun `a setup that succeeds says the reader is ready under its step`() =
        runTest {
            val viewModel = model()
            viewModel.enableTerminal()

            assertEquals("✓ Reader ready", viewModel.uiState.value.setupLine)
        }

    @Test
    fun `a failed setup's line is its failure, under its own step only`() =
        runTest {
            val viewModel = model(ScriptedTerminal(setup = Result.failure(coded("3001"))))
            viewModel.enableTerminal()

            val state = viewModel.uiState.value
            assertEquals("✗ a line", state.setupLine)
            assertEquals("", state.activationLine)
            assertEquals("", state.chargeLine)
        }

    @Test
    fun `a new setup clears what every step said`() =
        runTest {
            val viewModel = model()
            viewModel.readyTerminal()
            viewModel.setAmount("12.34")
            viewModel.charge()
            assertEquals("✓ Device activated", viewModel.uiState.value.activationLine)

            viewModel.enableTerminal()

            val state = viewModel.uiState.value
            assertEquals("✓ Reader ready", state.setupLine)
            assertEquals("the activation's line outlived a new setup", "", state.activationLine)
            assertEquals("the charge's line outlived a new setup", "", state.chargeLine)
        }

    @Test
    fun `a new setup clears a failed charge as well as its line`() =
        runTest {
            // The step reads the recorded failure, not the line, once the session is ready again, so clearing the
            // line alone brought the old failure back under a step that is ready to run.
            val viewModel = model(ScriptedTerminal(charge = Result.failure(coded("3017"))))
            viewModel.setAmount("12.34")
            viewModel.charge()
            assertNotNull(viewModel.uiState.value.chargeFailure)

            viewModel.enableTerminal()

            assertNull("the charge's failure outlived a new setup", viewModel.uiState.value.chargeFailure)
        }

    @Test
    fun `a new setup keeps a charge's warning that the card may have been charged`() =
        runTest {
            // A setup says nothing about the payment the warning names, so it stays until the next charge.
            val warned = TerminalFailure("a warning", RuntimeException("refused"), "3021", warnsOfCharge = true)
            val viewModel = model(ScriptedTerminal(charge = Result.failure(warned)))
            viewModel.setAmount("12.34")
            viewModel.charge()

            viewModel.enableTerminal()

            val state = viewModel.uiState.value
            assertEquals("✗ a warning", state.chargeFailure)
            assertTrue(state.chargeWarns)
        }

    @Test
    fun `a step's line is not another step's`() =
        runTest {
            val viewModel = model()
            viewModel.enableTerminal()
            viewModel.setActivationCode(DemoTerminalController.REJECTED_ACTIVATION_CODE)
            viewModel.activate()

            val state = viewModel.uiState.value
            assertEquals("✓ Reader ready", state.setupLine)
            assertEquals("✗ That activation code was rejected", state.activationLine)
            assertEquals("", state.chargeLine)
        }

    @Test
    fun `a rejected activation is recorded for its own step, and cleared by a retry`() =
        runTest {
            val viewModel = model()
            viewModel.enableTerminal()

            viewModel.setActivationCode(DemoTerminalController.REJECTED_ACTIVATION_CODE)
            viewModel.activate()
            val refused = viewModel.uiState.value
            assertNotNull("the step has nothing to report", refused.activationFailure)
            assertTrue("the reason is not the failure", refused.activationFailure!!.startsWith("✗"))
            assertFalse("a refused device counted as activated", refused.activated)

            viewModel.setActivationCode("ANY-CODE")
            viewModel.activate()
            val accepted = viewModel.uiState.value
            assertNull("the old failure outlived the retry", accepted.activationFailure)
            assertTrue("a completed activation was not recorded", accepted.activated)
        }

    @Test
    fun `a failed charge is recorded for its own step, and cleared by one that works`() =
        runTest {
            val viewModel = model()
            viewModel.readyTerminal()

            // Rejected before the terminal is reached, which is the path that returns early.
            viewModel.setAmount("not an amount")
            viewModel.charge()
            assertNotNull("the step has nothing to report", viewModel.uiState.value.chargeFailure)

            viewModel.setAmount("0")
            viewModel.charge()
            assertNotNull("a refused amount left the step clean", viewModel.uiState.value.chargeFailure)

            viewModel.setAmount("12.34")
            viewModel.charge()
            assertNull("the old failure outlived the charge that worked", viewModel.uiState.value.chargeFailure)
        }

    @Test
    fun `a failure on one action does not become another step's failure`() =
        runTest {
            val viewModel = model()
            viewModel.enableTerminal()
            viewModel.setActivationCode(DemoTerminalController.REJECTED_ACTIVATION_CODE)
            viewModel.activate()
            assertNotNull(viewModel.uiState.value.activationFailure)

            // Anything else running must leave that alone: the step it belongs to is still failed.
            viewModel.enableTerminal()

            assertNotNull(
                "the activation failure was cleared by another action",
                viewModel.uiState.value.activationFailure,
            )
            assertNull("that action's outcome landed on the charge step", viewModel.uiState.value.chargeFailure)
        }

    @Test
    fun `an ineligible device's line is collected and is the setup step's line`() =
        runTest {
            val viewModel = model(terminal = RefusedDeviceTerminal())
            viewModel.enableTerminal()

            val state = viewModel.uiState.value
            assertEquals(
                "This device isn't set up for Tap to Pay. Contact Payabli support with the device ID.",
                state.deviceFailure,
            )
            assertEquals(
                "✗ This device isn't set up for Tap to Pay. Contact Payabli support with the device ID.",
                state.setupLine,
            )
        }

    @Test
    fun `a failed charge's warning survives a refused initialize, and the landing outranks it`() =
        runTest {
            // A plain failure is cleared by the setup, as every step's line is. A warning that the card may have
            // been charged is what has to survive it.
            val warning = "This payment may have gone through. Check before charging again."
            val refused = TerminalFailure(warning, RuntimeException("refused"), warnsOfCharge = true)
            val viewModel = model(terminal = RefusedDeviceTerminal(chargeFailure = refused))
            viewModel.setAmount("12.34")
            viewModel.charge()
            viewModel.enableTerminal()

            val state = viewModel.uiState.value
            assertNotNull("the charge's warning was dropped", state.chargeFailure)
            assertEquals(
                "✗ $warning\nThis device isn't set up for Tap to Pay. Contact Payabli support with the device ID.",
                chargeStepFailure(
                    state.chargeFailure,
                    state.session,
                    state.failureReason,
                    state.deviceFailure,
                    state.chargeWarns,
                ),
            )
        }

    @Test
    fun `a retry refused by the reader keeps its may-have-gone-through warning on the charge step`() =
        runTest {
            val warning = "This payment may have gone through. Check before charging again."
            val refused = TerminalFailure(warning, RuntimeException("refused"), warnsOfCharge = true)
            val viewModel = model(terminal = RefusedDeviceTerminal(chargeFailure = refused))
            viewModel.setAmount("12.34")
            viewModel.charge()

            val state = viewModel.uiState.value
            assertEquals(
                "✗ $warning\nThis device isn't set up for Tap to Pay. Contact Payabli support with the device ID.",
                chargeStepFailure(
                    state.chargeFailure,
                    state.session,
                    state.failureReason,
                    state.deviceFailure,
                    state.chargeWarns,
                ),
            )
        }

    @Test
    fun `a failure after a refused reader prints the same way`() =
        runTest {
            val viewModel = model(terminal = RefusedDeviceTerminal())
            viewModel.enableTerminal()
            viewModel.setAmount("12.34")
            viewModel.charge()

            assertEquals("✗ not reached", viewModel.uiState.value.chargeLine)
        }

    @Test
    fun `the buttons are released once an action finishes`() =
        runTest {
            val viewModel = model()
            viewModel.enableTerminal()
            assertFalse("left disabled", viewModel.uiState.value.isWorking)
        }

    // --- the terminal's own state ---

    @Test
    fun `the session and the ready flag follow the terminal`() =
        runTest {
            val viewModel = model()
            assertEquals(TerminalSessionState.Idle, viewModel.uiState.value.session)
            assertFalse(viewModel.uiState.value.isReady)

            // The demo device is unregistered, so starting the terminal stops at the step that
            // asks for a code, and only activating it reaches ready.
            viewModel.enableTerminal()
            assertEquals(TerminalSessionState.PendingActivation, viewModel.uiState.value.session)
            assertFalse(viewModel.uiState.value.isReady)

            viewModel.setActivationCode("ANY-CODE")
            viewModel.activate()
            assertEquals(TerminalSessionState.Ready, viewModel.uiState.value.session)
            assertTrue(viewModel.uiState.value.isReady)
        }

    @Test
    fun `log lines arrive and can be cleared`() =
        runTest {
            val viewModel = model()
            viewModel.enableTerminal()
            assertFalse("nothing was recorded", viewModel.uiState.value.log.isEmpty)

            viewModel.clearLog()
            assertTrue(viewModel.uiState.value.log.isEmpty)
        }

    // --- the log ---

    @Test
    fun `a session state name the terminal reports is added to the log`() =
        runTest {
            val terminal = ScriptedTerminal()
            val viewModel = model(terminal)

            terminal.names.emit("FetchingConfig")

            assertEquals(listOf("FetchingConfig"), viewModel.uiState.value.log.entries)
        }

    @Test
    fun `the state already current when the screen opens is not logged`() =
        runTest {
            val terminal = DemoTerminalController(stepDelayMillis = 0)
            terminal.initialize()
            val viewModel = model(terminal)

            assertEquals(emptyList<String>(), viewModel.uiState.value.log.entries)

            viewModel.setActivationCode("ANY-CODE")
            viewModel.activate()
            assertEquals(
                listOf("Ready", "InitializingReader", "FetchingConfig", "AttestingDevice", "Idle"),
                viewModel.uiState.value.log.entries,
            )
        }

    @Test
    fun `a setup that ends waiting for activation logs each state and no failure`() =
        runTest {
            val viewModel = model()

            viewModel.enableTerminal()

            assertEquals(
                listOf("PendingActivation", "InitializingReader", "FetchingConfig", "AttestingDevice"),
                viewModel.uiState.value.log.entries,
            )
        }

    @Test
    fun `a failed setup writes its line to the log once`() =
        runTest {
            val terminal = ScriptedTerminal(setup = Result.failure(coded("3001")))
            val viewModel = model(terminal)

            viewModel.enableTerminal()

            assertEquals(listOf("setup failed · code=3001"), viewModel.uiState.value.log.entries)
        }

    @Test
    fun `a refused activation writes its line to the log once`() =
        runTest {
            val terminal = ScriptedTerminal(activation = Result.failure(coded("3024")))
            val viewModel = model(terminal)

            viewModel.setActivationCode("123456")
            viewModel.activate()

            assertEquals(listOf("activation failed · code=3024"), viewModel.uiState.value.log.entries)
        }

    @Test
    fun `an accepted activation sets the terminal up once, and a refused one does not`() =
        runTest {
            val accepted = ScriptedTerminal()
            model(accepted).apply {
                setActivationCode("123456")
                activate()
            }
            assertEquals(1, accepted.setups)

            val refused = ScriptedTerminal(activation = Result.failure(coded("3024")))
            model(refused).apply {
                setActivationCode("123456")
                activate()
            }
            assertEquals(0, refused.setups)
        }

    @Test
    fun `the setup an accepted activation runs says the reader is ready under the setup step`() =
        runTest {
            // A screen opened over a device already waiting for a code has run no setup of its own.
            val viewModel = model(ScriptedTerminal())

            viewModel.setActivationCode("123456")
            viewModel.activate()

            assertEquals("✓ Reader ready", viewModel.uiState.value.setupLine)
        }

    @Test
    fun `a setup that fails after an accepted activation writes its line to the log and to the setup step`() =
        runTest {
            val terminal = ScriptedTerminal(setup = Result.failure(coded("3016")))
            val viewModel = model(terminal)

            viewModel.setActivationCode("123456")
            viewModel.activate()

            val state = viewModel.uiState.value
            assertEquals(listOf("setup failed · code=3016"), state.log.entries)
            assertEquals("✗ a line", state.setupLine)
            assertTrue("the accepted code was reported as refused", state.activated)
            assertEquals(null, state.activationFailure)
        }

    @Test
    fun `a failed charge writes its line to the log once`() =
        runTest {
            val terminal = ScriptedTerminal(charge = Result.failure(coded("3020")))
            val viewModel = model(terminal)

            viewModel.setAmount("1.00")
            viewModel.charge()

            assertEquals(listOf("charge failed · code=3020"), viewModel.uiState.value.log.entries)
        }

    @Test
    fun `an amount that will not parse writes no log line, since nothing was sent`() =
        runTest {
            val viewModel = model(ScriptedTerminal())

            viewModel.setAmount("twelve pounds")
            viewModel.charge()

            assertTrue(viewModel.uiState.value.log.isEmpty)
        }

    private fun coded(
        code: String,
        paymentTransId: String? = null,
    ) = TerminalFailure("a line", RuntimeException("refused"), code, paymentTransId = paymentTransId)

    // --- closing a payment ---

    @Test
    fun `a close by ID that succeeds says so and adds no log line`() =
        runTest {
            val terminal = ScriptedTerminal()
            val viewModel = model(terminal)

            viewModel.setCloseTransactionId("txn-0009")
            viewModel.close()

            assertEquals(listOf("txn-0009"), terminal.closed)
            assertEquals("✓ Closed · txn txn-0009", viewModel.uiState.value.closeLine)
            assertTrue("a successful close was logged", viewModel.uiState.value.log.isEmpty)
        }

    @Test
    fun `a close that fails puts its code first in the log and shows its failure`() =
        runTest {
            val terminal = ScriptedTerminal(close = Result.failure(coded("3046")))
            val viewModel = model(terminal)
            terminal.names.emit("Ready")

            viewModel.setCloseTransactionId("txn-0009")
            viewModel.close()

            assertEquals(listOf("close failed · code=3046", "Ready"), viewModel.uiState.value.log.entries)
            assertEquals("✗ a line", viewModel.uiState.value.closeLine)
        }

    @Test
    fun `a close sends the ID without the space around it`() =
        runTest {
            val terminal = ScriptedTerminal()
            val viewModel = model(terminal)

            viewModel.setCloseTransactionId("  txn-0009 ")
            viewModel.close()

            assertEquals(listOf("txn-0009"), terminal.closed)
            assertEquals("✓ Closed · txn txn-0009", viewModel.uiState.value.closeLine)
        }

    @Test
    fun `a blank ID closes nothing`() =
        runTest {
            val terminal = ScriptedTerminal()
            val viewModel = model(terminal)

            viewModel.setCloseTransactionId("   ")
            viewModel.close()

            assertEquals(emptyList<String>(), terminal.closed)
            assertEquals("", viewModel.uiState.value.closeLine)
        }

    @Test
    fun `a close does not start while another action is running`() =
        runTest {
            val held = CompletableDeferred<Result<ChargeReceipt>>()
            val terminal = ScriptedTerminal(heldCharge = held)
            val viewModel = model(terminal)
            viewModel.setAmount("1.00")
            viewModel.charge()

            viewModel.setCloseTransactionId("txn-0009")
            viewModel.close()
            held.complete(Result.success(ChargeReceipt("txn-0001")))

            assertEquals(emptyList<String>(), terminal.closed)
        }

    @Test
    fun `a charge that succeeds fills the close field with its transaction ID`() =
        runTest {
            val viewModel = model()
            viewModel.readyTerminal()
            viewModel.setAmount("12.34")
            viewModel.charge()

            assertEquals("demo-txn-0001", viewModel.uiState.value.closeTransactionId)
        }

    @Test
    fun `a charge that fails naming a payment fills the close field with it`() =
        runTest {
            val viewModel = model(ScriptedTerminal(charge = Result.failure(coded("3047", paymentTransId = "txn-0007"))))
            viewModel.setAmount("12.34")
            viewModel.charge()

            assertEquals("txn-0007", viewModel.uiState.value.closeTransactionId)
        }

    @Test
    fun `a charge that fails naming no payment leaves the close field empty`() =
        runTest {
            val viewModel = model(ScriptedTerminal(charge = Result.failure(coded("3020"))))
            viewModel.setCloseTransactionId("txn-earlier")
            viewModel.setAmount("12.34")
            viewModel.charge()

            assertEquals("", viewModel.uiState.value.closeTransactionId)
        }

    @Test
    fun `a charge clears the close field as it starts`() =
        runTest {
            val held = CompletableDeferred<Result<ChargeReceipt>>()
            val viewModel = model(ScriptedTerminal(heldCharge = held))
            viewModel.setCloseTransactionId("txn-earlier")
            viewModel.setAmount("12.34")

            viewModel.charge()

            assertEquals("", viewModel.uiState.value.closeTransactionId)
            held.complete(Result.success(ChargeReceipt("txn-0001")))
            assertEquals("txn-0001", viewModel.uiState.value.closeTransactionId)
        }

    @Test
    fun `an amount that will not parse leaves the close field alone, since no charge started`() =
        runTest {
            val viewModel = model(ScriptedTerminal())
            viewModel.setCloseTransactionId("txn-earlier")
            viewModel.setAmount("twelve pounds")
            viewModel.charge()

            assertEquals("txn-earlier", viewModel.uiState.value.closeTransactionId)
        }

    @Test
    fun `the screen's state never prints the payment being closed`() =
        runTest {
            val viewModel = model(ScriptedTerminal())
            viewModel.setCloseTransactionId("txn-0009")
            viewModel.close()

            assertFalse(
                viewModel.uiState.value
                    .toString()
                    .contains("txn-0009"),
            )
        }

    // --- what an action clears as it starts, read while it runs, since its end overwrites the same lines ---

    @Test
    fun `a setup clears every step's line as it starts`() =
        runTest {
            val held = CompletableDeferred<Result<Unit>>()
            val viewModel =
                model(
                    ScriptedTerminal(
                        charge = Result.failure(coded("3017")),
                        setupAnswers = ArrayDeque(listOf(answered(Result.failure(coded("3016"))), held)),
                    ),
                )
            viewModel.enableTerminal()
            viewModel.setAmount("12.34")
            viewModel.charge()
            assertEquals("✗ a line", viewModel.uiState.value.setupLine)
            assertEquals("✗ a line", viewModel.uiState.value.chargeLine)

            viewModel.enableTerminal()

            val running = viewModel.uiState.value
            assertEquals("the last setup's line sat under the one running", "", running.setupLine)
            assertEquals("the charge's line sat beside a new setup", "", running.chargeLine)
            held.complete(Result.success(Unit))
        }

    @Test
    fun `a charge clears its own line as it starts`() =
        runTest {
            val held = CompletableDeferred<Result<ChargeReceipt>>()
            val viewModel =
                model(
                    ScriptedTerminal(
                        chargeAnswers = ArrayDeque(listOf(answered(Result.failure(coded("3017"))), held)),
                    ),
                )
            viewModel.setAmount("12.34")
            viewModel.charge()
            assertEquals("✗ a line", viewModel.uiState.value.chargeLine)

            viewModel.charge()

            assertEquals("the last charge's line sat under the one running", "", viewModel.uiState.value.chargeLine)
            held.complete(Result.success(ChargeReceipt("txn-0002")))
        }

    @Test
    fun `a close clears its own line as it starts`() =
        runTest {
            val held = CompletableDeferred<Result<Unit>>()
            val viewModel =
                model(
                    ScriptedTerminal(
                        closeAnswers = ArrayDeque(listOf(answered(Result.failure(coded("3022"))), held)),
                    ),
                )
            viewModel.setCloseTransactionId("txn-0009")
            viewModel.close()
            assertEquals("✗ a line", viewModel.uiState.value.closeLine)

            viewModel.close()

            assertEquals("the last close's line sat under the one running", "", viewModel.uiState.value.closeLine)
            held.complete(Result.success(Unit))
        }

    private fun <T> answered(result: Result<T>): CompletableDeferred<Result<T>> = CompletableDeferred(result)

    // --- the token probe ---

    @Test
    fun `a probe against nothing listening reports unreachable`() =
        runTest {
            // Port 1 on loopback: privileged, and nothing in this test binds it.
            val viewModel = model()
            viewModel.probeToken()

            val text = viewModel.uiState.value.tokenProbeText
            assertTrue("still mid-flight: $text", text.startsWith("✗"))
            assertFalse("left disabled", viewModel.uiState.value.isWorking)
        }
}

/** A device the reader refused: initialize fails and the session lands the ineligible reason. */
private class RefusedDeviceTerminal(
    private val chargeFailure: Throwable = RuntimeException("not reached"),
) : TerminalController {
    private val session = MutableStateFlow(TerminalSessionState.Error)

    override val sessionState: StateFlow<TerminalSessionState> = session.asStateFlow()

    // Nothing is emitted, so a subscriber that arrives late has missed nothing.
    override val sessionStateNames: Flow<String> = MutableSharedFlow(extraBufferCapacity = 64)
    override val isReady: StateFlow<Boolean> = MutableStateFlow(false)

    private val reason = MutableStateFlow<TerminalFailureReason?>(TerminalFailureReason.DeviceIneligible)

    override val failureReason: StateFlow<TerminalFailureReason?> = reason.asStateFlow()

    /** This app's line for the thrown error, published the way the terminal publishes it for that landing. */
    override val deviceFailure: StateFlow<String?> =
        MutableStateFlow(
            "This device isn't set up for Tap to Pay. Contact Payabli support with the device ID.",
        ).asStateFlow()

    override suspend fun initialize(): Result<Unit> =
        Result.failure(
            TerminalFailure(
                "This device isn't set up for Tap to Pay. Contact Payabli support with the device ID.",
                RuntimeException("This device is not set up for Tap to Pay with this app."),
            ),
        )

    override suspend fun charge(amount: BigDecimal): Result<ChargeReceipt> = Result.failure(chargeFailure)

    override suspend fun activateDevice(activationCode: String): Result<Unit> =
        Result.failure(RuntimeException("not reached"))

    override suspend fun close(paymentTransId: String): Result<Unit> = Result.failure(RuntimeException("not reached"))

    override fun activationId(): String? = null
}

/**
 * A terminal whose every action answers what the test set, and whose state names the test emits.
 *
 * @param heldCharge when set, a charge waits for it, so a test can look at the screen mid-charge.
 */
private class ScriptedTerminal(
    private val setup: Result<Unit> = Result.success(Unit),
    private val activation: Result<Unit> = Result.success(Unit),
    private val charge: Result<ChargeReceipt> = Result.success(ChargeReceipt("txn-0001")),
    private val close: Result<Unit> = Result.success(Unit),
    private val heldCharge: CompletableDeferred<Result<ChargeReceipt>>? = null,
    /** Answers for the first setups, charges and closes, in order, so a test can read the state mid-action. */
    private val setupAnswers: ArrayDeque<CompletableDeferred<Result<Unit>>> = ArrayDeque(),
    private val chargeAnswers: ArrayDeque<CompletableDeferred<Result<ChargeReceipt>>> = ArrayDeque(),
    private val closeAnswers: ArrayDeque<CompletableDeferred<Result<Unit>>> = ArrayDeque(),
) : TerminalController {
    val names = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 64)

    /** Every ID a close was sent for, in order. */
    val closed = mutableListOf<String>()

    /** How many times the terminal was set up. */
    var setups = 0
        private set

    override val sessionStateNames: Flow<String> = names
    override val sessionState: StateFlow<TerminalSessionState> = MutableStateFlow(TerminalSessionState.Idle)
    override val isReady: StateFlow<Boolean> = MutableStateFlow(false)
    override val failureReason: StateFlow<TerminalFailureReason?> = MutableStateFlow(null)
    override val deviceFailure: StateFlow<String?> = MutableStateFlow(null)

    override suspend fun initialize(): Result<Unit> {
        setups++
        return setupAnswers.removeFirstOrNull()?.await() ?: setup
    }

    override suspend fun charge(amount: BigDecimal): Result<ChargeReceipt> =
        chargeAnswers.removeFirstOrNull()?.await() ?: heldCharge?.await() ?: charge

    override suspend fun activateDevice(activationCode: String): Result<Unit> = activation

    override suspend fun close(paymentTransId: String): Result<Unit> {
        closed += paymentTransId
        return closeAnswers.removeFirstOrNull()?.await() ?: close
    }

    override fun activationId(): String? = null
}
