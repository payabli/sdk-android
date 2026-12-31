package com.payabli.sdk.payin.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.payabli.sdk.core.network.PayabliTransport
import com.payabli.sdk.payin.PayInPaymentFlow
import com.payabli.sdk.payin.PayabliPayInForm
import com.payabli.sdk.payin.R
import com.payabli.sdk.payin.client.FakePayInTransport
import com.payabli.sdk.payin.client.TEST_ACCOUNT
import com.payabli.sdk.payin.client.TEST_ROUTING
import com.payabli.sdk.payin.form.BANK_INSTRUMENT_FIELDS
import com.payabli.sdk.payin.form.CARD_INSTRUMENT_FIELDS
import com.payabli.sdk.payin.form.PayInField
import com.payabli.sdk.payin.form.PayInFormConfiguration
import com.payabli.sdk.payin.form.PayInFormDraft
import com.payabli.sdk.payin.form.PayInFormMethod
import com.payabli.sdk.payin.form.PayInFormSection
import com.payabli.sdk.payin.form.PayInLabelLayout
import com.payabli.sdk.payin.form.PayInMethodType
import com.payabli.sdk.payin.payment.APPROVED_TRANSACTION
import com.payabli.sdk.payin.payment.DECLINED_TRANSACTION
import com.payabli.sdk.payin.payment.GatedPayInTransport
import com.payabli.sdk.payin.payment.PayInSubmissionState
import com.payabli.sdk.payin.payment.PayabliPayInOperation
import com.payabli.sdk.payin.payment.TEST_ENTRY_POINT
import com.payabli.sdk.payin.payment.testOptions
import com.payabli.sdk.payin.telemetry.PayInFormReports
import com.payabli.sdk.testutils.logging.RecordingSdkLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.coroutines.cancellation.CancellationException

/**
 * What a host hears of the payer's postal code, through the public form and in the order it hears it.
 *
 * Every callback writes one line to [heard], so a call too many, a call missing and a call out of order all fail.
 */
