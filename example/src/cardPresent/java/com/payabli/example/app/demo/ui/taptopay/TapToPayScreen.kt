package com.payabli.example.app.demo.ui.taptopay

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.PreviewLightDark
import com.payabli.example.app.demo.config.DemoConfiguration
import com.payabli.example.app.demo.config.TokenHostDefaults
import com.payabli.example.app.demo.config.TokenHostResolver
import com.payabli.example.app.demo.flow.StepStatus
import com.payabli.example.app.demo.flow.TerminalRecovery
import com.payabli.example.app.demo.flow.TerminalSteps
import com.payabli.example.app.demo.preflight.Readiness
import com.payabli.example.app.demo.terminal.TerminalActionOutcome
import com.payabli.example.app.demo.terminal.TerminalFailureReason
import com.payabli.example.app.demo.terminal.TerminalLog
import com.payabli.example.app.demo.terminal.TerminalSessionState
import com.payabli.example.app.demo.terminal.chargeStepFailure
import com.payabli.example.app.demo.terminal.chipSpecFor
import com.payabli.example.app.demo.terminal.sessionFailureReason
import com.payabli.example.app.demo.ui.components.BorderedButton
import com.payabli.example.app.demo.ui.components.ContextLine
import com.payabli.example.app.demo.ui.components.DemoIcons
import com.payabli.example.app.demo.ui.components.DemoScreen
import com.payabli.example.app.demo.ui.components.EventRow
import com.payabli.example.app.demo.ui.components.PreviewSurface
import com.payabli.example.app.demo.ui.components.ProminentButton
import com.payabli.example.app.demo.ui.components.ReadinessCard
import com.payabli.example.app.demo.ui.components.RecheckWhenFocused
import com.payabli.example.app.demo.ui.components.SectionHeader
import com.payabli.example.app.demo.ui.components.StateChip
import com.payabli.example.app.demo.ui.components.StepRow
import com.payabli.example.app.demo.ui.components.TokenCheckStep
import com.payabli.example.app.demo.ui.theme.Dimens
import com.payabli.example.app.sdk.DemoEnvironment

/**
 * Take a contactless payment on this device.
 */
