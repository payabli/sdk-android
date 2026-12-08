package com.payabli.example.app.demo.terminal

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

/**
 * The stand-in has to walk the same sequence the real terminal will: the Tap to pay screen's button
 * states and chip transitions are driven entirely by it, and nothing else here covers them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DemoTerminalControllerTest {
    // Zero delay: runTest's scheduler skips delays anyway, and this keeps the intent explicit.
    private fun controller() = DemoTerminalController(stepDelayMillis = 0)

    /**
     * Collects a flow for the rest of the test.
     *
     * `backgroundScope` cancels the collector when the test ends, so `runTest` is not left waiting on
     * a flow that never completes. [UnconfinedTestDispatcher] starts collection the moment this
     * returns; the default dispatcher only queues it, so the first few emissions land before anyone is
     * subscribed and the assertion sees a truncated list.
     */
    private fun <T> TestScope.collectInBackground(flow: Flow<T>): List<T> {
        val seen = mutableListOf<T>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { flow.toList(seen) }
        return seen
    }

    @Test
    fun `starts idle and not ready`() =
        runTest {
            val terminal = controller()
            assertEquals(TerminalSessionState.Idle, terminal.sessionState.value)
            assertFalse(terminal.isReady.value)
        }

    @Test
    fun `an activation id is handed over only while a code is owed`() =
        runTest {
            val terminal = controller()
            assertEquals(null, terminal.activationId())

            terminal.initialize()
            assertEquals(DemoTerminalController.DEMO_ACTIVATION_ID, terminal.activationId())

            terminal.activateDevice("123456")
            assertEquals(null, terminal.activationId())
        }

    @Test
    fun `initialize walks attest then config then reader, and stops for activation`() =
        runTest {
            val terminal = controller()
            val seen = collectInBackground(terminal.sessionState)

            terminal.initialize()

            assertEquals(
                listOf(
                    TerminalSessionState.Idle,
                    TerminalSessionState.AttestingDevice,
                    TerminalSessionState.FetchingConfig,
                    TerminalSessionState.InitializingReader,
                    TerminalSessionState.PendingActivation,
                ),
                seen,
            )
        }

    @Test
    fun `initialize goes straight to ready once the device is activated`() =
        runTest {
            val terminal = controller()
            terminal.initialize()
            terminal.activateDevice("ANY-CODE")
            val seen = collectInBackground(terminal.sessionState)

            terminal.initialize()

            assertEquals(TerminalSessionState.Ready, seen.last())
            assertFalse(
                "a registered device was asked to activate again",
                TerminalSessionState.PendingActivation in seen,
            )
        }

    @Test
    fun `initialize names each state as the SDK names it, in order`() =
        runTest {
            val terminal = controller()
            val seen = collectInBackground(terminal.sessionStateNames)

            terminal.initialize()

            assertEquals(
                listOf("AttestingDevice", "FetchingConfig", "InitializingReader", "PendingActivation"),
                seen,
            )
        }

    @Test
    fun `a late subscriber is not handed the state already current`() =
        runTest {
            val terminal = controller()
            terminal.initialize()
            val seen = collectInBackground(terminal.sessionStateNames)

            assertEquals(emptyList<String>(), seen)

            terminal.activateDevice("ANY-CODE")
            assertEquals(listOf("Idle"), seen)
        }

    @Test
    fun `initialize succeeds and leaves the device awaiting its code`() =
        runTest {
            val terminal = controller()
            assertTrue(terminal.initialize().isSuccess)
            assertEquals(TerminalSessionState.PendingActivation, terminal.sessionState.value)
            assertFalse("charging was offered before activation", terminal.isReady.value)
        }

    @Test
    fun `an accepted code leaves the session idle, and the setup after it unlocks charging`() =
        runTest {
            val terminal = controller()
            terminal.initialize()

            assertTrue(terminal.activateDevice("ANY-CODE").isSuccess)

            assertEquals(TerminalSessionState.Idle, terminal.sessionState.value)
            assertFalse("charging was offered before the setup after activation", terminal.isReady.value)

            terminal.initialize()

            assertEquals(TerminalSessionState.Ready, terminal.sessionState.value)
            assertTrue(terminal.isReady.value)
        }

    @Test
    fun `a rejected code leaves the device awaiting one`() =
        runTest {
            val terminal = controller()
            terminal.initialize()

            assertTrue(terminal.activateDevice(DemoTerminalController.REJECTED_ACTIVATION_CODE).isFailure)

            assertEquals(TerminalSessionState.PendingActivation, terminal.sessionState.value)
        }

    /** Initialised, activated and set up again, which is what a charge needs. */
    private suspend fun DemoTerminalController.ready() {
        initialize()
        activateDevice("ANY-CODE")
        initialize()
    }

    // --- charge ---

    @Test
    fun `charging zero fails, and says what to do about it`() =
        runTest {
            val terminal = controller()
            terminal.initialize()
            val result = terminal.charge(BigDecimal.ZERO)
            assertTrue(result.isFailure)
            assertEquals("Enter an amount greater than zero", result.exceptionOrNull()?.message)
        }

    @Test
    fun `charging a negative amount fails`() =
        runTest {
            val terminal = controller()
            terminal.initialize()
            assertTrue(terminal.charge(BigDecimal("-1.00")).isFailure)
        }

    @Test
    fun `charging before the terminal is ready fails`() =
        runTest {
            val terminal = controller()
            val result = terminal.charge(BigDecimal("1.00"))
            assertTrue(result.isFailure)
            assertEquals("The terminal is not ready", result.exceptionOrNull()?.message)
        }

    @Test
    fun `a successful charge returns a transaction id`() =
        runTest {
            val terminal = controller()
            terminal.ready()
            val receipt = terminal.charge(BigDecimal("1.00")).getOrThrow()
            assertEquals("demo-txn-0001", receipt.paymentTransactionId)
        }

    @Test
    fun `each charge gets its own transaction id`() =
        runTest {
            val terminal = controller()
            terminal.ready()
            val first = terminal.charge(BigDecimal("1.00")).getOrThrow()
            val second = terminal.charge(BigDecimal("2.00")).getOrThrow()
            assertEquals("demo-txn-0001", first.paymentTransactionId)
            assertEquals("demo-txn-0002", second.paymentTransactionId)
        }

    @Test
    fun `a charge is named Charging once, as the SDK's one charging state, then Ready`() =
        runTest {
            val terminal = controller()
            terminal.ready()
            val seen = collectInBackground(terminal.sessionStateNames)

            terminal.charge(BigDecimal("1.00"))

            assertEquals(listOf("Charging", "Ready"), seen)
        }

    @Test
    fun `a charge moves through opening, waiting for a card and closing, then back to ready`() =
        runTest {
            val terminal = controller()
            terminal.ready()
            val seen = collectInBackground(terminal.sessionState)

            terminal.charge(BigDecimal("1.00"))

            assertEquals(
                listOf(
                    TerminalSessionState.Ready,
                    TerminalSessionState.OpeningPayment,
                    TerminalSessionState.WaitingForCard,
                    TerminalSessionState.ClosingPayment,
                    TerminalSessionState.Ready,
                ),
                seen,
            )
        }

    @Test
    fun `a charge cancelled mid-way leaves the terminal ready`() =
        runTest {
            val terminal = DemoTerminalController(stepDelayMillis = 1_000)
            terminal.ready()
            val charge = launch { terminal.charge(BigDecimal("1.00")) }
            advanceTimeBy(1_500)
            assertEquals(TerminalSessionState.WaitingForCard, terminal.sessionState.value)

            charge.cancelAndJoin()

            assertEquals(TerminalSessionState.Ready, terminal.sessionState.value)
            assertTrue(terminal.isReady.value)
        }

    @Test
    fun `a charge cancelled while waiting for a card still closes before ready`() =
        runTest {
            val terminal = DemoTerminalController(stepDelayMillis = 1_000)
            terminal.ready()
            val seen = collectInBackground(terminal.sessionState)
            val charge = launch { terminal.charge(BigDecimal("1.00")) }
            advanceTimeBy(1_500)

            charge.cancelAndJoin()

            assertEquals(
                listOf(
                    TerminalSessionState.Ready,
                    TerminalSessionState.OpeningPayment,
                    TerminalSessionState.WaitingForCard,
                    TerminalSessionState.ClosingPayment,
                    TerminalSessionState.Ready,
                ),
                seen,
            )
        }

    // --- close ---

    @Test
    fun `closing a payment it took succeeds`() =
        runTest {
            val terminal = controller()
            terminal.ready()
            val receipt = terminal.charge(BigDecimal("1.00")).getOrThrow()

            assertTrue(terminal.close(receipt.paymentTransactionId).isSuccess)
        }

    @Test
    fun `closing a payment it never took fails, so the failure path is reachable from the screen`() =
        runTest {
            val terminal = controller()
            terminal.ready()
            terminal.charge(BigDecimal("1.00"))

            assertTrue(terminal.close("demo-txn-0002").isFailure)
            assertTrue(terminal.close("not-a-payment").isFailure)
        }

    // --- activation ---

    @Test
    fun `an ordinary activation code succeeds`() =
        runTest {
            val terminal = controller()
            assertTrue(terminal.activateDevice("ABC123").isSuccess)
        }

    @Test
    fun `the sentinel code fails, so the error path is reachable from the screen`() =
        runTest {
            val terminal = controller()
            val result = terminal.activateDevice(DemoTerminalController.REJECTED_ACTIVATION_CODE)
            assertTrue(result.isFailure)
        }

    @Test
    fun `the sentinel is matched ignoring case and surrounding space`() =
        runTest {
            val terminal = controller()
            assertTrue(terminal.activateDevice("  reject  ").isFailure)
        }

    @Test
    fun `a rejected activation names nothing, since the state did not change`() =
        runTest {
            val terminal = controller()
            terminal.initialize()
            val seen = collectInBackground(terminal.sessionStateNames)

            terminal.activateDevice(DemoTerminalController.REJECTED_ACTIVATION_CODE)

            assertEquals(emptyList<String>(), seen)
        }
}
