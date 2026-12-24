package com.payabli.sdk.core.network.impl

import com.payabli.sdk.core.SessionWiring
import com.payabli.sdk.core.auth.testAuth
import com.payabli.sdk.core.logging.LogCategory
import com.payabli.sdk.core.logging.LoggerRegistry
import com.payabli.sdk.core.logging.SdkLogger
import com.payabli.sdk.core.network.PayabliTransport
import kotlinx.coroutines.CoroutineDispatcher
import java.net.URL
import java.net.URLConnection
import kotlin.time.Duration

/**
 * Builds a transport holding [decorations] as its whole chain, so a test can prove `execute` applies whatever
 * chain it holds without a decoration having to exist in production.
 *
 * @param baseUrl the origin every request goes to.
 * @param decorations the chain to apply.
 * @param dispatcher where the blocking exchange runs.
 * @param logger where each request and response is logged.
 * @param callTimeout the budget for one whole call.
 * @param maxResponseBytes the ceiling on a response body.
 * @return the transport, holding the supplied chain.
 */
internal fun PayabliService.Companion.createWithDecorations(
    baseUrl: String,
    decorations: List<PayabliRequestDecoration>,
    dispatcher: CoroutineDispatcher,
    logger: SdkLogger = LoggerRegistry.of(LogCategory.NETWORK),
    callTimeout: Duration = DEFAULT_CALL_TIMEOUT,
    maxResponseBytes: Long = DEFAULT_MAX_RESPONSE_BYTES,
): PayabliTransport =
    create(
        baseUrl,
        testAuth(),
        dispatcher,
        logger,
        callTimeout,
        maxResponseBytes,
        ClientFacts.NONE,
        SessionWiring(decorations = decorations),
    )

/**
 * Builds a transport that opens each connection through [connections], so a test can wrap the platform's connection
 * and act at an exact point of the exchange.
 *
 * @param baseUrl the origin every request goes to.
 * @param connections opens the connection for a resolved URL.
 * @param dispatcher where the blocking exchange runs.
 * @param callTimeout the budget for one whole call.
 * @param logger where each request and response is logged.
 * @return the transport, opening connections through [connections].
 */
internal fun PayabliService.Companion.createWithConnections(
    baseUrl: String,
    connections: (URL) -> URLConnection,
    dispatcher: CoroutineDispatcher,
    callTimeout: Duration = DEFAULT_CALL_TIMEOUT,
    logger: SdkLogger = LoggerRegistry.of(LogCategory.NETWORK),
): PayabliTransport =
    create(
        baseUrl,
        testAuth(),
        dispatcher,
        logger,
        callTimeout,
        DEFAULT_MAX_RESPONSE_BYTES,
        ClientFacts.NONE,
        SessionWiring(connections = connections),
    )
