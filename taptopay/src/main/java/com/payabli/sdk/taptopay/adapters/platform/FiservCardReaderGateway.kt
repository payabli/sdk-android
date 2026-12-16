package com.payabli.sdk.taptopay.adapters.platform

import android.content.Context
import com.fiserv.commercehub.ttp.provider.FiservTTPCardReader
import com.fiserv.commercehub.ttp.provider.constants.Currency
import com.fiserv.commercehub.ttp.provider.constants.Environment
import com.fiserv.commercehub.ttp.provider.constants.PaymentTransactionType
import com.fiserv.commercehub.ttp.provider.exception.FSSDKInternalSDKException
import com.fiserv.commercehub.ttp.provider.exception.FSSDKInternalSDKUninitializedException
import com.fiserv.commercehub.ttp.provider.exception.FSSDKNFCDisabledInternalException
import com.fiserv.commercehub.ttp.provider.exception.FSSDKNFCDisabledSDKException
import com.fiserv.commercehub.ttp.provider.exception.FSSDKNFCNotSupportSDKException
import com.fiserv.commercehub.ttp.provider.exception.FSSDKNFCNotSupportedInternalException
import com.fiserv.commercehub.ttp.provider.exception.FiservTTPCardReaderException
import com.fiserv.commercehub.ttp.provider.model.ChargesResponse
import com.fiserv.commercehub.ttp.provider.model.FiservTTPConfig
import com.fiserv.commercehub.ttp.provider.model.GatewayResponse
import com.fiserv.commercehub.ttp.provider.model.PaymentReceipt
import com.fiserv.commercehub.ttp.provider.model.ReferenceTransactionDetails
import com.fiserv.commercehub.ttp.provider.model.TransactionDetailsRequest
import com.fiserv.commercehub.ttp.provider.model.VoidResponse
import com.payabli.sdk.taptopay.adapters.CardReaderFailure
import com.payabli.sdk.taptopay.adapters.CardReaderGateway
import com.payabli.sdk.taptopay.adapters.ChargeRecord
import com.payabli.sdk.taptopay.adapters.GatewayResponseRecord
import com.payabli.sdk.taptopay.adapters.PaymentReceiptRecord
import com.payabli.sdk.taptopay.adapters.ProcessorResponseRecord
import com.payabli.sdk.taptopay.adapters.ReaderArming
import com.payabli.sdk.taptopay.adapters.ReaderCharge
import com.payabli.sdk.taptopay.adapters.ReaderCurrency
import com.payabli.sdk.taptopay.adapters.ReaderEnvironment
import com.payabli.sdk.taptopay.adapters.ReaderFailureKind
import com.payabli.sdk.taptopay.adapters.TransactionProcessingRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.math.BigDecimal
import kotlin.time.Duration.Companion.seconds

/**
 * The gateway against the real card reader, and all of the vendor surface this SDK has.
 *
 * The application context, never an Activity: the reader outlives any of them.
 *
 * **Both calls run on [dispatcher], never on the caller's thread.** Arming does not return when it is
 * called on the main thread, and a caller reaching this from a view-model's scope is the ordinary case.
 */
internal class FiservCardReaderGateway(
    context: Context,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val calls: ReaderCalls = FiservReaderCalls,
) : CardReaderGateway {
    private val context = context.applicationContext

    override suspend fun prepareReader(config: ReaderArming) {
        withContext(dispatcher) {
            val armed =
                mappingFailures {
                    FiservTTPCardReader
                        .initializeSession(context, config.toVendorConfig())
                        .first()
                        .getOrThrow()
                }
            // A reader that answers `false` is not armed, and the session would otherwise publish Ready over
            // it. The vendor's own version emits only `true` or a failed `Result`, so this is unreachable
            // today and is what a version bump would arrive through.
            if (!armed) throw CardReaderFailure(ReaderFailureKind.UNCLASSIFIED)
        }
    }

    override suspend fun startReading(request: ReaderCharge): ChargeRecord =
        withContext(dispatcher) { readingCard(request, calls) }
}

/** The reader's two processor calls for a sale, as the SDK sends them. */
internal interface ReaderCalls {
    /**
     * Sends the sale.
     *
     * @param amount what the payer is charged.
     * @param details the sale's own ids and how it is captured.
     * @return what the processor answered.
     */
    suspend fun sale(
        amount: BigDecimal,
        details: TransactionDetailsRequest,
    ): ChargeRecord

