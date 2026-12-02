package com.payabli.sdk.taptopay.network

import com.payabli.sdk.core.logging.LogCategory
import com.payabli.sdk.core.logging.LogField
import com.payabli.sdk.core.logging.LoggerRegistry
import com.payabli.sdk.core.logging.SdkLogger
import com.payabli.sdk.core.logging.debug
import com.payabli.sdk.core.logging.warn
import com.payabli.sdk.core.model.PayabliErrorType
import com.payabli.sdk.core.model.PayabliException
import com.payabli.sdk.core.model.PayabliGenericException
import com.payabli.sdk.core.model.PayabliValidationException
import com.payabli.sdk.core.network.HttpMethod
import com.payabli.sdk.core.network.PayabliHttpErrors
import com.payabli.sdk.core.network.PayabliJson
import com.payabli.sdk.core.network.PayabliRequest
import com.payabli.sdk.core.network.PayabliResponse
import com.payabli.sdk.core.network.PayabliTransport
import com.payabli.sdk.core.network.PayabliV2Envelope
import com.payabli.sdk.core.network.Retry
import com.payabli.sdk.core.network.RetryPolicy
import com.payabli.sdk.taptopay.model.TapToPayCustomerData
import com.payabli.sdk.taptopay.model.TapToPayInvoiceData
import com.payabli.sdk.taptopay.model.TapToPayPaymentDetails
import com.payabli.sdk.taptopay.provider.CardReadResult
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.HttpURLConnection
import java.net.HttpURLConnection.HTTP_CONFLICT
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import java.util.Locale

/**
 * The two MoneyIn calls a card-present charge is bracketed by.
 *
 * A tap is opened at Payabli before the card is read and closed after it. Between those two the reader
 * charges its own processor directly, so nothing in the middle passes through here.
 *
 * Takes a transport, so the bearer, the one 401 recovery and the replay rule all belong to the session's
 * authenticated transport. No access-token callback: one token path, and one place for a credential to be
 * wrong.
 *
 * **Stateless.** It holds no entry point, caches nothing and sequences nothing. Whoever owns the charge owns
 * the order of the calls.
 *
 * **The two routes are retried differently, and the rule is per route.** [initiate] sends an idempotency key
 * naming the attempt. A repeat under one key is refused and answers with no identifier, measured against a
 * live paypoint, so it does not open a second transaction. **It holds only while the service still
 * recognises the key**, and a repeat past that opens a transaction exactly as a first send would.
 * `ChargeKeyStore` holds the key and decides when to stop resending it; this client mints none and
 * reserves none, sending whatever it is handed. [initiate] is never retried here
 * either way: a refused repeat leaves nothing to carry on with, so only the caller holding the key decides
 * whether to send one. Closing is repeatable, so [update] is.
 *
 * **Neither call sees a card.** The reader charges its processor itself and answers with that processor's
 * response, which [update] forwards to Payabli unread. No Payabli code holds a key that could open it.
 */
