package com.payabli.sdk.payin.form

import androidx.compose.runtime.snapshots.Snapshot
import com.payabli.sdk.core.model.PayabliErrorCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When the draft empties itself, which is the whole of whether a payer keeps what they typed.
 *
 * A composition calls [PayInFormDraft.seed] every time it runs. A changed configuration restyles the form and
 * never restarts it, so a value goes only when the new configuration has no box left for it.
 */
class PayInFormDraftTest {
    private val configuration =
        PayInFormConfiguration(
            allowedMethods = listOf(PayInMethodType.Card, PayInMethodType.BankAccount),
            defaultMethod = PayInMethodType.Card,
        )

    private val draft = PayInFormDraft()

    private val method = PayInFormMethod()

    @Test
    fun aSwitchWhileASubmissionIsPendingKeepsTheMethodSentAndWhatWasTyped() {
        // The selector is disabled only once the form recomposes, so a tap in the frame after the submit lands.
        draft.seed(configuration, method)
        draft.enter(PayInField.CardNumber, "4111111111111111")
        draft.submissionPending = true

        draft.switchTo(PayInMethodType.BankAccount, configuration, method)

        assertEquals(PayInMethodType.Card, method.current)
        assertEquals("4111111111111111", draft.typed[PayInField.CardNumber])
    }

    @Test
    fun aSwitchOnceTheOutcomeArrivedMovesTheMethod() {
        draft.seed(configuration, method)
        draft.submissionPending = false

        draft.switchTo(PayInMethodType.BankAccount, configuration, method)

        assertEquals(PayInMethodType.BankAccount, method.current)
    }

    @Test
    fun seedingTwiceWithTheSameConfigurationKeepsWhatWasTypedInBetween() {
        // The rotation. The second call is the new composition, and the caller has handed over the same one.
        draft.seed(configuration, method)
        draft.enter(PayInField.CardholderName, "Ada Lovelace")

        draft.seed(configuration, method)

        assertEquals("Ada Lovelace", draft.typed[PayInField.CardholderName])
    }

    @Test
    fun aFormReopeningOnAnotherMethodKeepsNothingOutOfSight() {
        // A form with nowhere to keep its method returns on the starting one, over the same draft and configuration.
        draft.seed(configuration, method)
        draft.switchTo(PayInMethodType.BankAccount, configuration, method)
        draft.enter(PayInField.RoutingNumber, "021000021")
        draft.enter(PayInField.AccountHolder, "Ada Lovelace")

        draft.seed(configuration, PayInFormMethod())

        assertNull("a bank value stayed behind the card form", draft.typed[PayInField.RoutingNumber])
    }

    @Test
    fun anEqualConfigurationRebuiltByTheCallerIsNotANewOne() {
        // A host that builds its configuration inline hands over a different instance on every composition.
        draft.seed(configuration, method)
        draft.enter(PayInField.CardholderName, "Ada Lovelace")

        draft.seed(configuration.copy(), method)

        assertEquals("Ada Lovelace", draft.typed[PayInField.CardholderName])
    }

    @Test
    fun aDisplaySettingChangeKeepsWhatWasTypedAndTheChosenMethod() {
        // Masking is a display setting, which says nothing about what the payer has done.
        draft.seed(configuration, method)
        draft.switchTo(PayInMethodType.BankAccount, configuration, method)
        draft.enter(PayInField.AccountNumber, "000123456789")

        draft.seed(configuration.copy(formatting = PayInFormatting(masksAccountNumber = false)), method)

        assertEquals(PayInMethodType.BankAccount, method.current)
        assertEquals("000123456789", draft.typed[PayInField.AccountNumber])
    }

    @Test
    fun withdrawingTheChosenMethodDropsItsFieldsAndKeepsTheSharedOnes() {
        val both = configuration.copy(cardSections = cardWithBillingEmail(), bankSections = withBillingEmail())
        draft.seed(both, method)
        draft.switchTo(PayInMethodType.BankAccount, both, method)
        draft.enter(PayInField.AccountNumber, "000123456789")
        draft.enter(PayInField.BillingEmail, "ada@example.com")

        draft.seed(both.copy(allowedMethods = listOf(PayInMethodType.Card)), method)

        assertEquals(PayInMethodType.Card, method.current)
        assertFalse("a bank account number was kept behind a card form", PayInField.AccountNumber in draft.typed)
        assertEquals("ada@example.com", draft.typed[PayInField.BillingEmail])
    }

    @Test
    fun removingAFilledFieldDropsThatFieldAndNothingElse() {
        val withEmail = configuration.copy(cardSections = cardWithBillingEmail())
        draft.seed(withEmail, method)
        draft.enter(PayInField.CardholderName, "Ada Lovelace")
        draft.enter(PayInField.BillingEmail, "ada@example.com")

        draft.seed(configuration, method)

        assertFalse(PayInField.BillingEmail in draft.typed)
        assertEquals("Ada Lovelace", draft.typed[PayInField.CardholderName])
    }

