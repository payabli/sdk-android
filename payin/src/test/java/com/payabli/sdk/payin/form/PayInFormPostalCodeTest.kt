package com.payabli.sdk.payin.form

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the host is given for each reading of the form, against what it was last given. */
class PayInFormPostalCodeTest {
    private val postalCode = PayInFormPostalCode()

    private val heard = mutableListOf<String?>()

    private val filling = PayInFormFilling()

    private val refilled = PayInFormFilling()

    @Test
    fun aFormWithNoValidCodeOpensSilently() {
        tell(CARD, filling, null)
        tell(null, filling, null)
        assertHeard()

        tell(CARD, filling, A)
        assertHeard(A)
    }

    @Test
    fun aValidCodeIsGivenOnce() {
        tell(CARD, filling, A)
        tell(CARD, filling, A)

        assertHeard(A)
    }

    @Test
    fun anotherValidCodeIsGiven() {
        tell(CARD, filling, A)
        tell(CARD, filling, B)

        assertHeard(A, B)
    }

    @Test
    fun erasingTheCodeAndTypingItAgainGivesNothing() {
        tell(CARD, filling, A)
        tell(CARD, filling, null)
        tell(CARD, filling, A)
        assertHeard(A)

        tell(CARD, filling, null)
        tell(CARD, filling, B)
        assertHeard(A, B)
    }

    @Test
    fun aMethodWithNoPostalCodeFieldGivesNullOnceAndTheSameCodeIsGivenAgain() {
        tell(CARD, filling, A)
        tell(null, filling, null)
        tell(null, filling, null)
        tell(CARD, filling, null)
        assertHeard(A, null)

        tell(CARD, filling, A)
        assertHeard(A, null, A)
    }

    @Test
    fun aMethodWhoseFieldHoldsNoValidCodeGivesNullOnce() {
        tell(CARD, filling, A)
        tell(BANK, filling, null)
        tell(BANK, filling, null)
        assertHeard(A, null)

        tell(BANK, filling, A)
        assertHeard(A, null, A)
    }

    @Test
    fun aMethodWhoseFieldHoldsAnotherValidCodeGivesIt() {
        tell(CARD, filling, A)
        tell(BANK, filling, B)

        assertHeard(A, B)
    }

    @Test
    fun aMethodWhoseFieldHoldsTheSameCodeGivesNothingAndTheCodeIsNowThatFields() {
        tell(CARD, filling, A)
        tell(BANK, filling, A)
        tell(BANK, filling, null)
        assertHeard(A)

        tell(CARD, filling, null)
        assertHeard(A, null)
    }

    @Test
    fun aCodeErasedBeforeTheMethodChangedStillGivesNull() {
        tell(CARD, filling, A)
        tell(CARD, filling, null)
        tell(BANK, filling, null)

        assertHeard(A, null)
    }

    @Test
    fun aFormThatEmptiedItselfGivesNullOnceAndTheSameCodeIsGivenAgain() {
        tell(CARD, filling, A)
        tell(CARD, refilled, null)
        tell(CARD, refilled, null)
        assertHeard(A, null)

        tell(CARD, refilled, A)
        assertHeard(A, null, A)
    }

    @Test
    fun aFormThatEmptiedItselfAndHoldsTheSameCodeGivesNothingAndTheCodeIsNowThatFillings() {
        tell(CARD, filling, A)
        tell(CARD, refilled, A)
        tell(CARD, refilled, null)
        assertHeard(A)

        tell(CARD, PayInFormFilling(), null)
        assertHeard(A, null)
    }

    @Test
    fun withNoCallbackTheCodeStillCountsAsGiven() {
        postalCode.tell(CARD, filling, A, null)
        tell(CARD, filling, A)
        assertHeard()

        postalCode.tell(CARD, refilled, null, null)
        tell(CARD, refilled, A)
        assertHeard(A)
    }

    @Test
    fun aCallbackThatThrowsWasStillGivenTheCode() {
        runCatching { postalCode.tell(CARD, filling, A) { error("the host's own") } }
        tell(CARD, filling, A)
        assertHeard()

        tell(CARD, filling, B)
        assertHeard(B)
    }

    @Test
    fun aCodeAnotherFormReplacedIsGivenAgain() {
        tell(CARD, filling, A)
        tellFromAnotherForm(B)
        tellFromAnotherForm(null)

        tell(CARD, filling, A)
        tell(CARD, filling, A)

        assertHeard(A, B, A)
    }