internal class TTPTransactionClient(
    private val transport: PayabliTransport,
    private val logger: SdkLogger = LoggerRegistry.of(LogCategory.TAP_TO_PAY),
    private val retryPolicy: RetryPolicy = RetryPolicy(),
) {
    /**
     * Opens a transaction and returns the identifier the rest of the charge is keyed by.
     *
     * Nothing is charged here and no card has been read yet, so a failure at this point is the safe one:
     * the charge has not started and there is nothing to reconcile.
     *
     * [deviceId] has to be the identifier registration returned for this handset. It is what ties the
     * charge to this reader, and the identifier that comes back is what the rest of the charge is keyed by,
     * so the two travel together or neither means anything.
     *
     * [idempotencyKey] names the attempt, and it is required rather than defaulted so that a caller cannot
     * open a transaction without one by leaving an argument off. Two calls under one key are one attempt;
     * two attempts need two keys. Which of those a caller means is the caller's to know, so the key is
     * reserved above this and never minted here.
     */
    suspend fun initiate(
        entryPoint: String,
        deviceId: String,
        paymentDetails: TapToPayPaymentDetails,
        idempotencyKey: String,
        customer: TapToPayCustomerData,
        invoice: TapToPayInvoiceData = TapToPayInvoiceData(),
        orderDescription: String? = null,
    ): String {
        require(entryPoint.isNotBlank()) { "entryPoint is required" }
        require(deviceId.isNotBlank()) { "deviceId is required: the device has to be registered before it charges" }
        requireUsableKey(idempotencyKey)

        val body =
            InitiateBody(
                entryPoint = entryPoint.trim(),
                // Always written, empty where the caller named nothing, which is the shipping wire format.
                orderDescription = orderDescription.trimOrNull().orEmpty(),
                paymentDetails = paymentDetails.toBody(),
                paymentMethod = InitiatePaymentMethodBody(method = PAYMENT_METHOD_DEVICE, device = deviceId.trim()),
                customerData = customer.toBody(),
                invoiceData = invoice.toBody(),
            )
        val request =
            PayabliRequest.json(
                method = HttpMethod.POST,
                path = TTPRoutes.INITIATE,
                body = body,
                bodySerializer = InitiateBody.serializer(),
                route = TTPRoutes.INITIATE,
                headers = mapOf(PayabliRequest.IDEMPOTENCY_KEY_HEADER to idempotencyKey),
                isCallerRefusal = ::isFraudBlock,
                isOpenOutcome = ::isOpenOutcome,
            )
        val response = transport.execute(request)
        fraudBlockCode(response)?.let { code ->
            logger.warn(
                LogField.safe("event", "ttp_transaction_not_approved"),
                LogField.safe("route", TTPRoutes.INITIATE),
                LogField.safe("statusCode", response.statusCode),
                LogField.safe("errorCode", code),
            ) { "fraud control blocked the payer" }
            throw TTPTransactionException.Refused(code, stringField(response, "reason"), response.statusCode)
        }
        openOutcomeOf(response)?.let { failure ->
            logger.warn(
                LogField.safe("event", "ttp_transaction_not_approved"),
                LogField.safe("route", TTPRoutes.INITIATE),
                LogField.safe("statusCode", response.statusCode),
                LogField.safe("errorCode", failure.code),
            ) { "the service left the payment's outcome open" }
            throw failure
        }
        return read(TTPRoutes.INITIATE, response).paymentTransId
    }

    /**
     * Closes the transaction with what the reader's processor answered.
     *
     * The outcome the payer saw was decided at the reader, so this call closes the transaction rather than
     * deciding it. [paymentTransId] is the only part it has to get right; the body travels for the record.
     */
    suspend fun update(
        paymentTransId: String,
        result: CardReadResult,
    ) = send(
        paymentTransId,
        PayabliJson.format.encodeToString(JsonObject.serializer(), updateSuccessBody(result)),
    )

    /**
     * Closes the transaction after a tap that never completed.
     *
     * Sent so an opened transaction is not left standing. [description] is a record rather than a result:
     * a card that was never read has no outcome anywhere, and nothing about the close depends on the text.
     */
    suspend fun updateAfterFailedRead(
        paymentTransId: String,
        description: String,
    ) = send(
        paymentTransId,
        PayabliJson.format.encodeToString(
            UpdateFailureBody.serializer(),
            UpdateFailureBody(
                UpdateErrorDetail(
                    title = NFC_FAILURE_TITLE,
                    description = description,
                    failureReason = NFC_FAILURE_REASON,
                ),
            ),
        ),
    )

    /**
     * Closes a transaction this SDK holds no reader answer for.
     *
     * The body claims no outcome, because nothing here knows one.
     *
     * @param paymentTransId the transaction to close.
     */
    suspend fun close(paymentTransId: String) = send(paymentTransId, NO_OUTCOME_BODY)

    /**
     * The closes' shared `PATCH` carrying [body], retried. **Any 2xx is success and the response is not
     * decoded:** the reader decided the outcome, and decoding it would invite a caller to read a lag as a
     * different payment.
     */
    private suspend fun send(
        paymentTransId: String,
        body: String,
    ) {
        require(paymentTransId.isNotBlank()) { "paymentTransId is required" }
        val encoded = body.toByteArray(Charsets.UTF_8)
        Retry.run(route = TTPRoutes.UPDATE, policy = retryPolicy, logger = logger) {
            val response =
                transport.execute(
                    PayabliRequest(
                        method = HttpMethod.PATCH,
                        path = TTPRoutes.update(paymentTransId),
                        route = TTPRoutes.UPDATE,
                        headers = mapOf(CONTENT_TYPE to APPLICATION_JSON),
                        body = encoded,
                    ),
                )
            failureFor(TTPRoutes.UPDATE, response, notPermittedOrNull(response))?.let { throw it }
            logger.debug(
                LogField.safe("event", "ttp_transaction_closed"),
                LogField.safe("route", TTPRoutes.UPDATE),
                LogField.safe("statusCode", response.statusCode),
                LogField.safe("contentLength", encoded.size),
            ) { "the transaction was closed" }
        }
    }

    /**
     * Reads an opening response, in the order the classification depends on.
     *
     * 1. The status first, because a transport failure means what follows is not this service speaking.
     * 2. Then the envelope, because a refusal arrives as a `D`-prefixed code behind a 2xx and skipping this
     *    is how a decline reads as an approval. A success is a 201 as often as a 200, so neither is
     *    asserted.
     * 3. Only then the payload, and an approval carrying none is a failure like any other.
     *
     * **That last check belongs here rather than above.** The success record is written in this function, so
     * a caller rejecting an empty payload afterwards would throw with a call-succeeded record already in the
     * log and no failure beside it, and an incident would read as a success the caller never received.
     */
    private fun read(
        route: String,
        response: PayabliResponse,
    ): InitiatePayload {
        failureFor(route, response)?.let { failure ->
            // A 409 whose body is not a JSON object is the idempotency check refusing the key. Any other 409,
            // such as a refused duplicate sale, stays a conflict.
            throw when {
                failure.isConflict() && !response.bodyAsText().isJsonObject() -> ChargeKeyRefusal()
                failure is PayabliValidationException -> CustomerDataRefusal.of(failure) ?: failure
                else -> failure
            }
        }
        val envelope =
            try {
                PayabliJson.format.decodeFromString(
                    PayabliV2Envelope.serializer(InitiatePayload.serializer()),
                    response.bodyAsText(),
                )
            } catch (failure: SerializationException) {
                // The supertype is not caught: SerializationException extends IllegalArgumentException, so
                // catching that would swallow a programming error raised from inside a serializer.
                throw undecodable(route, response.statusCode, failure)
            }
        if (!envelope.isApproved) {
            logger.warn(
                LogField.safe("event", "ttp_transaction_not_approved"),
                LogField.safe("route", route),
                LogField.safe("statusCode", response.statusCode),
                LogField.safe("errorCode", envelope.code),
            ) { "the service did not approve the transaction" }
            // Only a `D` is the payment being refused. Anything else is the service reporting a problem, and
            // a caller acts on the two differently.
            throw if (envelope.isDeclined) {
                TTPTransactionException.Refused(envelope.code, envelope.reason, response.statusCode)
            } else {
                TTPTransactionException.ServiceRejected(envelope.code, envelope.reason, response.statusCode)
            }
        }
        // Blank counts as absent. The field is required, so kotlinx accepts `""` and the identifier is the
        // one part of an approval this has to get right: a blank one reaches the reader, takes a card, and
        // then fails the closing call's own nonblank check, leaving a processed charge nothing can close.
        //
        // A dot segment counts as absent too, and it is worse than blank: `.` and `..` are unreserved, so
        // percent-encoding leaves them intact and the closing PATCH resolves to a different path than the
        // one it names. That happens after the card has been taken. `PayInValidation.transId` refuses the
        // same two values on the card-not-present side, for the same reason.
        val payload =
            envelope.payload?.takeIf { it.paymentTransId.isUsableTransId() }
                ?: throw undecodable(route, response.statusCode, null)
        logger.debug(
            LogField.safe("event", "ttp_transaction_opened"),
            LogField.safe("route", route),
            LogField.safe("statusCode", response.statusCode),
        ) { "the transaction was opened" }
        return payload
    }

    /**
     * The transport-level reading of a status, or null when there is nothing wrong with it.
     *
     * A 404 is classified before the shared table, because it means something on these two routes that it
     * does not mean anywhere else and the shared table has no way to know that.
     *
     * @param route the route answered, for the log record.
     * @param response the answered request.
     * @param refusal what the route itself reads [response] as, which wins over the shared table.
     * @return the failure, or null when [response] is a success.
     */
    private fun failureFor(
        route: String,
        response: PayabliResponse,
        refusal: PayabliException? = null,
    ): Throwable? {
        val failure =
            when {
                response.statusCode == HTTP_NOT_FOUND ->
                    TTPTransactionException.NotEnabled(PayabliHttpErrors.from(response)?.rawCode)
                refusal != null -> refusal
                else -> PayabliHttpErrors.from(response)
            } ?: return null
        logger.warn(
            LogField.safe("event", "ttp_transaction_call_failed"),
            LogField.safe("route", route),
            LogField.safe("statusCode", response.statusCode),
            // The status alone does not say which failure a retry saw. Both forms are fixed vocabulary: a
            // code from the shared table, or the name of the one failure this route classifies itself.
            LogField.safe("errorCode", (failure as? PayabliException)?.type?.name ?: failure.javaClass.simpleName),
        ) { "the transaction call failed at the transport" }
        return failure
    }

    private fun undecodable(
        route: String,
        statusCode: Int,
        cause: Throwable?,
    ): TTPTransactionException {
        logger.warn(
            LogField.safe("event", "ttp_transaction_undecodable"),
            LogField.safe("route", route),
            LogField.safe("statusCode", statusCode),
        ) { "the transaction response could not be read" }
        return TTPTransactionException.Undecodable(cause, statusCode)
    }

    private companion object {
        const val CONTENT_TYPE = "Content-Type"
        const val APPLICATION_JSON = "application/json"

        /** A space is printable, so the range accepts padding at either end; HTTP would strip it. */
        const val FIRST_PRINTABLE = ' '
        const val LAST_PRINTABLE = '~'

        /**
         * Refuses a key the transport could not send, while the field is still named.
         *
         * `setRequestProperty` raises on an embedded carriage return or newline, which arrives as an
         * argument failure from inside the transport with nothing pointing at the key. Padding is refused
         * with the rest: what is read back from a header is trimmed, so a padded key would not match the
         * one that was stored and the repeat it is meant to name would read as a new attempt.
         *
         * The message never carries the value. A key names one attempt at moving money, and a log is a
         * wider audience than the call that made it.
         */
        fun requireUsableKey(value: String) {
            require(value.isNotBlank()) { "idempotencyKey must not be blank" }
            require(value == value.trim()) { "idempotencyKey must not be padded" }
            require(value.all { it in FIRST_PRINTABLE..LAST_PRINTABLE }) {
                "idempotencyKey must be usable as an HTTP header value"
            }
        }
    }
}

