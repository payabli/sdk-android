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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import com.payabli.example.app.demo.flow.FlowStep
import com.payabli.example.app.demo.flow.StepStatus
import com.payabli.example.app.demo.flow.TerminalSteps
import com.payabli.example.app.demo.preflight.Readiness
import com.payabli.example.app.demo.terminal.EventBuffer
import com.payabli.example.app.demo.terminal.TerminalEvent
import com.payabli.example.app.demo.terminal.TerminalEventCode
import com.payabli.example.app.demo.terminal.TerminalFailureReason
import com.payabli.example.app.demo.terminal.TerminalSessionState
import com.payabli.example.app.demo.terminal.chargeStepFailure
import com.payabli.example.app.demo.terminal.chipSpecFor
import com.payabli.example.app.demo.terminal.label
import com.payabli.example.app.demo.terminal.sessionFailureReason
import com.payabli.example.app.demo.terminal.shownDetail
import com.payabli.example.app.demo.ui.components.BorderedButton
import com.payabli.example.app.demo.ui.components.ContextLine
import com.payabli.example.app.demo.ui.components.DemoIcons
import com.payabli.example.app.demo.ui.components.DemoScreen
import com.payabli.example.app.demo.ui.components.EventRow
import com.payabli.example.app.demo.ui.components.PreviewSurface
import com.payabli.example.app.demo.ui.components.ProminentButton
import com.payabli.example.app.demo.ui.components.ReadinessCard
import com.payabli.example.app.demo.ui.components.RecheckWhenFocused
import com.payabli.example.app.demo.ui.components.ResultCard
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
    LaunchedEffect(actions.onAppear) { actions.onAppear() }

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

        StepRow(index = 2, step = steps[1]) {
            Column(verticalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing)) {
                FailureReason(
                    steps[1],
                    state.activationFailure.takeIf { state.setupAskedAgain }
                        ?: sessionFailureReason(state.session, state.failureReason, state.deviceFailure),
                )
                ProminentButton(
                    text = "Set up the terminal",
                    icon = DemoIcons.TapToPay,
                    onClick = actions.onEnable,
                    enabled = !state.isWorking,
                )
                TokenCheckStep(
                    text = state.tokenProbeText,
                    isChecking = state.isProbingToken,
                    onCheck = actions.onProbeToken,
                    enabled = !state.isWorking,
                )
            }
        }

        StepRow(index = 3, step = steps[2]) {
            Column(verticalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing)) {
                FailureReason(steps[2], state.activationFailure.orEmpty())
                BorderedButton(
                    text = "Activate this device",
                    icon = DemoIcons.Activate,
                    onClick = actions.onOpenActivation,
                    enabled = !state.isWorking,
                )
                Caption("Payabli issues the code.")
                OutcomeLine(state.activationNote)
            }
        }
        // Outside the step, so the path stays named once the step is done.
        OutcomeLine(state.activationPath)

        StepRow(index = 4, step = steps[3], repeatable = true) {
            Column(verticalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing)) {
                FailureReason(
                    steps[3],
                    chargeStepFailure(
                        state.chargeFailure,
                        state.session,
                        state.failureReason,
                        state.deviceFailure,
                        state.chargeWarns,
                    ),
                )
                PaymentBlock(state, actions.onAmountChange, actions.onCharge)
            }
        }

        Block(title = "Last result") {
            ResultCard(text = state.resultText, emptyText = "Nothing done yet")
        }

        ActivityBlock(state, actions.onClearEvents)
    }

    if (state.isActivationOpen) {
        ActivationSheet(state, actions)
    }

    if (state.isApprovalOpen) {
        ApprovalSheet(state, actions.onDismissApproval)
    }
}

/**
 * What a merchant looks at when the payment is taken, before going back for the next one.
 *
 * The result line carries the same identifier, and it is one row among four steps and an event list. A
 * payment being approved is the moment the whole screen exists for, so it is said once, on its own.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ApprovalSheet(
    state: TapToPayUiState,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState()
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(Dimens.ScreenPadding),
            verticalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = DemoIcons.Pass,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "Payment approved",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            // No amount: the SDK rounds to wire scale, so the input is not what was charged.
            ResultCard(text = state.resultText, emptyText = "")
            ProminentButton(
                text = "Take another payment",
                icon = DemoIcons.TapToPay,
                onClick = onDismiss,
                enabled = true,
            )
        }
    }
}

/** The reason a step failed, beside the controls that retry it. */
@Composable
private fun FailureReason(
    step: FlowStep,
    text: String,
) {
    if (step.status == StepStatus.Failed && text.isNotEmpty()) {
        ResultCard(text = text, emptyText = "")
    }
}

@Composable
private fun PaymentBlock(
    state: TapToPayUiState,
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
        if (!state.isReady && !state.session.isCharging) {
            Caption("Set up the terminal first. Charging needs a prepared reader.")
        }
    }
}

@Composable
private fun ActivityBlock(
    state: TapToPayUiState,
    onClearEvents: () -> Unit,
) {
    Block(title = "Activity") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            SectionHeader(title = "Events")
            TextButton(onClick = onClearEvents, enabled = !state.events.isEmpty) {
                Text("Clear")
            }
        }
        if (state.events.isEmpty) {
            Caption("No activity yet")
        } else {
            state.events.entries.forEach { event ->
                EventRow(label = event.label, detail = event.shownDetail)
            }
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
    LaunchedEffect(helpOpen) { if (!helpOpen) focusRequester.requestFocus() }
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
 * @param focusRequester focuses the field when the sheet opens and when help closes.
 */
@Composable
private fun ActivationCodeBoxes(
    entry: ActivationCodeEntry,
    onCodeChange: (String) -> Unit,
    focusRequester: FocusRequester,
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

/**
 * A step's own outcome line, selectable, in the error colour when it reports a failure.
 *
 * @param text the line, or empty for none.
 */
@Composable
private fun OutcomeLine(text: String) {
    if (text.isNotEmpty()) {
        SelectionContainer {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color =
                    if (text.startsWith("✗")) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private val InlineMarkup = Regex("""\*\*(.+?)\*\*|`(.+?)`""")
private val HiddenSelection = TextSelectionColors(handleColor = Color.Transparent, backgroundColor = Color.Transparent)
private val CodeBoxHeight = 52.dp
private val SheetSpacing = 16.dp

@Composable
private fun Block(
    title: String,
    note: String? = null,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing)) {
        SectionHeader(title = title, note = note)
        content()
    }
}

@Composable
private fun Caption(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@PreviewLightDark
@Composable
private fun TapToPayScreenPreview() {
    PreviewSurface {
        TapToPayScreen(
            state =
                TapToPayUiState(
                    configuration =
                        DemoConfiguration("test6", "com.payabli.example.app", "", DemoEnvironment.SANDBOX, true),
                    // Resolved, not typed out. A preview showing an address the resolver does not
                    // choose is a preview of a screen that cannot happen.
                    tokenServer =
                        TokenHostResolver.resolve(
                            launchOverride = null,
                            buildSettingHost = "",
                            isEmulator = true,
                            defaults = TokenHostDefaults.fromBuildConfig(),
                        ),
                    session = TerminalSessionState.Ready,
                    isReady = true,
                    resultText = "✓ Charge: demo-txn-0001",
                    events =
                        EventBuffer()
                            .add(TerminalEvent(TerminalEventCode.ReaderReady))
                            .add(TerminalEvent(TerminalEventCode.ChargeInitiated, "amount=1.00")),
                ),
            actions = TapToPayActions.none(),
        )
    }
}
