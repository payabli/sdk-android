package com.payabli.example.app.demo.ui.taptopay

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.payabli.example.app.AppContainer
import com.payabli.example.app.demo.config.DemoConfiguration
import com.payabli.example.app.demo.config.TokenServerTarget
import com.payabli.example.app.demo.net.TokenServerClient
import com.payabli.example.app.demo.net.TokenServerProbe
import com.payabli.example.app.demo.net.displayText
import com.payabli.example.app.demo.preflight.DeviceFacts
import com.payabli.example.app.demo.preflight.PreflightCheck
import com.payabli.example.app.demo.preflight.Readiness
import com.payabli.example.app.demo.preflight.TapToPayPreflight
import com.payabli.example.app.demo.preflight.problemsIn
import com.payabli.example.app.demo.preflight.readinessFrom
import com.payabli.example.app.demo.terminal.TerminalAction
import com.payabli.example.app.demo.terminal.TerminalActionOutcome
import com.payabli.example.app.demo.terminal.TerminalController
import com.payabli.example.app.demo.terminal.TerminalFailure
import com.payabli.example.app.demo.terminal.TerminalFailureReason
import com.payabli.example.app.demo.terminal.TerminalLog
import com.payabli.example.app.demo.terminal.TerminalSessionState
import com.payabli.example.app.demo.terminal.setupAskedAfter
import com.payabli.example.app.sdk.failureEventDetail
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class TapToPayUiState(
    val configuration: DemoConfiguration,
    val tokenServer: TokenServerTarget,
    val amountText: String = "1.00",
    val activationCode: String = "",
    /** The last setup's ✓ or ✗ line, shown under its step. A new setup clears every step's line. */
    val setupLine: String = "",
    /** The last activation's ✓ or ✗ line, shown under its step. */
    val activationLine: String = "",
    /** The last charge's ✓ or ✗ line, shown under its step. A success carries the payment's transaction ID. */
    val chargeLine: String = "",
    /**
     * The ID the close sends. A charge clears it as it starts, and fills it with the payment it took or the
     * one its failure names.
     */
    val closeTransactionId: String = "",
    /** The last close's ✓ or ✗ line. */
    val closeLine: String = "",
    val tokenProbeText: String = "",
    /** The SDK's session state names and the lines failed steps left, newest first. */
    val log: TerminalLog = TerminalLog(),
    val readiness: Readiness = Readiness.Ready,
    val problems: List<PreflightCheck> = emptyList(),
    val session: TerminalSessionState = TerminalSessionState.Idle,
    val isReady: Boolean = false,
    /** Why the session failed, as the SDK named it. Null while it has not. */
    val failureReason: TerminalFailureReason? = null,
    /**
     * Why this device cannot take contactless payments, in this app's line for the error's type, or
     * null when no such error has been caught. Four error codes land the ineligible reason, so the
     * terminal carries the line beside the reason.
     */
    val deviceFailure: String? = null,
    /**
     * Why the last activation attempt was refused, or null if it was not.
     *
     * The reason is captured here, not read from [activationLine], which a new setup clears while
     * this step is still failed. [session] cannot answer either: it reports the same thing for a
     * device that was refused and one that never needed activating.
     */
    val activationFailure: String? = null,
    /** The last activation was refused because the device is not waiting for one, until a setup finishes. */
    val setupAskedAgain: Boolean = false,
    /** Why the last charge failed. The session reports Ready either way. */
    val chargeFailure: String? = null,
    /** [chargeFailure] says the card was or may have been charged. */
    val chargeWarns: Boolean = false,
    /** An activation succeeded. [session] reads Ready whether one was needed or not. */
    val activated: Boolean = false,
    val charged: Boolean = false,
    val isActivationOpen: Boolean = false,
    /** The id the activation code is requested under, read when the activation sheet opens. */
    val activationId: String? = null,
    /** A token check is running. Narrower than [isWorking], which every terminal action also sets. */
    val isProbingToken: Boolean = false,
    /**
     * Which terminal action is in flight, or null.
     *
     * Which one, not whether: the session reaches [TerminalSessionState.Ready] before the call that
     * took it there returns, so a step reading a bare flag reports itself working over an action
     * belonging to a different step.
     */
    val workingAction: TerminalAction? = null,
) {
    /** Any work at all, which is what disables the controls. */
    val isWorking: Boolean get() = workingAction != null || isProbingToken

    /**
     * Never [chargeLine], [closeTransactionId] or [closeLine], which carry a payment's identifier.
     *
     * A data class prints every property it holds, and this one reaches assertion failures and crash
     * reports without passing anything that redacts. Both the SDK's result and this app's receipt withhold
     * that identifier from their own `toString`, and holding it here in a generated one gives it back the
     * route they closed. It stays on screen, where a merchant needs it.
     */
    override fun toString(): String = "TapToPayUiState(session=$session, isReady=$isReady, working=$workingAction)"
}