/**
 * Whether this identifier can address one transaction: not blank, and not `.` or `..`, which percent-encoding
 * leaves as they are and which resolve to the collection or its parent.
 */
internal fun String.isUsableTransId(): Boolean {
    val trimmed = trim()
    return trimmed.isNotEmpty() && trimmed != "." && trimmed != ".."
}

/**
 * The service refused the opening's idempotency key because it had already seen it.
 *
 * A conflict like any other until the charge reads it, which tells a resent held key from a new one.
 */
internal class ChargeKeyRefusal : PayabliException(PayabliErrorType.CONFLICT, "Conflict (409)") {
    override val httpStatus: Int get() = HTTP_CONFLICT
}

/**
 * The service refused the customer the opening carried, before any card was read.
 *
 * Classified exactly as the [validation] failure it is: the type, reason and detail are that failure's.
 *
 * @property validation the refusal as the transport read it.
 * @property requiredFields the customer fields the refusal names, empty when it names none.
 */
internal class CustomerDataRefusal(
    val validation: PayabliValidationException,
    val requiredFields: List<String>,
) : PayabliException(PayabliErrorType.VALIDATION_ERROR, validation.reason, validation.detail, validation) {
    override val httpStatus: Int get() = validation.httpStatus

    override val rawCode: String? get() = validation.rawCode

    companion object {
        private const val CODE = "E7020"
        private const val FIELD = "customerData"
        private const val IDENTIFIERS_PREFIX = "Missing customer identifiers: "

        /** The [TapToPayCustomerData] field that sets each identifier key, by the key lowercased. */
        private val FIELD_FOR_KEY =
            mapOf(
                "customernumber" to "customerNumber",
                "firstname" to "firstName",
                "lastname" to "lastName",
                "company" to "company",
                "phone" to "billingPhone",
                "email" to "billingEmail",
                "city" to "billingCity",
                "state" to "billingState",
                "zip" to "billingZip",
                "country" to "billingCountry",
                "shippingcity" to "shippingCity",
                "shippingstate" to "shippingState",
                "shippingzip" to "shippingZip",
                "shippingcountry" to "shippingCountry",
            )

        /**
         * The refusal [validation] is, when it refuses the opening's customer.
         *
         * @param validation a 400 the opening was answered with.
         * @return the refusal, with the fields its text names, or null when [validation] refuses something else.
         */
        fun of(validation: PayabliValidationException): CustomerDataRefusal? {
            if (validation.rawCode != CODE) return null
            val failures = validation.fieldErrors[FIELD] ?: return null
            val fields = failures.firstNotNullOfOrNull { fieldsNamed(it.message) }.orEmpty()
            return CustomerDataRefusal(validation, fields)
        }

        /**
         * The customer fields [message] lists after its fixed prefix, or null when it lists none.
         *
         * @param message the refusal's text for the customer.
         * @return each listed key as the customer field that sets it, or as given when no field does, in order.
         */
        private fun fieldsNamed(message: String): List<String>? {
            if (!message.startsWith(IDENTIFIERS_PREFIX)) return null
            return message
                .removePrefix(IDENTIFIERS_PREFIX)
                .split(',')
                .map(String::trim)
                .filter(String::isNotEmpty)
                .map { key -> FIELD_FOR_KEY[key.lowercase(Locale.ROOT)] ?: key }
        }
    }
}

