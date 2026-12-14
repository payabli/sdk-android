package com.payabli.sdk.taptopay.adapters.platform

import com.fiserv.commercehub.ttp.provider.exception.FSSDKInternalSDKException
import com.fiserv.commercehub.ttp.provider.model.Error
import com.fiserv.commercehub.ttp.provider.model.GatewayResponse
import com.fiserv.commercehub.ttp.provider.model.ReferenceTransactionDetails
import com.fiserv.commercehub.ttp.provider.model.TransactionDetailsRequest
import com.fiserv.commercehub.ttp.provider.model.TransactionProcessingDetails
import com.fiserv.commercehub.ttp.provider.model.VoidResponse
import com.payabli.sdk.taptopay.adapters.CardReaderGateway
import com.payabli.sdk.taptopay.adapters.ChargeRecord
import com.payabli.sdk.taptopay.adapters.GatewayResponseRecord
import com.payabli.sdk.taptopay.adapters.ReaderArming
import com.payabli.sdk.taptopay.adapters.ReaderCharge
import java.math.BigDecimal

/** The text the pinned vendor version reports for a request whose answer did not arrive in time. */
internal const val TIMED_OUT = "timeout"

/** What the same version reports for a connection the far end reset. */
internal const val DROPPED = "stream was reset: INTERNAL_ERROR"

/** What the same version reports for a payer cancelling the tap, which fails before any processor request. */
internal const val PAYER_CANCELLED = "Failed to complete payment. Code: 881 Message: Cancelled By User"

/** One sale or cancel as the reader was asked for it. */
internal data class SentCall(
    val amount: BigDecimal,
    val merchantTransactionId: String?,
    val merchantOrderId: String?,
)

/**
 * The reader's processor calls, answering from a script and recording what each was sent.
 *
 * @param sales one answer per sale, in order; a sale past the script answers with a captured record.
 * @param cancels one answer per cancel, in order.
 */
internal class FakeReaderCalls(
    private val sales: List<suspend () -> ChargeRecord> = emptyList(),
    private val cancels: List<suspend () -> VoidResponse?> = emptyList(),
) : ReaderCalls {
    val salesSent = mutableListOf<SentCall>()
    val cancelsSent = mutableListOf<SentCall>()
    val saleDetails = mutableListOf<TransactionDetailsRequest>()
    val cancelReferences = mutableListOf<ReferenceTransactionDetails>()

    override suspend fun sale(
        amount: BigDecimal,
        details: TransactionDetailsRequest,
    ): ChargeRecord {
        salesSent += SentCall(amount, details.merchantTransactionId, details.merchantOrderId)
        saleDetails += details
        return sales.getOrNull(salesSent.size - 1)?.invoke() ?: captured()
    }

    override suspend fun cancel(
        amount: BigDecimal,
        reference: ReferenceTransactionDetails,
    ): VoidResponse? {
        cancelsSent += SentCall(amount, reference.referenceMerchantTransactionId, reference.referenceMerchantOrderId)
        cancelReferences += reference
        val answer = cancels.getOrNull(cancelsSent.size - 1) ?: throw AssertionError("an unscripted cancel was sent")
        return answer()
    }
}

/** The shipping read path over [calls], with nothing to arm. */
internal class ReadingGateway(
    private val calls: ReaderCalls,
) : CardReaderGateway {
    override suspend fun prepareReader(config: ReaderArming) = Unit

    override suspend fun startReading(request: ReaderCharge): ChargeRecord = readingCard(request, calls)
}

internal fun captured(): ChargeRecord =
    ChargeRecord(gatewayResponse = GatewayResponseRecord(transactionState = "CAPTURED"), cardNetwork = "VISA")

internal fun timesOut(): Nothing = throw FSSDKInternalSDKException(TIMED_OUT)

internal fun voided(): VoidResponse = voidResponse("VOIDED", errors = null)

/** A refusal, as the vendor hands it back: a parsed answer carrying an error list and no state. */
internal fun refused(): VoidResponse =
    voidResponse(
        null,
        errors = listOf(Error("APIM", null, null, "ApiKey and/or Authentication supplied are invalid.", null)),
    )

internal fun voidResponse(
    state: String?,
    errors: List<Error>?,
): VoidResponse =
    VoidResponse(
        gatewayResponse =
            GatewayResponse(
                transactionType = "CANCEL",
                transactionState = state,
                transactionProcessingDetails =
                    TransactionProcessingDetails(
                        clientRequestId = "cancel-request",
                        transactionId = "cancel-ref",
                    ),
            ),
        transactionDetails = null,
        source = null,
        merchantDetails = null,
        paymentReceipt = null,
        transactionBatch = null,
        networkDetails = null,
        storedCredentials = null,
        additionalDataCommon = null,
        error = errors,
    )
