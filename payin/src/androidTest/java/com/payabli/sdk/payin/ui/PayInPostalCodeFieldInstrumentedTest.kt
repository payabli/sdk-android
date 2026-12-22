package com.payabli.sdk.payin.ui

import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.payabli.sdk.payin.R
import com.payabli.sdk.payin.client.TEST_PAN
import com.payabli.sdk.payin.client.TEST_SECURITY_CODE
import com.payabli.sdk.payin.form.CARD_INSTRUMENT_FIELDS
import com.payabli.sdk.payin.form.PayInField
import com.payabli.sdk.payin.form.PayInFieldError
import com.payabli.sdk.payin.form.PayInFormConfiguration
import com.payabli.sdk.payin.form.PayInFormDraft
import com.payabli.sdk.payin.form.PayInFormSection
import com.payabli.sdk.payin.form.PayInFormValues
import com.payabli.sdk.payin.form.PayInLabelLayout
import com.payabli.sdk.payin.form.PayInMethodType
import com.payabli.sdk.payin.form.TEST_EXPIRY
import com.payabli.sdk.payin.model.PayInException
import com.payabli.sdk.payin.model.PayInFailure
import com.payabli.sdk.payin.payment.PayInSubmissionState
import com.payabli.sdk.payin.telemetry.PayInFormReports
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Both postal code boxes on screen: the keyboard each asks for, what each keeps, and each state it can rest in.
 * While one is under test the other holds a valid code.
 */
