package com.payabli.sdk.payin.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.ViewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.payabli.sdk.core.network.PayabliTransport
import com.payabli.sdk.core.telemetry.TelemetryEvents
import com.payabli.sdk.core.telemetry.TelemetryRecorders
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
import com.payabli.sdk.payin.form.PayInFormLabels
import com.payabli.sdk.payin.form.PayInFormSection
import com.payabli.sdk.payin.form.PayInLabelLayout
import com.payabli.sdk.payin.form.PayInMethodType
import com.payabli.sdk.payin.model.PayInPaymentDetails
import com.payabli.sdk.payin.model.PayInTransactionOptions
import com.payabli.sdk.payin.payment.APPROVED_TRANSACTION
import com.payabli.sdk.payin.payment.GatedPayInTransport
import com.payabli.sdk.payin.payment.PayabliPayInOperation
import com.payabli.sdk.payin.payment.TEST_ENTRY_POINT
import com.payabli.sdk.payin.payment.cardForm
import com.payabli.sdk.testutils.logging.RecordingSdkLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.math.BigDecimal
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.cancellation.CancellationException

/**
 * When a tap on the submit button is refused while the host works out a new amount, through the public form.
 *
 * The timing cases stop the clock and tap between frames. Each tap is a touch and a call to the button's own click
 * action, which runs even where the button is drawn disabled.
 */