    @Test
    fun aRejectionStaysOnABoxTheNewConfigurationStillDraws() {
        // The refused value is still in the box, so lifting the mark would let the same value be sent again.
        draft.seed(configuration, method)
        draft.enter(PayInField.CardholderName, "Ada Lovelace")
        draft.rejectedFields = mapOf(PayInField.CardholderName to PayInFieldError.NotAccepted)

        draft.seed(configuration.copy(formatting = PayInFormatting(groupsCardNumber = false)), method)

        assertEquals(PayInFieldError.NotAccepted, draft.rejectedFields[PayInField.CardholderName])
    }

    @Test
    fun aRejectionGoesWithTheBoxTheNewConfigurationRemoves() {
        val withEmail = configuration.copy(cardSections = cardWithBillingEmail())
        draft.seed(withEmail, method)
        draft.enter(PayInField.BillingEmail, "ada@example.com")
        draft.rejectedFields =
            mapOf(
                PayInField.BillingEmail to PayInFieldError.NotAccepted,
                PayInField.CardholderName to PayInFieldError.NotAccepted,
            )

        draft.seed(configuration, method)

        assertFalse(PayInField.BillingEmail in draft.rejectedFields)
        assertEquals(PayInFieldError.NotAccepted, draft.rejectedFields[PayInField.CardholderName])
    }

    @Test
    fun theConfigurationDecidesTheInstrumentTheFormOpensOn() {
        draft.seed(configuration.copy(defaultMethod = PayInMethodType.BankAccount), method)

        assertEquals(PayInMethodType.BankAccount, method.current)
    }

    @Test
    fun typingClearsTheRejectionThatBoxWasCarrying() {
        draft.seed(configuration, method)
        draft.rejectedFields = mapOf(PayInField.CardholderName to PayInFieldError.NotAccepted)

        draft.enter(PayInField.CardholderName, "Grace Hopper")

        assertFalse(PayInField.CardholderName in draft.rejectedFields)
    }

    @Test
    fun switchingInstrumentDropsWhatTheNewOneHasNoBoxFor() {
        draft.seed(configuration, method)
        draft.enter(PayInField.CardNumber, "4111111111111111")
        draft.enter(PayInField.BillingEmail, "ada@example.com")

        draft.switchTo(PayInMethodType.BankAccount, configuration.copy(bankSections = withBillingEmail()), method)

        assertFalse("a card number was kept behind a bank form", PayInField.CardNumber in draft.typed)
        assertEquals("ada@example.com", draft.typed[PayInField.BillingEmail])
    }

    @Test
    fun aRefusalEmptiesTheInstrumentAndKeepsTheRest() {
        draft.seed(configuration, method)
        draft.enter(PayInField.CardNumber, "4111111111111111")
        draft.enter(PayInField.CardholderName, "Ada Lovelace")
        draft.enter(PayInField.BillingEmail, "ada@example.com")

        draft.clearAfter(succeeded = false)

        assertFalse(PayInField.CardNumber in draft.typed)
        assertEquals("Ada Lovelace", draft.typed[PayInField.CardholderName])
        assertEquals("ada@example.com", draft.typed[PayInField.BillingEmail])
    }

    @Test
    fun aSuccessEmptiesEverythingThePayerTyped() {
        draft.seed(configuration, method)
        draft.enter(PayInField.CardNumber, "4111111111111111")
        draft.enter(PayInField.CardholderName, "Ada Lovelace")
        draft.enter(PayInField.BillingEmail, "ada@example.com")
        draft.enter(PayInField.CustomerNumber, "C-1")

        draft.clearAfter(succeeded = true)

        assertEquals("kept after a success", emptyMap<PayInField, String>(), draft.typed)
    }

    @Test
    fun eachTimeTheFormEmptiesItselfItStartsAnotherFilling() {
        val emptied =
            mapOf<String, (PayInFormDraft) -> Unit>(
                "a success" to { it.clearAfter(succeeded = true) },
                "clear" to { it.clear() },
                "clearEntries" to { it.clearEntries() },
            )

        emptied.forEach { (name, empty) ->
            val draft = PayInFormDraft()
            draft.seed(configuration, method)
            val before = draft.filling

            empty(draft)

            assertNotSame(name, before, draft.filling)
        }
    }

    @Test
    fun whatThePayerDoesAndARefusalKeepTheFilling() {
        draft.seed(configuration, method)
        val before = draft.filling

        draft.enter(PayInField.CardPostalCode, "94107")
        draft.enter(PayInField.CardPostalCode, "")
        draft.clearAfter(succeeded = false)
        draft.switchTo(PayInMethodType.BankAccount, configuration, method)
        draft.seed(configuration.copy(defaultMethod = PayInMethodType.BankAccount), method)

        assertSame(before, draft.filling)
    }