@Composable
fun TapToPayScreen(
    state: TapToPayUiState,
    actions: TapToPayActions,
    modifier: Modifier = Modifier,
) {
    // Step 1 stops offering its own recheck as soon as it reads Done, which is exactly the state
    // this protects.
    RecheckWhenFocused(actions.onRecheck)

    val steps =
        TerminalSteps.forCharging(
            readiness = state.readiness,
            session = state.session,
            activationFailed = state.activationFailure != null,
            chargeFailed = state.chargeFailure != null,
            working = state.workingAction,
            activated = state.activated,
            charged = state.charged,
            setupAskedAgain = state.setupAskedAgain,
            readerDenied =
                state.failureReason == TerminalFailureReason.DeviceIneligible &&
                    state.readiness != Readiness.NotAvailable,
        )
    // While the screen offers recovery, the full setup is the way forward, so neither the setup button nor
    // Activate is offered beside it.
    val recovery = TerminalSteps.recovery(state.readiness, state.session)
    // Each shows under its step's controls, or in their place once the step is done and hides them.
    val setupLine =
        TerminalActionOutcome.stepLine(
            steps[1].status,
            state.setupLine,
            holds = state.session == TerminalSessionState.Ready || state.session.isCharging,
        ) {
            state.activationFailure.takeIf { state.setupAskedAgain }
                ?: sessionFailureReason(state.session, state.failureReason, state.deviceFailure)
        }
    val activationLine =
        TerminalActionOutcome.stepLine(
            steps[2].status,
            state.activationLine,
            holds = state.activated && state.session != TerminalSessionState.PendingActivation,
        ) {
            state.activationFailure.orEmpty()
        }

    DemoScreen(
        title = "Tap to Pay",
        modifier = modifier,
        actions = {
            StateChip(
                spec = chipSpecFor(state.session),
                modifier = Modifier.padding(end = Dimens.CardPadding),
            )
        },
    ) {
        ContextLine(
            entryPoint = state.configuration.entryPoint,
            host = state.configuration.environment.host,
        )

        SectionHeader(title = "Steps", note = "What the SDK needs, in the order it needs it.")

        StepRow(index = 1, step = steps[0]) {
            ReadinessCard(
                readiness = state.readiness,
                problems = state.problems,
                onRecheck = actions.onRecheck,
            )
        }

        StepRow(index = 2, step = steps[1], notice = { OutcomeLine(setupLine) }) {
            Column(verticalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing)) {
                if (recovery == null) {
                    ProminentButton(
                        text = "Set up the terminal",
                        icon = DemoIcons.TapToPay,
                        onClick = actions.onEnable,
                        enabled = !state.isWorking,
                    )
                }
                // A diagnostic, not a way forward, so it stays beside Recovery while this step shows: an errored
                // session is when the token server is most worth asking about.
                TokenCheckStep(
                    text = state.tokenProbeText,
                    isChecking = state.isProbingToken,
                    onCheck = actions.onProbeToken,
                    enabled = !state.isWorking,
                )
                OutcomeLine(setupLine)
            }
        }

        StepRow(index = 3, step = steps[2], notice = { OutcomeLine(activationLine) }) {
            Column(verticalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing)) {
                if (recovery == null) {
                    BorderedButton(
                        text = "Activate this device",
                        icon = DemoIcons.Activate,
                        onClick = actions.onOpenActivation,
                        enabled = !state.isWorking,
                    )
                    Caption("Payabli issues the code.")
                }
                OutcomeLine(activationLine)
            }
        }

        StepRow(
            index = 4,
            step = steps[3],
            repeatable = true,
            // A charge that fails can also stop the session, which blocks this step and hides its controls. A
            // warning that the card was or may have been charged stays: it is about a payment, not the session.
            notice = { if (state.chargeWarns) OutcomeLine(state.chargeFailure.orEmpty()) },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing)) {
                PaymentBlock(state, offersSetup = recovery == null, actions.onAmountChange, actions.onCharge)
                // A failed charge step always reads the session too: an ineligible landing outranks the
                // charge's own outcome, since the landing is the current failure.
                OutcomeLine(
                    if (steps[3].status == StepStatus.Failed) {
                        chargeStepFailure(
                            state.chargeFailure,
                            state.session,
                            state.failureReason,
                            state.deviceFailure,
                            state.chargeWarns,
                        )
                    } else {
                        state.chargeLine
                    },
                )
            }
        }

        CloseSection(state, actions.onCloseTransactionIdChange, actions.onClose)

        if (recovery != null) RecoverySection(recovery, state.isWorking, actions.onEnable)

        LogSection(state.log, actions.onClearLog)
    }

    if (state.isActivationOpen) {
        ActivationSheet(state, actions.onActivationCodeChange, actions.onActivate, actions.onDismissActivation)
    }
}

/**
 * An action's own result, under the controls that ran it, so a failure states its reason where it happened.
 * Only a ✗ line reads in the error colour; a session's own reason does not. The line is selectable so a
 * transaction ID can be copied.
 */
@Composable
private fun OutcomeLine(text: String) {
    if (text.isEmpty()) return
    SelectionContainer {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color =
                if (TerminalActionOutcome.isFailure(text)) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
        )
    }
}

@Composable
private fun PaymentBlock(
    state: TapToPayUiState,
    offersSetup: Boolean,
    onAmountChange: (String) -> Unit,
    onCharge: () -> Unit,
) {
    // No heading. The step above is titled "Take a payment", and a section header here repeats it.
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing)) {
        OutlinedTextField(
            value = state.amountText,
            onValueChange = onAmountChange,
            label = { Text("Amount") },
            prefix = { Text("$") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            // A working step keeps its controls, disabled. Left editable, the amount on screen can
            // stop matching the one being charged.
            enabled = !state.isWorking,
            modifier = Modifier.fillMaxWidth(),
        )
        ProminentButton(
            text = "Charge",
            icon = DemoIcons.Charge,
            onClick = onCharge,
            enabled = !state.isWorking && state.isReady,
        )
        // Beside Recovery the setup button is hidden, and the full setup is the way forward.
        if (offersSetup && !state.isReady && !state.session.isCharging) {
            Caption("Set up the terminal first. Charging needs a prepared reader.")
        }
    }
}

/**
 * Closes a payment by its transaction ID. The close runs whatever the session's state, so it is a section and
 * not a step. The field starts from the last charge.
 */
@Composable
private fun CloseSection(
    state: TapToPayUiState,
    onTransactionIdChange: (String) -> Unit,
    onClose: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing)) {
        SectionHeader(title = "Close a payment")
        OutlinedTextField(
            value = state.closeTransactionId,
            onValueChange = onTransactionIdChange,
            label = { Text("Transaction ID") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            // Left editable while an action runs, the ID on screen can stop matching the one being closed.
            enabled = !state.isWorking,
            modifier = Modifier.fillMaxWidth(),
        )
        BorderedButton(
            text = "Close payment",
            icon = DemoIcons.ClosePayment,
            onClick = onClose,
            enabled = !state.isWorking && state.closeTransactionId.isNotBlank(),
        )
        OutcomeLine(state.closeLine)
    }
}

