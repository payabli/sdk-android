package com.payabli.sdk.payin.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.compose.ui.unit.dp
import com.payabli.sdk.core.model.PayabliException
import com.payabli.sdk.payin.PayInFormSuccess
import com.payabli.sdk.payin.R
import com.payabli.sdk.payin.form.PayInFailureMessagePlacement
import com.payabli.sdk.payin.form.PayInFailureNotice
import com.payabli.sdk.payin.form.PayInField
import com.payabli.sdk.payin.form.PayInFormConfiguration
import com.payabli.sdk.payin.form.PayInFormDraft
import com.payabli.sdk.payin.form.PayInFormFilling
import com.payabli.sdk.payin.form.PayInFormLabels
import com.payabli.sdk.payin.form.PayInFormMethod
import com.payabli.sdk.payin.form.PayInFormPostalCode
import com.payabli.sdk.payin.form.PayInFormSection
import com.payabli.sdk.payin.form.PayInFormStyle
import com.payabli.sdk.payin.form.PayInFormSubmitter
import com.payabli.sdk.payin.form.PayInFormValues
import com.payabli.sdk.payin.form.PayInMethodType
import com.payabli.sdk.payin.form.PayInSectionStyle
import com.payabli.sdk.payin.form.PayInSummaryRows
import com.payabli.sdk.payin.form.accepts
import com.payabli.sdk.payin.form.postalCodeFieldOf
import com.payabli.sdk.payin.form.validPostalCode
import com.payabli.sdk.payin.model.ExpiryValue
import com.payabli.sdk.payin.model.PayInException
import com.payabli.sdk.payin.model.PayInPaymentDetails
import com.payabli.sdk.payin.payment.PayInSubmissionState
import com.payabli.sdk.payin.telemetry.PayInFormReports
import java.math.BigDecimal
import kotlin.coroutines.cancellation.CancellationException

/**
 * The form itself, which knows a submission state and nothing about where one comes from, split
 * from `PayabliPayInForm` so rendering does not depend on the flow. [draft] has no default:
 * where it is held decides what the payer keeps across a rotation.
 * @param submission the submission state this composition draws.
 * @param draft the payer's values; one draft draws one form.
 * @param formMethod the method on screen and the one the host was last told, which are the form's.
 * @param sent whether the service may have acted on the request an outcome answers, which is when the instrument goes.
 * @param configuration the form's configuration.
 * @param reports where the form's telemetry goes.
 * @param submitText the button's wording.
 * @param modifier the layout modifier.
 * @param amounts what the summary shows, or null for none.
 * @param labels the caller's wording, or the resources.
 * @param style the form's style, or the theme's.
 * @param holdsSubmit whether the host holds the submit button. It is kept nowhere.
 * @param onSubmit starts a submission; true once one is accepted.
 * @param onCompleted the service accepted it.
 * @param onFailed it did not complete; where the outcome is unknown the cause is `Unsettled`.
 * @param onMethodChanged the displayed method moved, by a payer switch or a configuration change.
 * @param onPostalCodeChanged takes the method's own postal code, or null once the last one given no longer stands.
 * @param formPostalCode the postal code the host was last given, which is the form's.
 * @param submitter this form, recorded on a submission it makes so that only it is handed the outcome while drawn.
 */