private fun Throwable.isConflict(): Boolean = this is PayabliException && type == PayabliErrorType.CONFLICT

private val FRAUD_BLOCK_CODES = setOf("E9005", "E9051")

/**
 * The fraud block [response] names, whatever its status.
 *
 * @param response the opening's answer.
 * @return the standard code, or null when the body names no fraud block.
 */
private fun fraudBlockCode(response: PayabliResponse): String? =
    stringField(response, "code")?.takeIf { it in FRAUD_BLOCK_CODES }

/**
 * Whether a 401 refuses the payer, which a token refresh cannot fix and a replay would send again.
 *
 * @param response the answered request.
 * @return true for a 401 whose body names a fraud block; false otherwise.
 */
private fun isFraudBlock(response: PayabliResponse): Boolean =
    response.statusCode == HttpURLConnection.HTTP_UNAUTHORIZED && fraudBlockCode(response) != null

/** The codes a processor's answer can carry when the payment may have gone through, and what each lands as. */
private val OPEN_OUTCOME_CODES: Map<String, PayabliErrorType> =
    mapOf(
        "E9060" to PayabliErrorType.UNKNOWN,
        "E9999" to PayabliErrorType.SERVER_ERROR,
    )

/**
 * Whether a 401 was written after the processor answered, so the payment may have gone through and a token refresh
 * would only send it again.
 *
 * @param response the answered request.
 * @return true for a 401 whose body names a code that leaves the outcome open; false otherwise.
 */