class TapToPayViewModel(
    private val terminal: TerminalController,
    private val tokenClient: TokenServerClient,
    private val configuration: DemoConfiguration,
    private val readDeviceFacts: () -> DeviceFacts,
    tokenServer: TokenServerTarget,
) : ViewModel() {
    private val _uiState =
        MutableStateFlow(TapToPayUiState(configuration = configuration, tokenServer = tokenServer))
    val uiState: StateFlow<TapToPayUiState> = _uiState.asStateFlow()

    init {
        recheck()
        // viewModelScope, so the subscription lives exactly as long as the screen's place in the back
        // stack. A scope of its own would keep collecting after the screen is gone. The names replay
        // nothing, so the state already current when the screen opens is not logged.
        viewModelScope.launch {
            terminal.sessionStateNames.collect { name ->
                _uiState.update { it.copy(log = it.log.add(name)) }
            }
        }
        viewModelScope.launch {
            terminal.sessionState.collect { state ->
                _uiState.update { it.copy(session = state) }
            }
        }
        viewModelScope.launch {
            terminal.failureReason.collect { reason ->
                _uiState.update { it.copy(failureReason = reason) }
            }
        }
        viewModelScope.launch {
            terminal.deviceFailure.collect { message ->
                _uiState.update { it.copy(deviceFailure = message) }
            }
        }
        viewModelScope.launch {
            terminal.isReady.collect { ready ->
                _uiState.update { it.copy(isReady = ready) }
            }
        }
    }

    fun setAmount(text: String) = _uiState.update { it.copy(amountText = text) }

    fun setActivationCode(text: String) = _uiState.update { it.copy(activationCode = text) }

    fun openActivation() = _uiState.update { it.copy(isActivationOpen = true, activationId = terminal.activationId()) }

    fun dismissActivation() = _uiState.update { it.copy(isActivationOpen = false) }

    fun setCloseTransactionId(text: String) = _uiState.update { it.copy(closeTransactionId = text) }

    /**
     * Closes the payment the field names. One more action through [run], so it cannot start beside a charge.
     * A failure is logged and a success is not.
     */
    fun close() {
        val paymentTransId = _uiState.value.closeTransactionId.trim()
        if (paymentTransId.isEmpty()) return
        run(TerminalAction.Close) {
            terminal.close(paymentTransId).map { paymentTransId }
        }
    }

    fun clearLog() = _uiState.update { it.copy(log = it.log.cleared()) }

    fun recheck() {
        val facts = readDeviceFacts()
        val checks = TapToPayPreflight.checks(facts, configuration.appId, configuration.signingCertificate)
        _uiState.update { it.copy(readiness = readinessFrom(checks), problems = problemsIn(checks)) }
    }

    fun enableTerminal() =
        run(TerminalAction.Initialize) {
            terminal.initialize().map { "" }
        }

    fun charge() {
        // Parsed here, so a bad amount produces a message that explains it. Restricting the field's
        // input would leave the keyboard silently refusing a character with no explanation.
        val amount =
            _uiState.value.amountText
                .trim()
                .toBigDecimalOrNull()
        if (amount == null) {
            val line = TerminalActionOutcome.failure(NumberFormatException("That is not an amount"))
            _uiState.update {
                it.copy(
                    chargeLine = line,
                    // This path returns before `run`, which is the only other thing that records a
                    // charge failure, so without it the step reads "do this next" over a stated one.
                    chargeFailure = line,
                )
            }
            return
        }
        run(TerminalAction.Charge) {
            terminal.charge(amount).map { it.paymentTransactionId }
        }
    }

    fun activate() {
        val code = _uiState.value.activationCode
        _uiState.update { it.copy(isActivationOpen = false) }
        run(TerminalAction.Activate) {
            terminal.activateDevice(code).onSuccess { setUpAfterActivation() }.map { "" }
        }
    }

    /**
     * Sets the terminal up once a code is accepted. A failure here is the setup step's, never the activation's:
     * the code is spent the moment it is accepted, so reporting the activation as refused would send someone to
     * spend a code that no longer exists.
     */
    private suspend fun setUpAfterActivation() {
        terminal.initialize().onFailure { failure ->
            _uiState.update {
                it.copy(
                    setupLine = TerminalActionOutcome.failure(failure),
                    log = it.log.add("${TerminalAction.Initialize.step} failed · ${failureEventDetail(failure)}"),
                )
            }
        }
    }

    fun probeToken() {
        if (_uiState.value.isWorking) return
        _uiState.update { it.copy(tokenProbeText = "Checking…", isProbingToken = true) }
        viewModelScope.launch {
            val outcome = tokenClient.probeAccessToken()
            _uiState.update {
                it.copy(
                    tokenProbeText = outcome.displayText(TokenServerProbe.TOKEN_LABEL),
                    isProbingToken = false,
                )
            }
        }
    }

    /**
     * Runs one terminal action and turns its outcome into its step's line. A failure also writes its step
     * and code to the log.
     *
     * No spinner: the session chip, the log and the step's status already show progress.
     * `isWorking` only disables the buttons.
     */
    private fun run(
        action: TerminalAction,
        block: suspend () -> Result<String>,
    ) {
        // Single flight, decided here. `isWorking` disables the buttons, but only once the state
        // has recomposed, and a second callback landing before that would run a second action.
        // Two charges would then be in flight, and whichever finished first would re-enable the
        // controls while the other was still running.
        if (_uiState.value.isWorking) return
        _uiState.update { it.startedWith(action) }
        viewModelScope.launch {
            val result = block()
            val outcome = TerminalActionOutcome.from(action, result)
            val reason = outcome.takeIf { result.isFailure }
            // A setup that leaves the device waiting for activation returns success, so it writes nothing here.
            val failureLine = result.exceptionOrNull()?.let { "${action.step} failed · ${failureEventDetail(it)}" }
            _uiState.update {
                it.copy(
                    log = failureLine?.let(it.log::add) ?: it.log,
                    setupLine = if (action.setsUp) outcome else it.setupLine,
                    activationLine = if (action == TerminalAction.Activate) outcome else it.activationLine,
                    chargeLine = if (action == TerminalAction.Charge) outcome else it.chargeLine,
                    closeLine = if (action == TerminalAction.Close) outcome else it.closeLine,
                    closeTransactionId =
                        if (action == TerminalAction.Charge) {
                            result.getOrElse { failure -> (failure as? TerminalFailure)?.paymentTransId.orEmpty() }
                        } else {
                            it.closeTransactionId
                        },
                    workingAction = null,
                    // An activation attempt moves this either way, and a setup clears a refusal that asked for one.
                    // Nothing else does, so a later failure elsewhere is not reported by the activation step.
                    activationFailure =
                        when {
                            action == TerminalAction.Activate -> reason
                            it.setupAskedAgain && action.setsUp -> null
                            else -> it.activationFailure
                        },
                    setupAskedAgain = setupAskedAfter(it.setupAskedAgain, action, result),
                    activated =
                        it.activated || (action == TerminalAction.Activate && result.isSuccess),
                    chargeFailure =
                        if (action == TerminalAction.Charge) reason else it.chargeFailure,
                    chargeWarns =
                        if (action == TerminalAction.Charge) {
                            (result.exceptionOrNull() as? TerminalFailure)?.warnsOfCharge == true
                        } else {
                            it.chargeWarns
                        },
                    charged =
                        if (action == TerminalAction.Charge) result.isSuccess else it.charged,
                )
            }
        }
    }

    /**
     * The state once [action] starts: its own step's line goes, since it described the attempt before. A setup
     * starts a new session, so it clears every step's line, as a failure since repaired must not sit under a
     * step that is ready to run again.
     */
    private fun TapToPayUiState.startedWith(action: TerminalAction): TapToPayUiState =
        copy(
            workingAction = action,
            setupLine = if (action.setsUp) "" else setupLine,
            activationLine = if (action.setsUp || action == TerminalAction.Activate) "" else activationLine,
            chargeLine = if (action.setsUp || action == TerminalAction.Charge) "" else chargeLine,
            // With the line, or the step reads the recorded failure again once the new session is ready. Not one
            // that says the card was or may have been charged: that stays until the next charge, beside a reader
            // refusal included, since a setup says nothing about the payment it names.
            chargeFailure = if (action.setsUp && !chargeWarns) null else chargeFailure,
            closeLine = if (action == TerminalAction.Close) "" else closeLine,
            // The field names the payment the charge about to start takes, once it ends.
            closeTransactionId = if (action == TerminalAction.Charge) "" else closeTransactionId,
        )

    companion object {
        fun from(container: AppContainer): TapToPayViewModel =
            TapToPayViewModel(
                terminal = container.cardPresent.terminal,
                tokenClient = container.tokenClient,
                configuration = container.configuration,
                readDeviceFacts = container.readDeviceFacts,
                tokenServer = container.tokenServer,
            )
    }
}
