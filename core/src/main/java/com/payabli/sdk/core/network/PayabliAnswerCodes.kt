package com.payabli.sdk.core.network

import androidx.annotation.RestrictTo
import com.payabli.sdk.core.model.PayabliErrorType
import java.net.HttpURLConnection.HTTP_UNAUTHORIZED

/**
 * The service codes a payment's answer is read by before its status: those that refuse the payer, and those that
 * leave the payment's outcome open. The status carrying them differs between environments, so the code decides.
 *
 * At 401 each one is the service's answer about the payment, not a refused token, so a request declares them to
 * the transport as [PayabliRequest.isCallerRefusal] and [PayabliRequest.isOpenOutcome].
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public object PayabliAnswerCodes {
    /**
     * The payer refusal [response] names, whatever its status: a decline, or a fraud block.
     *
     * @param response the answered request.
     * @return the code, or null when the body names no payer refusal.
     */
    public fun payerRefusalCode(response: PayabliResponse): String? =
        codeOf(response)?.takeIf { it.startsWith(DECLINE_PREFIX) || it in FRAUD_BLOCK_CODES }

    /**
     * Whether a 401 refuses the payer, which a token refresh cannot fix and a replay would send again.
     *
     * @param response the answered request.
     * @return true for a 401 whose body names a payer refusal; false otherwise.
     */
    public fun isPayerRefusal(response: PayabliResponse): Boolean =
        response.statusCode == HTTP_UNAUTHORIZED && payerRefusalCode(response) != null

    /**
     * The type the open outcome [response] names lands as, whatever its status.
     *
     * @param response the answered request.
     * @return [PayabliErrorType.UNKNOWN] or [PayabliErrorType.SERVER_ERROR], or null when the body names no code that
     *   leaves the outcome open.
     */
    public fun openOutcomeType(response: PayabliResponse): PayabliErrorType? = OPEN_OUTCOME_CODES[codeOf(response)]

    /**
     * Whether a 401 was written after the processor answered, so the payment may have gone through and a token
     * refresh would only send it again.
     *
     * @param response the answered request.
     * @return true for a 401 whose body names a code that leaves the outcome open; false otherwise.
     */
    public fun isOpenOutcome(response: PayabliResponse): Boolean =
        response.statusCode == HTTP_UNAUTHORIZED && openOutcomeType(response) != null

    private fun codeOf(response: PayabliResponse): String? =
        PayabliJson.decodeOrNull(PayabliHttpErrors.ServiceCode.serializer(), response.bodyAsText())?.rawCode
}

private val OPEN_OUTCOME_CODES: Map<String, PayabliErrorType> =
    mapOf(
        "E9060" to PayabliErrorType.UNKNOWN,
        "E9999" to PayabliErrorType.SERVER_ERROR,
    )

private const val DECLINE_PREFIX = "D"

private val FRAUD_BLOCK_CODES: Set<String> = setOf("E9005", "E9051")
