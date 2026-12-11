package com.payabli.example.app.demo.ui.taptopay

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.compose.ui.unit.dp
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
import com.payabli.example.app.demo.ui.theme.LocalStatusColors
import com.payabli.example.app.demo.ui.theme.monospaceBodyMedium
import com.payabli.example.app.sdk.DemoEnvironment
import kotlinx.coroutines.launch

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
    DisposableEffect(actions.onAppear, actions.onDisappear) {
        actions.onAppear()
        onDispose { actions.onDisappear() }
    }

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
                OutcomeLine(state.activationNote)
            }
        }
        // Outside the step, so the path stays named once the step is done.
        OutcomeLine(state.activationPath)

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
        ActivationSheet(state, actions)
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

/**
 * Half height, with the activation ID, six digit boxes over one field, and the line under them. **Get activation
 * code** shows while the boxes are empty and there is an activation ID, **Activate** otherwise. Dismissible while an
 * activation runs.
 *
 * @param state what the sheet shows.
 * @param actions what its controls call.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ActivationSheet(
    state: TapToPayUiState,
    actions: TapToPayActions,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    ModalBottomSheet(onDismissRequest = actions.onDismissActivation, sheetState = sheetState) {
        ActivationSheetContent(state, actions)
    }
}

/**
 * The activation sheet's body, which focuses the code field on open and holds the help sheet.
 *
 * @param state what the sheet shows.
 * @param actions what its controls call.
 */
@Composable
private fun ActivationSheetContent(
    state: TapToPayUiState,
    actions: TapToPayActions,
) {
    val focusRequester = remember { FocusRequester() }
    // Here, so the help sheet leaves with this one.
    var helpOpen by rememberSaveable { mutableStateOf(false) }
    // Also when work ends: the field is disabled while it runs, which drops its focus.
    LaunchedEffect(helpOpen, state.isWorking) { if (!helpOpen && !state.isWorking) focusRequester.requestFocus() }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                // The sheet's own insets cover the system bars and not the keyboard.
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(Dimens.ScreenPadding),
        verticalArrangement = Arrangement.spacedBy(SheetSpacing),
    ) {
        Text(
            text = "Activate device",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        ActivationIdSection(state.activationId)
        ActivationCodeBoxes(
            entry = state.codeEntry,
            onCodeChange = actions.onActivationCodeChange,
            focusRequester = focusRequester,
            enabled = !state.isWorking,
        )
        OutcomeLine(state.sheetMessage)
        if (state.codeEntry.digits.isEmpty() && state.activationId != null) {
            ProminentButton(
                text = "Get activation code",
                icon = DemoIcons.CheckToken,
                onClick = actions.onGetActivationCode,
                enabled = !state.isWorking,
            )
        } else {
            ProminentButton(
                text = "Activate",
                icon = DemoIcons.Activate,
                onClick = actions.onActivate,
                enabled = state.codeEntry.isComplete && !state.isWorking,
            )
        }
        Column {
            Caption("Provided by the Paypoint Device Management dashboard.")
            TextButton(onClick = { helpOpen = true }) { Text("Where do I get a code?") }
        }
    }
    if (helpOpen) {
        ActivationHelpSheet(onDone = { helpOpen = false })
    }
}

/**
 * The ID a backend sends with the paypoint to issue this device's activation code. Selectable, so it can be copied.
 *
 * @param activationId the ID, or null when the session is not waiting for activation.
 */