@RunWith(AndroidJUnit4::class)
class PayInPostalCodeFieldInstrumentedTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val draft = PayInFormDraft()

    private var submission by mutableStateOf<PayInSubmissionState>(PayInSubmissionState.Idle)

    private val sentOutcomes = mutableSetOf<PayInSubmissionState>()

    private var submits = 0

    private var submitted: PayInFormValues? = null

    private var contentSet = false

    /** The last request a box made to open a keyboard, held by the interceptor and never passed to the IME. */
    @Volatile
    private var inputRequest: PlatformTextInputMethodRequest? = null

    private val postalFields =
        mapOf(
            PayInField.CardPostalCode to R.string.payabli_payin_field_card_postal_code,
            PayInField.BillingPostalCode to R.string.payabli_payin_field_billing_postal_code,
        )

    @Test
    fun eachPostalCodeBoxAsksForANumberKeyboard() {
        showForm()
        postalFields.values.forEach { label ->
            rule.runOnIdle { inputRequest = null }
            box(label).performClick()
            rule.waitUntil(timeoutMillis = 5_000) { inputRequest != null }

            val inputType =
                rule.runOnUiThread<Int> {
                    val attributes = EditorInfo()
                    val connection = inputRequest!!.createInputConnection(attributes)
                    assertNotNull(string(label), connection)
                    attributes.inputType
                }

            // Exactly TYPE_CLASS_NUMBER: no password variation and no phone class.
            assertEquals(string(label), InputType.TYPE_CLASS_NUMBER, inputType)
        }
    }

    @Test
    fun aPastedCodeKeepsItsFirstFiveDigits() {
        showForm()
        postalFields.values.forEach { label ->
            mapOf("94107-1234" to "94107", "941071" to "94107", "9a4b1" to "941").forEach { (pasted, kept) ->
                box(label).performTextClearance()
                box(label).performTextInput(pasted)
                rule.waitForIdle()

                box(label).assert(hasEditableText(kept))
            }
        }
    }

    @Test
    fun aSixthTypedDigitIsDropped() {
        showForm()
        postalFields.values.forEach { label ->
            box(label).performTextClearance()
            box(label).performTextInput("94107")
            box(label).performTextInput("1")
            rule.waitForIdle()

            box(label).assert(hasEditableText("94107"))
        }
    }

    @Test
    fun aBlankCodeIsNotMarkedAndKeepsSubmitDisabled() {
        postalFields.forEach { (field, label) ->
            showForm(blank = field)

            box(label).assert(notMarked())
            submitButton().assertIsNotEnabled()
        }
    }

    @Test
    fun aFourDigitCodeIsMarkedAndCannotBeSubmitted() {
        postalFields.forEach { (field, label) ->
            showForm(blank = field)
            box(label).performTextInput("2203")
            rule.waitForIdle()

            box(label).assert(markedWith(exactlyFive())).assertIsEnabled()
            rule.onNodeWithText(exactlyFive()).assertExists()
            submitButton().assertIsNotEnabled()
            submitButton().performClick()
            rule.waitForIdle()
            rule.runOnIdle { assertEquals(string(label), 0, submits) }

            // Still editable: a fifth digit clears the mark.
            box(label).performTextInput("9")
            rule.waitForIdle()
            box(label).assert(notMarked())
        }
    }

    @Test
    fun aFiveDigitCodeIsNotMarkedAndSubmits() {
        postalFields.forEach { (field, label) ->
            showForm(blank = field)
            box(label).performTextInput("22039")
            rule.waitForIdle()

            box(label).assert(notMarked())
            rule.onNodeWithText(exactlyFive()).assertDoesNotExist()
            submitButton().assertIsEnabled().performClick()
            rule.waitForIdle()
            rule.runOnIdle {
                assertEquals(string(label), 1, submits)
                assertEquals(string(label), "22039", submitted?.get(field))
            }
        }
    }

    @Test
    fun aCodeTheServiceRefusedIsMarkedAndStaysEditable() {
        postalFields.forEach { (field, label) ->
            showForm()
            submitButton().performClick()
            rule.runOnIdle {
                submission =
                    PayInSubmissionState
                        .Failed(
                            cause = PayInException.Refused(PayInFailure("D1001", "Refused", null, null, 200)),
                            fieldErrors = mapOf(field to PayInFieldError.NotAccepted),
                        ).also { sentOutcomes += it }
            }
            rule.waitForIdle()

            box(label).assert(marked()).assertIsEnabled()

            box(label).performTextClearance()
            box(label).performTextInput("22039")
            rule.waitForIdle()
            box(label).assert(notMarked())
        }
    }

    /**
     * The whole card, both postal codes included, with [blank] left empty and every other box filled.
     *
     * Each call starts over, with a fresh draft and submission, so a test can run once per field.
     *
     * @param blank the field left empty, or null to fill every box.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun showForm(blank: PayInField? = null) {
        rule.runOnIdle {
            draft.clear()
            submission = PayInSubmissionState.Idle
            submits = 0
            submitted = null
        }
        val configuration =
            PayInFormConfiguration(
                allowedMethods = listOf(PayInMethodType.Card),
                defaultMethod = PayInMethodType.Card,
                cardSections = listOf(PayInFormSection(fields = CARD_INSTRUMENT_FIELDS + PayInField.BillingPostalCode)),
                labelLayout = PayInLabelLayout.Placeholder,
            )
        if (!contentSet) {
            contentSet = true
            rule.setContent {
                MaterialTheme {
                    InterceptPlatformTextInput(
                        interceptor = { request, _ ->
                            inputRequest = request
                            awaitCancellation()
                        },
                    ) {
                        PayInFormContent(
                            submission = submission,
                            draft = draft,
                            sent = { it in sentOutcomes },
                            configuration = configuration,
                            reports = PayInFormReports.None,
                            submitText = PayInSubmitText.Capture,
                            onSubmit = { values ->
                                submits++
                                submitted = values
                                true
                            },
                        )
                    }
                }
            }
        }
        rule.runOnIdle { draft.enter(PayInField.CardExpiration, TEST_EXPIRY) }
        fill(R.string.payabli_payin_field_cardholder_name, "Ada Lovelace")
        fill(R.string.payabli_payin_field_card_number, TEST_PAN)
        fill(R.string.payabli_payin_field_card_security_code, TEST_SECURITY_CODE)
        postalFields.forEach { (field, label) -> if (field != blank) fill(label, "22039") }
        rule.waitForIdle()
    }

    private fun fill(
        label: Int,
        text: String,
    ) {
        box(label).performTextClearance()
        box(label).performTextInput(text)
    }

    private fun box(label: Int): SemanticsNodeInteraction = rule.onNode(hasSetTextAction() and hasText(string(label)))

    private fun submitButton(): SemanticsNodeInteraction =
        rule.onNodeWithText(string(R.string.payabli_payin_submit_capture))

    private fun exactlyFive(): String =
        rule.activity.resources.getQuantityString(R.plurals.payabli_payin_error_not_exactly, 5, 5)

    private fun marked(): SemanticsMatcher = SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)

    /**
     * Whether the box carries [message] as its own error, which is what a screen reader reads on it.
     *
     * @param message the error message the box must carry.
     * @return a matcher on the box's error semantics.
     */
    private fun markedWith(message: String): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.Error, message)

    private fun notMarked(): SemanticsMatcher = SemanticsMatcher.keyNotDefined(SemanticsProperties.Error)

    /**
     * What the box draws, after any visual transformation; `hasText` would also read the raw input.
     *
     * @param text the text the box must draw.
     * @return a matcher on the box's editable text.
     */
    private fun hasEditableText(text: String): SemanticsMatcher =
        SemanticsMatcher("EditableText = $text") { it.config.getOrNull(SemanticsProperties.EditableText)?.text == text }

    private fun string(resource: Int): String = rule.activity.getString(resource)
}