@RunWith(AndroidJUnit4::class)
class PayInFormHoldSubmitInstrumentedTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val transport = FakePayInTransport.answering(APPROVED_TRANSACTION)

    // Written on the main thread and read on the test thread.
    private val events = CopyOnWriteArrayList<String>()

    private val heard = CopyOnWriteArrayList<String>()

    private var pricing: Pricing = PlainPricing()

    private var whenPostalCodeChanged: (String?) -> Unit = {}

    private var onPostalCodeChanged by mutableStateOf<((String?) -> Unit)?>(
        {
            heard += "postal $it"
            whenPostalCodeChanged(it)
        },
    )

    private var whenMethodChanged: (PayInMethodType) -> Unit = {}

    /** Runs once a typed postal code or a configuration is drawn, and before the form's own effects. */
    private var whenDrawn: (String?) -> Unit = {}

    private var payIn by mutableStateOf(flowOver(transport))

    private var onScreen by mutableStateOf(true)

    private var formKey by mutableIntStateOf(0)

    private var inDialog by mutableStateOf(false)

    private val otherTransport = FakePayInTransport.answering(APPROVED_TRANSACTION)

    private val otherPayIn = flowOver(otherTransport)

    private lateinit var filledBankAccount: Pair<PayInPaymentFlow, PayInFormConfiguration>

    private var otherOnScreen by mutableStateOf(false)

    private var labels by mutableStateOf(PayInFormLabels())

    private var storesMethod by mutableStateOf(false)

    private val both =
        PayInFormConfiguration(
            allowedMethods = listOf(PayInMethodType.Card, PayInMethodType.BankAccount),
            defaultMethod = PayInMethodType.BankAccount,
            cardSections = listOf(PayInFormSection(fields = CARD_INSTRUMENT_FIELDS)),
            bankSections = listOf(PayInFormSection(fields = BANK_INSTRUMENT_FIELDS + PayInField.BillingPostalCode)),
            labelLayout = PayInLabelLayout.Placeholder,
        )

    private val cardOnly =
        both.copy(allowedMethods = listOf(PayInMethodType.Card), defaultMethod = PayInMethodType.Card)

    /** Bank alone, so every box a payment needs can be typed: a card expiry is picked from a dialog. */
    private var configuration by mutableStateOf(both.copy(allowedMethods = listOf(PayInMethodType.BankAccount)))

    @Before
    fun listen() {
        TelemetryRecorders.install { event, _ -> events += event }
    }

    @After
    fun clear() {
        TelemetryRecorders.clear()
    }

    @Test
    fun aHoldKeptInPlainStateStopsEveryTapUntilItIsReleased() = holdsFromTheEditToTheRelease()

    @Test
    fun aHoldKeptInAViewModelStopsEveryTapUntilItIsReleased() {
        pricing = PricingViewModel()

        holdsFromTheEditToTheRelease()
    }

    @Test
    fun aHoldStopsEveryTapOnAFormInADialog() {
        inDialog = true

        holdsFromTheEditToTheRelease()
    }

    @Test
    fun aHoldStopsEveryTapAroundACardsPostalCode() {
        configuration = cardOnly

        holdsFromTheEditToTheRelease(CARD_POSTAL) {
            rule.runOnIdle { enterCard(payIn) }
            rule.waitForIdle()
            pay().performScrollTo()
        }
    }

    private fun holdsFromTheEditToTheRelease(
        postalCode: Int = BILLING_POSTAL,
        fill: () -> Unit = ::fill,
    ) {
        whenPostalCodeChanged = { if (it == B) pricing.hold() }
        show()
        fill()
        val press = pressAction()
        var pressedWhenDrawn = 0
        whenDrawn = {
            if (it == B) {
                assertEquals(listOf("postal $A"), heard)
                press()
                pressedWhenDrawn++
            }
        }

        rule.mainClock.autoAdvance = false
        box(postalCode).performTextReplacement(B)
        assertEquals(listOf("postal $A"), heard)
        tap(press)
        assertNothingSubmitted("before the edit was drawn")

        advanceUntilHeard("postal $B")
        assertEquals(1, pressedWhenDrawn)
        assertNothingSubmitted("between the edit being drawn and the callback")
        pay().assertIsEnabled()
        tap(press)
        assertNothingSubmitted("after the callback, before the hold was drawn")

        repeat(FRAMES) { frame ->
            rule.mainClock.advanceTimeByFrame()
            pay().assertIsNotEnabled()
            tap(press)
            assertNothingSubmitted("${frame + 1} frames after the callback")
        }

        rule.mainClock.autoAdvance = true
        rule.runOnIdle { pricing.release(NEW) }
        assertNothingSent()
        touch()
        assertSentOnce(NEW)
    }

    @Test
    fun aTapIsRefusedForOneFrameAfterTheCallbackAndThenTaken() {
        show()
        fill()
        val press = pressAction()

        rule.mainClock.autoAdvance = false
        box(BILLING_POSTAL).performTextReplacement(B)
        advanceUntilHeard("postal $B")
        tap(press)
        assertNothingSubmitted("in the callback's frame")
        rule.mainClock.advanceTimeByFrame()
        tap(press)
        assertNothingSubmitted("in the next frame")

        rule.mainClock.advanceTimeByFrame()
        touch()
        assertEquals("the touch missed the button", 1, submitted())
        rule.mainClock.autoAdvance = true

        assertSentOnce(OLD)
    }

    @Test
    fun aTapInsideTheCallbackIsRefused() {
        show()
        fill()
        val press = pressAction()
        whenPostalCodeChanged = { press() }

        box(BILLING_POSTAL).performTextReplacement(B)

        assertHeard("postal $A", "postal $B")
        assertNothingSent()
    }

    @Test
    fun aFirstPostalCodeHoldsATapToo() {
        show()
        fillBank()
        val press = pressAction()

        rule.mainClock.autoAdvance = false
        box(BILLING_POSTAL).performTextReplacement(A)
        tap(press)
        assertNothingSubmitted("before the first code was given")
        rule.mainClock.autoAdvance = true

        assertHeard("postal $A")
        assertNothingSent()
        submit()
        assertSentOnce(OLD)
    }

    @Test
    fun withNeitherPassedATapInTheFrameOfAnEditIsTaken() {
        onPostalCodeChanged = null
        show()
        fill()
        val press = pressAction()

        rule.mainClock.autoAdvance = false
        box(BILLING_POSTAL).performTextReplacement(B)
        tap(press)
        assertEquals(1, submitted())
        rule.mainClock.autoAdvance = true

        assertSentOnce(OLD)
        assertTrue("the code at the tap was not the one sent", "\"$B\"" in transport.bodyText())
    }

    @Test
    fun aCallbackPassedOverACodeAlreadyTypedHoldsNoTap() {
        val callback = onPostalCodeChanged
        onPostalCodeChanged = null
        show()
        fill()
        rule.runOnIdle { onPostalCodeChanged = callback }

        submit()
        assertSentOnce(OLD)
        assertHeard("postal null", "completed")
    }

    @Test
    fun aHoldWithoutACallbackRefusesATapAndKeepsNoneForLater() {
        onPostalCodeChanged = null
        show()
        fill()
        val press = pressAction()
        rule.runOnIdle { pricing.hold() }
        rule.waitForIdle()

        repeat(3) { tap(press) }
        assertNothingSent()
        rule.runOnIdle { pricing.release(NEW) }
        assertNothingSent()

        submit()
        assertSentOnce(NEW)
    }

    @Test
    fun aHeldFormStillTakesEditsAndMethodSwitches() {
        configuration = both
        show()
        fill()
        rule.runOnIdle { pricing.hold() }

        type(BILLING_POSTAL, B)
        tapMethod(R.string.payabli_payin_method_card)
        tapMethod(R.string.payabli_payin_method_bank_account)

        assertHeard("postal $A", "postal $B", "method Card", "postal null", "method BankAccount")
    }

    @Test
    fun aCancelledCallbackKeepsItsHoldAndLeavesPayWorkingOnceReleased() {
        whenPostalCodeChanged = {
            if (it == B) {
                pricing.hold()
                throw CancellationException(HOSTS_OWN)
            }
        }
        show()
        fill()
        val press = pressAction()

        rule.mainClock.autoAdvance = false
        box(BILLING_POSTAL).performTextReplacement(B)
        advanceUntilHeard("postal $B")
        tap(press)
        rule.mainClock.autoAdvance = true
        assertNothingSent()

        rule.runOnIdle { pricing.release(NEW) }
        submit()
        assertSentOnce(NEW)
    }

    @Test
    fun aCancelledCallbackWithNoHoldLeavesPayWorking() {
        whenPostalCodeChanged = { if (it == B) throw CancellationException(HOSTS_OWN) }
        show()
        fill()

        type(BILLING_POSTAL, B)

        assertHeard("postal $A", "postal $B")
        submit()
        assertSentOnce(OLD)
    }

    @Test
    fun anEditInTheFrameAfterTheCallbackLeavesPayWorking() {
        show()
        fill()

        rule.mainClock.autoAdvance = false
        box(BILLING_POSTAL).performTextReplacement(B)
        advanceUntilHeard("postal $B")
        box(BILLING_POSTAL).performTextReplacement("100")
        rule.mainClock.advanceTimeByFrame()
        box(BILLING_POSTAL).performTextReplacement(B)
        rule.mainClock.autoAdvance = true

        assertHeard("postal $A", "postal $B")
        submit()
        assertSentOnce(OLD)
    }

    @Test
    fun anotherPostalCodeInTheFrameAfterTheCallbackHasAFrameOfItsOwnAndLeavesPayWorking() {
        show()
        fill()
        val press = pressAction()

        rule.mainClock.autoAdvance = false
        box(BILLING_POSTAL).performTextReplacement(B)
        advanceUntilHeard("postal $B")
        box(BILLING_POSTAL).performTextReplacement(A)
        advanceUntilHeard("postal $A", times = 2)
        rule.mainClock.advanceTimeByFrame()
        tap(press)
        assertNothingSubmitted("in the frame after the second callback")
        rule.mainClock.autoAdvance = true

        submit()
        assertSentOnce(OLD)
    }

    @Test
    fun theSamePostalCodeTypedAgainHoldsNoTap() {
        show()
        fill()
        val press = pressAction()

        rule.mainClock.autoAdvance = false
        box(BILLING_POSTAL).performTextReplacement("941")
        box(BILLING_POSTAL).performTextReplacement(A)
        tap(press)
        assertEquals(1, submitted())
        rule.mainClock.autoAdvance = true

        assertSentOnce(OLD)
        assertHeard("postal $A", "postal null", "completed")
    }

    @Test
    fun aRecreatedActivityKeepsTheHoldAndPayWorksOnceItIsReleased() {
        whenPostalCodeChanged = { if (it == B) pricing.hold() }
        showInActivity()
        fill()
        type(BILLING_POSTAL, B)

        recreate()
        pay().performScrollTo()
        tap(pressAction())
        assertNothingSent()

        rule.runOnIdle { pricing.release(NEW) }
        submit()
        assertSentOnce(NEW)
        assertHeard("postal $A", "postal $B", "postal null", "completed")
    }

    @Test
    fun anActivityRecreatedInTheCallbacksFrameLeavesPayWorking() {
        recreatedInTheCallbacksFrame()

        submit()
        assertSentOnce(OLD)
        assertHeard("postal $A", "postal $B", "postal null", "completed")
    }

    @Test
    fun anActivityRecreatedInTheCallbacksFrameKeepsTheHold() {
        whenPostalCodeChanged = { if (it == B) pricing.hold() }
        recreatedInTheCallbacksFrame()

        pay().performScrollTo()
        tap(pressAction())
        assertNothingSent()
        rule.runOnIdle { pricing.release(NEW) }
        submit()
        assertSentOnce(NEW)
    }

    private fun recreatedInTheCallbacksFrame() {
        showInActivity()
        fill()
        rule.mainClock.autoAdvance = false
        box(BILLING_POSTAL).performTextReplacement(B)
        advanceUntilHeard("postal $B")
        recreate()
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
    }

    /** As a host's `onCreate` does. One call site for both activities, so the form's position in the content is one. */
    private fun showInActivity() {
        val activity = rule.activity
        rule.runOnUiThread { activity.setContent { Host() } }
        rule.waitForIdle()
    }

    private fun recreate() {
        val before = rule.activity
        rule.activityRule.scenario.recreate()
        val after = rule.activity
        assertTrue("the activity was not recreated", before !== after)
        showInActivity()
    }

    @Test
    fun aFormGivenAnotherKeyInTheFrameAfterTheCallbackSubmitsOnce() {
        changedInTheCallbacksFrame { formKey++ }

        submit()
        assertSentOnce(OLD)
    }

    @Test
    fun aFormGivenAnotherKeyInTheFrameAfterTheCallbackIsStillHeld() {
        whenPostalCodeChanged = { if (it == B) pricing.hold() }
        changedInTheCallbacksFrame { formKey++ }

        staysHeldUntilReleased()
    }

    @Test
    fun aFlowReplacedInTheFrameAfterTheCallbackSubmitsOnce() {
        changedInTheCallbacksFrame { payIn = flowOver(transport) }

        fill()
        submit()
        assertSentOnce(OLD)
    }

    @Test
    fun aFlowReplacedInTheFrameAfterTheCallbackIsStillHeld() {
        whenPostalCodeChanged = { if (it == B) pricing.hold() }
        changedInTheCallbacksFrame { payIn = flowOver(transport) }

        fill()
        staysHeldUntilReleased()
    }

    private fun changedInTheCallbacksFrame(change: () -> Unit) {
        show()
        fill()
        rule.mainClock.autoAdvance = false
        box(BILLING_POSTAL).performTextReplacement(B)
        advanceUntilHeard("postal $B")
        rule.runOnUiThread { change() }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
    }

    private fun staysHeldUntilReleased() {
        pay().performScrollTo()
        tap(pressAction())
        assertNothingSent()
        rule.runOnIdle { pricing.release(NEW) }
        submit()
        assertSentOnce(NEW)
    }

    @Test
    fun aDroppedPostalCodeFieldHoldsATapUntilTheHostHearsNull() {
        show()
        fill()
        val press = pressAction()
        var pressedWhenDrawn = 0
        val dropped = configuration.copy(bankSections = listOf(PayInFormSection(fields = BANK_INSTRUMENT_FIELDS)))
        whenDrawn = {
            // The code emptied with its field is drawn a frame after the field goes, which is after the callback.
            if (pressedWhenDrawn == 0) {
                assertEquals(listOf("postal $A"), heard)
                press()
                pressedWhenDrawn++
            }
        }

        rule.mainClock.autoAdvance = false
        rule.runOnUiThread { configuration = dropped }
        advanceUntilHeard("postal null")
        assertEquals(1, pressedWhenDrawn)
        assertNothingSubmitted("between the field being dropped and the callback")
        tap(press)
        assertNothingSubmitted("after the callback")
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()

        submit()
        assertSentOnce(OLD)
        assertHeard("postal $A", "postal null", "completed")
    }

    @Test
    fun aHoldOnOneFormLeavesAnotherFormsButtonAlone() {
        val pressOther = showTwoFilledForms()
        rule.runOnIdle { pricing.hold() }
        rule.waitForIdle()
        pay().assertIsNotEnabled()
        pay(OTHER_PAY).assertIsEnabled()

        tap(pressAction())
        assertNothingSubmitted("on the held form")
        rule.runOnUiThread { pressOther() }
        rule.waitForIdle()

        pay().assertIsNotEnabled()
        assertEquals(0, transport.count)
        assertEquals(1, otherTransport.count)
    }

    @Test
    fun anEditOnOneFormLeavesAnotherFormsButtonAlone() {
        val pressOther = showTwoFilledForms()
        val press = pressAction()

        rule.mainClock.autoAdvance = false
        rule.runOnUiThread { payIn.draft.enter(PayInField.BillingPostalCode, B) }
        tap(press)
        assertNothingSubmitted("on the edited form")
        advanceUntilHeard("postal $B")
        tap(press)
        assertNothingSubmitted("on the edited form after its callback")
        rule.runOnUiThread { pressOther() }
        assertEquals(1, submitted())
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()

        assertEquals(0, transport.count)
        assertEquals(1, otherTransport.count)
        submit()
        assertEquals(1, transport.count)
        assertEquals(1, otherTransport.count)
    }

    /** Shows both forms with every field filled, and returns the other form's click action. */
    private fun showTwoFilledForms(): () -> Unit {
        otherOnScreen = true
        show()
        rule.runOnIdle {
            listOf(payIn, otherPayIn).forEach(::enterBankAccount)
        }
        rule.waitForIdle()
        pay().performScrollTo()
        return pressAction(pay(OTHER_PAY))
    }

    @Test
    fun aSecondPaymentIsHeldAndSubmittedAsTheFirstWas() {
        whenPostalCodeChanged = { if (it != null) pricing.hold() }
        show()
        repeat(2) { paid ->
            fill()
            tap(pressAction())
            rule.waitForIdle()
            assertEquals(paid, transport.count)
            rule.runOnIdle { pricing.release(NEW) }
            submit()
            assertEquals(paid + 1, transport.count)
        }

        assertHeard("postal $A", "postal null", "completed", "postal $A", "postal null", "completed")
        assertEquals(2, submitted())
    }

    @Test
    fun aFormThatLeavesInTheFrameAfterTheCallbackSubmitsWhenItReturns() {
        show()
        fill()

        rule.mainClock.autoAdvance = false
        box(BILLING_POSTAL).performTextReplacement(B)
        advanceUntilHeard("postal $B")
        rule.runOnUiThread { onScreen = false }
        rule.mainClock.advanceTimeByFrame()
        pay().assertDoesNotExist()
        rule.runOnUiThread { onScreen = true }
        rule.mainClock.autoAdvance = true

        submit()
        assertSentOnce(OLD)
        assertHeard("postal $A", "postal $B", "postal null", "completed")
    }

    @Test
    fun aSwitchOfMethodAndBackSubmitsNothing() {
        configuration = both
        show()
        fill()
        val press = pressAction()

        rule.mainClock.autoAdvance = false
        listOf(R.string.payabli_payin_method_card, R.string.payabli_payin_method_bank_account).forEach { method ->
            rule.onNode(hasClickAction() and hasText(string(method))).performSemanticsAction(SemanticsActions.OnClick)
            repeat(FRAMES) {
                tap(press)
                rule.mainClock.advanceTimeByFrame()
            }
        }
        rule.mainClock.autoAdvance = true

        assertHeard("postal $A", "method Card", "postal null", "method BankAccount")
        assertNothingSent()
        fill()
        submit()
        assertSentOnce(OLD)
    }

    @Test
    fun aConfigurationThatMovesTheMethodAndBackSubmitsNothing() {
        val bankOnly = configuration
        show()
        fill()
        val press = pressAction()

        rule.mainClock.autoAdvance = false
        listOf(cardOnly, bankOnly).forEach { moved ->
            rule.runOnUiThread { configuration = moved }
            repeat(FRAMES) {
                rule.mainClock.advanceTimeByFrame()
                tap(press)
            }
        }
        rule.mainClock.autoAdvance = true

        assertHeard("postal $A", "method Card", "postal null", "method BankAccount")
        assertNothingSent()
        fill()
        submit()
        assertSentOnce(OLD)
    }

    @Test
    fun aHoldSetInTheMethodCallbackStopsEveryTapUntilItIsReleased() {
        whenMethodChanged = { pricing.hold() }
        val press = showCardBesideAFilledBankAccount()
        var pressedWhenDrawn = 0
        whenDrawn = {
            if (pressedWhenDrawn == 0) {
                assertEquals(listOf("postal $A", "postal $A"), heard)
                press()
                pressedWhenDrawn++
            }
        }

        moveToTheFilledBankAccount()
        assertEquals(1, pressedWhenDrawn)
        assertNothingSubmitted("between the method being drawn and the callback")
        pay().assertIsEnabled()
        tap(press)
        assertNothingSubmitted("after the callback, before the hold was drawn")

        repeat(FRAMES) { frame ->
            rule.mainClock.advanceTimeByFrame()
            pay().assertIsNotEnabled()
            tap(press)
            assertNothingSubmitted("${frame + 1} frames after the callback")
        }

        rule.mainClock.autoAdvance = true
        rule.runOnIdle { pricing.release(NEW) }
        assertNothingSent()
        submit()
        assertSentOnce(NEW)
        assertHeard("postal $A", "postal $A", "method BankAccount", "postal null", "completed")
    }

    @Test
    fun aHoldSetInTheMethodCallbackOutlastsTheNullThatFollowsIt() {
        whenMethodChanged = { pricing.hold() }
        configuration =
            both.copy(
                defaultMethod = PayInMethodType.Card,
                bankSections = listOf(PayInFormSection(fields = BANK_INSTRUMENT_FIELDS)),
            )
        show()
        rule.runOnIdle { enterCard(payIn) }
        assertHeard("postal $A")

        tapMethod(R.string.payabli_payin_method_bank_account)
        assertHeard("postal $A", "method BankAccount", "postal null")
        fillBank()
        pay().assertIsNotEnabled()
        tap(pressAction())
        assertNothingSent()

        rule.runOnIdle { pricing.release(NEW) }
        submit()
        assertSentOnce(NEW)
        assertHeard("postal $A", "method BankAccount", "postal null", "completed")
    }

    @Test
    fun aMethodChangedBeforeAnyPostalCodeIsTheOnlyCallAHoldingHostHears() {
        whenMethodChanged = { pricing.hold() }
        configuration =
            both.copy(
                defaultMethod = PayInMethodType.Card,
                bankSections = listOf(PayInFormSection(fields = BANK_INSTRUMENT_FIELDS)),
            )
        show()

        tapMethod(R.string.payabli_payin_method_bank_account)
        fillBank()
        assertHeard("method BankAccount")
        pay().assertIsNotEnabled()
        tap(pressAction())
        assertNothingSent()

        rule.runOnIdle { pricing.release(NEW) }
        submit()
        assertSentOnce(NEW)
        assertHeard("method BankAccount", "completed")
    }

    @Test
    fun aTapIsRefusedForOneFrameAfterTheMethodCallbackAndThenTaken() {
        val press = showCardBesideAFilledBankAccount()

        moveToTheFilledBankAccount()
        tap(press)
        assertNothingSubmitted("in the callback's frame")
        rule.mainClock.advanceTimeByFrame()
        tap(press)
        assertNothingSubmitted("in the next frame")

        rule.mainClock.advanceTimeByFrame()
        touch()
        assertEquals("the touch missed the button", 1, submitted())
        rule.mainClock.autoAdvance = true

        assertSentOnce(OLD)
    }

    @Test
    fun aCancelledMethodCallbackHoldsATapForItsFrameAndLeavesPayWorking() {
        whenMethodChanged = { throw CancellationException(HOSTS_OWN) }
        val press = showCardBesideAFilledBankAccount()

        moveToTheFilledBankAccount()
        tap(press)
        assertNothingSubmitted("in the callback's frame")
        rule.mainClock.autoAdvance = true

        submit()
        assertSentOnce(OLD)
    }

    @Test
    fun withoutAPostalCodeCallbackATapBeforeTheMethodCallbackIsTaken() {
        onPostalCodeChanged = null
        val press = showCardBesideAFilledBankAccount()
        whenDrawn = {
            if (submitted() == 0) {
                assertEquals(emptyList<String>(), heard)
                press()
            }
        }

        moveToTheFilledBankAccount()
        assertEquals(1, submitted())
        rule.mainClock.autoAdvance = true

        assertSentOnce(OLD)
    }

    @Test
    fun aMethodCallbackMadeWithoutAPostalCodeCallbackHoldsNoTapOnceOneIsPassed() {
        val callback = onPostalCodeChanged
        onPostalCodeChanged = null
        whenMethodChanged = { onPostalCodeChanged = callback }
        val press = showCardBesideAFilledBankAccount()

        moveToTheFilledBankAccount()
        rule.mainClock.advanceTimeByFrame()
        tap(press)
        assertEquals(1, submitted())
        rule.mainClock.autoAdvance = true

        assertSentOnce(OLD)
    }

    @Test
    fun aSwitchThereAndBackInOneFrameHoldsNoTap() {
        configuration = both
        show()
        fill()
        val press = pressAction()

        rule.mainClock.autoAdvance = false
        listOf(R.string.payabli_payin_method_card, R.string.payabli_payin_method_bank_account).forEach { method ->
            rule.onNode(hasClickAction() and hasText(string(method))).performSemanticsAction(SemanticsActions.OnClick)
        }
        rule.runOnUiThread { enterBankAccount(payIn) }
        tap(press)
        assertEquals(1, submitted())
        rule.mainClock.autoAdvance = true

        assertSentOnce(OLD)
        assertHeard("postal $A", "postal null", "completed")
    }

    @Test
    fun aMethodMovedDuringASubmissionLeavesPayWorking() {
        val gated = GatedPayInTransport.answering(APPROVED_TRANSACTION)
        payIn = flowOver(gated)
        show()
        fill()
        submit()
        runBlocking { withTimeout(ARRIVAL_MILLIS) { gated.arrived.await() } }
        rule.runOnIdle { configuration = cardOnly }
        rule.waitForIdle()
        gated.release()
        rule.waitForIdle()

        rule.runOnIdle { enterCard(payIn) }
        rule.waitForIdle()
        submit()
        assertEquals(2, submitted())
    }

    /**
     * Shows a card form with [A] typed, after another form filled a bank account with the same code on another flow.
     *
     * @return the card form's click action.
     */
    private fun showCardBesideAFilledBankAccount(): () -> Unit {
        filledBankAccount = payIn to configuration
        show()
        fill()
        rule.runOnIdle {
            formKey++
            payIn = otherPayIn
            configuration = cardOnly
        }
        rule.runOnIdle { enterCard(payIn) }
        rule.waitForIdle()
        pay().performScrollTo()
        return pressAction()
    }

    /** Hands the card form the filled bank account: every box is complete, and only the method is news. */
    private fun moveToTheFilledBankAccount() {
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread {
            payIn = filledBankAccount.first
            configuration = filledBankAccount.second
        }
        advanceUntilHeard("method BankAccount")
    }

    private fun enterCard(flow: PayInPaymentFlow) =
        cardForm(postalCode = A).values.forEach { (field, value) -> flow.draft.enter(field, value) }

    private fun enterBankAccount(flow: PayInPaymentFlow) {
        flow.draft.enter(PayInField.AccountHolder, "Ada Lovelace")
        flow.draft.enter(PayInField.RoutingNumber, TEST_ROUTING)
        flow.draft.enter(PayInField.AccountNumber, TEST_ACCOUNT)
        flow.draft.enter(PayInField.BillingPostalCode, A)
    }

    @Test
    fun aReleaseWithItsAmountSubmitsTheNewAmount() = releasesInOneFrame { pricing.release(NEW) }

    @Test
    fun anAmountThenAReleaseInOneFrameSubmitsTheNewAmount() =
        releasesInOneFrame {
            pricing.reprice(NEW)
            pricing.unhold()
        }

    @Test
    fun aReleaseThenAnAmountInOneFrameSubmitsTheNewAmount() =
        releasesInOneFrame {
            pricing.unhold()
            pricing.reprice(NEW)
        }

    private fun releasesInOneFrame(release: () -> Unit) {
        show()
        fill()
        val press = pressAction()
        rule.runOnIdle { pricing.hold() }
        rule.waitForIdle()

        rule.mainClock.autoAdvance = false
        rule.runOnUiThread { release() }
        tap(press)
        assertNothingSubmitted("before the release was drawn")
        rule.mainClock.advanceTimeByFrame()
        tap(press)
        rule.mainClock.autoAdvance = true

        assertSentOnce(NEW)
    }

    @Test
    fun anAmountDrawnBeforeTheReleaseIsStillHeld() {
        show()
        fill()
        val press = pressAction()
        rule.runOnIdle { pricing.hold() }
        rule.runOnIdle { pricing.reprice(NEW) }
        rule.waitForIdle()
        tap(press)
        assertNothingSent()

        rule.runOnIdle { pricing.unhold() }
        submit()
        assertSentOnce(NEW)
    }

    @Test
    fun aReleaseDrawnBeforeTheAmountSubmitsTheOldAmount() {
        show()
        fill()
        rule.runOnIdle { pricing.hold() }
        rule.waitForIdle()
        pay().assertIsNotEnabled()
        rule.runOnIdle { pricing.unhold() }
        submit()
        rule.runOnIdle { pricing.reprice(NEW) }

        assertSentOnce(OLD)
    }

    @Test
    fun theButtonSaysWhatItIsDoingInEveryState() {
        val gated = GatedPayInTransport.answering(APPROVED_TRANSACTION)
        payIn = flowOver(gated)
        show()
        assertPay("Pay", enabled = false, spinner = false)
        rule.runOnIdle { pricing.hold() }
        assertPay("Pay", enabled = false, spinner = true, state = "In progress")

        fill()
        assertPay("Pay", enabled = false, spinner = true, state = "In progress")
        rule.runOnIdle { pricing.release(NEW) }
        assertPay("Pay", enabled = true, spinner = false)

        submit()
        runBlocking { withTimeout(ARRIVAL_MILLIS) { gated.arrived.await() } }
        assertPay("Paying…", enabled = false, spinner = true)
        rule.runOnIdle { pricing.hold() }
        assertPay("Paying…", enabled = false, spinner = true)

        gated.release()
        assertHeard("postal $A", "postal null", "completed")
        assertPay("Pay", enabled = false, spinner = true, state = "In progress")
    }

    @Test
    fun aHeldButtonKeepsTheHostsWordingAndTheOperationsOwn() {
        labels = PayInFormLabels(submitButton = "Place order")
        show()
        rule.runOnIdle { pricing.hold() }
        assertPay("Place order", enabled = false, spinner = true, state = "In progress")

        rule.runOnIdle {
            labels = PayInFormLabels()
            storesMethod = true
        }
        assertPay("Save", enabled = false, spinner = true, state = "In progress")
    }

    @Test
    fun aHoldRaisedAfterTheTapStillDeliversTheOutcomeToAFormThatWasClosed() {
        val gated = GatedPayInTransport.answering(APPROVED_TRANSACTION)
        payIn = flowOver(gated)
        show()
        fill()
        submit()
        runBlocking { withTimeout(ARRIVAL_MILLIS) { gated.arrived.await() } }

        rule.runOnIdle {
            pricing.hold()
            onScreen = false
        }
        rule.waitForIdle()
        gated.release()
        rule.waitForIdle()
        rule.runOnIdle { onScreen = true }

        assertHeard("postal $A", "postal null", "completed")
        assertEquals(1, gated.sent.size)
    }

    /** What the host charges, and whether it holds the button. */
    private data class Quote(
        val amount: String,
        val held: Boolean,
    )

    private interface Pricing {
        @Composable
        fun quote(): Quote

        fun hold()

        fun unhold()

        fun reprice(amount: String)

        fun release(amount: String)
    }

    private class PlainPricing : Pricing {
        private var amount by mutableStateOf(OLD)

        private var held by mutableStateOf(false)

        @Composable
        override fun quote() = Quote(amount, held)

        override fun hold() {
            held = true
        }

        override fun unhold() {
            held = false
        }

        override fun reprice(amount: String) {
            this.amount = amount
        }

        override fun release(amount: String) {
            reprice(amount)
            unhold()
        }
    }

    private class PricingViewModel :
        ViewModel(),
        Pricing {
        private val quotes = MutableStateFlow(Quote(OLD, held = false))

        @Composable
        override fun quote() = quotes.collectAsState().value

        override fun hold() = quotes.update { it.copy(held = true) }

        override fun unhold() = quotes.update { it.copy(held = false) }

        override fun reprice(amount: String) = quotes.update { it.copy(amount = amount) }

        override fun release(amount: String) = quotes.update { Quote(amount, held = false) }
    }

    private fun show() {
        rule.setContent { Host() }
        rule.waitForIdle()
    }

    @Composable
    private fun Host() {
        MaterialTheme {
            if (inDialog) Dialog(onDismissRequest = {}) { Screen() } else Screen()
        }
    }

    @Composable
    private fun Screen() {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            val typed = payIn.draft.typed
            val drawn = typed[PayInField.BillingPostalCode] ?: typed[PayInField.CardPostalCode]
            DisposableEffect(drawn, configuration) {
                whenDrawn(drawn)
                onDispose {}
            }
            val quote = pricing.quote()
            if (onScreen) {
                key(formKey) {
                    PayabliPayInForm(
                        payIn = payIn,
                        operation = if (storesMethod) PayabliPayInOperation.StoreMethod() else capture(quote.amount),
                        configuration = configuration,
                        labels = labels,
                        holdsSubmit = quote.held,
                        onCompleted = { heard += "completed" },
                        onFailed = { heard += "failed" },
                        onMethodChanged = {
                            heard += "method $it"
                            whenMethodChanged(it)
                        },
                        onPostalCodeChanged = onPostalCodeChanged,
                    )
                }
            }
            if (otherOnScreen) {
                PayabliPayInForm(
                    payIn = otherPayIn,
                    operation = capture(OLD),
                    configuration = configuration,
                    labels = PayInFormLabels(submitButton = OTHER_PAY),
                    onCompleted = {},
                    onFailed = {},
                    onMethodChanged = {},
                    onPostalCodeChanged = {},
                )
            }
        }
    }

    private fun capture(amount: String) =
        PayabliPayInOperation.Capture(PayInTransactionOptions(PayInPaymentDetails(totalAmount = BigDecimal(amount))))

    private fun flowOver(transport: PayabliTransport): PayInPaymentFlow =
        PayInPaymentFlow.over(
            transport = transport,
            entryPoint = TEST_ENTRY_POINT,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
            dispatcher = Dispatchers.Main,
            logger = RecordingSdkLogger(),
        )

    private fun fill() {
        fillBank()
        type(BILLING_POSTAL, A)
        pay().performScrollTo()
        rule.waitForIdle()
    }

    private fun fillBank() {
        type(R.string.payabli_payin_field_account_holder, "Ada Lovelace")
        type(R.string.payabli_payin_field_routing_number, TEST_ROUTING)
        type(R.string.payabli_payin_field_account_number, TEST_ACCOUNT)
        pay().performScrollTo()
        rule.waitForIdle()
    }

    private fun type(
        label: Int,
        text: String,
    ) {
        box(label).performTextReplacement(text)
        rule.waitForIdle()
    }

    private fun box(label: Int) = rule.onNode(hasSetTextAction() and hasText(string(label)))

    private fun tapMethod(method: Int) {
        rule.onNode(hasClickAction() and hasText(string(method))).performScrollTo().performClick()
        rule.waitForIdle()
    }

    /** The submit button of the form under test, whatever it reads, or the one reading [wordings]. */
    private fun pay(vararg wordings: String = SUBMIT_WORDINGS): SemanticsNodeInteraction =
        rule.onNode(hasClickAction() and wordings.map { hasText(it) }.reduce(SemanticsMatcher::or))

    /** The button's click action, which reaches the form's current handler whether or not the button is enabled. */
    private fun pressAction(button: SemanticsNodeInteraction = pay()): () -> Unit {
        val press = checkNotNull(button.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        return { press() }
    }

    /** Touches the button, then calls its click action. */
    private fun tap(press: () -> Unit) {
        touch()
        rule.runOnUiThread { press() }
    }

    /** Touches the button with the test clock where it is: `performClick` moves it on. */
    private fun touch() {
        val before = rule.mainClock.currentTime
        pay().assertIsDisplayed().performTouchInput {
            down(center)
            up()
        }
        if (!rule.mainClock.autoAdvance) assertEquals("the touch moved the clock", before, rule.mainClock.currentTime)
    }

    private fun submit() {
        pay().performScrollTo().assertIsEnabled().performClick()
        rule.waitForIdle()
    }

    private fun advanceUntilHeard(
        line: String,
        times: Int = 1,
    ) {
        repeat(FRAMES) {
            if (heard.count { it == line } < times) rule.mainClock.advanceTimeByFrame()
        }
        assertEquals("$line in $heard", times, heard.count { it == line })
    }

    private fun submitted(): Int = events.count { it == TelemetryEvents.FORM_SUBMITTED }

    private fun assertNothingSubmitted(moment: String) = assertEquals("a tap $moment was taken", 0, submitted())

    private fun assertNothingSent() {
        rule.waitForIdle()
        assertEquals("a tap was reported as submitted", 0, submitted())
        assertEquals("a request was sent", 0, transport.count)
    }

    private fun assertSentOnce(amount: String) {
        rule.waitForIdle()
        assertEquals("the taps reported as submitted", 1, submitted())
        assertEquals("the requests sent", 1, transport.count)
        assertEquals(amount, TOTAL_AMOUNT.find(transport.bodyText())?.groupValues?.get(1))
    }

    private fun assertPay(
        text: String,
        enabled: Boolean,
        spinner: Boolean,
        state: String? = null,
    ) {
        rule.waitForIdle()
        rule.onNodeWithText(text).assertExists()
        val button = pay()
        if (enabled) button.assertIsEnabled() else button.assertIsNotEnabled()
        val config = button.fetchSemanticsNode().config
        assertEquals(text, config[SemanticsProperties.Text].joinToString())
        if (state == null) {
            assertNull(config.getOrNull(SemanticsProperties.StateDescription))
        } else {
            assertEquals(state, config.getOrNull(SemanticsProperties.StateDescription))
        }
        val drawnText = rule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val buttonBounds = button.fetchSemanticsNode().boundsInRoot
        assertEquals("room for a spinner beside $text", spinner, drawnText.center.x > buttonBounds.center.x + 1)
        // A held button is one stop for a screen reader; a submitting one has its spinner beside it.
        val submitting = spinner && state == null
        rule
            .onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate), useUnmergedTree = true)
            .assertCountEquals(if (submitting) 1 else 0)
        if (!submitting) button.onChildren().assertCountEquals(0)
    }

    private fun assertHeard(vararg lines: String) {
        rule.waitForIdle()
        assertEquals(lines.toList(), rule.runOnIdle { heard.toList() })
    }

    private fun string(resource: Int) = rule.activity.getString(resource)

    private companion object {
        const val A = "94107"
        const val B = "10001"
        const val OLD = "10.25"
        const val NEW = "12.75"
        const val OTHER_PAY = "Pay the other"
        const val FRAMES = 4
        const val ARRIVAL_MILLIS = 10_000L
        const val HOSTS_OWN = "the host's own"
        val SUBMIT_WORDINGS = arrayOf("Pay", "Paying…", "Save", "Place order")
        val CARD_POSTAL = R.string.payabli_payin_field_card_postal_code
        val BILLING_POSTAL = R.string.payabli_payin_field_billing_postal_code
        val TOTAL_AMOUNT = Regex(""""totalAmount":\s*"?([0-9.]+)""")
    }
}
