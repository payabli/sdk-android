package com.payabli.sdk.payin.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.payabli.sdk.core.model.PayabliException
import com.payabli.sdk.core.telemetry.TelemetryEvents
import com.payabli.sdk.core.telemetry.TelemetryRecorders
import com.payabli.sdk.payin.PayInFormSuccess
import com.payabli.sdk.payin.PayInPaymentFlow
import com.payabli.sdk.payin.PayabliPayInForm
import com.payabli.sdk.payin.R
import com.payabli.sdk.payin.client.FakePayInTransport
import com.payabli.sdk.payin.client.TEST_ACCOUNT
import com.payabli.sdk.payin.client.TEST_PAN
import com.payabli.sdk.payin.client.TEST_ROUTING
import com.payabli.sdk.payin.form.BANK_INSTRUMENT_FIELDS
import com.payabli.sdk.payin.form.CARD_INSTRUMENT_FIELDS
import com.payabli.sdk.payin.form.PayInField
import com.payabli.sdk.payin.form.PayInFormConfiguration
import com.payabli.sdk.payin.form.PayInFormSection
import com.payabli.sdk.payin.form.PayInLabelLayout
import com.payabli.sdk.payin.form.PayInMethodType
import com.payabli.sdk.payin.payment.APPROVED_TRANSACTION
import com.payabli.sdk.payin.payment.DECLINED_TRANSACTION
import com.payabli.sdk.payin.payment.PayabliPayInOperation
import com.payabli.sdk.payin.payment.TEST_ENTRY_POINT
import com.payabli.sdk.payin.payment.testOptions
import com.payabli.sdk.testutils.logging.RecordingSdkLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A flow is drawn by one form at a time, decided as each form appears. A form arriving over a drawn flow is a second
 * form: a debuggable app stops, and a release app skips it for good. A success gives the flow back while the form
 * stays drawn, and that form's next submission takes it back only if no other form has.
 */