    @Test
    fun aCodeAnotherFormReplacedAndThePayerErasedGivesNullOnceAndIsGivenAgain() {
        tell(CARD, filling, A)
        tellFromAnotherForm(B)

        tell(CARD, filling, null)
        tell(CARD, filling, null)
        assertHeard(A, B, null)

        tell(CARD, filling, A)
        assertHeard(A, B, null, A)
    }

    @Test
    fun aFormThatGaveNothingGivesNoNullForWhatAnotherGave() {
        tellFromAnotherForm(B)
        tell(CARD, filling, null)
        assertHeard(B)

        tell(CARD, filling, A)
        assertHeard(B, A)
    }

    @Test
    fun aCodeAnotherFormGaveLastTooIsNotGivenAgain() {
        tell(CARD, filling, A)
        tellFromAnotherForm(B)
        tellFromAnotherForm(A)

        tell(CARD, filling, A)
        tell(CARD, filling, null)
        assertHeard(A, B, A)

        tell(CARD, filling, B)
        assertHeard(A, B, A, B)
    }

    @Test
    fun whatAnotherFormGivesForAnotherFillingLeavesThisOnesCodeStanding() {
        tell(CARD, filling, A)
        tellFromAnotherForm(B)
        tellFromAnotherForm(A)
        tell(CARD, filling, A)
        another.tell(CARD, refilled, B) { heard += it }

        tell(CARD, filling, null)
        tell(CARD, filling, A)

        assertHeard(A, B, A, B)
    }

    @Test
    fun twoFormsInTurnEachGiveWhatTheOtherReplaced() {
        tell(CARD, filling, A)
        tellFromAnotherForm(B)
        tell(CARD, filling, A)
        tellFromAnotherForm(B)

        assertHeard(A, B, A, B)
    }

    @Test
    fun whatAnotherFormGaveForThisFillingCountsWhateverItGivesForAnother() {
        tell(CARD, filling, A)
        tellFromAnotherForm(B)
        another.tell(CARD, refilled, A) { heard += it }

        tell(CARD, filling, A)

        assertHeard(A, B, A, A)
    }

    @Test
    fun aCodeAnotherFormDroppedByDrawingNoBoxForItGivesNullOnReturn() {
        val form = form(card = CARD_INSTRUMENT_FIELDS, bank = BANK_INSTRUMENT_FIELDS + BANK)
        val onBank = PayInFormMethod()
        val draft = PayInFormDraft().apply { seed(form, onBank) }
        draft.switchTo(PayInMethodType.BankAccount, form, onBank)
        draft.enter(BANK, A)
        tell(BANK, draft.filling, form.validPostalCode(BANK, draft.typed))

        draft.seed(form, PayInFormMethod())
        another.tell(CARD, draft.filling, form.validPostalCode(CARD, draft.typed)) { heard += it }
        assertHeard(A)

        draft.seed(form, onBank)
        repeat(2) { tell(BANK, draft.filling, form.validPostalCode(BANK, draft.typed)) }
        assertHeard(A, null)
    }

    @Test
    fun aCodeHeldFromTheFieldBeforeGivesNullOnceAnotherFormDropsIt() {
        val form = form(card = CARD_INSTRUMENT_FIELDS, bank = BANK_INSTRUMENT_FIELDS + BANK)
        val method = PayInFormMethod()
        val draft = PayInFormDraft().apply { seed(form, method) }
        draft.enter(CARD, A)
        tell(CARD, draft.filling, form.validPostalCode(CARD, draft.typed))
        draft.switchTo(PayInMethodType.BankAccount, form, method)
        draft.enter(BANK, A)
        tell(BANK, draft.filling, form.validPostalCode(BANK, draft.typed))
        assertHeard(A)

        draft.seed(form, PayInFormMethod())
        draft.seed(form, method)
        tell(BANK, draft.filling, form.validPostalCode(BANK, draft.typed))

        assertHeard(A, null)
    }

    @Test
    fun droppingAnotherFieldsCodeLeavesTheOneBeingEditedStanding() {
        val form = form(card = CARD_INSTRUMENT_FIELDS + BANK, bank = BANK_INSTRUMENT_FIELDS + BANK)
        val method = PayInFormMethod()
        val draft = PayInFormDraft().apply { seed(form, method) }
        draft.enter(BANK, B)
        draft.enter(CARD, A)
        tell(CARD, draft.filling, form.validPostalCode(CARD, draft.typed))
        draft.enter(CARD, "100")

        val withoutBilling = form(card = CARD_INSTRUMENT_FIELDS, bank = BANK_INSTRUMENT_FIELDS)
        draft.seed(withoutBilling, method)
        tell(CARD, draft.filling, withoutBilling.validPostalCode(CARD, draft.typed))

        assertNull(draft.typed[BANK])
        assertHeard(A)
    }