private fun isOpenOutcome(response: PayabliResponse): Boolean =
    response.statusCode == HttpURLConnection.HTTP_UNAUTHORIZED && stringField(response, "code") in OPEN_OUTCOME_CODES

/**
 * The open outcome [response] is.
 *
 * @param response the opening's answer.
 * @return the failure, naming the transaction where the body names one, or null when [response] is not an open
 *   outcome.
 */
private fun openOutcomeOf(response: PayabliResponse): TTPTransactionException.OpenOutcome? {
    if (!isOpenOutcome(response)) return null
    val code = stringField(response, "code") ?: return null
    val type = OPEN_OUTCOME_CODES[code] ?: return null
    return TTPTransactionException.OpenOutcome(
        code = code,
        reason = stringField(response, "reason"),
        httpStatus = response.statusCode,
        type = type,
        paymentTransId = namedTransId(response),
    )
}

/**
 * The transaction a failed answer names under `data`.
 *
 * @param response the answered request.
 * @return the identifier trimmed, or null when absent or unusable.
 */
private fun namedTransId(response: PayabliResponse): String? =
    try {
        val data = (PayabliJson.format.parseToJsonElement(response.bodyAsText()) as? JsonObject)?.get("data")
        ((data as? JsonObject)?.get("paymentTransId") as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.trim()
            ?.takeIf { it.isUsableTransId() }
    } catch (_: SerializationException) {
        null
    }

/**
 * The refusal of a caller that may not act on the transaction, which a token refresh cannot fix.
 *
 * @param response the answered request.
 * @return the refusal, carrying the response's status and code, for a 400 whose body carries `E9001`; null
 *   otherwise.
 */
private fun notPermittedOrNull(response: PayabliResponse): PayabliGenericException? =
    if (response.statusCode != HttpURLConnection.HTTP_BAD_REQUEST ||
        PayabliHttpErrors.from(response)?.rawCode != NOT_PERMITTED_CODE
    ) {
        null
    } else {
        PayabliGenericException(
            PayabliErrorType.PERMISSION_DENIED,
            PayabliErrorType.PERMISSION_DENIED.message,
            null,
            null,
            response.statusCode,
            NOT_PERMITTED_CODE,
        )
    }

private const val NOT_PERMITTED_CODE = "E9001"

private const val NO_OUTCOME_BODY = "{}"

private fun stringField(
    response: PayabliResponse,
    name: String,
): String? =
    try {
        ((PayabliJson.format.parseToJsonElement(response.bodyAsText()) as? JsonObject)?.get(name) as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
    } catch (_: SerializationException) {
        null
    }

/**
 * Whether this body is a JSON object, which the idempotency check's refusal never is.
 *
 * @return true when the body parses as a JSON object.
 */
private fun String.isJsonObject(): Boolean =
    try {
        PayabliJson.format.parseToJsonElement(this) is JsonObject
    } catch (unreadable: SerializationException) {
        false
    }
