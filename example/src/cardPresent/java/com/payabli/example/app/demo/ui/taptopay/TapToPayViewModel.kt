package com.payabli.example.app.demo.ui.taptopay

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.payabli.example.app.AppContainer
import com.payabli.example.app.demo.config.AutomaticActivationSetting
import com.payabli.example.app.demo.config.DemoConfiguration
import com.payabli.example.app.demo.config.TokenServerTarget
import com.payabli.example.app.demo.net.ActivationIdReport
import com.payabli.example.app.demo.net.TokenServerActivation
import com.payabli.example.app.demo.net.TokenServerClient
import com.payabli.example.app.demo.net.TokenServerCodeAnswer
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class TapToPayUiState(
    val configuration: DemoConfiguration,
    val tokenServer: TokenServerTarget,
    val amountText: String = "1.00",
    val codeEntry: ActivationCodeEntry = ActivationCodeEntry.of(""),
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
     * Why the last activation attempt was refused, or null if it was not. [activationLine] cannot say, since a new
     * setup clears it while this step stays failed, and [session] reads the same for a refused device and one that
     * never needed activating.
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
    /** How this device is being activated, shown under the activation step. Empty until an activation is under way. */
    val activationPath: String = "",
    /** The last report or fetch for the activation code, shown in the activation step. It never fails the step. */
    val activationNote: String = "",
    /** The line under the activation sheet's boxes. */
    val sheetMessage: String = "",
    /** Set by the sheet's **Get activation code** alone. The automatic fetch runs under [workingAction]. */
    val isFetchingCode: Boolean = false,
    val isReportingId: Boolean = false,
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
    val isWorking: Boolean get() = workingAction != null || isProbingToken || isFetchingCode || isReportingId

    /**
     * Never [chargeLine], [closeTransactionId] or [closeLine]: each carries a payment's identifier, which the SDK's
     * result and this app's receipt keep out of their own `toString`, and this one reaches crash reports.
     */
    override fun toString(): String = "TapToPayUiState(session=$session, isReady=$isReady, working=$workingAction)"
}

