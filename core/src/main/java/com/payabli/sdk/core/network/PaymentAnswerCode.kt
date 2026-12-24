package com.payabli.sdk.core.network

import androidx.annotation.RestrictTo
import com.payabli.sdk.core.model.PayabliErrorType
import java.net.HttpURLConnection.HTTP_UNAUTHORIZED

/**
 * What a service code says about a payment before the answer's status is read. An answer naming neither case is
 * read by its status.
 *
 * @property code the code exactly as the service wrote it.
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public sealed class PaymentAnswerCode(
    public val code: String,
) {
    /** The payer is refused: a decline, or a fraud block. */
    public class PayerRefused internal constructor(
        code: String,
    ) : PaymentAnswerCode(code)

    /**
     * The payment may have gone through.
     *
     * @property type the type a caller receives.
     */
    public class OutcomeOpen internal constructor(
        code: String,
        public val type: PayabliErrorType,
    ) : PaymentAnswerCode(code)

    public companion object {
        /**
         * Reads the code an answer's body names, whatever its status.
         *
         * @param response the answer to a payment request.
         * @return what the code decides, or null when the body names no code or one that decides nothing.
         */
        public fun of(response: PayabliResponse): PaymentAnswerCode? {
            val code =
                PayabliJson.decodeOrNull(PayabliHttpErrors.ServiceCode.serializer(), response.bodyAsText())?.rawCode
                    ?: return null
            if (isDecline(code)) return PayerRefused(code)
            return when (code) {
                "E9005", "E9051" -> PayerRefused(code)
                "E9060" -> OutcomeOpen(code, PayabliErrorType.UNKNOWN)
                "E9999" -> OutcomeOpen(code, PayabliErrorType.SERVER_ERROR)
                else -> null
            }
        }

        /**
         * Whether a code is one of the approvals, which all start with `A`.
         *
         * @param code the code exactly as the service wrote it.
         * @return true for an approval; false otherwise.
         */
        public fun isApproval(code: String): Boolean = code.startsWith("A")

        /**
         * Whether a code is one of the declines, which all start with `D`.
         *
         * @param code the code exactly as the service wrote it.
         * @return true for a decline; false otherwise.
         */
        public fun isDecline(code: String): Boolean = code.startsWith("D")

        /**
         * Whether a 401 refuses the payer. A token refresh cannot fix it, and a replay would send the payment again.
         *
         * @param response the answered request.
         * @return true for a 401 whose code refuses the payer; false otherwise.
         */
        public fun isPayerRefusalAnswered401(response: PayabliResponse): Boolean =
            response.statusCode == HTTP_UNAUTHORIZED && of(response) is PayerRefused

        /**
         * Whether a 401 leaves the payment's outcome open. A token refresh cannot settle it, and a replay would send
         * the payment again.
         *
         * @param response the answered request.
         * @return true for a 401 whose code leaves the outcome open; false otherwise.
         */
        public fun isOpenOutcomeAnswered401(response: PayabliResponse): Boolean =
            response.statusCode == HTTP_UNAUTHORIZED && of(response) is OutcomeOpen
    }
}
