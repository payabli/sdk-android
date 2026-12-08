package com.payabli.example.app.demo.terminal

import com.payabli.example.app.demo.flow.StepStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.math.BigDecimal

/**
 * Stands in for the card-present SDK until it exists.
 *
 * It walks the real state machine and names each state as the SDK names it, so the screen that watches it
 * is exercising the sequence it will see for real: the chip changes four times, the log fills in order, and
 * the charge button stays disabled until the reader is prepared.
 *
 * Failures are deterministic and reachable without extra controls, so the error paths on screen are
 * live:
 *  - [charge] fails on an amount that is not greater than zero.
 *  - [activateDevice] fails on [REJECTED_ACTIVATION_CODE].
 *  - [close] fails on a transaction ID no charge here returned.
 *
 * The device starts unregistered, so [initialize] stops at [TerminalSessionState.PendingActivation]
 * and the activation step is asked for. Going straight to ready left that step deriving
 * [StepStatus.NotNeeded], which hides its own control, so the activation
 * path and its failure could not be reached by hand.
 *
 * @param stepDelayMillis zero in tests, so the sequence can be asserted without waiting.
 */
class DemoTerminalController(
    private val stepDelayMillis: Long = DEFAULT_STEP_DELAY_MILLIS,
) : TerminalController {
    private val _sessionState = MutableStateFlow(TerminalSessionState.Idle)
    override val sessionState: StateFlow<TerminalSessionState> = _sessionState.asStateFlow()

    // replay = 0: a subscriber that arrives late has missed those names, exactly as it would with a
    // real terminal. extraBufferCapacity keeps an emit from failing when nothing is listening yet.
    private val _sessionStateNames = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 64)
    override val sessionStateNames: Flow<String> = _sessionStateNames.asSharedFlow()

    // Its own flow, updated alongside the state. Deriving it with stateIn needs a scope to collect
    // in, and a scope handed in from outside is a coroutine that never completes: it hangs any test
    // that waits for its children, which is every runTest.
    private val _isReady = MutableStateFlow(false)
    override val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    /** Always null: this walks the sequence and has no failure state to reach. */
    override val failureReason: StateFlow<TerminalFailureReason?> = MutableStateFlow(null).asStateFlow()
    override val deviceFailure: StateFlow<String?> = MutableStateFlow(null).asStateFlow()

    private var chargeCounter = 0

    /** Every transaction ID a charge returned, which are the payments [close] can find. */
    private val issued = mutableSetOf<String>()

    /** A merchant registers a device once. Until then, starting the terminal asks for a code. */
    private var activated = false

    override suspend fun initialize(): Result<Unit> {
        step(TerminalSessionState.AttestingDevice)
        step(TerminalSessionState.FetchingConfig)
        step(TerminalSessionState.InitializingReader)
        step(if (activated) TerminalSessionState.Ready else TerminalSessionState.PendingActivation)
        return Result.success(Unit)
    }

    override suspend fun charge(amount: BigDecimal): Result<ChargeReceipt> {
        if (amount <= BigDecimal.ZERO) {
            return Result.failure(IllegalArgumentException("Enter an amount greater than zero"))
        }
        if (_sessionState.value != TerminalSessionState.Ready) {
            return Result.failure(IllegalStateException("The terminal is not ready"))
        }
        try {
            step(TerminalSessionState.OpeningPayment)
            step(TerminalSessionState.WaitingForCard)
            step(TerminalSessionState.ClosingPayment)
        } catch (withdrawn: CancellationException) {
            // Once the card was asked for, the opened payment is closed even when the caller leaves.
            if (_sessionState.value == TerminalSessionState.WaitingForCard) {
                withContext(NonCancellable) {
                    setState(TerminalSessionState.ClosingPayment)
                    delay(stepDelayMillis)
                }
            }
            throw withdrawn
        } finally {
            if (_sessionState.value.isCharging) setState(TerminalSessionState.Ready)
        }
        chargeCounter += 1
        val paymentTransId = "demo-txn-%04d".format(chargeCounter)
        issued += paymentTransId
        return Result.success(ChargeReceipt(paymentTransId))
    }

    override suspend fun activateDevice(activationCode: String): Result<Unit> {
        delay(stepDelayMillis)
        if (activationCode.trim().equals(REJECTED_ACTIVATION_CODE, ignoreCase = true)) {
            return Result.failure(IllegalArgumentException("That activation code was rejected"))
        }
        activated = true
        // As the SDK does: an accepted code leaves the session idle, and a setup takes it to ready.
        step(TerminalSessionState.Idle)
        return Result.success(Unit)
    }

    override suspend fun close(paymentTransId: String): Result<Unit> {
        delay(stepDelayMillis)
        return if (paymentTransId in issued) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalArgumentException("No payment has that transaction ID"))
        }
    }

    override fun activationId(): String? =
        DEMO_ACTIVATION_ID.takeIf { _sessionState.value == TerminalSessionState.PendingActivation }

    private suspend fun step(state: TerminalSessionState) {
        setState(state)
        delay(stepDelayMillis)
    }

    /** The one place the state moves, so `isReady` and the state's name cannot fall out of step with it. */
    private fun setState(state: TerminalSessionState) {
        val renamed = state.sdkCaseName != _sessionState.value.sdkCaseName
        _sessionState.value = state
        _isReady.value = state == TerminalSessionState.Ready
        // Not suspending, since this runs in `finally`, where a suspension meets the cancellation. The buffer keeps
        // tryEmit from dropping a name while a subscriber keeps up.
        if (renamed) _sessionStateNames.tryEmit(state.sdkCaseName)
    }

    companion object {
        const val DEFAULT_STEP_DELAY_MILLIS: Long = 600

        /** The id the stand-in hands over while it waits for a code. */
        const val DEMO_ACTIVATION_ID: String = "demo-activation-0001"

        /** Type this to see the activation failure path. Named in the screen's own help text. */
        const val REJECTED_ACTIVATION_CODE: String = "REJECT"
    }
}

/**
 * The name the SDK gives the state this one stands in for: it has one charging state and calls an error failed.
 * Written by hand, since `main` sees no SDK type, and compared with the real terminal's in `DemoStateNamesMatchTheSdkTest`.
 */
internal val TerminalSessionState.sdkCaseName: String
    get() =
        when (this) {
            TerminalSessionState.Idle -> "Idle"
            TerminalSessionState.AttestingDevice -> "AttestingDevice"
            TerminalSessionState.FetchingConfig -> "FetchingConfig"
            TerminalSessionState.InitializingReader -> "InitializingReader"
            TerminalSessionState.Ready -> "Ready"
            TerminalSessionState.OpeningPayment,
            TerminalSessionState.WaitingForCard,
            TerminalSessionState.ClosingPayment,
            -> "Charging"
            TerminalSessionState.SessionExpired -> "SessionExpired"
            TerminalSessionState.Reinitializing -> "Reinitializing"
            TerminalSessionState.PendingActivation -> "PendingActivation"
            TerminalSessionState.Error -> "Failed"
        }