class TapToPayViewModel(
    private val terminal: TerminalController,
    private val tokenClient: TokenServerClient,
    private val configuration: DemoConfiguration,
    private val readDeviceFacts: () -> DeviceFacts,
    tokenServer: TokenServerTarget,
    private val automaticActivation: AutomaticActivationSetting,
    private val activationPlan: PendingActivationPlan,
    private val tokenServerActivation: TokenServerActivation,
) : ViewModel() {
    /** The plan's refusal this screen last opened the sheet on, so a later trigger does not open it again. */
    private var shownRefusal: PendingActivationPlan.AutomaticRefusal? = null

    /** Whether this screen shows the plan's hold for setup, which [record] does not set. */
    private var shownHold = false

    /** How many compositions show the screen. A swap can show the new one before the old one leaves, so it counts. */
    private var appearances = 0

    /** Whether the screen has been shown, so a view model no screen drives yet still plans. */
    private var everAppeared = false

    /** Whether the screen is shown. A tab left keeps this view model, so the plan starts nothing while hidden. */
    private val shown: Boolean get() = !everAppeared || appearances > 0

    /** The token server request this screen started, until a code is sent: leaving the screen cancels it. */
    private var tokenServerRequest: Job? = null

    /** Counts the sheet's dismissals, so a request that outlives one does not open the sheet again. */
    private var dismissals = 0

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
                _uiState.update { it.withSession(state) }
                evaluate(PendingActivationPlan.Trigger.SessionChanged)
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
        // After the session collector, and without the current value, which is not a change of the switch.
        viewModelScope.launch {
            automaticActivation.enabled.drop(1).collect {
                evaluate(PendingActivationPlan.Trigger.SwitchChanged)
            }
        }
        // A change to the shared plan, made here or on another screen, which every screen shows.
        viewModelScope.launch {
            activationPlan.changes.drop(1).collect { evaluate(PendingActivationPlan.Trigger.WorkEnded) }
        }
    }

    fun setAmount(text: String) = _uiState.update { it.copy(amountText = text) }

    /**
     * Keeps what the code field holds, as digits only.
     *
     * @param text the field's text, typed or pasted.
     */
    fun setActivationCode(text: String) = _uiState.update { it.copy(codeEntry = ActivationCodeEntry.of(text)) }

    /** Opens the activation sheet, and sends a failed activation ID report again. */
    fun openActivation() {
        _uiState.update { it.copy(isActivationOpen = true, activationId = terminal.activationId()) }
        evaluate(PendingActivationPlan.Trigger.CodeRequested)
    }

    /** Closes the activation sheet and forgets what it held, so it opens empty next time. */
    fun dismissActivation() {
        dismissals++
        _uiState.update { it.withSheetClosed() }
        activationPlan.refusalDismissed()
    }

    /** Acts on a device waiting for activation when the screen is shown. */
    fun onAppear() {
        everAppeared = true
        appearances++
        evaluate(PendingActivationPlan.Trigger.Appeared)
    }

    /** Cancels the screen's token server request while it has sent no code; the next [onAppear] runs the plan again. */
    fun onDisappear() {
        everAppeared = true
        appearances = (appearances - 1).coerceAtLeast(0)
        if (!shown) tokenServerRequest?.cancel()
    }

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

    /**
     * Sends the six digits in the sheet. A refusal stays in the sheet only while the session takes another code;
     * otherwise the sheet closes and the activation step shows the refusal.
     */
    fun activate() {
        val entry = _uiState.value.codeEntry
        if (!entry.isComplete || !claim(TerminalAction.Activate)) return
        _uiState.update { it.copy(codeEntry = ActivationCodeEntry.of(""), sheetMessage = "") }
        // A typed code is usually the token server's own, so it counts as the one code the automatic step may send.
        terminal.activationId()?.let(activationPlan::codeSent)
        viewModelScope.launch {
            val result = terminal.activateDevice(entry.digits).onSuccess { setUpAfterActivation() }.map { "" }
            record(TerminalAction.Activate, result)
            val failure = result.exceptionOrNull()
            _uiState.update {
                when {
                    failure == null -> it.copy(isActivationOpen = false, activationPath = activatedPath(PATH_TYPED))
                    !it.isActivationOpen -> it
                    asksForAnotherCode(failure) -> it.copy(sheetMessage = TerminalActionOutcome.failure(failure))
                    else -> it.copy(isActivationOpen = false)
                }
            }
            evaluate(PendingActivationPlan.Trigger.WorkEnded)
        }
    }

    /**
     * Sets the terminal up once a code is accepted, and writes the setup step's line either way. A failure here is
     * the setup step's, never the activation's: the code is spent once accepted, so reporting the activation as
     * refused would send someone to spend a code that no longer exists.
     */
    private suspend fun setUpAfterActivation() {
        val result = terminal.initialize()
        val failureLine =
            result.exceptionOrNull()?.let { "${TerminalAction.Initialize.step} failed · ${failureEventDetail(it)}" }
        _uiState.update {
            it.copy(
                setupLine = TerminalActionOutcome.from(TerminalAction.Initialize, result.map { "" }),
                log = failureLine?.let(it.log::add) ?: it.log,
            )
        }
    }

    /** Fills the sheet's boxes with this device's code from the local token server. Leaving the screen cancels it. */
    fun getActivationCode() {
        if (_uiState.value.isWorking) return
        val activationId = terminal.activationId()
        if (activationId == null) {
            _uiState.update { it.copy(sheetMessage = "✗ This device is not waiting for an activation code") }
            return
        }
        _uiState.update { it.copy(sheetMessage = "", isFetchingCode = true) }
        startTokenServerRequest {
            try {
                val answer = tokenServerActivation.issueCode(configuration.entryPoint, activationId)
                val takesAnswer =
                    PendingActivationPlan.sheetTakesAnswer(
                        activationId = activationId,
                        sheetIsOpen = _uiState.value.isActivationOpen,
                        pendingActivationId = terminal.activationId(),
                    )
                if (takesAnswer) fillIn(answer)
            } finally {
                _uiState.update { it.copy(isFetchingCode = false) }
            }
            evaluate(PendingActivationPlan.Trigger.WorkEnded)
        }
    }

    /** Checks the token server's token route. Leaving the screen cancels the check and clears its line. */
    fun probeToken() {
        if (_uiState.value.isWorking) return
        _uiState.update { it.copy(tokenProbeText = "Checking…", isProbingToken = true) }
        startTokenServerRequest {
            var outcome: TokenServerProbe? = null
            try {
                outcome = tokenClient.probeAccessToken()
            } finally {
                val line = outcome?.displayText(TokenServerProbe.TOKEN_LABEL).orEmpty()
                _uiState.update { it.copy(tokenProbeText = line, isProbingToken = false) }
            }
            evaluate(PendingActivationPlan.Trigger.WorkEnded)
        }
    }

    /**
     * Runs what [PendingActivationPlan] decides for the session's activation ID: with "Activate automatically" on,
     * fetches the code and activates; off, reports the ID and opens the sheet. Does nothing while work is running. For
     * an ID the plan holds back for setup it runs nothing, and the setup step asks to be run again.
     *
     * @param trigger why the screen is asking.
     */
    private fun evaluate(trigger: PendingActivationPlan.Trigger) {
        val pendingId = terminal.activationId()
        showPlan(pendingId)
        if (!shown || _uiState.value.isWorking) return
        when (val step = activationPlan.step(pendingId, automaticActivation.enabled.value, trigger)) {
            is PendingActivationPlan.Step.ActivateAutomatically -> activateAutomatically(step)
            is PendingActivationPlan.Step.ReportActivationId -> reportActivationId(step)
            null -> {
                val unnamed = _uiState.value.activationPath.isEmpty()
                val awaitsCode = pendingId != null && !activationPlan.waitsForSetup(pendingId)
                if (awaitsCode && unnamed && activationPlan.hasHandled(pendingId)) {
                    _uiState.update { it.copy(activationPath = PATH_WAITING) }
                }
            }
        }
    }

    /**
     * Fetches this device's code from the token server and activates with it, once. The sheet opens when another
     * code could help: none was issued, the one issued is not six digits, or it was refused. An activation that ends
     * without asking for another code closes it.
     *
     * @param step the step the plan returned.
     */
    private fun activateAutomatically(step: PendingActivationPlan.Step.ActivateAutomatically) {
        if (!claim(TerminalAction.Activate)) return
        _uiState.update { it.copy(activationPath = PATH_FETCHING) }
        // No code has been sent before the token server answers, so until then the next screen may fetch one.
        activationPlan.awaitingAnswer(step)
        startTokenServerRequest {
            var settled = false
            try {
                val answer = tokenServerActivation.issueCode(configuration.entryPoint, step.activationId)
                activationPlan.answered(step)
                completeAutomaticActivation(step, answer)
                settled = true
            } finally {
                if (!settled) release(path = "")
            }
            evaluate(PendingActivationPlan.Trigger.WorkEnded)
        }
    }

    /**
     * The activation that follows [activateAutomatically]'s fetch. Every return releases or records its claim.
     *
     * @param step the step the plan returned.
     * @param answer what the token server issued for the step's activation ID.
     */
    private suspend fun completeAutomaticActivation(
        step: PendingActivationPlan.Step.ActivateAutomatically,
        answer: TokenServerCodeAnswer,
    ) {
        if (!isStillCurrent(step)) {
            release(path = "")
            return
        }
        val code =
            when (answer) {
                is TokenServerCodeAnswer.NoCode ->
                    return askForCode("✗ The token server issued no code: ${answer.line}")
                is TokenServerCodeAnswer.Code -> answer.code
            }
        if (!ActivationCodeEntry.isCode(code)) {
            return askForCode("✗ The token server's code is not six digits, so it was not sent")
        }
        // A code may be sent from here, and a sent code is spent, so leaving the screen no longer cancels this.
        tokenServerRequest = null
        if (!activationPlan.claimCodeSend(step.activationId)) {
            release(path = PATH_WAITING)
            return
        }
        val result = terminal.activateDevice(code).onSuccess { setUpAfterActivation() }.map { "" }
        record(TerminalAction.Activate, result)
        val failure = result.exceptionOrNull()
        when {
            failure == null ->
                _uiState.update {
                    it.withSheetClosed().copy(
                        activationPath = activatedPath(PATH_AUTOMATIC),
                    )
                }
            // Every screen, this one included, opens the sheet on it from the plan.
            asksForAnotherCode(failure) ->
                activationPlan.automaticCodeRefused(step.activationId, TerminalActionOutcome.failure(failure))
            else -> _uiState.update { it.withSheetClosed().copy(activationPath = PATH_REFUSED) }
        }
    }

    /**
     * Whether [step] still fits the session after a suspension: the same ID waits, in the same mode, and no refusal has
     * sent it back to setup meanwhile, on this screen or another.
     *
     * @param step the step being run.
     * @return true when the step may go on.
     */
    private fun isStillCurrent(step: PendingActivationPlan.Step): Boolean {
        val activationId =
            when (step) {
                is PendingActivationPlan.Step.ActivateAutomatically -> step.activationId
                is PendingActivationPlan.Step.ReportActivationId -> step.activationId
            }
        val current = PendingActivationPlan.isCurrent(step, terminal.activationId(), automaticActivation.enabled.value)
        return current && !activationPlan.waitsForSetup(activationId)
    }

    /**
     * Shows what the shared plan holds, whichever screen recorded it. The setup step asks to be run again exactly while
     * the plan holds for setup: a hold that starts fails the step, closes the sheet and drops a line saying a code is
     * on its way, and a hold answered anywhere lifts. A refusal not yet shown here opens the sheet on it.
     *
     * @param pendingId the session's activation ID while it waits for activation, otherwise null.
     */
    private fun showPlan(pendingId: String?) {
        pendingId?.let(activationPlan::sessionWaits)
        val held = activationPlan.showsHold(pendingId)
        val asked = _uiState.value.setupAskedAgain
        when {
            held && !shownHold -> _uiState.update { it.heldForSetup(activationPlan.holdReason) }
            // A setup that failed here cleared the step, and the session still waits under the hold.
            held && !asked ->
                _uiState.update {
                    it.copy(
                        setupAskedAgain = true,
                        activationFailure = activationPlan.holdReason,
                    )
                }
            !held && asked ->
                _uiState.update {
                    it.copy(
                        setupAskedAgain = false,
                        activationFailure = null,
                    )
                }
        }
        shownHold = held
        if (pendingId == null || activationPlan.refusalFor(pendingId) == null) closeRetiredRefusal()
        if (pendingId == null || activationPlan.waitsForSetup(pendingId)) return
        val refusal = activationPlan.refusalFor(pendingId)
        if (refusal != null && refusal !== shownRefusal) {
            shownRefusal = refusal
            _uiState.update { it.withRefusal(refusal.line) }
        }
    }

    /**
     * Closes the sheet a retired refusal opened here, once the refusal is retired anywhere. A sheet showing anything
     * else stays, one whose activation is running included, since starting it clears the line.
     */
    private fun closeRetiredRefusal() {
        val retired = shownRefusal ?: return
        shownRefusal = null
        _uiState.update {
            val showsIt = it.isActivationOpen && it.sheetMessage == retired.line
            if (showsIt) it.withSheetClosed() else it
        }
    }

    /**
     * Fails the setup step on [reason], closes the sheet, and drops a line saying a code is awaited or being fetched.
     *
     * @param reason the refusal that asked for setup, as the plan recorded it.
     * @return this state held for setup.
     */
    private fun TapToPayUiState.heldForSetup(reason: String?): TapToPayUiState {
        val awaitsCode = activationPath == PATH_WAITING || activationPath == PATH_FETCHING
        return withSheetClosed().copy(
            setupAskedAgain = true,
            activationFailure = reason ?: activationFailure,
            activationPath = if (awaitsCode) "" else activationPath,
        )
    }

    /**
     * Opens the activation sheet, empty, with a refused automatic code's line under the boxes.
     *
     * @param line the refusal.
     * @return this state with the sheet open on the refusal.
     */
    private fun TapToPayUiState.withRefusal(line: String): TapToPayUiState =
        copy(
            activationPath = PATH_WAITING,
            codeEntry = ActivationCodeEntry.of(""),
            sheetMessage = line,
            isActivationOpen = true,
            activationId = terminal.activationId(),
        )

    /**
     * Reports this device's activation ID to the local token server, then opens the sheet with the outcome. A failed
     * report blocks nothing and is sent again on a later trigger, and one cut off by the screen going away is sent by
     * the next screen.
     *
     * @param step the step the plan returned.
     */
    private fun reportActivationId(step: PendingActivationPlan.Step.ReportActivationId) {
        _uiState.update { it.copy(activationPath = PATH_WAITING, isReportingId = true) }
        activationPlan.awaitingAnswer(step)
        val dismissalsAtStart = dismissals
        startTokenServerRequest {
            try {
                val report = tokenServerActivation.reportId(configuration.entryPoint, step.activationId)
                activationPlan.answered(step)
                val note =
                    when (report) {
                        ActivationIdReport.Reported -> "✓ Activation ID reported to the token server"
                        is ActivationIdReport.NotTaken -> {
                            activationPlan.reportFailed(step.activationId)
                            "✗ The token server did not take the activation ID: ${report.line}"
                        }
                    }
                val current = isStillCurrent(step)
                val opens = current && dismissals == dismissalsAtStart
                _uiState.update {
                    if (opens) {
                        it.copy(
                            activationNote = note,
                            sheetMessage = note,
                            isActivationOpen = true,
                            activationId = terminal.activationId(),
                        )
                    } else if (current && it.isActivationOpen) {
                        // Reopened since it was closed: the sheet shows the outcome without opening again.
                        it.copy(activationNote = note, sheetMessage = note)
                    } else {
                        it.copy(activationNote = note)
                    }
                }
            } finally {
                _uiState.update { it.copy(isReportingId = false) }
            }
            evaluate(PendingActivationPlan.Trigger.WorkEnded)
        }
    }

    /**
     * Starts [block] as the screen's token server request, so [onDisappear] can cancel it. Started after the job is
     * kept, so a block that clears [tokenServerRequest] before suspending is not overwritten.
     *
     * @param block the request and what follows it.
     */
    private fun startTokenServerRequest(block: suspend () -> Unit) {
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    block()
                } finally {
                    // A cancelled request can unwind after the screen came back, whose own trigger found it working.
                    if (!isActive && shown && viewModelScope.isActive) evaluate(PendingActivationPlan.Trigger.Appeared)
                }
            }
        tokenServerRequest = job
        job.start()
    }

    /**
     * Puts the token server's answer in the sheet: a six-digit code in the boxes, anything else as the line under them.
     *
     * @param answer what the token server returned.
     */
    private fun fillIn(answer: TokenServerCodeAnswer) {
        val entry = (answer as? TokenServerCodeAnswer.Code)?.let { ActivationCodeEntry.exactly(it.code) }
        _uiState.update {
            when {
                entry != null -> it.copy(codeEntry = entry)
                answer is TokenServerCodeAnswer.NoCode ->
                    it.copy(sheetMessage = "✗ The token server issued no code: ${answer.line}")
                else -> it.copy(sheetMessage = "✗ The token server's code is not six digits, so it was not filled in")
            }
        }
    }

    /**
     * Closes the activation sheet and empties its line and its boxes.
     *
     * @return this state with the sheet closed and empty.
     */
    private fun TapToPayUiState.withSheetClosed(): TapToPayUiState =
        copy(isActivationOpen = false, sheetMessage = "", codeEntry = ActivationCodeEntry.of(""))

    /**
     * The line naming how the device was activated, or none once the setup that followed lands a wait again.
     *
     * @param path how the accepted code was entered.
     * @return [path], or empty while the session waits for another code.
     */
    private fun activatedPath(path: String): String = if (terminal.activationId() == null) path else ""

    /**
     * Whether a refused activation leaves a session that takes another code. Reads the terminal's activation ID,
     * which answers at once, not its session state, which is published later and can still read waiting.
     *
     * @param failure the refusal.
     * @return true when the refusal is about the code and the session still waits for one.
     */
    private fun asksForAnotherCode(failure: Throwable): Boolean =
        PendingActivationPlan.asksForAnotherCode(
            asksForSetup = (failure as? TerminalFailure)?.asksForSetup == true,
            pendingActivationId = terminal.activationId(),
        )

    /**
     * Ends the automatic path's claim with the sheet open on [line], waiting for a code.
     *
     * @param line why no code was sent, shown in the sheet and in the activation step.
     */
    private fun askForCode(line: String) = release(path = PATH_WAITING, line = line)

    /**
     * Ends a claim that made no terminal call, so the step is not marked failed and the result line is unchanged.
     *
     * @param path the path line to show.
     * @param line when not null, shown in the activation step and in the sheet, which opens.
     */
    private fun release(
        path: String,
        line: String? = null,
    ) {
        _uiState.update {
            val released = it.copy(workingAction = null, activationPath = path)
            if (line == null) {
                released
            } else {
                released.copy(
                    activationNote = line,
                    sheetMessage = line,
                    codeEntry = ActivationCodeEntry.of(""),
                    isActivationOpen = true,
                    activationId = terminal.activationId(),
                )
            }
        }
    }

    /**
     * Runs one terminal action and turns its outcome into its step's line; a failure also logs its step and code.
     * `isWorking` only disables the buttons, since the session chip, the log and the step's status show progress.
     */
    private fun run(
        action: TerminalAction,
        block: suspend () -> Result<String>,
    ) {
        if (!claim(action)) return
        viewModelScope.launch {
            record(action, block())
            evaluate(PendingActivationPlan.Trigger.WorkEnded)
        }
    }

    /**
     * Marks [action] as running unless other work is, in the same main-thread turn as the check.
     *
     * @param action the terminal action about to run.
     * @return false when other work is running, and nothing was claimed.
     */
    private fun claim(action: TerminalAction): Boolean {
        // Single flight, decided here. `isWorking` disables the buttons only once the state has recomposed, so a
        // second callback landing before that would start a second action, and whichever finished first would
        // re-enable the controls while the other was still running.
        if (_uiState.value.isWorking) return false
        _uiState.update { it.startedWith(action) }
        return true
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
            activationPath = if (action.setsUp) "" else activationPath,
            activationNote = if (action.setsUp || action == TerminalAction.Activate) "" else activationNote,
            // A setup starts a new session, which this screen has not activated.
            activated = activated && !action.setsUp,
        )

    /**
     * Records how a claimed action ended, and releases the claim.
     *
     * @param action the action that ran.
     * @param result its outcome, with the detail its step's line shows.
     */
    private fun record(
        action: TerminalAction,
        result: Result<String>,
    ) {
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
        // The plan holds the request: it outlives this screen, and every screen alive shows it.
        if (action == TerminalAction.Activate || action.setsUp) {
            val state = _uiState.value
            when {
                state.setupAskedAgain -> activationPlan.setupAsked(terminal.activationId(), state.activationFailure)
                // A setup that failed answers nothing, so a refusal for setup still holds its ID.
                action.setsUp && result.isFailure -> activationPlan.setupFailed()
                else -> activationPlan.setupAnswered(setUp = action.setsUp)
            }
        }
    }

    /**
     * This state over [session]. A line saying a code is awaited or being fetched goes once the session stops waiting
     * for one, since whatever ended the wait names its own path.
     *
     * @param session the terminal's session state.
     * @return the state with [session].
     */
    private fun TapToPayUiState.withSession(session: TerminalSessionState): TapToPayUiState {
        val awaitsCode = activationPath == PATH_WAITING || activationPath == PATH_FETCHING
        val ended = awaitsCode && session != TerminalSessionState.PendingActivation
        return copy(session = session, activationPath = if (ended) "" else activationPath)
    }

    companion object {
        private const val PATH_FETCHING = "Getting the activation code from the token server"
        private const val PATH_WAITING = "Waiting for the activation code"
        private const val PATH_AUTOMATIC = "Activated automatically from the token server"
        private const val PATH_TYPED = "Activated with a code entered in the sheet"
        private const val PATH_REFUSED = "The token server's code was refused"

        fun from(container: AppContainer): TapToPayViewModel =
            TapToPayViewModel(
                terminal = container.cardPresent.terminal,
                tokenClient = container.tokenClient,
                configuration = container.configuration,
                readDeviceFacts = container.readDeviceFacts,
                tokenServer = container.tokenServer,
                automaticActivation = container.automaticActivation,
                activationPlan = container.cardPresent.activationPlan,
                tokenServerActivation = container.cardPresent.tokenServerActivation,
            )
    }
}