    @Test
    fun droppingACodeNoLongerStandingLeavesTheOneBeingEditedStanding() {
        val form = form(card = CARD_INSTRUMENT_FIELDS + BANK, bank = BANK_INSTRUMENT_FIELDS + BANK)
        val method = PayInFormMethod()
        val draft = PayInFormDraft().apply { seed(form, method) }
        draft.switchTo(PayInMethodType.BankAccount, form, method)
        draft.enter(BANK, B)
        tell(BANK, draft.filling, form.validPostalCode(BANK, draft.typed))
        draft.switchTo(PayInMethodType.Card, form, method)
        tell(CARD, draft.filling, form.validPostalCode(CARD, draft.typed))
        draft.enter(CARD, A)
        tell(CARD, draft.filling, form.validPostalCode(CARD, draft.typed))
        draft.enter(CARD, "100")

        val withoutBilling = form(card = CARD_INSTRUMENT_FIELDS, bank = BANK_INSTRUMENT_FIELDS)
        draft.seed(withoutBilling, method)
        tell(CARD, draft.filling, withoutBilling.validPostalCode(CARD, draft.typed))

        assertNull(draft.typed[BANK])
        assertHeard(B, null, A)
    }

    @Test
    fun aTakenOverMemoryGivesAnEqualCodeOnceMore() {
        tell(CARD, filling, A)
        postalCode.takenOver()

        tell(CARD, refilled, A)
        tell(CARD, refilled, A)

        assertHeard(A, A)
    }

    @Test
    fun aTakenOverMemoryWithNoValidCodeGivesNullOnce() {
        tell(CARD, filling, A)
        postalCode.takenOver()

        tell(CARD, filling, null)
        tell(CARD, filling, null)

        assertHeard(A, null)
    }

    @Test
    fun aSwitchThereAndBackThatDroppedTheCodeGivesNull() {
        val form = form(card = CARD_INSTRUMENT_FIELDS, bank = BANK_INSTRUMENT_FIELDS + BANK)
        val method = PayInFormMethod()
        val draft = PayInFormDraft().apply { seed(form, method) }
        draft.enter(CARD, A)
        tell(CARD, draft.filling, form.validPostalCode(CARD, draft.typed))

        draft.switchTo(PayInMethodType.BankAccount, form, method)
        draft.switchTo(PayInMethodType.Card, form, method)
        tell(CARD, draft.filling, form.validPostalCode(CARD, draft.typed))

        assertHeard(A, null)
    }

    @Test
    fun aSwitchGivesOneNullAndASharedCodeOnce() {
        val form = form(card = CARD_INSTRUMENT_FIELDS + BANK, bank = BANK_INSTRUMENT_FIELDS + BANK)
        val method = PayInFormMethod()
        val draft = PayInFormDraft().apply { seed(form, method) }
        draft.enter(CARD, A)
        draft.enter(BANK, A)
        tell(CARD, draft.filling, form.validPostalCode(CARD, draft.typed))

        draft.switchTo(PayInMethodType.BankAccount, form, method)
        repeat(2) { tell(BANK, draft.filling, form.validPostalCode(BANK, draft.typed)) }
        assertHeard(A)

        draft.switchTo(PayInMethodType.Card, form, method)
        repeat(2) { tell(CARD, draft.filling, form.validPostalCode(CARD, draft.typed)) }
        assertHeard(A, null)
    }

    @Test
    fun theCodeIsNotInTheText() {
        tell(CARD, filling, A)
        assertHeard(A)

        assertEquals("PayInFormPostalCode(field=CardPostalCode)", postalCode.toString())
        assertEquals("PayInFormFilling(fields=[CardPostalCode])", filling.toString())
    }

    @Test
    fun eachMethodHasItsOwnPostalCodeField() {
        val form = form(card = CARD_INSTRUMENT_FIELDS + BANK, bank = BANK_INSTRUMENT_FIELDS + BANK)

        assertEquals(CARD, form.postalCodeFieldOf(PayInMethodType.Card))
        assertEquals(BANK, form.postalCodeFieldOf(PayInMethodType.BankAccount))
    }

    @Test
    fun aMethodWhoseFormDrawsNoPostalCodeFieldHasNone() {
        val form = form(card = CARD_INSTRUMENT_FIELDS + BANK, bank = BANK_INSTRUMENT_FIELDS)

        assertNull(form.postalCodeFieldOf(PayInMethodType.BankAccount))
        assertEquals(CARD, form.postalCodeFieldOf(PayInMethodType.Card))
    }

