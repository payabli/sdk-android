package com.payabli.sdk.payin.form

import com.payabli.sdk.payin.model.ExpiryValue

/**
 * The postal code the host was last given. It is the form's and outlives the flow it was typed for, so a form handed
 * another flow still knows what the host holds. [toString] names no code.
 */
internal class PayInFormPostalCode {
    private var told: String? = null

    private var field: PayInField? = null

    private var filling: PayInFormFilling? = null

    private var inDoubt = false

    /**
     * Gives the host [valid] when it differs from the code last given, and null when that code no longer stands. An
     * edit in the same field and filling leaves it standing. Once another form gave something else for the filling it
     * does not stand: an equal code is given again, and null when none is valid.
     *
     * @param field the postal code field of the method on screen, or null when it has none.
     * @param filling the draft's [PayInFormDraft.filling].
     * @param valid the code in [field] when the form would submit it, or null.
     * @param onChanged the host's callback. With none, the code still counts as given.
     */
    fun tell(
        field: PayInField?,
        filling: PayInFormFilling,
        valid: String?,
        onChanged: ((String?) -> Unit)?,
    ) {
        val stands = !inDoubt && filling.agreesWith(told)
        if (valid == null && stands && isLastToldFrom(field, filling)) return
        this.field = field
        this.filling = filling
        inDoubt = false
        if (valid == null && told == null) return
        filling.given(field, valid)
        if (valid == told && stands) return
        told = valid
        onChanged?.invoke(valid)
    }

    /**
     * Whether the next [tell] gives another valid code, or null for a code whose field or filling went. What it gives
     * only because of doubt, an equal code or null, isn't counted: nothing has to make that call, so a tap waiting for
     * it could wait for good.
     *
     * @param field the postal code field of the method on screen, or null when it has none.
     * @param filling the draft's [PayInFormDraft.filling].
     * @param valid the code in [field] when the form would submit it, or null.
     * @return true when the code, or the field or filling of one that is gone, changed; false otherwise, in doubt too.
     */
    fun hasYetToGive(
        field: PayInField?,
        filling: PayInFormFilling,
        valid: String?,
    ): Boolean = valid != told && (valid != null || !isLastToldFrom(field, filling))

    /**
     * Whether the last [tell] was for this field and filling, so a code missing from it now is the payer's edit.
     *
     * @param field the postal code field of the method on screen, or null when it has none.
     * @param filling the draft's filling.
     * @return true when both are the last ones told from; false otherwise.
     */
    private fun isLastToldFrom(
        field: PayInField?,
        filling: PayInFormFilling,
    ): Boolean = field == this.field && filling === this.filling

    /**
     * Records that another form may have taken this memory over, so the host of the one that has it now may hold
     * something else. The next [tell] then gives a valid code even when it is equal. With none valid it gives null, and
     * only when this memory gave a code.
     */
    fun takenOver() {
        inDoubt = true
    }

    override fun toString(): String = "PayInFormPostalCode(field=$field)"
}

/**
 * One filling of the form, which several forms can show in turn, and what they last gave their host for it. See
 * [PayInFormDraft.filling]. [toString] names no code.
 */
internal class PayInFormFilling {
    private var isGiven = false

    private var last: String? = null

    private val fields = mutableSetOf<PayInField>()

    /**
     * Records what a form showing this filling gave, or found its host already holds.
     *
     * @param field the postal code field it is from, or null for none.
     * @param code the code, or null when the one given before no longer stands.
     */
    fun given(
        field: PayInField?,
        code: String?,
    ) {
        isGiven = true
        // Only the fields of the code that stands count: a box holding an older one can go without ending it.
        if (code != last) fields.clear()
        last = code
        if (field != null && code != null) fields += field
    }

    /**
     * Whether a form that gave [code] last is still right about what its host holds.
     *
     * @param code what the form gave last, or null.
     * @return true when nothing was given for this filling, or [code] was the last; false otherwise.
     */
    fun agreesWith(code: String?): Boolean = !isGiven || last == code

    /**
     * Whether a code was given from one of [dropped].
     *
     * @param dropped fields whose values are gone.
     * @return true when at least one of them gave a code for this filling; false otherwise.
     */
    fun gaveFrom(dropped: Set<PayInField>): Boolean = dropped.any { it in fields }

    override fun toString(): String = "PayInFormFilling(fields=$fields)"
}

/**
 * The postal code field [method] asks for, the card's or the bank account's own.
 *
 * @param method the method on screen.
 * @return the field, or null when the form draws no such box for [method].
 */
internal fun PayInFormConfiguration.postalCodeFieldOf(method: PayInMethodType): PayInField? =
    when (method) {
        PayInMethodType.Card -> PayInField.CardPostalCode
        PayInMethodType.BankAccount -> PayInField.BillingPostalCode
    }.takeIf { it in inputFieldsFor(method) }

/**
 * The payer's code in [field], once it passes the field's own check. That check takes five digits and nothing around
 * them, so the code is what the request sends.
 *
 * @param field the field to read, or null for none.
 * @param typed what the payer has typed.
 * @return the code, or null when there is no field or its value doesn't pass.
 */
@JvmSynthetic
internal fun PayInFormConfiguration.validPostalCode(
    field: PayInField?,
    typed: Map<PayInField, String>,
): String? = field?.let { typed[it] }?.takeIf { it.isNotBlank() && accepts(field, it, at = null) }

/**
 * Whether the form would submit [value] in [field].
 *
 * @param field the field asked about.
 * @param value what the payer has typed in it.
 * @param at the date an expiry is checked against, or null to leave that check out.
 * @return true when the value is neither missing nor wrong; false otherwise.
 */
internal fun PayInFormConfiguration.accepts(
    field: PayInField,
    value: String,
    at: ExpiryValue?,
): Boolean =
    !(isRequired(field) && PayInFieldRules.missing(field, value)) && PayInFieldRules.error(field, value, at) == null