@RunWith(AndroidJUnit4::class)
class PayInFormPostalCodeInstrumentedTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val heard = mutableListOf<String>()

    private val hears: (String?) -> Unit = { heard += "postal $it" }

    private var onPostalCodeChanged by mutableStateOf<((String?) -> Unit)?>(hears)

    private var whenCompleted: () -> Unit = {}

    private var whenMethodChanged: () -> Unit = {}

    private val first = flowOver(FakePayInTransport.answering(APPROVED_TRANSACTION))

    private val second = flowOver(FakePayInTransport.answering(APPROVED_TRANSACTION))

    private var payIn by mutableStateOf(first)

    private var onScreen by mutableStateOf(true)

    private var otherOnScreen by mutableStateOf(false)

    private var sheetOnScreen by mutableStateOf(false)

    /** Both methods, with a billing postal code on the bank tab only. */
    private val both = form(bank = BANK_INSTRUMENT_FIELDS + PayInField.BillingPostalCode)

    private val bankWithoutPostalCode = form(bank = BANK_INSTRUMENT_FIELDS)

    private val billingOnBothTabs =
        form(
            card = CARD_INSTRUMENT_FIELDS + PayInField.BillingPostalCode,
            bank = BANK_INSTRUMENT_FIELDS + PayInField.BillingPostalCode,
        )

    /** Bank alone, so every box a payment needs can be typed: a card expiry is picked from a dialog. */
    private val bankOnly = both.copy(allowedMethods = listOf(PayInMethodType.BankAccount))

    private var configuration by mutableStateOf(both)

    @Test
    fun typingFiveDigitsReportsOnce() {
        show()
        assertHeard()

        A.forEach { digit -> box(CARD_POSTAL).performTextInput(digit.toString()) }

        assertHeard("postal $A")
    }

    @Test
    fun anotherValidValueReportsAgain() {
        show()
        type(CARD_POSTAL, A)
        retype(CARD_POSTAL, B)

        assertHeard("postal $A", "postal $B")
    }

    @Test
    fun erasingAndRetypingTheSameValueReportsNothing() {
        show()
        type(CARD_POSTAL, A)
        retype(CARD_POSTAL, "941")
        retype(CARD_POSTAL, A)
        assertHeard("postal $A")

        retype(CARD_POSTAL, B)
        assertHeard("postal $A", "postal $B")
    }

    @Test
    fun switchingToAMethodWithoutTheFieldReportsNull() {
        configuration = bankWithoutPostalCode
        show()
        type(CARD_POSTAL, A)

        tapBank()
        assertHeard("postal $A", "method BankAccount", "postal null")

        tapCard()
        type(CARD_POSTAL, A)
        assertHeard("postal $A", "method BankAccount", "postal null", "method Card", "postal $A")
    }

    @Test
    fun aMethodCallbackThatIsCancelledStillLeavesThePostalCodeReported() {
        whenMethodChanged = { throw CancellationException(HOSTS_OWN) }
        show()
        type(CARD_POSTAL, A)

        tapBank()
        assertHeard("postal $A", "method BankAccount", "postal null")

        type(BILLING_POSTAL, B)
        assertHeard("postal $A", "method BankAccount", "postal null", "postal $B")
    }

    @Test
    fun switchingToAnEmptyFieldReportsNull() {
        show()
        type(CARD_POSTAL, A)

        tapBank()
        assertHeard("postal $A", "method BankAccount", "postal null")

        type(BILLING_POSTAL, A)
        assertHeard("postal $A", "method BankAccount", "postal null", "postal $A")
    }

    @Test
    fun switchingToBankReportsTheBillingPostalCode() {
        configuration = billingOnBothTabs
        show()
        type(BILLING_POSTAL, B)
        assertHeard()

        type(CARD_POSTAL, A)
        assertHeard("postal $A")

        tapBank()
        assertHeard("postal $A", "method BankAccount", "postal $B")
    }

    @Test
    fun switchingToAFieldHoldingTheSameValueReportsNothing() {
        configuration = billingOnBothTabs
        show()
        type(BILLING_POSTAL, A)
        type(CARD_POSTAL, A)

        tapBank()
        retype(BILLING_POSTAL, "1")
        assertHeard("postal $A", "method BankAccount")

        retype(BILLING_POSTAL, B)
        assertHeard("postal $A", "method BankAccount", "postal $B")
    }

    @Test
    fun switchingBackToTheCardTabDoesNotReportTheBillingPostalCode() {
        configuration = billingOnBothTabs
        show()
        tapBank()
        type(BILLING_POSTAL, B)

        tapCard()
        assertHeard("method BankAccount", "postal $B", "method Card", "postal null")
    }

    @Test
    fun aConfigurationThatRemovesTheFieldReportsNull() {
        configuration = bankOnly
        show()
        type(BILLING_POSTAL, A)

        rule.runOnIdle { configuration = bankWithoutBilling() }
        assertHeard("postal $A", "postal null")

        rule.runOnIdle { configuration = bankOnly }
        type(BILLING_POSTAL, A)
        assertHeard("postal $A", "postal null", "postal $A")
    }

    @Test
    fun aConfigurationThatRemovesAnErasedFieldReportsNull() {
        configuration = bankOnly
        show()
        type(BILLING_POSTAL, A)
        box(BILLING_POSTAL).performTextClearance()
        assertHeard("postal $A")

        rule.runOnIdle { configuration = bankWithoutBilling() }

        assertHeard("postal $A", "postal null")
    }

    @Test
    fun aConfigurationThatMovesTheMethodReportsTheMethodThenThePostalCode() {
        show()
        type(CARD_POSTAL, A)

        rule.runOnIdle { configuration = bankOnly }

        assertHeard("postal $A", "method BankAccount", "postal null")
    }

    @Test
    fun rotationReportsNothingAgain() {
        val restorer = StateRestorationTester(rule)
        restorer.setContent { Host() }
        type(CARD_POSTAL, A)

        restorer.emulateSavedInstanceStateRestore()
        rule.onNodeWithText(A).assertExists()
        assertHeard("postal $A")

        retype(CARD_POSTAL, B)
        assertHeard("postal $A", "postal $B")
    }

    @Test
    fun leavingAndReturningReportsNothingAgain() {
        show()
        type(CARD_POSTAL, A)

        rule.runOnIdle { onScreen = false }
        assertHeard("postal $A")
        rule.runOnIdle { onScreen = true }
        rule.onNodeWithText(A).assertExists()
        assertHeard("postal $A")

        retype(CARD_POSTAL, B)
        assertHeard("postal $A", "postal $B")
    }

    @Test
    fun anotherFlowReportsNullAndTheSameValueAgain() {
        show()
        type(CARD_POSTAL, A)

        rule.runOnIdle { payIn = second }
        assertHeard("postal $A", "postal null")

        type(CARD_POSTAL, A)
        assertHeard("postal $A", "postal null", "postal $A")
    }

    @Test
    fun anotherFlowReportsNullForACodeThePayerHadErased() {
        show()
        type(CARD_POSTAL, A)
        box(CARD_POSTAL).performTextClearance()
        assertHeard("postal $A")

        rule.runOnIdle { payIn = second }

        assertHeard("postal $A", "postal null")
    }

    @Test
    fun aFlowHandedBackReportsNullForTheOneItReplaces() {
        show()
        type(CARD_POSTAL, A)
        rule.runOnIdle { payIn = second }
        type(CARD_POSTAL, A)

        rule.runOnIdle { payIn = first }
        assertHeard("postal $A", "postal null", "postal $A", "postal null")

        type(CARD_POSTAL, A)
        assertHeard("postal $A", "postal null", "postal $A", "postal null", "postal $A")
    }

    @Test
    fun aFlowReplacedWhileTheFormIsAwayReportsNullOnReturn() {
        show()
        type(CARD_POSTAL, A)

        rule.runOnIdle { onScreen = false }
        rule.waitForIdle()
        rule.runOnIdle { payIn = second }
        assertHeard("postal $A")
        rule.runOnIdle { onScreen = true }

        assertHeard("postal $A", "postal null")
    }

    @Test
    fun aFormSkippedWhileAnotherDrawsItsFlowReportsNullOnceItDrawsAgain() {
        otherOnScreen = true
        show()
        type(CARD_POSTAL, A)

        // The other form draws the second flow, so this one draws nothing.
        rule.runOnIdle { payIn = second }
        rule.waitForIdle()
        box(CARD_POSTAL).assertDoesNotExist()
        assertHeard("postal $A")

        rule.runOnIdle { payIn = first }
        assertHeard("postal $A", "postal null")

        type(CARD_POSTAL, A)
        assertHeard("postal $A", "postal null", "postal $A")
    }

    @Test
    fun aFlowAnotherFormEmptiedWhileThisOneWasAwayReportsNullOnReturn() {
        configuration = bankOnly
        payIn = second
        show()
        type(BILLING_POSTAL, A)
        rule.runOnIdle { onScreen = false }
        rule.waitForIdle()

        // The other form pays with the flow, and the next payer has half typed a code when it leaves.
        rule.runOnIdle { otherOnScreen = true }
        rule.onNodeWithText(A).assertExists()
        fillBank()
        submit()
        type(BILLING_POSTAL, "100")
        rule.runOnIdle { otherOnScreen = false }
        rule.waitForIdle()
        assertHeard("postal $A")

        rule.runOnIdle { onScreen = true }
        assertHeard("postal $A", "postal null")
    }

    @Test
    fun aSuccessReportsNullBeforeItCompletes() {
        configuration = bankOnly
        show()
        type(BILLING_POSTAL, A)
        fillBank()
        submit()
        assertHeard("postal $A", "postal null", "completed")

        type(BILLING_POSTAL, A)
        fillBank()
        submit()
        assertHeard("postal $A", "postal null", "completed", "postal $A", "postal null", "completed")
    }

    @Test
    fun aSecondSuccessWithNoPostalCodeReportsNothingMore() {
        configuration = bankOnly
        show()
        type(BILLING_POSTAL, A)
        fillBank()
        submit()

        rule.runOnIdle { configuration = bankWithoutBilling() }
        fillBank()
        submit()

        assertHeard("postal $A", "postal null", "completed", "completed")
    }

    @Test
    fun aSuccessWhoseCallbackRemovesTheFormStillReportsNullFirst() {
        configuration = bankOnly
        whenCompleted = { onScreen = false }
        show()
        type(BILLING_POSTAL, A)
        fillBank()
        submit()
        assertHeard("postal $A", "postal null", "completed")

        rule.runOnIdle { onScreen = true }
        assertHeard("postal $A", "postal null", "completed")
        type(BILLING_POSTAL, A)
        assertHeard("postal $A", "postal null", "completed", "postal $A")
    }

    @Test
    fun aSuccessWhoseCallbackThrowsStillReportsNullFirst() {
        configuration = bankOnly
        whenCompleted = { error(HOSTS_OWN) }
        show()
        type(BILLING_POSTAL, A)
        fillBank()

        val thrown = runCatching { submit() }.exceptionOrNull()

        assertTrue("the host's failure was not the one thrown: $thrown", HOSTS_OWN in thrown.toString())
        assertEquals(listOf("postal $A", "postal null", "completed"), heard)
    }

    @Test
    fun aRefusalReportsNothing() {
        payIn = flowOver(FakePayInTransport.answering(DECLINED_TRANSACTION))
        configuration = bankOnly
        show()
        type(BILLING_POSTAL, A)
        fillBank()
        submit()
        rule.onNodeWithText(A).assertExists()
        assertHeard("postal $A", "failed")

        retype(BILLING_POSTAL, B)
        assertHeard("postal $A", "failed", "postal $B")
    }

    @Test
    fun aSuccessLandingAfterTheFlowWasReplacedReportsNothingMore() {
        val transport = GatedPayInTransport.answering(APPROVED_TRANSACTION)
        payIn = flowOver(transport)
        configuration = bankOnly
        show()
        type(BILLING_POSTAL, A)
        fillBank()
        submit()
        runBlocking { withTimeout(ARRIVAL_MILLIS) { transport.arrived.await() } }
        rule.runOnIdle { payIn = second }
        type(BILLING_POSTAL, B)

        transport.release()

        assertHeard("postal $A", "postal null", "postal $B", "completed")
    }

    @Test
    fun aSuccessThatLandedWhileTheFormWasAwayReportsNullFirstWhenItReturnsWithAnotherFlow() {
        paidWhileAwayThenReturnsWithAnotherFlow()

        assertHeard("postal $A", "postal null", "completed")
    }

    @Test
    fun aLateSuccessWhoseCallbackRemovesTheFormStillReportsNullFirst() {
        whenCompleted = { onScreen = false }
        paidWhileAwayThenReturnsWithAnotherFlow()

        assertHeard("postal $A", "postal null", "completed")
    }

    private fun paidWhileAwayThenReturnsWithAnotherFlow() {
        val transport = submitted()
        rule.runOnIdle { onScreen = false }
        rule.waitForIdle()
        transport.release()
        rule.waitForIdle()
        rule.runOnIdle { payIn = second }
        rule.waitForIdle()

        rule.runOnIdle { onScreen = true }
    }

    @Test
    fun aSuccessLandingInTheFrameThatReplacesItsFlowReportsNullFirst() {
        val transport = submitted()
        val paid = payIn

        rule.mainClock.autoAdvance = false
        transport.release()
        rule.waitUntil(timeoutMillis = 5_000) { paid.submissionState.value is PayInSubmissionState.Succeeded }
        rule.runOnUiThread { payIn = second }
        rule.mainClock.autoAdvance = true

        assertHeard("postal $A", "postal null", "completed")
    }

    /** Pays with a code typed, and returns while the request is on its way. */
    private fun submitted(): GatedPayInTransport {
        val transport = GatedPayInTransport.answering(APPROVED_TRANSACTION)
        payIn = flowOver(transport)
        configuration = bankOnly
        show()
        type(BILLING_POSTAL, A)
        fillBank()
        submit()
        runBlocking { withTimeout(ARRIVAL_MILLIS) { transport.arrived.await() } }
        return transport
    }

    @Test
    fun aPostalCodeCallbackThatThrowsAfterASuccessStillLeavesItDelivered() {
        onPostalCodeChanged = {
            hears(it)
            if (it == null) error(HOSTS_OWN)
        }
        configuration = bankOnly
        show()
        type(BILLING_POSTAL, A)
        fillBank()

        val thrown = runCatching { submit() }.exceptionOrNull()

        assertTrue("the host's failure was not the one thrown: $thrown", HOSTS_OWN in thrown.toString())
        assertEquals(listOf("postal $A", "postal null", "completed"), heard)
        assertEquals(PayInSubmissionState.Idle, payIn.submissionState.value)
    }

    @Test
    fun aTapHandledBeforeTheReportIsReportedMethodFirst() {
        val draft = PayInFormDraft()
        val method = PayInFormMethod()
        rule.setContent {
            MaterialTheme {
                val typed = draft.typed[PayInField.CardPostalCode]
                // Runs once the composition is applied and ahead of the form's effects, as a tap between the two does.
                DisposableEffect(typed) {
                    if (typed == B) draft.switchTo(PayInMethodType.BankAccount, both, method)
                    onDispose {}
                }
                PayInFormContent(
                    submission = PayInSubmissionState.Idle,
                    draft = draft,
                    sent = { true },
                    configuration = both,
                    reports = PayInFormReports.None,
                    submitText = PayInSubmitText.Capture,
                    onMethodChanged = { heard += "method $it" },
                    onPostalCodeChanged = hears,
                    formMethod = method,
                )
            }
        }
        type(CARD_POSTAL, A)

        retype(CARD_POSTAL, B)

        assertHeard("postal $A", "postal $B", "method BankAccount", "postal null")
    }

    @Test
    fun aNewFormOverACodeAlreadyTypedReportsItOnce() {
        show()
        type(CARD_POSTAL, A)

        rule.runOnIdle {
            onScreen = false
            sheetOnScreen = true
        }
        rule.onNodeWithText(A).assertExists()
        assertHeard("postal $A", "postal $A")

        retype(CARD_POSTAL, B)
        assertHeard("postal $A", "postal $A", "postal $B")
    }

    @Test
    fun aNewFormOpeningOnAMethodWithNoPostalCodeReportsNothing() {
        show()
        type(CARD_POSTAL, A)

        rule.runOnIdle {
            onScreen = false
            configuration = bankWithoutBilling()
            sheetOnScreen = true
        }

        rule.onNodeWithText(string(R.string.payabli_payin_field_routing_number)).assertExists()
        rule.onNodeWithText(A).assertDoesNotExist()
        assertHeard("postal $A")
    }

    @Test
    fun aFormReturningAfterAnotherReportedForItsFlowReportsTheSameValueAgain() {
        show()
        type(CARD_POSTAL, A)
        rule.runOnIdle {
            onScreen = false
            sheetOnScreen = true
        }
        retype(CARD_POSTAL, B)
        retype(CARD_POSTAL, "100")
        assertHeard("postal $A", "postal $A", "postal $B")

        rule.runOnIdle {
            sheetOnScreen = false
            onScreen = true
        }
        assertHeard("postal $A", "postal $A", "postal $B", "postal null")

        retype(CARD_POSTAL, A)
        assertHeard("postal $A", "postal $A", "postal $B", "postal null", "postal $A")
    }

    @Test
    fun aFormReturningAfterAnotherDroppedItsCodeReportsNull() {
        show()
        tapBank()
        type(BILLING_POSTAL, A)
        rule.runOnIdle {
            onScreen = false
            sheetOnScreen = true
        }
        rule.onNodeWithText(string(CARD_POSTAL)).assertExists()
        assertHeard("method BankAccount", "postal $A")

        rule.runOnIdle {
            sheetOnScreen = false
            onScreen = true
        }
        rule.onNodeWithText(A).assertDoesNotExist()
        assertHeard("method BankAccount", "postal $A", "postal null")
    }

    @Test
    fun aHostEndingTheFlowsScopeReportsNull() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        payIn = flowOver(FakePayInTransport.answering(APPROVED_TRANSACTION), scope)
        show()
        type(CARD_POSTAL, A)

        // Cancelled off the main thread, where the draft is then emptied.
        scope.cancel()
        assertHeard("postal $A", "postal null")

        type(CARD_POSTAL, A)
        assertHeard("postal $A", "postal null", "postal $A")
    }

    @Test
    fun aCallbackPassedLaterHearsTheNextChangeOnly() {
        onPostalCodeChanged = null
        show()
        type(CARD_POSTAL, A)

        rule.runOnIdle { onPostalCodeChanged = hears }
        assertHeard()
        retype(CARD_POSTAL, "9")
        retype(CARD_POSTAL, A)
        assertHeard()

        retype(CARD_POSTAL, B)
        assertHeard("postal $B")
    }

    @Test
    fun aCallbackReplacedWhileTheFormIsDrawnIsTheOneCalled() {
        show()
        type(CARD_POSTAL, A)

        rule.runOnIdle { onPostalCodeChanged = { heard += "newer $it" } }
        retype(CARD_POSTAL, B)

        assertHeard("postal $A", "newer $B")
    }

    @Test
    fun aFormWithNoCallbackSwitchesSubmitsAndCompletes() {
        onPostalCodeChanged = null
        show()
        type(CARD_POSTAL, A)
        tapBank()
        type(BILLING_POSTAL, B)
        fillBank()
        submit()

        assertHeard("method BankAccount", "completed")
    }

    private fun show() {
        rule.setContent { Host() }
        rule.waitForIdle()
    }

    /** The form under test, and another at its own position that draws the second flow and tells [heard] nothing. */
    @Composable
    private fun Host() {
        MaterialTheme {
            CompositionLocalProvider(LocalPayInFormStopsOnASecondForm provides false) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (otherOnScreen) OtherForm()
                    if (sheetOnScreen) SheetForm()
                    if (onScreen) {
                        PayabliPayInForm(
                            payIn = payIn,
                            operation = PayabliPayInOperation.Capture(testOptions()),
                            configuration = configuration,
                            onCompleted = {
                                heard += "completed"
                                whenCompleted()
                            },
                            onFailed = { heard += "failed" },
                            onMethodChanged = {
                                heard += "method $it"
                                whenMethodChanged()
                            },
                            onPostalCodeChanged = onPostalCodeChanged,
                        )
                    }
                }
            }
        }
    }

    /** The form under test's flow and callback, at another position. */
    @Composable
    private fun SheetForm() {
        PayabliPayInForm(
            payIn = payIn,
            operation = PayabliPayInOperation.Capture(testOptions()),
            configuration = configuration,
            onCompleted = {},
            onFailed = {},
            onMethodChanged = {},
            onPostalCodeChanged = hears,
        )
    }

    @Composable
    private fun OtherForm() {
        PayabliPayInForm(
            payIn = second,
            operation = PayabliPayInOperation.Capture(testOptions()),
            configuration = bankOnly,
            onCompleted = {},
            onFailed = {},
            onMethodChanged = {},
        )
    }

    private fun form(
        card: List<PayInField> = CARD_INSTRUMENT_FIELDS,
        bank: List<PayInField>,
    ) = PayInFormConfiguration(
        allowedMethods = listOf(PayInMethodType.Card, PayInMethodType.BankAccount),
        defaultMethod = PayInMethodType.Card,
        cardSections = listOf(PayInFormSection(fields = card)),
        bankSections = listOf(PayInFormSection(fields = bank)),
        labelLayout = PayInLabelLayout.Placeholder,
    )

    private fun bankWithoutBilling() = bankWithoutPostalCode.copy(allowedMethods = listOf(PayInMethodType.BankAccount))

    private fun flowOver(
        transport: PayabliTransport,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
    ): PayInPaymentFlow =
        PayInPaymentFlow.over(
            transport = transport,
            entryPoint = TEST_ENTRY_POINT,
            scope = scope,
            dispatcher = Dispatchers.Main,
            logger = RecordingSdkLogger(),
        )

    private fun fillBank() {
        type(R.string.payabli_payin_field_account_holder, "Ada Lovelace")
        type(R.string.payabli_payin_field_routing_number, TEST_ROUTING)
        type(R.string.payabli_payin_field_account_number, TEST_ACCOUNT)
    }

    private fun submit() {
        rule.onNodeWithText(string(R.string.payabli_payin_submit_capture)).performScrollTo().performClick()
        rule.waitForIdle()
    }

    private fun tapBank() = tap(R.string.payabli_payin_method_bank_account)

    private fun tapCard() = tap(R.string.payabli_payin_method_card)

    private fun tap(method: Int) {
        rule.onNode(hasClickAction() and hasText(string(method))).performScrollTo().performClick()
        rule.waitForIdle()
    }

    private fun type(
        label: Int,
        text: String,
    ) {
        box(label).performTextInput(text)
        rule.waitForIdle()
    }

    private fun retype(
        label: Int,
        text: String,
    ) {
        box(label).performTextClearance()
        rule.waitForIdle()
        type(label, text)
    }

    private fun box(label: Int) = rule.onNode(hasSetTextAction() and hasText(string(label)))

    private fun assertHeard(vararg lines: String) {
        rule.waitForIdle()
        assertEquals(lines.toList(), rule.runOnIdle { heard.toList() })
    }

    private fun string(resource: Int) = rule.activity.getString(resource)

    private companion object {
        const val A = "94107"
        const val B = "10001"
        const val ARRIVAL_MILLIS = 10_000L
        const val HOSTS_OWN = "the host's own"
        val CARD_POSTAL = R.string.payabli_payin_field_card_postal_code
        val BILLING_POSTAL = R.string.payabli_payin_field_billing_postal_code
    }
}
