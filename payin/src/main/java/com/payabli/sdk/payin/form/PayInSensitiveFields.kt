package com.payabli.sdk.payin.form

/**
 * Which fields a form empties once a sent submission is refused; a success empties every field. A value, so a test
 * pins the list and a field added to the form has to be classified first.
 */
internal object PayInSensitiveFields {
    /**
     * The instrument, and nothing that identifies the payer, who retries without typing that again. The routing
     * number is here although it is published: it is half of what charges the account.
     */
    val CLEARED_ON_OUTCOME: Set<PayInField> =
        setOf(
            PayInField.CardNumber,
            PayInField.CardExpiration,
            PayInField.CardSecurityCode,
            PayInField.RoutingNumber,
            PayInField.AccountNumber,
        )
}

/**
 * Of the errors the service sent back about individual fields, the ones whose box [method] still
 * draws. Switching instrument does not clear that: a field both instruments ask for keeps the value
 * and the objection, and an error about a field the new instrument does not draw is dropped.
 *
 * @param errors the service's field errors, kept from the refused submission.
 * @param method the instrument the form now draws.
 * @return the errors whose boxes [method] still draws.
 */
internal fun PayInFormConfiguration.rejectedFieldsOnScreen(
    errors: Map<PayInField, PayInFieldError>,
    method: PayInMethodType,
): Map<PayInField, PayInFieldError> = errors.filterKeys { it in inputFieldsFor(method) }