/**
 * The full setup, offered while the session is expired or errored. Not a step, so it is a section of its own,
 * saying what the setup does about this cause.
 */
@Composable
private fun RecoverySection(
    recovery: TerminalRecovery,
    isWorking: Boolean,
    onRunFullSetup: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(
            modifier = Modifier.padding(Dimens.ItemSpacing),
            verticalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing),
        ) {
            SectionHeader(title = "Recovery")
            Caption(recovery.line)
            BorderedButton(
                text = "Run full setup",
                icon = DemoIcons.Reinitialize,
                onClick = onRunFullSetup,
                enabled = !isWorking,
            )
        }
    }
}

/** The SDK's session state names and the lines failed steps left, newest first. */
@Composable
private fun LogSection(
    log: TerminalLog,
    onClear: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionHeader(title = "Log")
            TextButton(onClick = onClear, enabled = !log.isEmpty) {
                Text("Clear")
            }
        }
        if (log.isEmpty) {
            Caption("No state changes yet")
        } else {
            log.entries.forEach { line -> EventRow(label = line) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ActivationSheet(
    state: TapToPayUiState,
    onActivationCodeChange: (String) -> Unit,
    onActivate: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState()
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(Dimens.ScreenPadding),
            verticalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing),
        ) {
            SectionHeader(
                title = "Activate this device",
                note = "Enter the code Payabli issued for it.",
            )
            ActivationIdLine(state)
            OutlinedTextField(
                value = state.activationCode,
                onValueChange = onActivationCodeChange,
                label = { Text("Activation code") },
                singleLine = true,
                keyboardOptions =
                    KeyboardOptions(
                        // Codes are issued in upper case, and autocorrect on a code is only ever
                        // a way to get a wrong one.
                        capitalization = KeyboardCapitalization.Characters,
                        autoCorrectEnabled = false,
                    ),
                modifier = Modifier.fillMaxWidth(),
            )
            Caption("Six digits, issued to the merchant out of band.")
            ProminentButton(
                text = "Activate",
                icon = DemoIcons.Activate,
                onClick = onActivate,
                enabled = state.activationCode.isNotBlank(),
            )
        }
    }
}

/** Selectable, so it can be copied into the request for the activation code. */
@Composable
private fun ActivationIdLine(state: TapToPayUiState) {
    val text =
        state.activationId?.let { "Activation id: $it" }
            ?: "No activation id. Set up the terminal first."
    SelectionContainer { Text(text, style = MaterialTheme.typography.bodyMedium) }
}

@Composable
private fun Caption(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * Resolved, not typed out. A preview showing an address the resolver does not choose is a preview of a screen
 * that cannot happen.
 */
private fun previewState(): TapToPayUiState =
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

@PreviewLightDark
@Composable
private fun TapToPayScreenPreview() {
    PreviewSurface {
        TapToPayScreen(
            state =
                previewState().copy(
                    session = TerminalSessionState.Ready,
                    isReady = true,
                    activated = true,
                    charged = true,
                    setupLine = "✓ Reader ready",
                    activationLine = "✓ Device activated",
                    chargeLine = "✓ Charged · txn demo-txn-0001",
                    closeTransactionId = "demo-txn-0001",
                    log =
                        TerminalLog()
                            .add("PendingActivation")
                            .add("Ready")
                            .add("Charging")
                            .add("Ready"),
                ),
            actions = TapToPayActions.none(),
        )
    }
}

/** An expired session: steps 2 and 3 offer nothing, and Recovery offers the full setup. */
@PreviewLightDark
@Composable
private fun TapToPayScreenRecoveryPreview() {
    PreviewSurface {
        TapToPayScreen(
            state =
                previewState().copy(
                    session = TerminalSessionState.SessionExpired,
                    setupLine = "✓ Reader ready",
                    closeTransactionId = "demo-txn-0002",
                    closeLine = "✗ That couldn't be completed. Please try again.",
                    log =
                        TerminalLog()
                            .add("Ready")
                            .add("close failed · code=1020")
                            .add("SessionExpired"),
                ),
            actions = TapToPayActions.none(),
        )
    }
}