@Composable
private fun ActivationIdSection(activationId: String?) {
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.StepTitleGap)) {
        Text(
            text = "Activation ID",
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (activationId != null) {
            SelectionContainer {
                Text(activationId, style = monospaceBodyMedium(), color = MaterialTheme.colorScheme.onSurface)
            }
        } else {
            Text("No activation is owed.", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/**
 * Six digit boxes drawn over one number field, so typing, paste, backspace and TalkBack all act on that field.
 *
 * @param entry the digits the boxes show.
 * @param onCodeChange receives the field's whole text on every edit.
 * @param focusRequester focuses the field when the sheet opens, when help closes and when work ends.
 * @param enabled false while a fetch or an activation runs, so typing cannot race it.
 */
@Composable
private fun ActivationCodeBoxes(
    entry: ActivationCodeEntry,
    onCodeChange: (String) -> Unit,
    focusRequester: FocusRequester,
    enabled: Boolean,
) {
    var focused by remember { mutableStateOf(false) }
    val digits = entry.digits
    // Rebuilt from the entry on every change, with the cursor at the end, so every edit acts on the last digit.
    val value = remember(digits) { TextFieldValue(digits, TextRange(digits.length)) }
    Box(modifier = Modifier.fillMaxWidth().height(CodeBoxHeight)) {
        CompositionLocalProvider(LocalTextSelectionColors provides HiddenSelection) {
            BasicTextField(
                value = value,
                onValueChange = { onCodeChange(it.text) },
                enabled = enabled,
                modifier =
                    Modifier
                        .matchParentSize()
                        .focusRequester(focusRequester)
                        .onFocusChanged { focused = it.isFocused }
                        .semantics {
                            contentDescription = "Activation code"
                            contentType = ContentType.SmsOtpCode
                        },
                // The field draws nothing; the boxes above it show its digits.
                textStyle = TextStyle(color = Color.Transparent),
                cursorBrush = SolidColor(Color.Transparent),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, autoCorrectEnabled = false),
                singleLine = true,
                decorationBox = { field ->
                    Box {
                        if (digits.isEmpty()) Text("Six digits", color = Color.Transparent)
                        field()
                    }
                },
            )
        }
        Row(
            modifier = Modifier.fillMaxSize().clearAndSetSemantics {},
            horizontalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing),
        ) {
            repeat(ActivationCodeEntry.LENGTH) { index ->
                DigitBox(
                    digit = entry.digitAt(index),
                    isNext = focused && index == minOf(digits.length, ActivationCodeEntry.LENGTH - 1),
                )
            }
        }
    }
}

/**
 * One box of the activation code.
 *
 * @param digit the digit shown, or null for an empty box.
 * @param isNext whether the next digit typed lands here, which draws a heavier primary border.
 */
@Composable
private fun RowScope.DigitBox(
    digit: Char?,
    isNext: Boolean,
) {
    val shape = RoundedCornerShape(Dimens.CardCorner)
    Box(
        modifier =
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.surfaceContainer, shape)
                .border(
                    width = if (isNext) 2.dp else 1.dp,
                    color =
                        if (isNext) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            LocalStatusColors.current.neutral.copy(alpha = 0.4f)
                        },
                    shape = shape,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = digit?.toString().orEmpty(),
            style =
                MaterialTheme.typography.titleLarge.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum",
                ),
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/**
 * Where an activation code comes from, over the activation sheet. **Done** slides it away before it leaves.
 *
 * @param onDone called once the sheet has closed.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ActivationHelpSheet(onDone: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    ModalBottomSheet(onDismissRequest = onDone, sheetState = sheetState) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(Dimens.ScreenPadding),
            verticalArrangement = Arrangement.spacedBy(Dimens.SectionSpacing),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Getting a code",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                TextButton(
                    onClick = {
                        scope.launch { sheetState.hide() }.invokeOnCompletion {
                            if (!sheetState.isVisible) onDone()
                        }
                    },
                ) { Text("Done") }
            }
            HelpSection(
                title = "From the dashboard",
                paragraphs =
                    listOf(
                        "Payabli paypoint portal → **Device Management** → find this device → options → " +
                            "**Activate device**.",
                        "The code is issued server-side against this device id, and is never generated on the phone.",
                    ),
            )
            HorizontalDivider()
            HelpSection(
                title = "Self-service, for local testing",
                paragraphs =
                    listOf(
                        "The bundled token server can list devices and request a code for one.",
                        "See `example-server/README.md`, section “Tap to Pay device activation”, for the endpoints " +
                            "and what they return.",
                    ),
            )
            HorizontalDivider()
            HelpSection(
                title = "Additional constraints",
                paragraphs =
                    listOf(
                        "Six digits, zero-padded. A leading zero matters, so keep it as text.",
                        "Valid for 30 minutes. Five wrong attempts discard it and a new one must be issued.",
                        "Requesting again inside the window returns the same code rather than a new one.",
                    ),
            )
        }
    }
}

/**
 * A titled group of paragraphs in the help sheet.
 *
 * @param title the group's heading.
 * @param paragraphs each one rendered with [inlineMarkup].
 */
@Composable
private fun HelpSection(
    title: String,
    paragraphs: List<String>,
) {
    val codeStyle = SpanStyle(fontFamily = FontFamily.Monospace)
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing)) {
        Text(text = title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        paragraphs.forEach { paragraph ->
            Text(
                text = inlineMarkup(paragraph, codeStyle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/**
 * Renders `**bold**` in bold and `` `code` `` in [codeStyle], and everything else as written.
 *
 * @param text the paragraph, with that markup.
 * @param codeStyle the style for a code span.
 * @return the styled paragraph, without the markers.
 */
private fun inlineMarkup(
    text: String,
    codeStyle: SpanStyle,
): AnnotatedString =
    buildAnnotatedString {
        var end = 0
        InlineMarkup.findAll(text).forEach { match ->
            append(text.substring(end, match.range.first))
            val (bold, code) = match.destructured
            if (bold.isNotEmpty()) {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(bold) }
            } else {
                withStyle(codeStyle) { append(code) }
            }
            end = match.range.last + 1
        }
        append(text.substring(end))
    }

private val InlineMarkup = Regex("""\*\*(.+?)\*\*|`(.+?)`""")
private val HiddenSelection = TextSelectionColors(handleColor = Color.Transparent, backgroundColor = Color.Transparent)
private val CodeBoxHeight = 52.dp
private val SheetSpacing = 16.dp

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