@RunWith(AndroidJUnit4::class)
class PayInFormOneFormPerFlowInstrumentedTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var transport = FakePayInTransport.answering(APPROVED_TRANSACTION)

    private val flow by lazy { newFlow() }

    private var secondFormsFlow by mutableStateOf<PayInPaymentFlow?>(null)

    private var firstOnScreen by mutableStateOf(true)

    private var secondOnScreen by mutableStateOf(true)

    private var secondTakesCards = false

    private var firstTakesBoth = false

    private var secondOnCompleted = false

    private var withEmail = false

    private var secondDrawnFirst by mutableStateOf(false)

    private val told = mutableListOf<Any>()

    private val recorded = mutableListOf<String>()

    @Before
    fun listen() {
        TelemetryRecorders.install { event, _ -> recorded += event }
    }

    @After
    fun clear() {
        TelemetryRecorders.clear()
    }

    @Test
    fun aSecondFormOverADrawnFlowStopsADebuggableAppAsItAppears() {
        val thrown =
            assertThrows(IllegalStateException::class.java) {
                show { TwoForms(stops = true) }
            }

        assertTrue(
            "the message does not say what the mistake is: ${thrown.message}",
            "PayabliPayIn" in thrown.message.orEmpty(),
        )
    }

    @Test
    fun aSecondFormElsewhereDrawsNothing() {
        show { TwoForms(stops = false) }
        rule.onNodeWithText(holderLabel()).performTextInput(HOLDER)
        rule.waitForIdle()

        assertFormsDrawn(1)
        rule.onNodeWithText(HOLDER).assertExists()
        assertTrue("the second form told the host $told", told.isEmpty())
        assertEquals(1, recorded.count { it == TelemetryEvents.FORM_PRESENTED })
    }

    @Test
    fun theSecondFormStaysSkippedOnceTheFirstLeaves() {
        show { TwoForms(stops = false) }

        rule.runOnIdle { firstOnScreen = false }
        rule.waitForIdle()

        assertFormsDrawn(0)
        assertTrue("the second form told the host $told", told.isEmpty())
        assertEquals(1, recorded.count { it == TelemetryEvents.FORM_PRESENTED })
    }

    @Test
    fun aFormReplacedByAnotherOverTheSameFlowInOneFrameIsNoSecondForm() {
        // A host switching layouts: one form leaves and another over the same flow arrives in the same composition.
        var wide by mutableStateOf(true)
        show {
            CompositionLocalProvider(LocalPayInFormStopsOnASecondForm provides true) {
                if (wide) Column { PaymentForm() } else PaymentForm()
            }
        }
        rule.onNodeWithText(holderLabel()).performTextInput(HOLDER)

        rule.runOnIdle { wide = false }
        rule.waitForIdle()

        rule.onNodeWithText(HOLDER).assertExists()
        rule.onNodeWithText(routingLabel()).assertIsEnabled()
        assertFormsDrawn(1)
    }

    @Test
    fun aFormAnAnimatedNavigateBringsOverADrawnFlowDrawsNothing() {
        lateinit var navigator: NavHostController
        show(autoAdvance = false) { navigator = TwoScreens() }
        rule.onNodeWithText(holderLabel()).performTextInput(HOLDER)

        rule.runOnIdle { navigator.navigate(SECOND_SCREEN) }
        rule.mainClock.advanceTimeBy(MID_ANIMATION)
        rule.waitForIdle()

        assertFormsDrawn(1)
        rule.mainClock.advanceTimeBy(PAST_ANIMATION)
        rule.waitForIdle()

        assertEquals(SECOND_SCREEN, navigator.currentDestination?.route)
        assertFormsDrawn(0)
        assertEquals(1, recorded.count { it == TelemetryEvents.FORM_PRESENTED })
    }

    @Test
    fun aFormAppearingAfterASuccessDrawsTheFlowBesideTheCompletedForm() {
        secondOnScreen = false
        show { TwoForms(stops = true) }
        submitBank(onForm = 0)
        assertEquals("the success did not reach the host: $told", 1, told.count { it is PayInFormSuccess })

        rule.runOnIdle { secondOnScreen = true }
        rule.waitForIdle()

        assertFormsDrawn(2)
        assertEquals(2, recorded.count { it == TelemetryEvents.FORM_PRESENTED })
    }

    @Test
    fun aFormAppearingAfterAFailedSubmissionIsSkipped() {
        transport = FakePayInTransport.answering(DECLINED_TRANSACTION)
        secondOnScreen = false
        show { TwoForms(stops = false) }
        submitBank(onForm = 0)
        assertEquals("the refusal did not reach the host: $told", 1, told.count { it is PayabliException })

        rule.runOnIdle { secondOnScreen = true }
        rule.waitForIdle()

        assertFormsDrawn(1)
        assertEquals(1, recorded.count { it == TelemetryEvents.FORM_PRESENTED })
    }

    @Test
    fun aCompletedFormAloneOnScreenSubmitsANewPayment() {
        secondOnScreen = false
        show { TwoForms(stops = true) }
        submitBank(onForm = 0)

        submitBank(onForm = 0)

        assertEquals("requests sent", 2, transport.count)
        assertEquals("successes told: $told", 2, told.count { it is PayInFormSuccess })
        assertFormsDrawn(1)
    }

    @Test
    fun aCompletedFormWhoseFlowAnotherTookSendsNothingAndDrawsNothing() {
        secondOnScreen = false
        show { TwoForms(stops = true) }
        submitBank(onForm = 0)
        rule.runOnIdle { secondOnScreen = true }
        rule.waitForIdle()
        assertFormsDrawn(2)

        submitBank(onForm = 0)

        assertEquals("requests sent", 1, transport.count)
        assertEquals("successes told: $told", 1, told.count { it is PayInFormSuccess })
        assertFormsDrawn(1)
        assertEquals(
            "a skipped submit reported one",
            1,
            recorded.count { it == TelemetryEvents.FORM_SUBMITTED },
        )
    }

    @Test
    fun aSuccessEmptiesEveryFieldOfTheCompletedForm() {
        secondOnScreen = false
        withEmail = true
        show { TwoForms(stops = true) }
        type(emailLabel(), EMAIL, onForm = 0)
        submitBank(onForm = 0)
        assertEquals("the success did not reach the host: $told", 1, told.count { it is PayInFormSuccess })

        assertEquals("left in the draft", emptyMap<PayInField, String>(), rule.runOnIdle { flow.draft.typed })
        rule.onNodeWithText(HOLDER).assertDoesNotExist()
        rule.onNodeWithText(EMAIL).assertDoesNotExist()
        rule.onNodeWithText(TEST_ROUTING).assertDoesNotExist()
    }

    @Test
    fun aRefusalKeepsTheCustomerFieldsAndEmptiesTheInstrument() {
        transport = FakePayInTransport.answering(DECLINED_TRANSACTION)
        secondOnScreen = false
        withEmail = true
        show { TwoForms(stops = true) }
        type(emailLabel(), EMAIL, onForm = 0)
        submitBank(onForm = 0)
        assertEquals("the refusal did not reach the host: $told", 1, told.count { it is PayabliException })

        rule.onNodeWithText(HOLDER).assertExists()
        rule.onNodeWithText(EMAIL).assertExists()
        rule.onNodeWithText(TEST_ROUTING).assertDoesNotExist()
    }

    @Test
    fun aFormShownFromOnCompletedOnTheSameFlowOpensWithNothingTyped() {
        secondOnScreen = false
        secondOnCompleted = true
        withEmail = true
        show { TwoForms(stops = true) }
        type(emailLabel(), EMAIL, onForm = 0)
        submitBank(onForm = 0)

        assertFormsDrawn(2)
        rule.onNodeWithText(HOLDER).assertDoesNotExist()
        rule.onNodeWithText(EMAIL).assertDoesNotExist()
        assertEquals("left in the draft", emptyMap<PayInField, String>(), rule.runOnIdle { flow.draft.typed })
    }

    @Test
    fun aFormHandedAnotherFlowLeavesWhatACompletedFormStillDraws() {
        secondOnScreen = false
        show { TwoForms(stops = true) }
        submitBank(onForm = 0)
        type(holderLabel(), HOLDER, onForm = 0)
        rule.runOnIdle { secondOnScreen = true }
        rule.waitForIdle()

        rule.runOnIdle { secondFormsFlow = newFlow() }
        rule.waitForIdle()

        assertFormsDrawn(2)
        assertEquals("forms showing the holder", 1, rule.onAllNodesWithText(HOLDER).fetchSemanticsNodes().size)
    }

    @Test
    fun aCompletedFormOnAnotherMethodLeavesWhatThePayerTypesInTheFormHoldingTheFlow() {
        secondTakesCards = true
        secondOnScreen = false
        show { TwoForms(stops = true) }
        submitBank(onForm = 0)
        rule.runOnIdle { secondOnScreen = true }
        rule.waitForIdle()

        type(string(R.string.payabli_payin_field_cardholder_name), HOLDER, onForm = 0)
        type(string(R.string.payabli_payin_field_card_number), TEST_PAN, onForm = 0)

        val typed = rule.runOnIdle { flow.draft.typed }
        assertEquals("the card number", TEST_PAN, typed[PayInField.CardNumber])
        assertEquals("the name on the card", HOLDER, typed[PayInField.CardholderName])
    }

    @Test
    fun aCompletedFormAloneOnScreenDropsTheCardItHidesOnASwitch() {
        secondOnScreen = false
        firstTakesBoth = true
        show { TwoForms(stops = true) }
        submitBank(onForm = 0)

        rule.onNodeWithText(string(R.string.payabli_payin_method_card)).performClick()
        rule.waitForIdle()
        type(string(R.string.payabli_payin_field_card_number), TEST_PAN, onForm = 0)
        rule.onNodeWithText(string(R.string.payabli_payin_method_bank_account)).performClick()
        rule.waitForIdle()

        assertEquals(
            "the card number left out of sight",
            null,
            rule.runOnIdle { flow.draft.typed[PayInField.CardNumber] },
        )
    }

    @Test
    fun aRecreationLeavesTheFlowWithTheFormThatTookItFromACompletedForm() {
        secondOnScreen = false
        secondOnCompleted = true
        val restorer = showRestorable()
        submitBank(onForm = 0)
        assertFormsDrawn(2)

        restorer.emulateSavedInstanceStateRestore()
        rule.waitForIdle()

        assertFormsDrawn(2)
        submitBank(onForm = 1)
        assertEquals("requests sent", 2, transport.count)
    }

    @Test
    fun aRecreationKeepsTheCardTypedInTheFormThatTookTheFlowFromACompletedBankForm() {
        secondTakesCards = true
        secondOnScreen = false
        secondOnCompleted = true
        val restorer = showRestorable()
        submitBank(onForm = 0)
        type(string(R.string.payabli_payin_field_cardholder_name), HOLDER, onForm = 0)
        type(string(R.string.payabli_payin_field_card_number), TEST_PAN, onForm = 0)

        restorer.emulateSavedInstanceStateRestore()
        rule.waitForIdle()

        val typed = rule.runOnIdle { flow.draft.typed }
        assertEquals("the card number", TEST_PAN, typed[PayInField.CardNumber])
        assertEquals("the name on the card", HOLDER, typed[PayInField.CardholderName])
    }

    @Test
    fun aRecreationKeepsASkippedFormSkippedWhateverOrderTheFormsComeBackIn() {
        secondTakesCards = true
        secondOnScreen = false
        secondDrawnFirst = true
        val restorer = showRestorable()
        rule.runOnIdle { secondOnScreen = true }
        rule.waitForIdle()
        rule.onNodeWithText(string(R.string.payabli_payin_field_card_number)).assertDoesNotExist()

        restorer.emulateSavedInstanceStateRestore()
        rule.waitForIdle()

        rule.onNodeWithText(routingLabel()).assertExists()
        rule.onNodeWithText(string(R.string.payabli_payin_field_card_number)).assertDoesNotExist()
    }

    private fun showRestorable(): StateRestorationTester {
        val restorer = StateRestorationTester(rule)
        restorer.setContent { MaterialTheme { TwoForms(stops = false) } }
        rule.waitForIdle()
        return restorer
    }

    private fun newFlow() =
        PayInPaymentFlow.over(
            transport = transport,
            entryPoint = TEST_ENTRY_POINT,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
            dispatcher = Dispatchers.Main,
            logger = RecordingSdkLogger(),
        )

    private fun show(
        autoAdvance: Boolean = true,
        content: @Composable () -> Unit,
    ) {
        rule.mainClock.autoAdvance = autoAdvance
        rule.setContent { MaterialTheme { content() } }
        rule.waitForIdle()
    }

    /** Fills the bank fields of the form at [onForm] and submits it, waiting for the outcome to land. */
    private fun submitBank(onForm: Int) {
        type(holderLabel(), HOLDER, onForm)
        type(routingLabel(), TEST_ROUTING, onForm)
        type(accountLabel(), TEST_ACCOUNT, onForm)
        rule.onAllNodesWithText(submitLabel())[onForm].performScrollTo().performClick()
        rule.waitForIdle()
    }

    private fun type(
        label: String,
        text: String,
        onForm: Int,
    ) {
        rule.onAllNodesWithText(label)[onForm].performTextReplacement(text)
        rule.waitForIdle()
    }

    private fun formsDrawn() = rule.onAllNodesWithText(holderLabel()).fetchSemanticsNodes().size

    private fun assertFormsDrawn(expected: Int) {
        assertEquals("forms drawn", expected, formsDrawn())
        assertEquals(
            "submit buttons drawn",
            expected,
            rule.onAllNodesWithText(submitLabel()).fetchSemanticsNodes().size,
        )
    }

    @Composable
    private fun TwoForms(stops: Boolean) {
        CompositionLocalProvider(LocalPayInFormStopsOnASecondForm provides stops) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (secondDrawnFirst) Second()
                if (firstOnScreen) PaymentForm(flow, if (firstTakesBoth) bothForm else bankOn())
                if (!secondDrawnFirst) Second()
            }
        }
    }

    @Composable
    private fun Second() {
        if (secondOnScreen) PaymentForm(secondFormsFlow ?: flow, if (secondTakesCards) cardForm else bankOn())
    }

    /** Two destinations that each draw a form over the one flow, as a host's checkout and its edit screen might. */
    @Composable
    private fun TwoScreens(): NavHostController {
        val navigator = rememberNavController()
        CompositionLocalProvider(LocalPayInFormStopsOnASecondForm provides false) {
            NavHost(navigator, startDestination = FIRST_SCREEN) {
                composable(FIRST_SCREEN) { PaymentForm() }
                composable(SECOND_SCREEN) { PaymentForm() }
            }
        }
        return navigator
    }

    @Composable
    private fun PaymentForm(
        payIn: PayInPaymentFlow = flow,
        configuration: PayInFormConfiguration = bankForm,
    ) {
        PayabliPayInForm(
            payIn = payIn,
            operation = PayabliPayInOperation.Capture(testOptions()),
            configuration = configuration,
            onCompleted = { success: PayInFormSuccess ->
                told += success
                if (secondOnCompleted) secondOnScreen = true
            },
            onFailed = { failure: PayabliException -> told += failure },
            onMethodChanged = { told += it },
        )
    }

    private val bankForm =
        PayInFormConfiguration(
            allowedMethods = listOf(PayInMethodType.BankAccount),
            defaultMethod = PayInMethodType.BankAccount,
            bankSections = listOf(PayInFormSection(fields = BANK_INSTRUMENT_FIELDS)),
            labelLayout = PayInLabelLayout.Placeholder,
        )

    private val bankWithEmailForm =
        bankForm.copy(
            bankSections = listOf(PayInFormSection(fields = BANK_INSTRUMENT_FIELDS + PayInField.BillingEmail)),
        )

    private val bothForm =
        PayInFormConfiguration(
            allowedMethods = listOf(PayInMethodType.BankAccount, PayInMethodType.Card),
            defaultMethod = PayInMethodType.BankAccount,
            bankSections = listOf(PayInFormSection(fields = BANK_INSTRUMENT_FIELDS)),
            cardSections = listOf(PayInFormSection(fields = CARD_INSTRUMENT_FIELDS)),
            labelLayout = PayInLabelLayout.Placeholder,
        )

    private val cardForm =
        PayInFormConfiguration(
            allowedMethods = listOf(PayInMethodType.Card),
            defaultMethod = PayInMethodType.Card,
            cardSections = listOf(PayInFormSection(fields = CARD_INSTRUMENT_FIELDS)),
            labelLayout = PayInLabelLayout.Placeholder,
        )

    private fun holderLabel() = string(R.string.payabli_payin_field_account_holder)

    private fun routingLabel() = string(R.string.payabli_payin_field_routing_number)

    private fun accountLabel() = string(R.string.payabli_payin_field_account_number)

    private fun bankOn() = if (withEmail) bankWithEmailForm else bankForm

    private fun emailLabel() = string(R.string.payabli_payin_field_billing_email)

    private fun submitLabel() = string(R.string.payabli_payin_submit_capture)

    private fun string(resource: Int) = rule.activity.getString(resource)

    private companion object {
        const val HOLDER = "Ada Lovelace"
        const val EMAIL = "ada@example.com"
        const val FIRST_SCREEN = "checkout"
        const val SECOND_SCREEN = "edit"
        const val MID_ANIMATION = 150L
        const val PAST_ANIMATION = 1_500L
    }
}
