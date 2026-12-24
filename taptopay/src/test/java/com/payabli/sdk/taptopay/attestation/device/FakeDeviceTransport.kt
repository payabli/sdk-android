package com.payabli.sdk.taptopay.attestation.device

import com.payabli.sdk.core.network.PayabliRequest
import com.payabli.sdk.core.network.PayabliResponse
import com.payabli.sdk.core.network.PayabliSendMark
import com.payabli.sdk.core.network.PayabliTransport
import com.payabli.sdk.core.network.PayabliV2Envelope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.yield
import kotlinx.serialization.KSerializer

/**
 * A scripted [PayabliTransport] that stamps no credential and recovers no 401, so a test exercises only a client's
 * own request assembly and response handling. It moves the send mark as the authenticated transport does.
 */
internal class FakeDeviceTransport(
    /** A failure raised before the request is handed over, as one that never left the device is. */
    private val unsent: (PayabliRequest) -> Exception? = { null },
    /** A failure raised after the hand-off is taken back, as a send answered 401 whose refresh failed is. */
    private val refused: (PayabliRequest) -> Exception? = { null },
    private val respond: suspend (PayabliRequest) -> PayabliResponse,
) : PayabliTransport {
    val requests: MutableList<PayabliRequest> = mutableListOf()

    /** The single request made, failing the test rather than returning a default when that is not so. */
    val request: PayabliRequest get() = requests.single()

    /** The single request's body as text. Empty when it carried none, which is itself worth asserting. */
    val requestBody: String get() = request.body?.toString(Charsets.UTF_8).orEmpty()

    /**
     * Suspends once before answering, so a cancelled caller is seen to cancel here as it is over a real transport.
     * Takes the hand-off back on a 401 the request does not read as an open outcome.
     */
    override suspend fun execute(request: PayabliRequest): PayabliResponse {
        unsent(request)?.let { throw it }
        currentCoroutineContext()[PayabliSendMark]?.mark()
        refused(request)?.let {
            currentCoroutineContext()[PayabliSendMark]?.lower()
            throw it
        }
        requests += request
        yield()
        val response = respond(request)
        if (response.statusCode == 401 && !request.isOpenOutcome(response)) {
            currentCoroutineContext()[PayabliSendMark]?.lower()
        }
        return response
    }

    /**
     * Unsupported, loudly.
     *
     * The device routes carry the legacy `isSuccess` envelope, so this overload is the wrong shape for every
     * one of them and a client reaching it is a defect. Throwing names that defect at the moment it happens;
     * returning a plausible empty envelope would let the client decode nothing successfully and the test pass.
     */
    override suspend fun <T> execute(
        request: PayabliRequest,
        payloadSerializer: KSerializer<T>,
    ): PayabliV2Envelope<T> =
        throw UnsupportedOperationException(
            "the device routes use the legacy envelope; a v2 decode here means the client chose the wrong seam",
        )

    companion object {
        /** Answers every request with [body] at [statusCode], ignoring what was asked. */
        fun answering(
            body: String,
            statusCode: Int = 200,
        ): FakeDeviceTransport =
            FakeDeviceTransport { PayabliResponse(statusCode, body = body.toByteArray(Charsets.UTF_8)) }
    }
}

/** A success envelope wrapping [payload] as `responseData`. */
internal fun successEnvelope(payload: String): String =
    """{"responseText":"Success","isSuccess":true,"responseData":$payload,"pageIdentifier":"a-temporary-token"}"""

/**
 * A decline envelope, in the shape the service actually emits.
 *
 * `responseData` is typed `object` server-side, so a real decline carries the whole `ResponseApiData` surface
 * rather than the two fields that matter. The extra keys are here so these tests decode what the service
 * sends rather than a tidied version of it.
 */
internal fun declineEnvelope(
    resultCode: Int?,
    resultText: String,
): String {
    val code = resultCode?.toString() ?: "null"
    return """
        {"responseText":"Declined","isSuccess":false,
         "responseData":{"resultCode":$code,"resultText":"$resultText",
                         "referenceId":null,"authCode":null,"customerId":0}}
        """.trimIndent()
}