@Composable
internal fun PayInFormContent(
    submission: PayInSubmissionState,
    draft: PayInFormDraft,
    sent: (PayInSubmissionState) -> Boolean,
    configuration: PayInFormConfiguration,
    reports: PayInFormReports,
    submitText: PayInSubmitText,
    modifier: Modifier = Modifier,
    amounts: PayInPaymentDetails? = null,
    labels: PayInFormLabels = PayInFormLabels(),
    style: PayInFormStyle? = null,
    holdsSubmit: Boolean = false,
    onSubmit: (PayInFormValues) -> Boolean = { false },
    onCompleted: (PayInFormSuccess) -> Unit = {},
    onFailed: (PayabliException) -> Unit = {},
    onMethodChanged: (PayInMethodType) -> Unit = {},
    onPostalCodeChanged: ((String?) -> Unit)? = null,
    formMethod: PayInFormMethod = remember { PayInFormMethod() },
    formPostalCode: PayInFormPostalCode = remember { PayInFormPostalCode() },
    submitter: PayInFormSubmitter? = null,
) {
    // The newest lambdas without re-registering anything. A host that writes them inline passes new objects
    // on every recomposition, and the effects below are keyed on the submission and the method rather than
    // on them.
    val completed by rememberUpdatedState(onCompleted)
    val failed by rememberUpdatedState(onFailed)
    val wasSent by rememberUpdatedState(sent)
    val methodChanged by rememberUpdatedState(onMethodChanged)
    val postalCodeChanged by rememberUpdatedState(onPostalCodeChanged)

    val isSubmitting = submission is PayInSubmissionState.Submitting

    // What the host changes in a call is drawn a frame later, so the call counts as drawn only after that frame. An
    // effect of its own counts it, because the effect making the call can be cancelled part way.
    var callsMade by remember { mutableIntStateOf(0) }
    var callsDrawn by remember { mutableIntStateOf(0) }
    val made = callsMade
    LaunchedEffect(made) {
        withFrameNanos { }
        callsDrawn = made
    }

    /**
     * Gives the host the postal code, counting the call before it is made.
     *
     * @param field the postal code field of the method on screen, or null when it has none.
     * @param filling the draft's filling.
     * @param valid the code the form would submit, or null.
     */
    fun tellPostalCode(
        field: PayInField?,
        filling: PayInFormFilling,
        valid: String?,
    ) = formPostalCode.tell(
        field,
        filling,
        valid,
        postalCodeChanged?.let { changed ->
            { code ->
                callsMade++
                changed(code)
            }
        },
    )

    /**
     * Gives the host the method, counting the call before it is made. Uncounted for a host that takes no postal code.
     *
     * @param method the method on screen.
     */
    fun tellMethod(method: PayInMethodType) {
        if (postalCodeChanged != null) callsMade++
        methodChanged(method)
    }

    // State, so refreshing it recomposes. Read on every composition instead, an idle form across
    // the turn of a month kept the month it opened in: the button stayed enabled, the expired field
    // showed nothing, and only the click knew better, so tapping did nothing and said nothing.
    var today by remember { mutableStateOf(ExpiryValue.today()) }

    // Before anything below reads the draft, and on every composition: a caller replacing the configuration
    // restyles the form and keeps what the payer typed wherever the new one still has a box for it.
    draft.seed(configuration, formMethod)

    val method = formMethod.current
    val typed = draft.typed

    // The form holds what the host was last told, not this composition: either can move while no form is composed, so
    // the next showing has to read a move as a change. The method goes first, so a host pricing by both has it.
    val postalCodeField = configuration.postalCodeFieldOf(method)
    val postalCode = configuration.validPostalCode(postalCodeField, typed)
    val filling = draft.filling
    LaunchedEffect(formMethod, method, postalCodeField, filling, postalCode) {
        val previous = formMethod.told
        formMethod.told = method
        // The code as composed, never the draft as it stands: a tap since then has a method of its own to tell first.
        runBoth(
            { if (previous != null && previous != method) tellMethod(method) },
            { tellPostalCode(postalCodeField, filling, postalCode) },
        )
    }

    // `enabled` only stops the second tap once the state has reached Submitting and the button has recomposed,
    // which is a frame away. Two taps inside that frame are two payments. The latch clears itself on the next
    // frame, so nothing here can be left stuck by an outcome that never arrives.
    var justSubmitted by remember { mutableStateOf(false) }
    LaunchedEffect(justSubmitted) {
        if (justSubmitted) {
            withFrameNanos { }
            justSubmitted = false
        }
    }

    val sections = configuration.sectionsFor(method)

    /**
     * Whether a box still holds a value the service rejected.
     *
     * Only fields this instrument draws: a rejection naming one that is not on screen would leave a form nobody
     * can complete.
     *
     * @param chosen the instrument on screen.
     * @return true when a box still holds a rejected value; false otherwise.
     */
    fun anyRejectedFieldStands(chosen: PayInMethodType): Boolean =
        draft.rejectedFields.keys.any { it in configuration.inputFieldsFor(chosen) }

    /**
     * Whether the host has yet to answer the payer's method or postal code: it hasn't been given the ones on screen
     * now, or what it changed when it was given one isn't drawn. Never for a host that takes no postal code.
     *
     * @param chosen the instrument on screen.
     * @return true when a tap now could submit an amount the host is about to replace; false otherwise.
     */
    fun hostHasYetToAnswer(chosen: PayInMethodType): Boolean {
        if (postalCodeChanged == null) return false
        val field = configuration.postalCodeFieldOf(chosen)
        val live = configuration.validPostalCode(field, typed)
        return callsMade != callsDrawn ||
            formMethod.told != chosen ||
            formPostalCode.hasYetToGive(field, draft.filling, live)
    }

    val savesMethod = submitText == PayInSubmitText.StoreMethod

    // Keyed on the state itself, so a second rejection of the same field marks it again. `Succeeded` and
    // `Failed` are not data classes, so two identical consecutive rejections are two instances and the
    // StateFlow publishes both; `PayInSubmissionStateIdentityTest` pins that.
    LaunchedEffect(submission) {
        // Only an outcome this form sent: a shared flow would clear a payer's boxes mid-typing.
        val outcome =
            submission.takeIf { draft.submissionPending && draft.outcomeIsFor(submitter) } ?: return@LaunchedEffect
        val rejected = (outcome as? PayInSubmissionState.Failed)?.fieldErrors.orEmpty()

        reports.refusedFields(rejected)
        draft.rejectedFields = rejected
        // A mark on screen replaces the message, except for an unknown outcome, which a mark can't express.
        // The next Submitting, or a success, clears it. The Idle after a failure never reaches here, because
        // submissionPending is already false, so the message stays until the payer submits again.
        draft.failureNotice =
            (outcome as? PayInSubmissionState.Failed)
                ?.cause
                ?.takeIf { it is PayInException.Unsettled || !anyRejectedFieldStands(formMethod.current) }
                ?.let { PayInFailureNotice(PayInFailureMessage.categoryOf(it), draft.sentSavesMethod) }
        // On the composition's dispatcher; moving either call to the flow's coroutine needs withContext(Main).
        // Only once the service may have acted on it: a refusal before that, of any kind, leaves what the payer typed.
        val clearAfter = { succeeded: Boolean ->
            if (wasSent(outcome)) draft.clearAfter(succeeded)
            // Here, because the host's callback for the outcome can take the form off screen before the next frame.
            val field = configuration.postalCodeFieldOf(formMethod.current)
            tellPostalCode(field, draft.filling, configuration.validPostalCode(field, draft.typed))
        }
        draft.submissionPending = outcome.deliver(clearAfter, completed, failed)
        if (!draft.submissionPending) draft.submitter = null
    }

    val context =
        PayInFormContext(
            configuration = configuration,
            labels = labels,
            style = rememberResolvedStyle(style),
            today = today,
            enabled = !isSubmitting,
            rejectedFields = draft.rejectedFields,
            refreshClock = { today = ExpiryValue.today() },
            amounts = amounts,
        )

    val complete = !anyRejectedFieldStands(method) && configuration.isComplete(typed, method, today)

    val notice = draft.failureNotice?.categoryOn(savesMethod)?.takeIf { configuration.showsFailureMessage }
    val noticeText = notice?.let { PayInFailureMessage.text(it, savesMethod = savesMethod, labels = labels) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(context.style.spacing.content),
    ) {
        FormHeader(labels, context.style)

        if (noticeText != null && configuration.failureMessagePlacement == PayInFailureMessagePlacement.Top) {
            FailureNotice(noticeText, context.style)
        }

        if (configuration.methodsOffered.size > 1) {
            MethodSelector(configuration.methodsOffered, method, isSubmitting) { chosen ->
                draft.switchTo(chosen, configuration, formMethod)
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(context.style.spacing.section)) {
            placeAmounts(sections, amounts).forEach { drawn ->
                FormSection(drawn, typed, context, draft::enter)
            }
        }

        if (noticeText != null &&
            configuration.failureMessagePlacement == PayInFailureMessagePlacement.AboveSubmitButton
        ) {
            FailureNotice(noticeText, context.style)
        }

        PayInSubmitButton(
            text = labels.submitButtonOrNull() ?: stringResource(submitText.idle),
            busyText = stringResource(submitText.busy),
            enabled = complete && !isSubmitting && !holdsSubmit,
            isSubmitting = isSubmitting,
            isHeld = holdsSubmit,
            style = context.style,
            onClick = {
                // Checked again here, and read from the draft: `enabled` reflects the last composition, not
                // the state at the tap.
                today = ExpiryValue.today()
                val chosen = formMethod.current
                val readyToSend =
                    !justSubmitted &&
                        !holdsSubmit &&
                        !hostHasYetToAnswer(chosen) &&
                        !anyRejectedFieldStands(chosen) &&
                        configuration.isComplete(typed, chosen, today)
                if (readyToSend) {
                    justSubmitted = true
                    draft.sentSavesMethod = savesMethod
                    // Only once it was accepted. Refused, nothing was sent, so nothing is pending.
                    val accepted = onSubmit(configuration.valuesFor(chosen, typed))
                    if (accepted) draft.submitter = submitter
                    draft.submissionPending = accepted
                }
            },
        )
    }
}

/**
 * Hands a terminal outcome to the caller, and answers whether a submission is still this form's to
 * wait for. Idle says the flow holds nothing of this form's, so the flag goes: a form keeping it
 * would take the next outcome on that flow as its own.
 *
 * @param clearAfter empties the draft where the service may have acted on the request, given whether it succeeded.
 * @param onCompleted the service accepted it.
 * @param onFailed it did not complete; where the outcome is unknown the cause is `Unsettled`.
 * @return true when a submission is still this form's to wait for; false otherwise.
 */
internal fun PayInSubmissionState.deliver(
    clearAfter: (succeeded: Boolean) -> Unit,
    onCompleted: (PayInFormSuccess) -> Unit,
    onFailed: (PayabliException) -> Unit,
): Boolean =
    when (this) {
        is PayInSubmissionState.Succeeded -> {
            runBoth({ clearAfter(true) }, { onCompleted(asSuccess()) })
            false
        }

        is PayInSubmissionState.Failed -> {
            runBoth({ clearAfter(false) }, { onFailed(cause) })
            false
        }

        PayInSubmissionState.Idle -> false
        PayInSubmissionState.Submitting -> true
    }

/**
 * Runs [first] and then [second], whatever [first] throws. Once both have run it throws the first failure with the
 * other suppressed in it, taking a cancellation only when there is nothing else.
 *
 * @param first runs first.
 * @param second runs once [first] has returned or thrown.
 */
private inline fun runBoth(
    first: () -> Unit,
    second: () -> Unit,
) {
    val failures = listOf(runCatching(first), runCatching(second)).mapNotNull { it.exceptionOrNull() }
    val thrown = failures.firstOrNull { it !is CancellationException } ?: failures.firstOrNull() ?: return
    // A throwable refuses to be suppressed in itself, and a host can throw one object twice.
    failures.filter { it !== thrown }.forEach(thrown::addSuppressed)
    throw thrown
}

/**
 * The success the form holds, in the type the caller's callback takes.
 *
 * @return the payment, or the stored method.
 */
private fun PayInSubmissionState.Succeeded.asSuccess(): PayInFormSuccess =
    when (this) {
        is PayInSubmissionState.Succeeded.Payment -> PayInFormSuccess.Payment(result)
        is PayInSubmissionState.Succeeded.Method -> PayInFormSuccess.Method(storedMethod)
    }

/**
 * What the payer has typed for one instrument. Reads the live map rather than a captured list:
 * a click or an edit lands before the next composition, and the method is state while a field
 * list taken earlier is not, so the two could describe different tabs.
 *
 * @param method the instrument on screen.
 * @param typed what the payer has typed, live.
 * @return the payer's values for one instrument.
 */
private fun PayInFormConfiguration.valuesFor(
    method: PayInMethodType,
    typed: Map<PayInField, String>,
): PayInFormValues = PayInFormValues(method, inputFieldsFor(method).associateWith { typed[it].orEmpty() })

/**
 * Whether every field this instrument asks for is filled in and none of them is wrong.
 *
 * @param typed what the payer has typed.
 * @param method the instrument on screen.
 * @param at the date the expiry is checked against.
 * @return true when every field is filled and none is wrong; false otherwise.
 */
private fun PayInFormConfiguration.isComplete(
    typed: Map<PayInField, String>,
    method: PayInMethodType,
    at: ExpiryValue,
): Boolean = inputFieldsFor(method).all { accepts(it, typed[it].orEmpty(), at) }

/**
 * The caller's heading and standfirst, each shown only when they gave one.
 *
 * @param labels the caller's wording.
 * @param style the form's style.
 */
@Composable
private fun FormHeader(
    labels: PayInFormLabels,
    style: PayInFormStyle,
) {
    val title = labels.titleOrNull()
    val subtitle = labels.subtitleOrNull()
    if (title == null && subtitle == null) return

    Column(verticalArrangement = Arrangement.spacedBy(style.spacing.header)) {
        title?.let { Text(text = it, style = style.title) }
        subtitle?.let { Text(text = it, style = style.subtitle) }
    }
}

/**
 * The form's message for a failure no box on screen shows, marked as a polite live region.
 *
 * @param text what the payer reads.
 * @param style the form's style.
 */
@Composable
private fun FailureNotice(
    text: String,
    style: PayInFormStyle,
) {
    Text(
        text = text,
        style = style.error,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun MethodSelector(
    methods: List<PayInMethodType>,
    selected: PayInMethodType,
    isSubmitting: Boolean,
    onSelect: (PayInMethodType) -> Unit,
) {
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        methods.forEachIndexed { index, option ->
            SegmentedButton(
                selected = option == selected,
                onClick = { onSelect(option) },
                enabled = !isSubmitting,
                shape = SegmentedButtonDefaults.itemShape(index = index, count = methods.size),
            ) {
                Text(PayInStrings.method(option))
            }
        }
    }
}

@Composable
private fun FormSection(
    drawn: DrawnSection,
    typed: Map<PayInField, String>,
    context: PayInFormContext,
    onValueChange: (PayInField, String) -> Unit,
) {
    val style = context.style
    val section = drawn.section
    Column(verticalArrangement = Arrangement.spacedBy(style.spacing.sectionTitle)) {
        sectionTitle(section)?.let { Text(text = it, style = style.sectionTitle) }

        if (section.style == PayInSectionStyle.Summary) {
            SummaryRows(drawn.amounts, drawn.total, context)
            return@Column
        }

        InputRows(section.fields, typed, context, onValueChange)
    }
}

/**
 * Lays out a section's fields, pairing two short ones onto a row. Two share a row only where each
 * would still be at least [PAIRED_FIELD_MIN_WIDTH] grown by the font scale, so a form in a narrow
 * container un-pairs for the same reason a large font scale does.
 *
 * @param fields the section's fields.
 * @param typed what the payer has typed.
 * @param context the form's drawing context.
 * @param onValueChange where an edit goes.
 */
@Composable
private fun InputRows(
    fields: List<PayInField>,
    typed: Map<PayInField, String>,
    context: PayInFormContext,
    onValueChange: (PayInField, String) -> Unit,
) {
    val gap = context.style.spacing.pairedField
    BoxWithConstraints {
        val fontScale = LocalDensity.current.fontScale
        val fitsTwo = maxWidth >= (PAIRED_FIELD_MIN_WIDTH * fontScale) * 2 + gap
        val pairs = remember(fields, fitsTwo) { fields.intoRows(fitsTwo) }

        Column(verticalArrangement = Arrangement.spacedBy(context.style.spacing.fieldGroup)) {
            pairs.forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    row.forEach { field ->
                        // Keyed, so what a box remembers belongs to the field rather than to the
                        // slot. A configuration that puts a different field here would otherwise
                        // hand it an open menu, an opened picker, or a revealed secret.
                        key(field) {
                            PayInFieldBox(
                                field = field,
                                value = typed[field].orEmpty(),
                                context = context,
                                onValueChange = { onValueChange(field, it) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SummaryRows(
    rows: List<Pair<PayInField, BigDecimal>>,
    total: BigDecimal?,
    context: PayInFormContext,
) {
    Column(verticalArrangement = Arrangement.spacedBy(context.style.spacing.label)) {
        rows.forEach { (field, amount) -> SummaryRow(PayInStrings.label(field, context.labels), amount, context) }
        total?.let { SummaryRow(PayInStrings.total(context.labels), it, context) }
    }
}

@Composable
private fun SummaryRow(
    label: String,
    amount: BigDecimal,
    context: PayInFormContext,
) {
    // Merged, so a screen reader announces the label and its figure as one row.
    Row(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(context.style.spacing.pairedField),
    ) {
        // The label yields. Two unconstrained children let a long one take the row and
        // leave the amount at zero width, which is the half a payer needs.
        Text(text = label, style = context.style.label, modifier = Modifier.weight(1f))
        Text(
            text = PayInSummaryRows.formattedAmount(amount, context.amounts?.currency),
            style = context.style.supporting,
        )
    }
}

/**
 * Two narrow fields share a row while there is room for both.
 *
 * @param fitsTwo whether two narrow fields fit on one row.
 * @return the fields as rows, narrow ones paired while there is room.
 */
private fun List<PayInField>.intoRows(fitsTwo: Boolean): List<List<PayInField>> {
    if (!fitsTwo) return map { listOf(it) }

    val rows = mutableListOf<List<PayInField>>()
    var index = 0
    while (index < size) {
        val field = this[index]
        val next = getOrNull(index + 1)
        if (field.isNarrow && next?.isNarrow == true) {
            rows += listOf(field, next)
            index += 2
        } else {
            rows += listOf(field)
            index += 1
        }
    }
    return rows
}

/** Narrower than this a field's own label starts to wrap, so it takes the row to itself. */
private val PAIRED_FIELD_MIN_WIDTH = 148.dp

@Composable
private fun sectionTitle(section: PayInFormSection): String? =
    section.heading(stringResource(R.string.payabli_payin_section_summary))

/**
 * The host's title unless blank, else [summaryDefault] on a summary. An inputs section without one has no heading.
 *
 * @param summaryDefault what a summary draws when the host gave no title.
 * @return the section's heading, or null when it draws none.
 */
internal fun PayInFormSection.heading(summaryDefault: String): String? =
    title?.takeIf { it.isNotBlank() } ?: summaryDefault.takeIf { style == PayInSectionStyle.Summary }

@PreviewLightDark
@Composable
private fun PayabliPayInFormPreview() {
    PayInFormContent(
        submission = PayInSubmissionState.Idle,
        draft = remember { PayInFormDraft() },
        sent = { false },
        configuration = PayInFormConfiguration(),
        reports = PayInFormReports.None,
        submitText = PayInSubmitText.Capture,
    )
}
