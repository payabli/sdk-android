package com.payabli.example.app.demo.terminal

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The card-present half of the seam.
 *
 * The Tap to pay screen talks to this and never to an SDK type. `TapToPayTerminal` is what the app
 * installs; [DemoTerminalController] walks the same sequence with no SDK behind it, for tests and for a
 * build with no paypoint to reach.
 *
 * Every action returns a [Result]. Each one has a visible failure path on screen, and a screen that
 * has to catch is a screen that will one day forget to.
 */
interface TerminalController {
    val sessionState: StateFlow<TerminalSessionState>

    /**
     * The SDK's own name for its session state's case, without the payload, each time that name changes.
     *
     * Nothing is replayed, so a subscriber does not receive the name already current when it subscribes.
     */
    val sessionStateNames: Flow<String>

    /** True when a payment can be taken right now. */
    val isReady: StateFlow<Boolean>

    /**
     * Why the session failed, or null while it has not.
     *
     * Its own flow, written wherever [sessionState] is, so the two cannot disagree about a failure.
     */
    val failureReason: StateFlow<TerminalFailureReason?>

    /**
     * Why this device cannot take contactless payments, in this app's line for the error's type, or
     * null while none has been. Four error codes land the ineligible reason and a line fixed to
     * the reason cannot say which.
     */
    val deviceFailure: StateFlow<String?>

    /** Attest, fetch configuration, prepare the reader. */
    suspend fun initialize(): Result<Unit>

    /** Take a payment. [amount] is in major units. */
    suspend fun charge(amount: java.math.BigDecimal): Result<ChargeReceipt>

    /**
     * Activate this device with a code issued by Payabli. Activation leaves the session idle, so the caller sets
     * the terminal up afterwards.
     */
    suspend fun activateDevice(activationCode: String): Result<Unit>

    /**
     * Send the close for a payment by its transaction ID, whatever the session's state.
     *
     * @param paymentTransId the payment to close.
     */
    suspend fun close(paymentTransId: String): Result<Unit>

    /**
     * The id a merchant's backend sends to request this device's activation code. Null unless the session
     * is waiting for one.
     */
    fun activationId(): String?
}

/** What a successful charge produced. Carries no card data of any kind. */
data class ChargeReceipt(
    val paymentTransactionId: String,
) {
    /** Presence, matching `TapToPayResult`: a data class prints every property it holds. */
    override fun toString(): String = "ChargeReceipt(hasPaymentTransactionId=${paymentTransactionId.isNotEmpty()})"
}