    /**
     * Sends one cancel.
     *
     * @param amount the amount of the sale it cancels.
     * @param reference the sale it cancels.
     * @return what the processor answered, a refusal included.
     */
    suspend fun cancel(
        amount: BigDecimal,
        reference: ReferenceTransactionDetails,
    ): VoidResponse?
}

private object FiservReaderCalls : ReaderCalls {
    override suspend fun sale(
        amount: BigDecimal,
        details: TransactionDetailsRequest,
    ): ChargeRecord =
        FiservTTPCardReader
            .charges(amount, PaymentTransactionType.SALE, details, null, null)
            .first()
            .getOrThrow()
            .toRecord()

    override suspend fun cancel(
        amount: BigDecimal,
        reference: ReferenceTransactionDetails,
    ): VoidResponse? = FiservTTPCardReader.cancels(amount, reference).first().getOrThrow()
}

/**
 * Reads a card for [request] through [calls], cancelling the sale when its processor request timed out or its
 * stream was reset.
 *
 * @param request the sale and the ids it is sent with.
 * @param calls the reader's processor calls.
 * @return the sale's record, or the cancel's when the sale was reversed.
 * @throws CardReaderFailure for every failure the reader raises.
 */
internal suspend fun readingCard(
    request: ReaderCharge,
    calls: ReaderCalls,
): ChargeRecord =
    mappingFailures {
        reversingTimeout(
            charge = { calls.sale(request.amount, request.saleDetails()) },
            cancel = { calls.cancel(request.amount, request.cancelReference()) },
        )
    }

private fun ReaderCharge.saleDetails(): TransactionDetailsRequest =
    TransactionDetailsRequest(
        // A sale is captured as it is authorized. The reader refuses one that is not.
        true,
        merchantTransactionId,
        merchantOrderId,
        // Nothing here stores an instrument. A token is the card-not-present path's to mint.
        false,
    )

/**
 * Runs [charge], and cancels the sale by its own ids when its processor request timed out or its stream was reset.
 * Up to [REVERSAL_ATTEMPTS] cancels are sent, another only after one timed out or passed [CANCEL_DEADLINE], and
 * the reversal runs to the end whether or not the caller is still waiting.
 *
 * @param charge sends the sale. A failure other than a timeout or a stream reset passes on unchanged.
 * @param cancel sends one cancel for the same sale.
 * @return the sale's record, or the cancel's when the sale was reversed.
 * @throws CardReaderFailure of kind [ReaderFailureKind.TIMED_OUT] when no cancel reversed a timed-out sale.
 * @throws FSSDKInternalSDKException the reset itself when no cancel reversed a reset sale.
 */
internal suspend fun reversingTimeout(
    charge: suspend () -> ChargeRecord,
    cancel: suspend () -> VoidResponse?,
): ChargeRecord {
    val unreversed: Exception =
        try {
            return charge()
        } catch (internal: FSSDKInternalSDKException) {
            when {
                internal.additionalInfo.namesATimeout() -> CardReaderFailure(ReaderFailureKind.TIMED_OUT)
                internal.additionalInfo.namesALostConnection() -> internal
                else -> throw internal
            }
        }
    return withContext(NonCancellable) { reversing(cancel) } ?: throw unreversed
}

/** @return the cancel's record, or null when no cancel reversed the sale. */
private suspend fun reversing(cancel: suspend () -> VoidResponse?): ChargeRecord? {
    repeat(REVERSAL_ATTEMPTS) {
        val answer =
            try {
                (withTimeoutOrNull(CANCEL_DEADLINE) { Answered(cancel()) } ?: return@repeat).response
            } catch (internal: FSSDKInternalSDKException) {
                if (internal.additionalInfo.namesATimeout()) return@repeat
                return null
            } catch (vendor: FiservTTPCardReaderException) {
                return null
            }
        // The vendor hands back a refused cancel as an answer too, so only the state says it reversed the sale.
        if (answer != null && answer.gatewayResponse?.transactionState.equals("VOIDED", ignoreCase = true)) {
            return answer.toRecord()
        }
        return null
    }
    return null
}

private const val REVERSAL_ATTEMPTS = 3

/**
 * How long one cancel may run. The reader's own timeouts restart on every byte, so they do not bound a slow answer.
 * Its cancel suspends rather than blocking a thread, so passing this deadline also closes the request it has open.
 */
private val CANCEL_DEADLINE = 10.seconds