    @Test
    fun onlyACodeTheFormWouldSubmitIsValid() {
        val form = form(card = CARD_INSTRUMENT_FIELDS, bank = BANK_INSTRUMENT_FIELDS + BANK)
        val refused = listOf("", " ", "1234", "123456", "1234a", "12345 ", " 12345", "12345-6789", "K1A 0B1")

        listOf(CARD, BANK).forEach { field ->
            refused.forEach { assertNull("'$it' in $field", form.validPostalCode(field, mapOf(field to it))) }
            assertEquals(A, form.validPostalCode(field, mapOf(field to A)))
        }
    }

    @Test
    fun aCodeIsReadFromItsOwnFieldOnly() {
        val form = form(card = CARD_INSTRUMENT_FIELDS + BANK, bank = BANK_INSTRUMENT_FIELDS + BANK)
        val typed = mapOf(BANK to B)

        assertNull(form.validPostalCode(CARD, typed))
        assertNull(form.validPostalCode(null, typed))
        assertEquals(B, form.validPostalCode(BANK, typed))
    }

    @Test
    fun aCodeIsYetToBeGivenOnlyWhileItDiffersFromTheLastOneGiven() {
        assertTrue(postalCode.hasYetToGive(CARD, filling, A))
        assertFalse(postalCode.hasYetToGive(CARD, filling, null))

        tell(CARD, filling, A)
        assertFalse(postalCode.hasYetToGive(CARD, filling, A))
        assertTrue(postalCode.hasYetToGive(CARD, filling, B))
    }

    @Test
    fun nullIsYetToBeGivenOnlyOnceTheFieldOrTheFillingOfTheCodeGivenWent() {
        assertFalse(postalCode.hasYetToGive(null, refilled, null))

        tell(CARD, filling, A)
        assertFalse(postalCode.hasYetToGive(CARD, filling, null))
        assertTrue(postalCode.hasYetToGive(null, filling, null))
        assertTrue(postalCode.hasYetToGive(BANK, filling, null))
        assertTrue(postalCode.hasYetToGive(CARD, refilled, null))
    }

    @Test
    fun whatIsGivenOnlyBecauseOfDoubtIsNotYetToBeGiven() {
        tell(CARD, filling, A)
        postalCode.takenOver()

        assertFalse(postalCode.hasYetToGive(CARD, filling, A))
        assertFalse(postalCode.hasYetToGive(CARD, filling, null))
        tell(CARD, filling, null)
        assertHeard(A, null)
    }

    @Test
    fun nothingIsYetToBeGivenOnceTheSameReadingWasTold() {
        val readings =
            listOf(CARD, BANK, null).flatMap { field ->
                listOf(filling, refilled).flatMap { filling ->
                    listOf(A, B, null).filter { it == null || field != null }.map { Triple(field, filling, it) }
                }
            }
        var pending = 0

        readings.forEach { first ->
            readings.forEach { second ->
                readings.forEach { third ->
                    listOf(false, true).forEach { takenOver ->
                        val fresh = PayInFormPostalCode()
                        listOf(first, second, third).forEach { (field, filling, valid) ->
                            if (takenOver) fresh.takenOver()
                            if (fresh.hasYetToGive(field, filling, valid)) pending++
                            fresh.tell(field, filling, valid, null)
                            assertFalse("$field $valid", fresh.hasYetToGive(field, filling, valid))
                        }
                    }
                }
            }
        }

        assertTrue("no reading was ever pending", pending > 0)
    }

    private fun form(
        card: List<PayInField>,
        bank: List<PayInField>,
    ) = PayInFormConfiguration(
        cardSections = listOf(PayInFormSection(fields = card)),
        bankSections = listOf(PayInFormSection(fields = bank)),
    )

    private fun tell(
        field: PayInField?,
        filling: PayInFormFilling,
        valid: String?,
    ) = postalCode.tell(field, filling, valid) { heard += it }

    private val another = PayInFormPostalCode()

    private fun tellFromAnotherForm(valid: String?) = another.tell(CARD, filling, valid) { heard += it }

    private fun assertHeard(vararg codes: String?) = assertEquals(codes.toList(), heard)

    private companion object {
        val CARD = PayInField.CardPostalCode
        val BANK = PayInField.BillingPostalCode
        const val A = "94107"
        const val B = "10001"
    }
}