    @Test
    fun droppingThePostalCodeAFormGaveStartsAnotherFillingAndKeepingItDoesNot() {
        val billing = listOf(PayInField.BillingPostalCode)
        val form =
            PayInFormConfiguration(
                cardSections = listOf(PayInFormSection(fields = CARD_INSTRUMENT_FIELDS + billing)),
                bankSections = listOf(PayInFormSection(fields = BANK_INSTRUMENT_FIELDS + billing)),
            )
        val withoutBilling = form.copy(cardSections = listOf(PayInFormSection(fields = CARD_INSTRUMENT_FIELDS)))
        val drops =
            mapOf<String, () -> Unit>(
                "a switch" to { draft.switchTo(PayInMethodType.BankAccount, form, method) },
                "a configuration" to { draft.seed(withoutBilling, method) },
            )
        draft.seed(form, method)

        drops.forEach { (name, drop) ->
            val field = if (name == "a switch") PayInField.CardPostalCode else PayInField.BillingPostalCode
            draft.switchTo(PayInMethodType.Card, form, method)
            draft.enter(field, "94107")
            PayInFormPostalCode().tell(field, draft.filling, "94107") {}
            val before = draft.filling
            draft.seed(form, method)
            draft.enter(PayInField.CardNumber, "4111111111111111")
            assertSame(name, before, draft.filling)

            drop()

            assertNull(name, draft.typed[field])
            assertNotSame(name, before, draft.filling)
        }
    }

    @Test
    fun theValuesAreGoneBeforeTheNextFillingStarts() {
        // A reader between the two writes takes a value still held under the new filling for one typed since.
        listOf<(PayInFormDraft) -> Unit>({ it.clearAfter(succeeded = true) }, { it.clearEntries() }).forEach { empty ->
            val draft = PayInFormDraft()
            draft.enter(PayInField.CardPostalCode, "94107")
            val before = draft.filling
            val heldUnderTheNext = mutableListOf<Int>()

            val observer =
                Snapshot.registerGlobalWriteObserver {
                    if (draft.filling !== before) heldUnderTheNext += draft.typed.size
                }
            try {
                empty(draft)
            } finally {
                observer.dispose()
            }

            assertTrue("no write was seen under the next filling", heldUnderTheNext.isNotEmpty())
            assertEquals(listOf(0), heldUnderTheNext.distinct())
        }
    }

    @Test
    fun aFailureMessageIsDrawnOnlyOnTheOperationThatFailed() {
        // A host switching a declined payment's form to a save would otherwise show a save failure that never ran.
        val payment = PayInFailureNotice(PayabliErrorCategory.DECLINED, savesMethod = false)

        assertEquals(PayabliErrorCategory.DECLINED, payment.categoryOn(savesMethod = false))
        assertNull(payment.categoryOn(savesMethod = true))
        assertNull(
            PayInFailureNotice(PayabliErrorCategory.DECLINED, savesMethod = true).categoryOn(savesMethod = false),
        )
    }

    @Test
    fun clearingTakesEverythingAndStartsTheFormAgainAfterwards() {
        draft.seed(configuration, method)
        draft.switchTo(PayInMethodType.BankAccount, configuration, method)
        draft.enter(PayInField.AccountHolder, "Ada Lovelace")
        draft.submissionPending = true
        draft.failureNotice = PayInFailureNotice(PayabliErrorCategory.DECLINED, savesMethod = false)

        draft.clear()
        assertTrue(draft.typed.isEmpty())
        assertFalse(draft.submissionPending)
        assertNull(draft.failureNotice)

        // Seeded again with the configuration it was started from: a clear that kept it would skip the start.
        draft.enter(PayInField.AccountHolder, "Ada Lovelace")
        draft.seed(configuration, method)
        assertTrue("a cleared draft was not started again", draft.typed.isEmpty())
    }

    private fun cardWithBillingEmail(): List<PayInFormSection> =
        PayInFormConfiguration.defaultCardSections().map { section ->
            if (section.style ==
                PayInSectionStyle.Inputs
            ) {
                section.copy(fields = section.fields + PayInField.BillingEmail)
            } else {
                section
            }
        }

    @Test
    fun theFormThatSubmittedIsHandedItsOutcomeWhileItIsDrawnElsewhere() {
        val submitted = Form(onScreen = true)
        val draft = PayInFormDraft().apply { submitter = submitted }

        assertTrue(draft.outcomeIsFor(submitted))
        assertFalse(draft.outcomeIsFor(Form(onScreen = true)))
    }

    @Test
    fun anotherFormDrawingTheDraftIsHandedTheOutcomeOnceTheFormThatSubmittedIsGone() {
        val draft = PayInFormDraft().apply { submitter = Form(onScreen = false) }

        assertTrue(draft.outcomeIsFor(Form(onScreen = true)))
    }

    private class Form(
        override val onScreen: Boolean,
    ) : PayInFormSubmitter

    private fun withBillingEmail(): List<PayInFormSection> =
        listOf(
            PayInFormSection(
                fields =
                    listOf(
                        PayInField.AccountHolder,
                        PayInField.RoutingNumber,
                        PayInField.AccountNumber,
                        PayInField.AccountType,
                        PayInField.BillingEmail,
                    ),
            ),
        )
}