/** Tells a cancel that answered nothing apart from one that ran out of time. */
private class Answered(
    val response: VoidResponse?,
)

/**
 * Whether a vendor internal failure's text says its request ran out of time, the only thing that names one.
 * The client's own timer reports `timeout`; over HTTP/1.1 the socket's can fire first and pass its text through.
 */
private fun String?.namesATimeout(): Boolean =
    this == "timeout" || this?.contains("timed out", ignoreCase = true) == true

/**
 * Whether a vendor internal failure's text says the processor request's stream was reset. The text does not say
 * whether the request arrived, and a cancel for one that did not is refused.
 */
private fun String?.namesALostConnection(): Boolean = this?.startsWith("stream was reset") == true

/** The sale a cancel reverses, named by the ids the charge was sent with. Internal so a test can read them. */
internal fun ReaderCharge.cancelReference(): ReferenceTransactionDetails =
    ReferenceTransactionDetails(
        referenceMerchantTransactionId = merchantTransactionId,
        referenceMerchantOrderId = merchantOrderId,
    )

/** Internal so the diagnostic tier arms the reader through the same mapping the SDK ships. */
internal fun ReaderArming.toVendorConfig(): FiservTTPConfig =
    FiservTTPConfig(
        merchantId = merchantId,
        terminalId = terminalId,
        apiKey = apiKey,
        secretKey = secretKey,
        ppid = ppId,
        hostPort = hostPort,
        environment = environment.toVendorEnvironment(),
        currencyCode = currency.toVendorCurrency(),
    )

private fun ReaderEnvironment.toVendorEnvironment(): Environment =
    when (this) {
        ReaderEnvironment.CERT -> Environment.CERT
        ReaderEnvironment.PROD -> Environment.PROD
    }

private fun ReaderCurrency.toVendorCurrency(): Currency =
    when (this) {
        ReaderCurrency.USD -> Currency.USD
    }

/** A list of fields, so the card the same object carries cannot travel with them. */
private fun ChargesResponse.toRecord(): ChargeRecord =
    ChargeRecord(
        gatewayResponse = gatewayResponse?.toRecord(),
        paymentReceipt = paymentReceipt?.toRecord(),
        cardNetwork = source?.card?.scheme,
    )

/** The same fields from a cancel that reversed the sale. */
private fun VoidResponse.toRecord(): ChargeRecord =
    ChargeRecord(
        gatewayResponse = gatewayResponse?.toRecord(),
        paymentReceipt = paymentReceipt?.toRecord(),
        cardNetwork = source?.card?.scheme,
    )

private fun GatewayResponse.toRecord(): GatewayResponseRecord =
    GatewayResponseRecord(
        transactionType = transactionType,
        transactionState = transactionState,
        transactionOrigin = transactionOrigin,
        gatewayTransactionId = gatewayTransactionId,
        gatewayName = gatewayName,
        gatewayOrderId = gatewayOrderId,
        transactionProcessingDetails =
            transactionProcessingDetails?.let { details ->
                TransactionProcessingRecord(
                    orderId = details.orderId,
                    transactionTimestamp = details.transactionTimestamp,
                    apiTraceId = details.apiTraceId,
                    clientRequestId = details.clientRequestId,
                    transactionId = details.transactionId,
                )
            },
    )

private fun PaymentReceipt.toRecord(): PaymentReceiptRecord? =
    processorResponseDetails?.let { processor ->
        PaymentReceiptRecord(
            ProcessorResponseRecord(
                approvalStatus = processor.approvalStatus,
                approvalCode = processor.approvalCode,
                responseCode = processor.responseCode,
                responseMessage = processor.responseMessage,
                referenceNumber = processor.referenceNumber,
                schemeTransactionId = processor.schemeTransactionId,
            ),
        )
    }

/**
 * Runs [block], converting every failure the vendor raises into a [CardReaderFailure].
 *
 * A cancellation passes through: a caller withdrawing is not a device problem.
 *
 * The last clause catches the vendor's whole hierarchy rather than one of its members. Read off the AAR:
 * `FiservTTPCardReaderException` is the root, `FSSDKException` extends it, and every other type the vendor
 * declares descends from one of those. So nothing it raises escapes, and there is no clause here for
 * anything it does not.
 *
 * **A defect in this SDK is not a reader failure.** A `NullPointerException` filed as `UNCLASSIFIED` reports as
 * a service that was briefly away and invites a retry that cannot work. Unhandled, it lands on
 * `SDK_INTERNAL_ERROR`, which is the reason for a failure whose remedy is unknown.
 */
