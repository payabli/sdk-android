package com.payabli.example.app.demo.ui

import androidx.lifecycle.viewModelScope
import com.payabli.example.app.demo.config.AutomaticActivationSetting
import com.payabli.example.app.demo.config.DemoConfiguration
import com.payabli.example.app.demo.config.TokenHostSource
import com.payabli.example.app.demo.config.TokenServerTarget
import com.payabli.example.app.demo.flow.StepStatus
import com.payabli.example.app.demo.flow.TerminalSteps
import com.payabli.example.app.demo.net.ActivationIdReport
import com.payabli.example.app.demo.net.JsonPostResult
import com.payabli.example.app.demo.net.TokenServerActivation
import com.payabli.example.app.demo.net.TokenServerClient
import com.payabli.example.app.demo.net.TokenServerCodeAnswer
import com.payabli.example.app.demo.preflight.DeviceFacts
import com.payabli.example.app.demo.terminal.ChargeReceipt
import com.payabli.example.app.demo.terminal.DemoTerminalController
import com.payabli.example.app.demo.terminal.TerminalAction
import com.payabli.example.app.demo.terminal.TerminalController
import com.payabli.example.app.demo.terminal.TerminalFailure
import com.payabli.example.app.demo.terminal.TerminalFailureReason
import com.payabli.example.app.demo.terminal.TerminalSessionState
import com.payabli.example.app.demo.terminal.chargeStepFailure
import com.payabli.example.app.demo.ui.taptopay.ActivationCodeEntry
import com.payabli.example.app.demo.ui.taptopay.PendingActivationPlan
import com.payabli.example.app.demo.ui.taptopay.TapToPayUiState
import com.payabli.example.app.demo.ui.taptopay.TapToPayViewModel
import com.payabli.example.app.drainHttpRequest
import com.payabli.example.app.sdk.DemoEnvironment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.math.BigDecimal
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS
import kotlin.concurrent.thread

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

    /**
     * A fresh plan per view model by default: the demo device's activation ID is a constant, so a shared plan would
     * mark it handled for every later test.
     */
    private fun TestScope.model(
        terminal: TerminalController = DemoTerminalController(stepDelayMillis = 0),
        automatic: Boolean,
        plan: PendingActivationPlan = PendingActivationPlan(),
        activation: TokenServerActivation = FakeTokenServerActivation(),
        setting: AutomaticActivationSetting = AutomaticActivationSetting(initial = automatic),
        // The client's own IO dispatcher, so the probe finishes before the assertion reads the
        // state. Left on Dispatchers.IO the socket work lands on a real thread and the test sees
        // "Checking…", which is the line the probe starts with.
        tokenClient: TokenServerClient =
            TokenServerClient(target, ioDispatcher = UnconfinedTestDispatcher(testScheduler)),
    ) = TapToPayViewModel(
        terminal = terminal,
        tokenClient = tokenClient,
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
        automaticActivation = setting,
        activationPlan = plan,
        tokenServerActivation = activation,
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
            val viewModel = model(automatic = false)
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
            val viewModel = model(automatic = false)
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
            val viewModel = model(automatic = false)
            viewModel.enableTerminal()
            viewModel.setAmount("twelve pounds")
            viewModel.charge()

            assertEquals("✗ That is not an amount", viewModel.uiState.value.chargeLine)
        }

    /** Started and activated, which is what a charge needs from the demo device. */
    private fun TapToPayViewModel.readyTerminal() {
        enableTerminal()
        setActivationCode("123456")
        activate()
    }

    @Test
    fun `a setup starts a new session that has not been activated yet`() =
        runTest {
            val viewModel = model(automatic = false)
            viewModel.readyTerminal()
            assertTrue(viewModel.uiState.value.activated)

            viewModel.enableTerminal()

            assertFalse("an activation from the last session still counts", viewModel.uiState.value.activated)
        }

    @Test
    fun `a well-formed amount charges and reports the transaction under its step`() =
        runTest {
            val viewModel = model(automatic = false)
            viewModel.readyTerminal()
            viewModel.setAmount("12.34")
            viewModel.charge()

            assertEquals("✓ Charged · txn demo-txn-0001", viewModel.uiState.value.chargeLine)
        }

    @Test
    fun `the screen's state never prints the transaction a charge returned`() =
        runTest {
            val viewModel = model(automatic = false)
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
            val viewModel = model(automatic = false)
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
            val viewModel = model(automatic = false)
            viewModel.enableTerminal()

            viewModel.openActivation()

            assertEquals(DemoTerminalController.DEMO_ACTIVATION_ID, viewModel.uiState.value.activationId)
        }

    @Test
    fun `opening activation before setup shows no id`() =
        runTest {
            val viewModel = model(automatic = false)

            viewModel.openActivation()

            assertNull(viewModel.uiState.value.activationId)
        }

    @Test
    fun `a rejected activation code reports the failure and keeps the sheet open on it`() =
        runTest {
            val viewModel = model(automatic = false)
            viewModel.enableTerminal()
            viewModel.openActivation()
            viewModel.setActivationCode(DemoTerminalController.REJECTED_ACTIVATION_CODE)
            viewModel.activate()

            val state = viewModel.uiState.value
            assertTrue("the sheet closed on a session that takes another code", state.isActivationOpen)
            assertEquals("✗ That activation code was rejected", state.sheetMessage)
            assertTrue(state.activationLine.startsWith("✗"))
        }

    @Test
    fun `an accepted activation code reports the success under its step`() =
        runTest {
            val viewModel = model(automatic = false)
            viewModel.enableTerminal()
            viewModel.setActivationCode("123456")
            viewModel.activate()

            assertEquals("✓ Device activated", viewModel.uiState.value.activationLine)
        }

    @Test
    fun `a setup that succeeds says the reader is ready under its step`() =
        runTest {
            val viewModel = model(automatic = false)
            viewModel.enableTerminal()

            assertEquals("✓ Reader ready", viewModel.uiState.value.setupLine)
        }

    @Test
    fun `a failed setup's line is its failure, under its own step only`() =
        runTest {
            val viewModel = model(ScriptedTerminal(setup = Result.failure(coded("3001"))), automatic = false)
            viewModel.enableTerminal()

            val state = viewModel.uiState.value
            assertEquals("✗ a line", state.setupLine)
            assertEquals("", state.activationLine)
            assertEquals("", state.chargeLine)
        }

    @Test
    fun `a new setup clears what every step said`() =
        runTest {
            val viewModel = model(automatic = false)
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
            val viewModel = model(ScriptedTerminal(charge = Result.failure(coded("3017"))), automatic = false)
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
            val viewModel = model(ScriptedTerminal(charge = Result.failure(warned)), automatic = false)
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
            val viewModel = model(automatic = false)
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
            val viewModel = model(automatic = false)
            viewModel.enableTerminal()

            viewModel.setActivationCode(DemoTerminalController.REJECTED_ACTIVATION_CODE)
            viewModel.activate()
            val refused = viewModel.uiState.value
            assertNotNull("the step has nothing to report", refused.activationFailure)
            assertTrue("the reason is not the failure", refused.activationFailure!!.startsWith("✗"))
            assertFalse("a refused device counted as activated", refused.activated)

            viewModel.setActivationCode("123456")
            viewModel.activate()
            val accepted = viewModel.uiState.value
            assertNull("the old failure outlived the retry", accepted.activationFailure)
            assertTrue("a completed activation was not recorded", accepted.activated)
        }

    @Test
    fun `a failed charge is recorded for its own step, and cleared by one that works`() =
        runTest {
            val viewModel = model(automatic = false)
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
            val viewModel = model(automatic = false)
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
            val viewModel = model(terminal = RefusedDeviceTerminal(), automatic = false)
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
            val viewModel = model(terminal = RefusedDeviceTerminal(chargeFailure = refused), automatic = false)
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
            val viewModel = model(terminal = RefusedDeviceTerminal(chargeFailure = refused), automatic = false)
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
            val viewModel = model(terminal = RefusedDeviceTerminal(), automatic = false)
            viewModel.enableTerminal()
            viewModel.setAmount("12.34")
            viewModel.charge()

            assertEquals("✗ not reached", viewModel.uiState.value.chargeLine)
        }

    @Test
    fun `the buttons are released once an action finishes`() =
        runTest {
            val viewModel = model(automatic = false)
            viewModel.enableTerminal()
            assertFalse("left disabled", viewModel.uiState.value.isWorking)
        }

    // --- the terminal's own state ---

    @Test
    fun `the session and the ready flag follow the terminal`() =
        runTest {
            val viewModel = model(automatic = false)
            assertEquals(TerminalSessionState.Idle, viewModel.uiState.value.session)
            assertFalse(viewModel.uiState.value.isReady)

            // The demo device is unregistered, so starting the terminal stops at the step that
            // asks for a code, and only activating it reaches ready.
            viewModel.enableTerminal()
            assertEquals(TerminalSessionState.PendingActivation, viewModel.uiState.value.session)
            assertFalse(viewModel.uiState.value.isReady)

            viewModel.setActivationCode("123456")
            viewModel.activate()
            assertEquals(TerminalSessionState.Ready, viewModel.uiState.value.session)
            assertTrue(viewModel.uiState.value.isReady)
        }

    @Test
    fun `log lines arrive and can be cleared`() =
        runTest {
            val viewModel = model(automatic = false)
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
            val viewModel = model(terminal, automatic = false)

            terminal.names.emit("FetchingConfig")

            assertEquals(listOf("FetchingConfig"), viewModel.uiState.value.log.entries)
        }

    @Test
    fun `the state already current when the screen opens is not logged`() =
        runTest {
            val terminal = DemoTerminalController(stepDelayMillis = 0)
            terminal.initialize()
            val viewModel = model(terminal, automatic = false)

            assertEquals(emptyList<String>(), viewModel.uiState.value.log.entries)

            viewModel.setActivationCode("123456")
            viewModel.activate()
            assertEquals(
                listOf("Ready", "InitializingReader", "FetchingConfig", "AttestingDevice", "Idle"),
                viewModel.uiState.value.log.entries,
            )
        }

    @Test
    fun `a setup that ends waiting for activation logs each state and no failure`() =
        runTest {
            val viewModel = model(automatic = false)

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
            val viewModel = model(terminal, automatic = false)

            viewModel.enableTerminal()

            assertEquals(listOf("setup failed · code=3001"), viewModel.uiState.value.log.entries)
        }

    @Test
    fun `a refused activation writes its line to the log once`() =
        runTest {
            val terminal = ScriptedTerminal(activation = Result.failure(coded("3024")))
            val viewModel = model(terminal, automatic = false)

            viewModel.setActivationCode("123456")
            viewModel.activate()

            assertEquals(listOf("activation failed · code=3024"), viewModel.uiState.value.log.entries)
        }

    @Test
    fun `an accepted activation sets the terminal up once, and a refused one does not`() =
        runTest {
            val accepted = ScriptedTerminal()
            model(accepted, automatic = false).apply {
                setActivationCode("123456")
                activate()
            }
            assertEquals(1, accepted.setups)

            val refused = ScriptedTerminal(activation = Result.failure(coded("3024")))
            model(refused, automatic = false).apply {
                setActivationCode("123456")
                activate()
            }
            assertEquals(0, refused.setups)
        }

    @Test
    fun `the setup an accepted activation runs says the reader is ready under the setup step`() =
        runTest {
            // A screen opened over a device already waiting for a code has run no setup of its own.
            val viewModel = model(ScriptedTerminal(), automatic = false)

            viewModel.setActivationCode("123456")
            viewModel.activate()

            assertEquals("✓ Reader ready", viewModel.uiState.value.setupLine)
        }

    @Test
    fun `a setup that fails after an accepted activation writes its line to the log and to the setup step`() =
        runTest {
            val terminal = ScriptedTerminal(setup = Result.failure(coded("3016")))
            val viewModel = model(terminal, automatic = false)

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
            val viewModel = model(terminal, automatic = false)

            viewModel.setAmount("1.00")
            viewModel.charge()

            assertEquals(listOf("charge failed · code=3020"), viewModel.uiState.value.log.entries)
        }

    @Test
    fun `an amount that will not parse writes no log line, since nothing was sent`() =
        runTest {
            val viewModel = model(ScriptedTerminal(), automatic = false)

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
            val viewModel = model(terminal, automatic = false)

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
            val viewModel = model(terminal, automatic = false)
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
            val viewModel = model(terminal, automatic = false)

            viewModel.setCloseTransactionId("  txn-0009 ")
            viewModel.close()

            assertEquals(listOf("txn-0009"), terminal.closed)
            assertEquals("✓ Closed · txn txn-0009", viewModel.uiState.value.closeLine)
        }

    @Test
    fun `a blank ID closes nothing`() =
        runTest {
            val terminal = ScriptedTerminal()
            val viewModel = model(terminal, automatic = false)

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
            val viewModel = model(terminal, automatic = false)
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
            val viewModel = model(automatic = false)
            viewModel.readyTerminal()
            viewModel.setAmount("12.34")
            viewModel.charge()

            assertEquals("demo-txn-0001", viewModel.uiState.value.closeTransactionId)
        }

    @Test
    fun `a charge that fails naming a payment fills the close field with it`() =
        runTest {
            val viewModel =
                model(
                    ScriptedTerminal(charge = Result.failure(coded("3047", paymentTransId = "txn-0007"))),
                    automatic = false,
                )
            viewModel.setAmount("12.34")
            viewModel.charge()

            assertEquals("txn-0007", viewModel.uiState.value.closeTransactionId)
        }

    @Test
    fun `a charge that fails naming no payment leaves the close field empty`() =
        runTest {
            val viewModel = model(ScriptedTerminal(charge = Result.failure(coded("3020"))), automatic = false)
            viewModel.setCloseTransactionId("txn-earlier")
            viewModel.setAmount("12.34")
            viewModel.charge()

            assertEquals("", viewModel.uiState.value.closeTransactionId)
        }

    @Test
    fun `a charge clears the close field as it starts`() =
        runTest {
            val held = CompletableDeferred<Result<ChargeReceipt>>()
            val viewModel = model(ScriptedTerminal(heldCharge = held), automatic = false)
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
            val viewModel = model(ScriptedTerminal(), automatic = false)
            viewModel.setCloseTransactionId("txn-earlier")
            viewModel.setAmount("twelve pounds")
            viewModel.charge()

            assertEquals("txn-earlier", viewModel.uiState.value.closeTransactionId)
        }

    @Test
    fun `the screen's state never prints the payment being closed`() =
        runTest {
            val viewModel = model(ScriptedTerminal(), automatic = false)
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
                    automatic = false,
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
                    automatic = false,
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
                    automatic = false,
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
            val viewModel = model(automatic = false)
            viewModel.probeToken()

            val text = viewModel.uiState.value.tokenProbeText
            assertTrue("still mid-flight: $text", text.startsWith("✗"))
            assertFalse("left disabled", viewModel.uiState.value.isWorking)
        }

    // --- a device waiting for its activation code ---

    /** The steps as the screen derives them from [state]. */
    private fun steps(state: TapToPayUiState) =
        TerminalSteps.forCharging(
            readiness = state.readiness,
            session = state.session,
            activationFailed = state.activationFailure != null,
            working = state.workingAction,
            activated = state.activated,
            setupAskedAgain = state.setupAskedAgain,
        )

    /** The activation step as the screen derives it from [state]. */
    private fun activationStep(state: TapToPayUiState) = steps(state)[2]

    @Test
    fun `with the switch on, a waiting device gets its code and is activated with it once`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val viewModel = model(terminal, automatic = true, activation = activation)

            terminal.startPending()

            val state = viewModel.uiState.value
            assertEquals(listOf(PENDING_ID), activation.issuedFor)
            assertEquals(listOf("012345"), terminal.activationCodes)
            assertEquals("Activated automatically from the token server", state.activationPath)
            assertFalse("the sheet opened on a device that was activated", state.isActivationOpen)
            assertTrue(state.activated)
            assertFalse(state.isWorking)
        }

    @Test
    fun `with the switch on, an accepted code sets the terminal up and says so under the setup step`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val viewModel = model(terminal, automatic = true, activation = activation)

            terminal.startPending()

            val state = viewModel.uiState.value
            assertEquals("no setup followed the accepted code", 1, terminal.setups)
            assertEquals(TerminalSessionState.Ready, state.session)
            assertEquals("✓ Reader ready", state.setupLine)
            assertEquals("✓ Device activated", state.activationLine)
        }

    @Test
    fun `with the switch on, a setup after an accepted code that lands a new wait fetches for the new id`() =
        runTest {
            val terminal = PendingDeviceTerminal().apply { waitAfterActivation = "pending-2" }
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val viewModel = model(terminal, automatic = true, activation = activation)

            terminal.startPending()

            assertEquals(listOf(PENDING_ID, "pending-2"), activation.issuedFor)
            assertEquals(listOf("012345", "012345"), terminal.activationCodes)
            assertEquals(TerminalSessionState.Ready, viewModel.uiState.value.session)
        }

    @Test
    fun `with the switch on, a setup that waits again under the same id does not say it activated`() =
        runTest {
            val terminal = PendingDeviceTerminal().apply { waitAfterActivation = PENDING_ID }
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val viewModel = model(terminal, automatic = true, activation = activation)

            terminal.startPending()

            assertEquals(listOf("012345"), terminal.activationCodes)
            assertEquals("Waiting for the activation code", viewModel.uiState.value.activationPath)
            assertFalse(viewModel.uiState.value.isActivationOpen)
        }

    @Test
    fun `a typed code whose setup waits again under the same id does not say it activated`() =
        runTest {
            val terminal = PendingDeviceTerminal().apply { waitAfterActivation = PENDING_ID }
            val viewModel = model(terminal, automatic = false, activation = FakeTokenServerActivation())
            terminal.startPending()

            viewModel.setActivationCode("012345")
            viewModel.activate()

            assertEquals(listOf("012345"), terminal.activationCodes)
            assertEquals("Waiting for the activation code", viewModel.uiState.value.activationPath)
        }

    @Test
    fun `with the switch on, a setup that fails after an accepted code fails the setup step, not the activation`() =
        runTest {
            val terminal = PendingDeviceTerminal().apply { failAfterActivation = IllegalStateException("reader down") }
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val viewModel = model(terminal, automatic = true, activation = activation)

            terminal.startPending()

            val state = viewModel.uiState.value
            assertEquals("✗ reader down", state.setupLine)
            assertEquals("✓ Device activated", state.activationLine)
            assertNull("the spent code's activation was reported refused", state.activationFailure)
            assertEquals(listOf("012345"), terminal.activationCodes)
            assertTrue(state.log.entries.any { it.startsWith("setup failed") })
        }

    @Test
    fun `a setup after an accepted code cut off by the screen going away sends no code again on the next screen`() =
        runTest {
            val terminal = PendingDeviceTerminal().apply { holdAfterActivation = CompletableDeferred() }
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val shared = PendingActivationPlan()
            val leaving = model(terminal, automatic = true, plan = shared, activation = activation)
            terminal.startPending()
            assertTrue(leaving.uiState.value.isWorking)

            leaving.viewModelScope.cancel()
            // The device waits again under the ID whose code was spent, so only the plan's mark stops a resend.
            terminal.startPending()
            val next = model(terminal, automatic = true, plan = shared, activation = activation)
            next.onAppear()

            assertEquals("the spent code was fetched again", listOf(PENDING_ID), activation.issuedFor)
            assertEquals("the spent code was sent again", listOf("012345"), terminal.activationCodes)
            terminal.holdAfterActivation?.complete(Unit)
            next.enableTerminal()

            assertEquals(TerminalSessionState.Ready, next.uiState.value.session)
            assertEquals("the spent code was sent again", listOf("012345"), terminal.activationCodes)
        }

    @Test
    fun `leaving the screen cancels a code fetch, which sends nothing, and coming back fetches again`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = CompletableDeferred())
            val viewModel = model(terminal, automatic = true, activation = activation)
            terminal.startPending()
            assertEquals(listOf(PENDING_ID), activation.issuedFor)

            viewModel.onDisappear()
            activation.code.complete(TokenServerCodeAnswer.Code("012345"))

            assertEquals("a code was sent off the screen", emptyList<String>(), terminal.activationCodes)
            assertFalse(viewModel.uiState.value.isWorking)

            viewModel.onAppear()

            assertEquals(listOf(PENDING_ID, PENDING_ID), activation.issuedFor)
            assertEquals(listOf("012345"), terminal.activationCodes)
        }

    @Test
    fun `a cancelled fetch that unwinds after the screen came back is fetched again`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = CompletableDeferred(), outlivesCaller = true)
            val viewModel = model(terminal, automatic = true, activation = activation)
            terminal.startPending()

            viewModel.onDisappear()
            viewModel.onAppear()
            activation.code.complete(TokenServerCodeAnswer.Code("012345"))

            assertEquals(listOf(PENDING_ID, PENDING_ID), activation.issuedFor)
            assertEquals(listOf("012345"), terminal.activationCodes)
        }

    @Test
    fun `a cancelled report that unwinds after the screen came back is sent again`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(report = CompletableDeferred(), outlivesCaller = true)
            val viewModel = model(terminal, automatic = false, activation = activation)
            terminal.startPending()

            viewModel.onDisappear()
            viewModel.onAppear()
            activation.report.complete(ActivationIdReport.Reported)

            assertEquals(listOf(PENDING_ID, PENDING_ID), activation.reportedFor)
            assertTrue(viewModel.uiState.value.isActivationOpen)
        }

    @Test
    fun `a screen shown again before the old one leaves keeps its fetch and its plan running`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = CompletableDeferred())
            val viewModel = model(terminal, automatic = true, activation = activation)
            viewModel.onAppear()
            terminal.startPending()

            viewModel.onAppear()
            viewModel.onDisappear()
            activation.code.complete(TokenServerCodeAnswer.Code("012345"))

            assertEquals(listOf(PENDING_ID), activation.issuedFor)
            assertEquals(listOf("012345"), terminal.activationCodes)
        }

    @Test
    fun `a device that starts waiting while the screen is away gets its code once the screen is back`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val viewModel = model(terminal, automatic = true, activation = activation)
            viewModel.onDisappear()

            terminal.startPending()

            assertEquals("a code was fetched off the screen", emptyList<String>(), activation.issuedFor)
            viewModel.onAppear()
            assertEquals(listOf("012345"), terminal.activationCodes)
        }

    @Test
    fun `leaving the screen after the code was sent lets the activation and its setup finish`() =
        runTest {
            val terminal = PendingDeviceTerminal().apply { holdAfterActivation = CompletableDeferred() }
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val viewModel = model(terminal, automatic = true, activation = activation)
            terminal.startPending()

            viewModel.onDisappear()
            terminal.holdAfterActivation?.complete(Unit)

            assertEquals(TerminalSessionState.Ready, viewModel.uiState.value.session)
            assertEquals("✓ Device activated", viewModel.uiState.value.activationLine)
        }

    @Test
    fun `leaving the screen cancels Get activation code, and coming back offers it again`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = CompletableDeferred())
            val viewModel = model(terminal, automatic = false, activation = activation)
            terminal.startPending()
            viewModel.getActivationCode()
            assertTrue("the fetch never started", viewModel.uiState.value.isFetchingCode)

            viewModel.onDisappear()
            viewModel.onAppear()

            assertFalse("the controls stayed disabled", viewModel.uiState.value.isWorking)
            activation.code.complete(TokenServerCodeAnswer.Code("012345"))
            assertEquals("a cancelled fetch filled the boxes", "", viewModel.uiState.value.codeEntry.digits)
        }

    @Test
    fun `a Get activation code that unwinds once the screen is back frees the controls and fills nothing`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = CompletableDeferred(), outlivesCaller = true)
            val viewModel = model(terminal, automatic = false, activation = activation)
            terminal.startPending()
            viewModel.getActivationCode()

            viewModel.onDisappear()
            viewModel.onAppear()
            activation.code.complete(TokenServerCodeAnswer.Code("012345"))

            assertFalse("the controls stayed disabled", viewModel.uiState.value.isWorking)
            assertEquals("a cancelled fetch filled the boxes", "", viewModel.uiState.value.codeEntry.digits)
        }

    @Test
    fun `leaving the screen cancels a token check, and coming back offers it again with no line`() =
        runTest {
            HeldRequests().use { server ->
                val client = TokenServerClient(TokenServerTarget(server.baseUrl, TokenHostSource.Emulator))
                val viewModel = model(automatic = false, tokenClient = client)
                viewModel.probeToken()
                assertTrue("the check never reached the server", server.arrived.await(BOUND_MILLIS, MILLISECONDS))

                viewModel.onDisappear()
                viewModel.onAppear()

                val freed =
                    withContext(Dispatchers.Default) {
                        withTimeoutOrNull(BOUND_MILLIS) { viewModel.uiState.first { !it.isWorking } }
                    }
                assertNotNull("the controls stayed disabled", freed)
                assertEquals("the cancelled check left its line", "", freed?.tokenProbeText)
            }
        }

    @Test
    fun `leaving the screen cancels an activation id report, and coming back sends it again`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(report = CompletableDeferred())
            val viewModel = model(terminal, automatic = false, activation = activation)
            terminal.startPending()

            viewModel.onDisappear()
            activation.report.complete(ActivationIdReport.Reported)

            assertFalse("the sheet opened off the screen", viewModel.uiState.value.isActivationOpen)
            viewModel.onAppear()
            assertEquals(listOf(PENDING_ID, PENDING_ID), activation.reportedFor)
            assertTrue(viewModel.uiState.value.isActivationOpen)
        }

    @Test
    fun `a sheet closed while a retried report runs stays closed when the report answers`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation =
                FakeTokenServerActivation(report = CompletableDeferred(ActivationIdReport.NotTaken("HTTP 500")))
            val viewModel = model(terminal, automatic = false, activation = activation)
            terminal.startPending()
            viewModel.dismissActivation()
            activation.report = CompletableDeferred()

            viewModel.openActivation()
            viewModel.dismissActivation()
            activation.report.complete(ActivationIdReport.Reported)

            assertEquals(listOf(PENDING_ID, PENDING_ID), activation.reportedFor)
            assertFalse("the report opened a sheet the user closed", viewModel.uiState.value.isActivationOpen)
            assertEquals("✓ Activation ID reported to the token server", viewModel.uiState.value.activationNote)
        }

    @Test
    fun `a sheet closed and opened again while a report runs shows its outcome`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation =
                FakeTokenServerActivation(report = CompletableDeferred(ActivationIdReport.NotTaken("HTTP 500")))
            val viewModel = model(terminal, automatic = false, activation = activation)
            terminal.startPending()
            viewModel.dismissActivation()
            activation.report = CompletableDeferred()
            viewModel.openActivation()
            viewModel.dismissActivation()
            viewModel.openActivation()

            activation.report.complete(ActivationIdReport.Reported)

            assertTrue(viewModel.uiState.value.isActivationOpen)
            assertEquals("✓ Activation ID reported to the token server", viewModel.uiState.value.sheetMessage)
        }

    @Test
    fun `a report answered after the device moved to another id leaves the open sheet's line alone`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation =
                FakeTokenServerActivation(report = CompletableDeferred(ActivationIdReport.NotTaken("HTTP 500")))
            val viewModel = model(terminal, automatic = false, activation = activation)
            terminal.startPending()
            viewModel.dismissActivation()
            activation.report = CompletableDeferred()
            viewModel.openActivation()
            viewModel.dismissActivation()
            viewModel.openActivation()
            terminal.pendingId = "pending-2"
            val oldReport = activation.report
            // Holds the new ID's report, which follows, so only the old one's answer can write the line.
            activation.report = CompletableDeferred()

            oldReport.complete(ActivationIdReport.Reported)

            assertNotEquals(
                "an old id's report wrote the open sheet's line",
                "✓ Activation ID reported to the token server",
                viewModel.uiState.value.sheetMessage,
            )
        }

    @Test
    fun `with the switch on, no code opens the sheet with empty boxes, whatever was typed before`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.NoCode("HTTP 404"))
            val viewModel = model(terminal, automatic = true, activation = activation)
            viewModel.setActivationCode("12")

            terminal.startPending()

            val state = viewModel.uiState.value
            assertTrue(state.isActivationOpen)
            assertEquals("", state.codeEntry.digits)
        }

    @Test
    fun `a refusal retired by another screen's activation closes the sheet it opened here`() =
        runTest {
            val terminal = PendingDeviceTerminal(refusal = TerminalFailure("The code isn't right", RuntimeException()))
            val shared = PendingActivationPlan()
            val activating =
                model(
                    terminal,
                    automatic = true,
                    plan = shared,
                    activation = FakeTokenServerActivation(TokenServerCodeAnswer.Code("012345")),
                )
            val other =
                model(
                    terminal,
                    automatic = true,
                    plan = shared,
                    activation = FakeTokenServerActivation(TokenServerCodeAnswer.Code("012345")),
                )
            terminal.startPending()
            assertTrue("the refusal did not reach the other screen", other.uiState.value.isActivationOpen)

            terminal.refusal = null
            activating.setActivationCode("123456")
            activating.activate()

            assertFalse("the other screen kept the retired refusal open", other.uiState.value.isActivationOpen)
        }

    @Test
    fun `a refusal retired by this screen's own running activation leaves its sheet open until it ends`() =
        runTest {
            val terminal =
                PendingDeviceTerminal(
                    refusal = TerminalFailure("The code isn't right", RuntimeException()),
                    activationHold = CompletableDeferred(),
                )
            val viewModel =
                model(
                    terminal,
                    automatic = true,
                    activation = FakeTokenServerActivation(TokenServerCodeAnswer.Code("012345")),
                )
            terminal.startPending()
            terminal.activationHold?.complete(Unit)
            assertTrue(viewModel.uiState.value.isActivationOpen)

            terminal.refusal = null
            terminal.activationHold = CompletableDeferred()
            viewModel.setActivationCode("123456")
            viewModel.activate()

            assertTrue("the sheet closed under its running activation", viewModel.uiState.value.isActivationOpen)
            terminal.activationHold?.complete(Unit)
            assertFalse(viewModel.uiState.value.isActivationOpen)
        }

    @Test
    fun `with the switch on, no code opens the sheet with the line and leaves the step unfailed`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation =
                FakeTokenServerActivation(code = TokenServerCodeAnswer.NoCode("HTTP 404: No pending device."))
            val viewModel = model(terminal, automatic = true, activation = activation)

            terminal.startPending()

            val state = viewModel.uiState.value
            val line = "✗ The token server issued no code: HTTP 404: No pending device."
            assertTrue(terminal.activationCodes.isEmpty())
            assertTrue(state.isActivationOpen)
            assertEquals(line, state.sheetMessage)
            assertEquals(line, state.activationNote)
            assertEquals("Waiting for the activation code", state.activationPath)
            assertNull("a fetch that sent nothing was recorded as a refusal", state.activationFailure)
            assertEquals("", state.activationLine)
            assertFalse(state.isWorking)
            assertTrue(activationStep(state).status != StepStatus.Failed)
        }

    @Test
    fun `with the switch on, a code that is not six digits is not sent`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("12345"))
            val viewModel = model(terminal, automatic = true, activation = activation)

            terminal.startPending()

            val state = viewModel.uiState.value
            assertTrue(terminal.activationCodes.isEmpty())
            assertTrue(state.isActivationOpen)
            assertEquals("✗ The token server's code is not six digits, so it was not sent", state.sheetMessage)
            assertNull(state.activationFailure)
            assertEquals("", state.activationLine)
            assertTrue(activationStep(state).status != StepStatus.Failed)
        }

    @Test
    fun `with the switch on, a refused code on a still pending session asks for another in the sheet`() =
        runTest {
            val terminal = PendingDeviceTerminal(refusal = TerminalFailure("That code was refused", RuntimeException()))
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val viewModel = model(terminal, automatic = true, activation = activation)

            terminal.startPending()

            val state = viewModel.uiState.value
            assertTrue(state.isActivationOpen)
            assertEquals("✗ That code was refused", state.sheetMessage)
            assertEquals("✗ That code was refused", state.activationFailure)
            assertEquals("Waiting for the activation code", state.activationPath)
            assertEquals("fetched again after a refusal", 1, activation.issuedFor.size)
        }

    @Test
    fun `with the switch on, a refusal that asks for setup opens no sheet`() =
        runTest {
            val refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true)
            val terminal = PendingDeviceTerminal(refusal = refusal)
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val viewModel = model(terminal, automatic = true, activation = activation)

            terminal.startPending()

            val state = viewModel.uiState.value
            assertFalse(state.isActivationOpen)
            assertEquals("The token server's code was refused", state.activationPath)
            assertEquals(1, activation.issuedFor.size)
        }

    @Test
    fun `with the switch on, a code refused for setup is fetched again once the terminal is set up again`() =
        runTest {
            val refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true)
            val terminal = PendingDeviceTerminal(refusal = refusal)
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val viewModel = model(terminal, automatic = true, activation = activation)
            terminal.startPending()
            assertTrue(viewModel.uiState.value.setupAskedAgain)

            viewModel.enableTerminal()

            assertEquals("setting up again did not fetch a code", listOf(PENDING_ID, PENDING_ID), activation.issuedFor)
            assertEquals(listOf("012345", "012345"), terminal.activationCodes)
        }

    @Test
    fun `a typed code refused for setup stops the plan until the terminal is set up again`() =
        runTest {
            val refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true)
            val terminal = PendingDeviceTerminal(refusal = refusal)
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val setting = AutomaticActivationSetting(initial = false)
            val viewModel = model(terminal, automatic = false, activation = activation, setting = setting)
            terminal.startPending()
            viewModel.setActivationCode("123456")
            viewModel.activate()
            assertTrue(viewModel.uiState.value.setupAskedAgain)
            assertEquals(TerminalSessionState.PendingActivation, terminal.sessionState.value)

            setting.setEnabled(true)
            viewModel.openActivation()

            assertTrue("fetched a code for a device that has to be set up again", activation.issuedFor.isEmpty())
            assertEquals(listOf("123456"), terminal.activationCodes)

            viewModel.dismissActivation()
            viewModel.enableTerminal()

            assertEquals("setting up again did not resume the plan", listOf(PENDING_ID), activation.issuedFor)
        }

    @Test
    fun `a setup that fails keeps a refusal for setup holding the automatic step`() =
        runTest {
            val terminal =
                PendingDeviceTerminal(
                    refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true),
                )
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val viewModel = model(terminal, automatic = true, activation = activation)
            terminal.startPending()
            assertTrue(viewModel.uiState.value.setupAskedAgain)

            terminal.setupFailure = TerminalFailure("The service could not be reached", RuntimeException())
            viewModel.enableTerminal()

            assertEquals("fetched a code after a setup that failed", listOf(PENDING_ID), activation.issuedFor)
            assertTrue("the setup step stopped asking for setup", viewModel.uiState.value.setupAskedAgain)
            assertEquals(StepStatus.Blocked, activationStep(viewModel.uiState.value).status)
        }

    @Test
    fun `a typed code refused after a refusal for setup does not send the automatic code again`() =
        runTest {
            val terminal =
                PendingDeviceTerminal(
                    refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true),
                )
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val viewModel = model(terminal, automatic = true, activation = activation)
            terminal.startPending()
            assertTrue(viewModel.uiState.value.setupAskedAgain)

            terminal.refusal = TerminalFailure("The code isn't right", RuntimeException())
            viewModel.openActivation()
            viewModel.setActivationCode("111111")
            viewModel.activate()

            assertEquals("the automatic code was fetched again", listOf(PENDING_ID), activation.issuedFor)
            assertEquals(listOf("012345", "111111"), terminal.activationCodes)
        }

    @Test
    fun `a refusal that asks for setup holds on the next screen, which asks for setup`() =
        runTest {
            val refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true)
            val terminal = PendingDeviceTerminal(refusal = refusal)
            val shared = PendingActivationPlan()
            val setting = AutomaticActivationSetting(initial = false)
            val gone = model(terminal, automatic = false, plan = shared, setting = setting)
            terminal.startPending()
            gone.setActivationCode("123456")
            gone.activate()
            assertTrue(gone.uiState.value.setupAskedAgain)
            gone.viewModelScope.cancel()

            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val next = model(terminal, automatic = false, plan = shared, activation = activation, setting = setting)
            assertTrue("the next screen does not ask for setup", next.uiState.value.setupAskedAgain)
            assertEquals(
                "the setup step lost its reason",
                "✗ Set the terminal up again",
                next.uiState.value.activationFailure,
            )
            assertEquals(StepStatus.Failed, steps(next.uiState.value)[1].status)
            assertEquals(StepStatus.Blocked, activationStep(next.uiState.value).status)
            setting.setEnabled(true)
            next.openActivation()

            assertTrue("fetched a code for a device that has to be set up again", activation.issuedFor.isEmpty())
            assertEquals("the path line says a code is awaited", "", next.uiState.value.activationPath)

            next.dismissActivation()
            next.enableTerminal()

            assertEquals("setting up again did not resume the plan", listOf(PENDING_ID), activation.issuedFor)
        }

    @Test
    fun `the switch turned on during a typed code refused for setup fetches nothing`() =
        runTest {
            val terminal =
                PendingDeviceTerminal(
                    refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true),
                    activationHold = CompletableDeferred(),
                )
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val setting = AutomaticActivationSetting(initial = false)
            val viewModel = model(terminal, automatic = false, activation = activation, setting = setting)
            terminal.startPending()

            viewModel.setActivationCode("123456")
            viewModel.activate()
            setting.setEnabled(true)
            terminal.activationHold?.complete(Unit)

            assertTrue("fetched a code for a device that has to be set up again", activation.issuedFor.isEmpty())
            assertFalse(viewModel.uiState.value.isActivationOpen)
        }

    @Test
    fun `with the switch off, the sheet opens only once the report has ended`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(report = CompletableDeferred())
            val viewModel = model(terminal, automatic = false, activation = activation)

            terminal.startPending()

            assertEquals(listOf(PENDING_ID), activation.reportedFor)
            assertFalse("the sheet opened before the report ended", viewModel.uiState.value.isActivationOpen)
            assertEquals("Waiting for the activation code", viewModel.uiState.value.activationPath)
            assertTrue(viewModel.uiState.value.isWorking)

            activation.report.complete(ActivationIdReport.Reported)

            val state = viewModel.uiState.value
            assertTrue(state.isActivationOpen)
            assertEquals("✓ Activation ID reported to the token server", state.sheetMessage)
            assertEquals("✓ Activation ID reported to the token server", state.activationNote)
            assertFalse(state.isWorking)
            assertTrue(activation.issuedFor.isEmpty())
        }

    @Test
    fun `with the switch off, a failed report still opens the sheet once it has ended`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(report = CompletableDeferred())
            val viewModel = model(terminal, automatic = false, activation = activation)

            terminal.startPending()
            assertFalse(viewModel.uiState.value.isActivationOpen)

            activation.report.complete(ActivationIdReport.NotTaken("HTTP 500"))

            val state = viewModel.uiState.value
            assertTrue(state.isActivationOpen)
            assertEquals("✗ The token server did not take the activation ID: HTTP 500", state.sheetMessage)
            assertNull("a failed report failed the step", state.activationFailure)
        }

    @Test
    fun `turning the switch off while the code is fetched sends nothing`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = CompletableDeferred())
            val setting = AutomaticActivationSetting(initial = true)
            val viewModel = model(terminal, automatic = true, activation = activation, setting = setting)

            terminal.startPending()
            setting.setEnabled(false)
            activation.code.complete(TokenServerCodeAnswer.Code("012345"))

            assertTrue("a code was sent after the switch went off", terminal.activationCodes.isEmpty())
            assertEquals(TerminalSessionState.PendingActivation, viewModel.uiState.value.session)
            assertEquals("the manual path did not follow", listOf(PENDING_ID), activation.reportedFor)
        }

    @Test
    fun `closing the sheet while its code is fetched leaves the boxes empty`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = CompletableDeferred())
            val viewModel = model(terminal, automatic = false, activation = activation)
            terminal.startPending()

            viewModel.getActivationCode()
            viewModel.dismissActivation()
            activation.code.complete(TokenServerCodeAnswer.Code("012345"))

            val state = viewModel.uiState.value
            assertEquals(listOf(PENDING_ID), activation.issuedFor)
            assertEquals("", state.codeEntry.digits)
            assertFalse(state.isActivationOpen)
            assertFalse(state.isWorking)
        }

    @Test
    fun `closing the sheet while a typed code is refused keeps it closed, and the step says why`() =
        runTest {
            val terminal =
                PendingDeviceTerminal(
                    refusal = TerminalFailure("That code was refused", RuntimeException()),
                    activationHold = CompletableDeferred(),
                )
            val viewModel = model(terminal, automatic = false)
            terminal.startPending()

            viewModel.setActivationCode("123456")
            viewModel.activate()
            viewModel.dismissActivation()
            terminal.activationHold?.complete(Unit)

            val state = viewModel.uiState.value
            assertFalse("the refusal reopened the sheet", state.isActivationOpen)
            assertEquals("the refusal wrote into the closed sheet", "", state.sheetMessage)
            assertEquals("✗ That code was refused", state.activationFailure)
            assertEquals(StepStatus.Failed, activationStep(state).status)
        }

    @Test
    fun `a typed code that activates closes the sheet and names the typed path`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val viewModel = model(terminal, automatic = false)
            terminal.startPending()
            assertTrue("the report did not open the sheet", viewModel.uiState.value.isActivationOpen)

            viewModel.setActivationCode("123456")
            viewModel.activate()

            val state = viewModel.uiState.value
            assertFalse(state.isActivationOpen)
            assertEquals("Activated with a code entered in the sheet", state.activationPath)
        }

    @Test
    fun `sending a typed code clears the report's note from the activation step`() =
        runTest {
            val terminal = PendingDeviceTerminal(activationHold = CompletableDeferred())
            val viewModel = model(terminal, automatic = false)
            terminal.startPending()
            assertEquals("✓ Activation ID reported to the token server", viewModel.uiState.value.activationNote)

            viewModel.setActivationCode("123456")
            viewModel.activate()

            assertEquals(TerminalAction.Activate, viewModel.uiState.value.workingAction)
            assertEquals("", viewModel.uiState.value.activationNote)
            terminal.activationHold?.complete(Unit)
        }

    @Test
    fun `a refusal that ends the wait closes the sheet, though the session still reads waiting`() =
        runTest {
            val refusal = TerminalFailure("This phone must be set up again", RuntimeException())
            val terminal = PendingDeviceTerminal(refusal = refusal, refusalEndsWait = true)
            val viewModel = model(terminal, automatic = false)
            terminal.startPending()
            assertTrue("the report did not open the sheet", viewModel.uiState.value.isActivationOpen)

            viewModel.setActivationCode("123456")
            viewModel.activate()

            val state = viewModel.uiState.value
            assertEquals(TerminalSessionState.PendingActivation, state.session)
            assertFalse("the sheet stayed open on a device that is no longer waiting", state.isActivationOpen)
            assertEquals("✗ This phone must be set up again", state.activationFailure)
        }

    @Test
    fun `with the switch on, a refusal that ends the wait opens no sheet, though the session still reads waiting`() =
        runTest {
            val refusal = TerminalFailure("This phone must be set up again", RuntimeException())
            val terminal = PendingDeviceTerminal(refusal = refusal, refusalEndsWait = true)
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val viewModel = model(terminal, automatic = true, activation = activation)

            terminal.startPending()

            val state = viewModel.uiState.value
            assertEquals(TerminalSessionState.PendingActivation, state.session)
            assertEquals(listOf("012345"), terminal.activationCodes)
            assertFalse("the sheet opened on a device that is no longer waiting", state.isActivationOpen)
            assertEquals("The token server's code was refused", state.activationPath)
            assertEquals(1, activation.issuedFor.size)
        }

    @Test
    fun `an automatic code that activates closes a sheet the report opened`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val setting = AutomaticActivationSetting(initial = false)
            val viewModel = model(terminal, automatic = false, activation = activation, setting = setting)
            terminal.startPending()
            assertTrue("the report did not open the sheet", viewModel.uiState.value.isActivationOpen)
            viewModel.setActivationCode("12")

            setting.setEnabled(true)

            val state = viewModel.uiState.value
            assertEquals(listOf("012345"), terminal.activationCodes)
            assertFalse("the sheet stayed open over a ready terminal", state.isActivationOpen)
            assertEquals("", state.sheetMessage)
            assertEquals("", state.codeEntry.digits)
            assertEquals("Activated automatically from the token server", state.activationPath)
        }

    @Test
    fun `an automatic code refused for good closes a sheet the report opened`() =
        runTest {
            val refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true)
            val terminal = PendingDeviceTerminal(refusal = refusal)
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val setting = AutomaticActivationSetting(initial = false)
            val viewModel = model(terminal, automatic = false, activation = activation, setting = setting)
            terminal.startPending()
            assertTrue("the report did not open the sheet", viewModel.uiState.value.isActivationOpen)

            setting.setEnabled(true)

            val state = viewModel.uiState.value
            assertEquals(listOf("012345"), terminal.activationCodes)
            assertFalse("the sheet stayed open on a refusal that takes no other code", state.isActivationOpen)
            assertEquals("", state.sheetMessage)
            assertEquals("The token server's code was refused", state.activationPath)
        }

    @Test
    fun `the switch turned on during the report opens no sheet, and the automatic path runs once it ends`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = CompletableDeferred(), report = CompletableDeferred())
            val setting = AutomaticActivationSetting(initial = false)
            val viewModel = model(terminal, automatic = false, activation = activation, setting = setting)
            terminal.startPending()

            setting.setEnabled(true)
            assertTrue("fetched while the report was running", activation.issuedFor.isEmpty())
            activation.report.complete(ActivationIdReport.Reported)

            assertFalse("the report opened the sheet in automatic mode", viewModel.uiState.value.isActivationOpen)
            assertEquals(listOf(PENDING_ID), activation.issuedFor)
            activation.code.complete(TokenServerCodeAnswer.Code("012345"))
            assertEquals(listOf(PENDING_ID), activation.issuedFor)
            assertEquals(listOf("012345"), terminal.activationCodes)
        }

    @Test
    fun `the switch turned on during Get activation code runs the automatic path once it ends`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = CompletableDeferred())
            val setting = AutomaticActivationSetting(initial = false)
            val viewModel = model(terminal, automatic = false, activation = activation, setting = setting)
            terminal.startPending()
            assertTrue("the report did not open the sheet", viewModel.uiState.value.isActivationOpen)

            viewModel.getActivationCode()
            setting.setEnabled(true)
            assertEquals("fetched while the sheet's request was running", listOf(PENDING_ID), activation.issuedFor)
            activation.code.complete(TokenServerCodeAnswer.Code("012345"))

            assertEquals(listOf(PENDING_ID, PENDING_ID), activation.issuedFor)
            assertEquals(listOf("012345"), terminal.activationCodes)
        }

    @Test
    fun `the switch turned on during a typed activation fetches nothing once it is refused`() =
        runTest {
            val terminal =
                PendingDeviceTerminal(
                    refusal = TerminalFailure("That code was refused", RuntimeException()),
                    activationHold = CompletableDeferred(),
                )
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("123456"))
            val setting = AutomaticActivationSetting(initial = false)
            val viewModel = model(terminal, automatic = false, activation = activation, setting = setting)
            terminal.startPending()

            viewModel.setActivationCode("123456")
            viewModel.activate()
            setting.setEnabled(true)
            assertTrue("fetched while the typed code was being sent", activation.issuedFor.isEmpty())
            terminal.activationHold?.complete(Unit)

            assertTrue("fetched a code after one was sent for the id", activation.issuedFor.isEmpty())
            assertEquals(listOf("123456"), terminal.activationCodes)
            assertTrue("the sheet closed on the refusal", viewModel.uiState.value.isActivationOpen)
        }

    @Test
    fun `with the switch on, a refused code is not sent again when the switch goes off and on`() =
        runTest {
            val terminal = PendingDeviceTerminal(refusal = TerminalFailure("That code was refused", RuntimeException()))
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val setting = AutomaticActivationSetting(initial = true)
            val viewModel = model(terminal, automatic = true, activation = activation, setting = setting)
            terminal.startPending()
            assertTrue(viewModel.uiState.value.isActivationOpen)

            setting.setEnabled(false)
            assertEquals("the switch turned off did not report the id", listOf(PENDING_ID), activation.reportedFor)
            setting.setEnabled(true)
            viewModel.openActivation()

            assertEquals("fetched the refused code again", listOf(PENDING_ID), activation.issuedFor)
            assertEquals("sent the refused code again", listOf("012345"), terminal.activationCodes)
            assertEquals("Waiting for the activation code", viewModel.uiState.value.activationPath)
        }

    @Test
    fun `a typed code refused on a still pending session stops the automatic step the switch turns on`() =
        runTest {
            val terminal = PendingDeviceTerminal(refusal = TerminalFailure("That code was refused", RuntimeException()))
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("123456"))
            val setting = AutomaticActivationSetting(initial = false)
            val viewModel = model(terminal, automatic = false, activation = activation, setting = setting)
            terminal.startPending()
            viewModel.setActivationCode("123456")
            viewModel.activate()

            setting.setEnabled(true)

            assertTrue("fetched a code after one was sent for the id", activation.issuedFor.isEmpty())
            assertEquals(listOf("123456"), terminal.activationCodes)
        }

    @Test
    fun `a refused code is not sent again by the next screen when the switch goes off and on`() =
        runTest {
            val terminal = PendingDeviceTerminal(refusal = TerminalFailure("That code was refused", RuntimeException()))
            val shared = PendingActivationPlan()
            val setting = AutomaticActivationSetting(initial = true)
            val first = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val gone = model(terminal, automatic = true, plan = shared, activation = first, setting = setting)
            terminal.startPending()
            assertEquals(listOf("012345"), terminal.activationCodes)
            gone.viewModelScope.cancel()

            val second = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val next = model(terminal, automatic = true, plan = shared, activation = second, setting = setting)
            setting.setEnabled(false)
            setting.setEnabled(true)
            next.openActivation()

            assertTrue("the next screen fetched the refused code again", second.issuedFor.isEmpty())
            assertEquals("sent the refused code again", listOf("012345"), terminal.activationCodes)
        }

    @Test
    fun `Get activation code asked twice while the first runs asks the token server once`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = CompletableDeferred())
            val viewModel = model(terminal, automatic = false, activation = activation)
            terminal.startPending()

            viewModel.getActivationCode()
            viewModel.getActivationCode()

            assertEquals(listOf(PENDING_ID), activation.issuedFor)
            activation.code.complete(TokenServerCodeAnswer.Code("012345"))
        }

    @Test
    fun `the automatic path's claim is released when the screen goes away mid-fetch`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = CompletableDeferred())
            val viewModel = model(terminal, automatic = true, activation = activation)
            terminal.startPending()
            assertEquals(TerminalAction.Activate, viewModel.uiState.value.workingAction)

            viewModel.viewModelScope.cancel()

            assertNull("the claim outlived the fetch", viewModel.uiState.value.workingAction)
            assertFalse(viewModel.uiState.value.isWorking)
        }

    @Test
    fun `Get activation code fills the boxes, leading zero kept`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val viewModel = model(terminal, automatic = false, activation = activation)
            terminal.startPending()

            viewModel.getActivationCode()

            assertEquals("012345", viewModel.uiState.value.codeEntry.digits)
            assertEquals("", viewModel.uiState.value.sheetMessage)
        }

    @Test
    fun `Get activation code answered with a refusal shows the status and the detail`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val refused =
                TokenServerCodeAnswer.from(
                    JsonPostResult.Answered(404, """{"detail":"No pending device."}"""),
                )
            val activation = FakeTokenServerActivation(code = refused)
            val viewModel = model(terminal, automatic = false, activation = activation)
            terminal.startPending()

            viewModel.getActivationCode()

            val state = viewModel.uiState.value
            assertEquals("✗ The token server issued no code: HTTP 404: No pending device.", state.sheetMessage)
            assertEquals("", state.codeEntry.digits)
        }

    @Test
    fun `a trigger while setup is working asks nothing, and the end of setup acts once`() =
        runTest {
            val terminal = PendingDeviceTerminal(setupHold = CompletableDeferred())
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val plan = PendingActivationPlan()
            val viewModel = model(terminal, automatic = true, plan = plan, activation = activation)

            viewModel.enableTerminal()
            viewModel.onAppear()

            assertEquals(TerminalSessionState.PendingActivation, viewModel.uiState.value.session)
            assertTrue("fetched while setup was working", activation.issuedFor.isEmpty())
            assertFalse("recorded as handled while setup was working", plan.hasHandled(PENDING_ID))

            terminal.setupHold?.complete(Unit)

            assertEquals(listOf(PENDING_ID), activation.issuedFor)
            assertEquals(listOf("012345"), terminal.activationCodes)
        }

    @Test
    fun `the same id after setting up again is not fetched again`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation()
            val viewModel = model(terminal, automatic = true, activation = activation)
            terminal.startPending()
            viewModel.dismissActivation()

            viewModel.enableTerminal()

            assertEquals(1, activation.issuedFor.size)
            assertEquals("Waiting for the activation code", viewModel.uiState.value.activationPath)
        }

    @Test
    fun `a second screen sharing the plan does not fetch the same id again`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val shared = PendingActivationPlan()
            val first = FakeTokenServerActivation()
            model(terminal, automatic = true, plan = shared, activation = first)
            terminal.startPending()
            assertEquals(1, first.issuedFor.size)
            assertEquals(TerminalSessionState.PendingActivation, terminal.sessionState.value)

            val second = FakeTokenServerActivation()
            model(terminal, automatic = true, plan = shared, activation = second)
            val fresh = FakeTokenServerActivation()
            model(terminal, automatic = true, plan = PendingActivationPlan(), activation = fresh)

            assertTrue("a shared plan fetched the same id again", second.issuedFor.isEmpty())
            assertEquals("a fresh plan did not fetch", 1, fresh.issuedFor.size)
        }

    @Test
    fun `a report cut off by the screen going away is sent by the next screen`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val shared = PendingActivationPlan()
            val first = FakeTokenServerActivation(report = CompletableDeferred())
            val gone = model(terminal, automatic = false, plan = shared, activation = first)
            terminal.startPending()
            assertEquals(listOf(PENDING_ID), first.reportedFor)

            gone.viewModelScope.cancel()
            val second = FakeTokenServerActivation()
            val next = model(terminal, automatic = false, plan = shared, activation = second)

            assertEquals("the next screen did not send the report", listOf(PENDING_ID), second.reportedFor)
            assertTrue(next.uiState.value.isActivationOpen)
            assertFalse("the cut-off report went on after the screen went away", gone.uiState.value.isActivationOpen)
            assertFalse(gone.uiState.value.isReportingId)
        }

    @Test
    fun `two screens alive at once over one plan send the automatic code once`() =
        runTest {
            val terminal = PendingDeviceTerminal(activationHold = CompletableDeferred())
            val shared = PendingActivationPlan()
            val firstCode = CompletableDeferred<TokenServerCodeAnswer>()
            val leaving =
                model(terminal, automatic = true, plan = shared, activation = FakeTokenServerActivation(firstCode))
            terminal.startPending()
            val secondCode = CompletableDeferred<TokenServerCodeAnswer>()
            val arriving = FakeTokenServerActivation(secondCode)
            val next = model(terminal, automatic = true, plan = shared, activation = arriving)

            firstCode.complete(TokenServerCodeAnswer.Code("012345"))
            secondCode.complete(TokenServerCodeAnswer.Code("012345"))
            terminal.activationHold?.complete(Unit)

            assertEquals("the code was sent by both screens", listOf("012345"), terminal.activationCodes)
            assertFalse(next.uiState.value.isWorking)
            assertFalse(leaving.uiState.value.isWorking)
            assertEquals("the screen still says a code is awaited", "", next.uiState.value.activationPath)
        }

    @Test
    fun `an automatic code refused on a leaving screen opens the sheet on the screen that stays`() =
        runTest {
            val refusal = TerminalFailure("The code isn't right", RuntimeException())
            val terminal = PendingDeviceTerminal(refusal = refusal, activationHold = CompletableDeferred())
            val shared = PendingActivationPlan()
            val leaving =
                model(
                    terminal,
                    automatic = true,
                    plan = shared,
                    activation = FakeTokenServerActivation(TokenServerCodeAnswer.Code("012345")),
                )
            terminal.startPending()
            assertEquals("the leaving screen did not send its code", listOf("012345"), terminal.activationCodes)
            val staying =
                model(
                    terminal,
                    automatic = true,
                    plan = shared,
                    activation = FakeTokenServerActivation(TokenServerCodeAnswer.Code("012345")),
                )
            assertFalse(staying.uiState.value.isActivationOpen)

            terminal.activationHold?.complete(Unit)

            assertEquals("the code was sent by both screens", listOf("012345"), terminal.activationCodes)
            val shown = staying.uiState.value
            assertTrue("the staying screen did not open the sheet", shown.isActivationOpen)
            assertEquals(leaving.uiState.value.sheetMessage, shown.sheetMessage)
            assertTrue("the refusal is not on the staying screen", shown.sheetMessage.contains("The code isn't right"))
            assertEquals("", shown.codeEntry.digits)
        }

    @Test
    fun `an automatic code refused for setup on a leaving screen asks for setup on the screen that stays`() =
        runTest {
            val refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true)
            val terminal = PendingDeviceTerminal(refusal = refusal, activationHold = CompletableDeferred())
            val shared = PendingActivationPlan()
            model(
                terminal,
                automatic = true,
                plan = shared,
                activation = FakeTokenServerActivation(TokenServerCodeAnswer.Code("012345")),
            )
            terminal.startPending()
            val staying =
                model(
                    terminal,
                    automatic = true,
                    plan = shared,
                    activation = FakeTokenServerActivation(TokenServerCodeAnswer.Code("012345")),
                )
            assertFalse(staying.uiState.value.setupAskedAgain)
            staying.openActivation()
            assertTrue(staying.uiState.value.isActivationOpen)

            terminal.activationHold?.complete(Unit)

            val shown = staying.uiState.value
            assertTrue("the staying screen did not ask for setup", shown.setupAskedAgain)
            assertEquals("the staying screen still says a code is on its way", "", shown.activationPath)
            assertFalse(shown.isActivationOpen)
        }

    @Test
    fun `a screen opened after an automatic refusal stays closed while the session waits under another id`() =
        runTest {
            val terminal = PendingDeviceTerminal(refusal = TerminalFailure("The code isn't right", RuntimeException()))
            val shared = PendingActivationPlan()
            model(
                terminal,
                automatic = true,
                plan = shared,
                activation = FakeTokenServerActivation(TokenServerCodeAnswer.Code("012345")),
            )
            terminal.startPending()
            terminal.pendingId = "pending-2"

            // Its report never answers, so nothing but the plan can open the sheet or write its line.
            val silent = FakeTokenServerActivation(report = CompletableDeferred())
            val later = model(terminal, automatic = false, plan = shared, activation = silent)

            assertEquals("the later screen did not report its own id", listOf("pending-2"), silent.reportedFor)
            assertFalse("the sheet opened on another id's refusal", later.uiState.value.isActivationOpen)
            assertEquals("", later.uiState.value.sheetMessage)
        }

    @Test
    fun `a hold for setup answered on one screen lifts on the other, and comes back on the next refusal`() =
        runTest {
            val refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true)
            val terminal = PendingDeviceTerminal(refusal = refusal)
            val shared = PendingActivationPlan()
            val first = model(terminal, automatic = false, plan = shared)
            val second = model(terminal, automatic = false, plan = shared)
            terminal.startPending()
            first.setActivationCode("123456")
            first.activate()
            assertTrue("the other screen does not ask for setup", second.uiState.value.setupAskedAgain)
            assertEquals(StepStatus.Failed, steps(second.uiState.value)[1].status)

            second.enableTerminal()

            val lifted = first.uiState.value
            assertFalse("the hold stayed on the screen that did not set up", lifted.setupAskedAgain)
            assertNull("the setup step kept the answered refusal", lifted.activationFailure)
            assertTrue(steps(lifted)[1].status != StepStatus.Failed)

            second.setActivationCode("654321")
            second.activate()

            assertTrue("the next refusal for setup did not hold the other screen", first.uiState.value.setupAskedAgain)
            assertEquals(StepStatus.Failed, steps(first.uiState.value)[1].status)
        }

    @Test
    fun `a hold for setup shows its own reason over a screen's older refusal`() =
        runTest {
            val terminal = PendingDeviceTerminal(refusal = TerminalFailure("The code isn't right", RuntimeException()))
            val shared = PendingActivationPlan()
            val first = model(terminal, automatic = false, plan = shared)
            val second = model(terminal, automatic = false, plan = shared)
            terminal.startPending()
            second.setActivationCode("111111")
            second.activate()
            assertEquals("✗ The code isn't right", second.uiState.value.activationFailure)

            terminal.refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true)
            first.setActivationCode("123456")
            first.activate()

            assertEquals("✗ Set the terminal up again", second.uiState.value.activationFailure)
        }

    @Test
    fun `a refusal for setup that ends the wait holds every screen`() =
        runTest {
            val refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true)
            val terminal = PendingDeviceTerminal(refusal = refusal, refusalEndsWait = true)
            val shared = PendingActivationPlan()
            val first = model(terminal, automatic = false, plan = shared)
            val second = model(terminal, automatic = false, plan = shared)
            terminal.startPending()
            first.setActivationCode("123456")
            first.activate()
            assertNull(terminal.activationId())

            assertTrue("the other screen does not ask for setup", second.uiState.value.setupAskedAgain)
            assertEquals("✗ Set the terminal up again", second.uiState.value.activationFailure)
            assertTrue("the screen that was refused stopped asking", first.uiState.value.setupAskedAgain)
        }

    @Test
    fun `a session waiting under a new id after a hold with no id lifts it on every screen and runs the step`() =
        runTest {
            val refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true)
            val terminal = PendingDeviceTerminal(refusal = refusal, refusalEndsWait = true)
            val shared = PendingActivationPlan()
            val report = FakeTokenServerActivation()
            val first = model(terminal, automatic = false, plan = shared, activation = report)
            val second = model(terminal, automatic = false, plan = shared)
            terminal.startPending()
            first.setActivationCode("123456")
            first.activate()
            assertTrue(second.uiState.value.setupAskedAgain)

            terminal.pendingId = "pending-2"
            terminal.stopWaiting()
            terminal.startPending()

            assertFalse("the hold stayed on a screen over a new wait", first.uiState.value.setupAskedAgain)
            assertFalse("the hold stayed on a screen over a new wait", second.uiState.value.setupAskedAgain)
            assertEquals("the new id was not reported", listOf(PENDING_ID, "pending-2"), report.reportedFor)
        }

    @Test
    fun `a fetch answered after another screen's refusal for setup sends nothing and opens no sheet`() =
        runTest {
            val refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true)
            val terminal = PendingDeviceTerminal(refusal = refusal)
            val shared = PendingActivationPlan()
            val fetch = FakeTokenServerActivation(code = CompletableDeferred())
            val fetching = model(terminal, automatic = true, plan = shared, activation = fetch)
            val typing = model(terminal, automatic = false, plan = shared, setting = AutomaticActivationSetting(false))
            terminal.startPending()
            assertEquals(listOf(PENDING_ID), fetch.issuedFor)
            typing.setActivationCode("123456")
            typing.activate()
            assertTrue(fetching.uiState.value.setupAskedAgain)

            fetch.code.complete(TokenServerCodeAnswer.NoCode("HTTP 404"))

            val shown = fetching.uiState.value
            assertFalse("the sheet opened on a held id", shown.isActivationOpen)
            assertEquals("the path line says a code is awaited", "", shown.activationPath)
            assertTrue(shown.setupAskedAgain)
        }

    @Test
    fun `a fetched code answered after another screen's refusal for setup is not sent`() =
        runTest {
            val refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true)
            val terminal = PendingDeviceTerminal(refusal = refusal)
            val shared = PendingActivationPlan()
            val fetch = FakeTokenServerActivation(code = CompletableDeferred())
            val fetching = model(terminal, automatic = true, plan = shared, activation = fetch)
            terminal.startPending()
            // Another screen's refusal, held with no code recorded as sent, so only the hold can stop this send.
            shared.setupAsked(PENDING_ID, reason = "✗ Set the terminal up again")

            fetch.code.complete(TokenServerCodeAnswer.Code("012345"))

            assertTrue("a code was sent for a held id", terminal.activationCodes.isEmpty())
            assertEquals("", fetching.uiState.value.activationPath)
        }

    @Test
    fun `a report answered after another screen's refusal for setup opens no sheet`() =
        runTest {
            val refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true)
            val terminal = PendingDeviceTerminal(refusal = refusal)
            val shared = PendingActivationPlan()
            val report = FakeTokenServerActivation(report = CompletableDeferred())
            val reporting = model(terminal, automatic = false, plan = shared, activation = report)
            val typing = model(terminal, automatic = false, plan = shared)
            terminal.startPending()
            assertEquals(listOf(PENDING_ID), report.reportedFor)
            typing.setActivationCode("123456")
            typing.activate()

            report.report.complete(ActivationIdReport.Reported)

            val shown = reporting.uiState.value
            assertFalse("the sheet opened on a held id", shown.isActivationOpen)
            assertEquals("the path line says a code is awaited", "", shown.activationPath)
            assertTrue(shown.setupAskedAgain)
        }

    @Test
    fun `the screen whose typed code is refused for setup drops the waiting line, as the other screen does`() =
        runTest {
            val refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true)
            val terminal = PendingDeviceTerminal(refusal = refusal)
            val shared = PendingActivationPlan()
            val refused = model(terminal, automatic = false, plan = shared)
            val other = model(terminal, automatic = false, plan = shared)
            terminal.startPending()
            assertEquals("Waiting for the activation code", refused.uiState.value.activationPath)
            refused.setActivationCode("123456")

            refused.activate()

            assertEquals("the refused screen still says a code is awaited", "", refused.uiState.value.activationPath)
            assertEquals("", other.uiState.value.activationPath)
            assertTrue(refused.uiState.value.setupAskedAgain)
        }

    @Test
    fun `a failed setup that ends the wait drops the hold's reason on every screen`() =
        runTest {
            val refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true)
            val terminal = PendingDeviceTerminal(refusal = refusal)
            val shared = PendingActivationPlan()
            val setting = model(terminal, automatic = false, plan = shared)
            val other = model(terminal, automatic = false, plan = shared)
            terminal.startPending()
            setting.setActivationCode("123456")
            setting.activate()
            assertTrue(other.uiState.value.setupAskedAgain)

            terminal.setupFailure = TerminalFailure("The service could not be reached", RuntimeException())
            terminal.setupFailureState = TerminalSessionState.Error
            setting.enableTerminal()
            val later = model(terminal, automatic = false, plan = shared)

            assertTrue("a failed setup answered the hold", shared.holdsForSetup)
            for ((name, screen) in listOf("setting" to setting, "other" to other, "later" to later)) {
                val shown = screen.uiState.value
                assertFalse("the hold hid the setup's own failure on $name", shown.setupAskedAgain)
                assertNull("the $name screen shows the hold's reason over the setup's failure", shown.activationFailure)
            }
        }

    @Test
    fun `a setup cut off by its screen going away leaves the hold for the next screen`() =
        runTest {
            val terminal = PendingDeviceTerminal(setupHold = CompletableDeferred())
            val shared = PendingActivationPlan()
            val leaving = model(terminal, automatic = false, plan = shared)
            terminal.startPending()
            shared.setupAsked(PENDING_ID, reason = "✗ Set the terminal up again")
            leaving.enableTerminal()
            assertTrue(leaving.uiState.value.isWorking)

            leaving.viewModelScope.cancel()
            val next = model(terminal, automatic = false, plan = shared)

            assertTrue("the cut-off setup answered the hold", shared.holdsForSetup)
            assertTrue(next.uiState.value.setupAskedAgain)
            assertEquals("✗ Set the terminal up again", next.uiState.value.activationFailure)
        }

    @Test
    fun `a typed code cut off by its screen going away leaves the hold for the next screen`() =
        runTest {
            val terminal = PendingDeviceTerminal(activationHold = CompletableDeferred())
            val shared = PendingActivationPlan()
            val leaving = model(terminal, automatic = false, plan = shared)
            terminal.startPending()
            shared.setupAsked(PENDING_ID, reason = "✗ Set the terminal up again")
            leaving.setActivationCode("123456")
            leaving.activate()
            assertTrue(leaving.uiState.value.isWorking)

            leaving.viewModelScope.cancel()
            val next = model(terminal, automatic = false, plan = shared)

            assertTrue("the cut-off activation answered the hold", shared.holdsForSetup)
            assertTrue(next.uiState.value.setupAskedAgain)
        }

    @Test
    fun `the sheet opened while a refusal for setup holds stays open`() =
        runTest {
            val refusal = TerminalFailure("Set the terminal up again", RuntimeException(), asksForSetup = true)
            val terminal = PendingDeviceTerminal(refusal = refusal)
            val viewModel = model(terminal, automatic = false)
            terminal.startPending()
            viewModel.setActivationCode("123456")
            viewModel.activate()
            assertTrue(viewModel.uiState.value.setupAskedAgain)
            assertFalse(viewModel.uiState.value.isActivationOpen)

            viewModel.openActivation()

            assertTrue("the hold closed the sheet the operator opened", viewModel.uiState.value.isActivationOpen)
        }

    @Test
    fun `a change to the shared plan does not send a failed report again`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val shared = PendingActivationPlan()
            val activation =
                FakeTokenServerActivation(report = CompletableDeferred(ActivationIdReport.NotTaken("HTTP 500")))
            model(terminal, automatic = false, plan = shared, activation = activation)
            terminal.startPending()
            assertEquals(listOf(PENDING_ID), activation.reportedFor)

            shared.automaticCodeRefused("pending-9", "✗ The code isn't right")

            assertEquals("a plan change sent the failed report again", listOf(PENDING_ID), activation.reportedFor)
        }

    @Test
    fun `a refusal already shown on a screen does not empty the boxes on its next trigger`() =
        runTest {
            val terminal = PendingDeviceTerminal(refusal = TerminalFailure("The code isn't right", RuntimeException()))
            val viewModel =
                model(
                    terminal,
                    automatic = true,
                    activation = FakeTokenServerActivation(TokenServerCodeAnswer.Code("012345")),
                )
            terminal.startPending()
            assertTrue(viewModel.uiState.value.isActivationOpen)
            viewModel.setActivationCode("123")

            viewModel.onAppear()

            assertEquals("the boxes were emptied", "123", viewModel.uiState.value.codeEntry.digits)
        }

    @Test
    fun `a refusal dismissed on one screen does not open the sheet on a screen opened later`() =
        runTest {
            val terminal = PendingDeviceTerminal(refusal = TerminalFailure("The code isn't right", RuntimeException()))
            val shared = PendingActivationPlan()
            val first =
                model(
                    terminal,
                    automatic = true,
                    plan = shared,
                    activation = FakeTokenServerActivation(TokenServerCodeAnswer.Code("012345")),
                )
            terminal.startPending()
            assertTrue(first.uiState.value.isActivationOpen)
            first.dismissActivation()

            val later = model(terminal, automatic = true, plan = shared, activation = FakeTokenServerActivation())

            assertFalse("a dismissed refusal opened the sheet again", later.uiState.value.isActivationOpen)
        }

    @Test
    fun `a screen opened after an automatic refusal shows it while the session still waits`() =
        runTest {
            val terminal = PendingDeviceTerminal(refusal = TerminalFailure("The code isn't right", RuntimeException()))
            val shared = PendingActivationPlan()
            model(
                terminal,
                automatic = true,
                plan = shared,
                activation = FakeTokenServerActivation(TokenServerCodeAnswer.Code("012345")),
            )
            terminal.startPending()

            val later = model(terminal, automatic = true, plan = shared, activation = FakeTokenServerActivation())

            assertTrue("the later screen did not open the sheet", later.uiState.value.isActivationOpen)
            assertTrue(
                later.uiState.value.sheetMessage
                    .contains("The code isn't right"),
            )
        }

    @Test
    fun `a screen opened after an automatic refusal stays closed once the session stops waiting`() =
        runTest {
            val terminal = PendingDeviceTerminal(refusal = TerminalFailure("The code isn't right", RuntimeException()))
            val shared = PendingActivationPlan()
            model(
                terminal,
                automatic = true,
                plan = shared,
                activation = FakeTokenServerActivation(TokenServerCodeAnswer.Code("012345")),
            )
            terminal.startPending()
            terminal.stopWaiting()

            val later = model(terminal, automatic = true, plan = shared, activation = FakeTokenServerActivation())

            assertFalse(
                "a refusal for a session no longer waiting opened the sheet",
                later.uiState.value.isActivationOpen,
            )
            assertEquals("", later.uiState.value.sheetMessage)
        }

    @Test
    fun `an automatic code refused while the session waits leaves the boxes empty`() =
        runTest {
            val refusal = TerminalFailure("The code isn't right", RuntimeException())
            val terminal = PendingDeviceTerminal(refusal = refusal)
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val setting = AutomaticActivationSetting(initial = false)
            val viewModel = model(terminal, automatic = false, activation = activation, setting = setting)
            terminal.startPending()
            viewModel.getActivationCode()
            assertEquals("012345", viewModel.uiState.value.codeEntry.digits)

            setting.setEnabled(true)

            assertEquals(listOf("012345"), terminal.activationCodes)
            assertTrue(viewModel.uiState.value.isActivationOpen)
            assertEquals("the refused code is still in the boxes", "", viewModel.uiState.value.codeEntry.digits)
        }

    @Test
    fun `get activation code says why when the device is not waiting for one`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation()
            val viewModel = model(terminal, automatic = false, activation = activation)

            viewModel.getActivationCode()

            assertTrue(activation.issuedFor.isEmpty())
            assertEquals(
                "✗ This device is not waiting for an activation code",
                viewModel.uiState.value.sheetMessage,
            )
        }

    @Test
    fun `an automatic fetch cut off by the screen going away is made by the next screen`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val shared = PendingActivationPlan()
            val first = FakeTokenServerActivation(code = CompletableDeferred())
            val gone = model(terminal, automatic = true, plan = shared, activation = first)
            terminal.startPending()

            gone.viewModelScope.cancel()
            val second = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            model(terminal, automatic = true, plan = shared, activation = second)

            assertEquals("the next screen did not fetch", listOf(PENDING_ID), second.issuedFor)
            assertEquals(listOf("012345"), terminal.activationCodes)
        }

    @Test
    fun `an automatic fetch still running after its screen went away is made again by the next screen at once`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val shared = PendingActivationPlan()
            val held = CompletableDeferred<TokenServerCodeAnswer>()
            val first = FakeTokenServerActivation(code = held, outlivesCaller = true)
            val gone = model(terminal, automatic = true, plan = shared, activation = first)
            terminal.startPending()

            gone.viewModelScope.cancel()
            // No code for the next screen, so nothing is sent and only the plan stops a third fetch.
            val second = FakeTokenServerActivation()
            model(terminal, automatic = true, plan = shared, activation = second)
            assertEquals("the next screen waited for the cut-off request", listOf(PENDING_ID), second.issuedFor)

            held.complete(TokenServerCodeAnswer.Code("012345"))
            assertEquals(TerminalSessionState.PendingActivation, terminal.sessionState.value)
            val third = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            model(terminal, automatic = true, plan = shared, activation = third)
            assertTrue("the cut-off request's end marked the step again", third.issuedFor.isEmpty())
            assertTrue(terminal.activationCodes.isEmpty())
        }

    @Test
    fun `a report still running after its screen went away is sent again by the next screen at once`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val shared = PendingActivationPlan()
            val held = CompletableDeferred<ActivationIdReport>()
            val first = FakeTokenServerActivation(report = held, outlivesCaller = true)
            val gone = model(terminal, automatic = false, plan = shared, activation = first)
            terminal.startPending()

            gone.viewModelScope.cancel()
            val second = FakeTokenServerActivation()
            model(terminal, automatic = false, plan = shared, activation = second)
            assertEquals("the next screen waited for the cut-off report", listOf(PENDING_ID), second.reportedFor)

            held.complete(ActivationIdReport.Reported)
            val third = FakeTokenServerActivation()
            model(terminal, automatic = false, plan = shared, activation = third)
            assertTrue("the cut-off report's end marked the step again", third.reportedFor.isEmpty())
        }

    @Test
    fun `an automatic code cut off while it is sent is not sent again by the next screen`() =
        runTest {
            val terminal = PendingDeviceTerminal(activationHold = CompletableDeferred())
            val shared = PendingActivationPlan()
            val first = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val gone = model(terminal, automatic = true, plan = shared, activation = first)
            terminal.startPending()
            assertEquals(listOf("012345"), terminal.activationCodes)

            gone.viewModelScope.cancel()
            // A cut-off activation leaves the session waiting, as the SDK's does.
            assertEquals(TerminalSessionState.PendingActivation, terminal.sessionState.value)
            val second = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            model(terminal, automatic = true, plan = shared, activation = second)

            assertTrue("a code that may have been spent was fetched again", second.issuedFor.isEmpty())
            assertEquals(listOf("012345"), terminal.activationCodes)
        }

    @Test
    fun `the switch's first value is not taken for a change`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            terminal.startPending()
            val activation =
                FakeTokenServerActivation(report = CompletableDeferred(ActivationIdReport.NotTaken("HTTP 500")))

            model(terminal, automatic = false, activation = activation)

            assertEquals(listOf(PENDING_ID), activation.reportedFor)
        }

    @Test
    fun `asking for the code sends a failed report again`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation =
                FakeTokenServerActivation(report = CompletableDeferred(ActivationIdReport.NotTaken("HTTP 500")))
            val viewModel = model(terminal, automatic = false, activation = activation)
            terminal.startPending()
            viewModel.dismissActivation()

            activation.report = CompletableDeferred(ActivationIdReport.Reported)
            viewModel.openActivation()

            assertEquals(listOf(PENDING_ID, PENDING_ID), activation.reportedFor)
            assertEquals("✓ Activation ID reported to the token server", viewModel.uiState.value.activationNote)
        }

    @Test
    fun `the state's description carries neither a typed code nor an issued one`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val activation = FakeTokenServerActivation(code = TokenServerCodeAnswer.Code("012345"))
            val viewModel = model(terminal, automatic = false, activation = activation)
            terminal.startPending()

            viewModel.getActivationCode()
            assertEquals("012345", viewModel.uiState.value.codeEntry.digits)
            assertFalse(
                viewModel.uiState.value
                    .toString()
                    .contains("012345"),
            )

            viewModel.setActivationCode("987654")
            assertFalse(
                viewModel.uiState.value
                    .toString()
                    .contains("987654"),
            )
        }

    @Test
    fun `the state's description carries no code, activation id or token server line`() =
        runTest {
            val terminal = PendingDeviceTerminal()
            val viewModel = model(terminal, automatic = false, activation = FakeTokenServerActivation())
            terminal.startPending()
            val line = "✗ The token server issued no code: HTTP 404: device $PENDING_ID"

            val description =
                viewModel.uiState.value
                    .copy(
                        codeEntry = ActivationCodeEntry.of("012345"),
                        activationId = PENDING_ID,
                        sheetMessage = line,
                        activationNote = line,
                        activationFailure = line,
                        activationLine = line,
                        setupLine = line,
                    ).toString()

            for (secret in listOf("012345", PENDING_ID, "HTTP 404")) {
                assertFalse("the description carries $secret: $description", description.contains(secret))
            }
        }

    private companion object {
        const val PENDING_ID = "pending-1"

        /** How long a test waits on a real socket before calling the screen stuck. */
        const val BOUND_MILLIS = 3_000L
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

/**
 * The token server's activation routes, each answering from a deferred, so a test can hold the screen mid-call.
 *
 * @property code what [issueCode] answers, once complete.
 * @property report what [reportId] answers, once complete.
 */
private class FakeTokenServerActivation(
    var code: CompletableDeferred<TokenServerCodeAnswer> =
        CompletableDeferred(TokenServerCodeAnswer.NoCode("HTTP 404")),
    var report: CompletableDeferred<ActivationIdReport> = CompletableDeferred(ActivationIdReport.Reported),
    private val outlivesCaller: Boolean = false,
) : TokenServerActivation {
    constructor(code: TokenServerCodeAnswer) : this(code = CompletableDeferred(code))

    val issuedFor = mutableListOf<String>()
    val reportedFor = mutableListOf<String>()

    override suspend fun issueCode(
        entry: String,
        deviceId: String,
    ): TokenServerCodeAnswer {
        issuedFor += deviceId
        return answer(code)
    }

    override suspend fun reportId(
        entry: String,
        deviceId: String,
    ): ActivationIdReport {
        reportedFor += deviceId
        return answer(report)
    }

    /**
     * Waits for [deferred]. With [outlivesCaller] the wait goes on past the caller's cancellation, as a blocking
     * request does, and then throws that cancellation, as the client's `withContext` does.
     */
    private suspend fun <T> answer(deferred: CompletableDeferred<T>): T {
        if (!outlivesCaller) return deferred.await()
        val value = withContext(NonCancellable) { deferred.await() }
        currentCoroutineContext().ensureActive()
        return value
    }
}

/**
 * A device that waits for activation once set up, and records every code sent to it.
 *
 * @property refusal what every activation answers, or null to activate.
 * @property setupHold when set, setup publishes the waiting state and then holds until it completes.
 * @property activationHold when set, an activation holds until it completes.
 * @property refusalEndsWait when true, a refusal ends the wait in what [activationId] reads at once, while
 *   [sessionState] is not published and still reads waiting.
 */
private class PendingDeviceTerminal(
    var refusal: Throwable? = null,
    val setupHold: CompletableDeferred<Unit>? = null,
    var activationHold: CompletableDeferred<Unit>? = null,
    private val refusalEndsWait: Boolean = false,
) : TerminalController {
    private val session = MutableStateFlow(TerminalSessionState.Idle)
    private val ready = MutableStateFlow(false)

    override val sessionState: StateFlow<TerminalSessionState> = session.asStateFlow()
    override val sessionStateNames: Flow<String> = MutableSharedFlow(extraBufferCapacity = 64)
    override val isReady: StateFlow<Boolean> = ready.asStateFlow()
    override val failureReason: StateFlow<TerminalFailureReason?> = MutableStateFlow(null)
    override val deviceFailure: StateFlow<String?> = MutableStateFlow(null)

    val activationCodes = mutableListOf<String>()

    /** What a setup answers once the session waits again; null for success. */
    var setupFailure: Throwable? = null

    /** Where a failed setup leaves the session, when not waiting for activation. */
    var setupFailureState: TerminalSessionState? = null

    /** The wait ended in the device itself, before [sessionState] says so. */
    private var waitEnded = false

    /** The ID the session waits under; a new setup can land on another. */
    var pendingId = "pending-1"

    /** Ends the wait without an activation, as a session reset would. */
    fun stopWaiting() {
        session.value = TerminalSessionState.Idle
    }

    /** Lands the session on waiting for activation, as a setup that ended there would. */
    fun startPending() {
        waitEnded = false
        session.value = TerminalSessionState.PendingActivation
    }

    /** An activation was accepted, so the next setup brings the reader up instead of waiting again. */
    private var activated = false

    /** How many setups ran. */
    var setups = 0

    /** When set, the setup after an accepted activation holds here until it completes. */
    var holdAfterActivation: CompletableDeferred<Unit>? = null

    /** When set, the setup after an accepted activation lands a new wait under this ID instead of Ready. */
    var waitAfterActivation: String? = null

    /** When set, the setup after an accepted activation fails with this and leaves the session errored. */
    var failAfterActivation: Throwable? = null

    override suspend fun initialize(): Result<Unit> {
        setups++
        waitEnded = false
        session.value = TerminalSessionState.AttestingDevice
        if (activated) {
            holdAfterActivation?.await()
            waitAfterActivation?.let { id ->
                waitAfterActivation = null
                activated = false
                pendingId = id
                session.value = TerminalSessionState.PendingActivation
                return Result.success(Unit)
            }
            failAfterActivation?.let { failure ->
                session.value = TerminalSessionState.Error
                return Result.failure(failure)
            }
            session.value = TerminalSessionState.Ready
            ready.value = true
            return Result.success(Unit)
        }
        session.value = TerminalSessionState.PendingActivation
        setupHold?.await()
        val failure = setupFailure ?: return Result.success(Unit)
        setupFailureState?.let { session.value = it }
        return Result.failure(failure)
    }

    override suspend fun charge(amount: BigDecimal): Result<ChargeReceipt> =
        Result.failure(IllegalStateException("The terminal is not ready"))

    override suspend fun activateDevice(activationCode: String): Result<Unit> {
        activationCodes += activationCode
        activationHold?.await()
        refusal?.let {
            waitEnded = refusalEndsWait
            return Result.failure(it)
        }
        // The session rests until the setup the screen runs next brings the reader up.
        activated = true
        session.value = TerminalSessionState.Idle
        return Result.success(Unit)
    }

    override suspend fun close(paymentTransId: String): Result<Unit> =
        Result.failure(IllegalStateException("No payment"))

    override fun activationId(): String? =
        pendingId.takeIf { session.value == TerminalSessionState.PendingActivation && !waitEnded }
}

/**
 * A token server that takes every request and answers none, until it is closed.
 *
 * @property arrived counted down once a whole request has arrived.
 */
private class HeldRequests : java.io.Closeable {
    private val listener = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
    private val release = CountDownLatch(1)
    val arrived = CountDownLatch(1)
    val baseUrl = "http://127.0.0.1:${listener.localPort}"

    private val accepting =
        thread(isDaemon = true) {
            runCatching {
                while (!listener.isClosed) {
                    val socket = listener.accept()
                    thread(isDaemon = true) { socket.use(::hold) }
                }
            }
        }

    private fun hold(socket: Socket) {
        runCatching {
            drainHttpRequest(socket.getInputStream())
            arrived.countDown()
            release.await(HOLD_MILLIS, MILLISECONDS)
        }
    }

    override fun close() {
        release.countDown()
        listener.close()
        accepting.join(HOLD_MILLIS)
    }

    private companion object {
        const val HOLD_MILLIS = 30_000L
    }
}