internal suspend fun <T> mappingFailures(block: suspend () -> T): T =
    try {
        block()
    } catch (uninitialized: FSSDKInternalSDKUninitializedException) {
        throw uninitialized.asFailure(ReaderFailureKind.SESSION_UNUSABLE)
    } catch (disabled: FSSDKNFCDisabledSDKException) {
        throw disabled.asFailure(ReaderFailureKind.CONTACTLESS_DISABLED)
    } catch (disabled: FSSDKNFCDisabledInternalException) {
        throw disabled.asFailure(ReaderFailureKind.CONTACTLESS_DISABLED)
    } catch (unsupported: FSSDKNFCNotSupportSDKException) {
        throw unsupported.asFailure(ReaderFailureKind.CONTACTLESS_UNAVAILABLE)
    } catch (unsupported: FSSDKNFCNotSupportedInternalException) {
        throw unsupported.asFailure(ReaderFailureKind.CONTACTLESS_UNAVAILABLE)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (internal: FSSDKInternalSDKException) {
        val ended = internal.additionalInfo in SESSION_ENDED_TEXTS
        throw internal.asFailure(if (ended) ReaderFailureKind.SESSION_UNUSABLE else refusalKind(internal.code))
    } catch (vendor: FiservTTPCardReaderException) {
        throw vendor.asFailure(refusalKind(vendor.code))
    }

/**
 * The vendor's refusals for a session it holds as expired or inactive. They carry the code every vendor
 * internal failure carries, so the text is the only thing that names them.
 */
private val SESSION_ENDED_TEXTS =
    setOf(
        "Session expired. Please activate the session using initializeSession",
        "Session is currently inactive. Please activate the session using initializeSession",
    )

/**
 * What a vendor refusal code means for the session. One exception type covers every arming refusal, so the
 * code is all that separates a denied device from a service that was briefly away.
 *
 * Anything unlisted stays unclassified: a terminal code filed as retryable costs a wasted retry, the
 * reverse hides an outage.
 *
 * Internal so a test can name a code, which is the half of this that rots.
 */
internal fun refusalKind(code: String?): ReaderFailureKind =
    when (code) {
        in DEVICE_DENIED_CODES -> ReaderFailureKind.DEVICE_DENIED
        in UNCONFIRMED_DENIAL_CODES -> ReaderFailureKind.DEVICE_DENIED_UNCONFIRMED
        else -> ReaderFailureKind.UNCLASSIFIED
    }

/** Refusals the vendor documents, or whose meaning its own error table states. */
private val DEVICE_DENIED_CODES =
    setOf(
        // Device denied. The vendor's own text: suspended or deactivated.
        "677",
        // Suspected fraud, reported when the platform attestation behind the reader fails.
        "018",
        // Security violation.
        "670",
        // Invalid device ID or setup.
        "202",
        // This device or OS build is not one the vendor supports.
        "745",
    )

/**
 * Refusals treated as terminal on measurement alone.
 *
 * Move a code up to [DEVICE_DENIED_CODES] once the vendor states what it means, or out of both if it turns
 * out to be transient.
 */
private val UNCONFIRMED_DENIAL_CODES =
    setOf(
        // Undocumented, and absent from the vendor's own error table. Seen only at arming, alternating with
        // 677 on a handset the vendor denies. Raised with the vendor 2026-08-26; unanswered.
        "705",
    )

/**
 * The vendor's exception as a [CardReaderFailure], with its stack trace and nothing it wrote.
 *
 * The failure reaches a host as `TapToPayException.cause.cause`, so anything carried across here is on the
 * public chain and in every crash report that walks it. What crosses is the classified [kind] and the
 * fixed-vocabulary code. What does not is the vendor's type, field, message and additional info, which are
 * prose this SDK does not control and which can echo the credentials arming was given, and the exception
 * itself, which would be a vendor type a caller could catch. The trace is kept, since it names where inside
 * the vendor library the failure arose and carries no message.
 *
 * The full text is still reachable where it is wanted: `FiservDiagnosticsLiveTest` reads it from the
 * vendor's own exception, on a path a host never takes.
 *
 * Internal so a test can hold the result, which is where a vendor type would reappear.
 */
internal fun FiservTTPCardReaderException.asFailure(kind: ReaderFailureKind): CardReaderFailure =
    CardReaderFailure(kind = kind, code = code).also { it.stackTrace = stackTrace }
