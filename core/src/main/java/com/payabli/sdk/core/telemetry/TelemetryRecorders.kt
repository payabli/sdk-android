package com.payabli.sdk.core.telemetry

import androidx.annotation.RestrictTo
import com.payabli.sdk.core.logging.LogCategory
import com.payabli.sdk.core.logging.LogField
import com.payabli.sdk.core.logging.LoggerRegistry
import com.payabli.sdk.core.logging.warn
import com.payabli.sdk.core.model.PayabliErrorType
import com.payabli.sdk.core.model.PayabliGenericException
import com.payabli.sdk.core.network.impl.RedactedCause

/**
 * The one installed [TelemetryRecorder], and the call every emitting site actually makes.
 *
 * A small service locator, the same shape as `LoggerRegistry` and for the same reason: a dependency-injection
 * framework is barred, and a capability that had to be handed a recorder would need one threaded through
 * every constructor between the session and the call site.
 *
 * **Nothing is installed by default, and that is the whole design.** Absent an installed recorder every
 * [record] is a field read and a return, so an app on `:core` alone pays nothing and
 * every emitting call site is written the same way whether a recorder is installed or not.
 *
 * [record] is `inline`, so [current] and [refused] are part of this artifact's binary surface even though a
 * host cannot name them: an inlined body is copied into every calling module and has to be able to reach what
 * it uses. What that costs is that changing either signature needs the calling modules rebuilt, which is what
 * `:payabli-bom` is for. What it buys is that an app without the telemetry module allocates nothing at all.
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public object TelemetryRecorders {
    private val logger get() = LoggerRegistry.of(LogCategory.TELEMETRY)

    @Volatile
    private var installed: TelemetryRecorder? = null

    /**
     * Installs [recorder], replacing whatever was there: a session re-initialized after a terminal
     * failure installs again, and a refusal would leave the new session on the dead one's queue.
     *
     * An unclassified failure converts here and reports nothing.
     *
     * @param recorder the recorder to install, replacing whatever was there.
     */
    public fun install(recorder: TelemetryRecorder) {
        try {
            installed = recorder
        } catch (original: Exception) {
            throw unexpectedFailure(original)
        } catch (original: LinkageError) {
            throw unexpectedFailure(original)
        }
    }

    /**
     * Removes the installed recorder, so [record] goes back to costing nothing.
     *
     * An unclassified failure converts here and reports nothing.
     */
    public fun clear() {
        try {
            installed = null
        } catch (original: Exception) {
            throw unexpectedFailure(original)
        } catch (original: LinkageError) {
            throw unexpectedFailure(original)
        }
    }

    /**
     * The failure an install or a removal answers an unclassified original with: the SDK's unknown failure,
     * the original kept as its redacted cause. Neither belongs to a failure event, so the caller throws
     * this and reports nothing.
     *
     * @param original the failure as it was thrown, before conversion.
     * @return the failure to throw in the original's place.
     */
    private fun unexpectedFailure(original: Throwable): PayabliGenericException =
        PayabliGenericException(
            PayabliErrorType.UNKNOWN,
            PayabliErrorType.UNKNOWN.message,
            cause = RedactedCause(original),
        )

    /**
     * Records [event] as belonging to [session] rather than to whatever is installed now.
     *
     * For an operation reported when it finishes, which can be after a re-initialize has replaced the session
     * it began under. A recorder that is not [SessionScopedRecorder] still receives the event and its
     * properties; only the session is dropped.
     *
     * @param session the session the event belongs to.
     * @param event the catalog name of the event.
     * @param properties the declared properties, built only if a recorder is installed.
     */
    public inline fun recordFor(
        session: TelemetrySessionContext,
        event: String,
        properties: () -> Map<String, String> = { emptyMap() },
    ) {
        val recorder = current() ?: return
        try {
            if (recorder is SessionScopedRecorder) {
                recorder.record(event, properties(), session)
            } else {
                recorder.record(event, properties())
            }
        } catch (failure: Exception) {
            refused(failure)
        } catch (failure: LinkageError) {
            refused(failure)
        }
    }

    /**
     * Records [event] as belonging to one payment, carrying [paymentCorrelator] where the recorder keeps one: as
     * belonging to [session] when there is one, otherwise to the installed recorder's own session.
     *
     * [paymentCorrelator] and [properties] are built only if a recorder is installed. A recorder that is not
     * [SessionScopedRecorder] still receives the event and its properties for a [session]; only the session and
     * the correlator are dropped.
     *
     * @param session the session the event belongs to, or null for the installed recorder's own.
     * @param event the catalog name of the event.
     * @param paymentCorrelator the correlator of the payment the event belongs to, or null for none.
     * @param properties the declared properties, built only if a recorder is installed.
     */
    public inline fun recordForPayment(
        session: TelemetrySessionContext?,
        event: String,
        paymentCorrelator: () -> String?,
        properties: () -> Map<String, String> = { emptyMap() },
    ) {
        val recorder = current() ?: return
        try {
            when {
                session == null -> recorder.recordForPayment(event, properties(), paymentCorrelator())
                recorder is SessionScopedRecorder ->
                    recorder.record(event, properties(), session.forPayment(paymentCorrelator()))
                else -> recorder.record(event, properties())
            }
        } catch (failure: Exception) {
            refused(failure)
        } catch (failure: LinkageError) {
            refused(failure)
        }
    }

    /**
     * The installed recorder, read once per [record].
     *
     * Reachable because [record] is inlined into other modules. Nothing else should call it: a caller that
     * held the recorder itself would keep a dead one alive across a re-initialize.
     *
     * @return the installed recorder, or null when none is.
     */
    @PublishedApi
    internal fun current(): TelemetryRecorder? = installed

    /**
     * Records that a recorder threw. Reachable for the reason [current] is.
     *
     * @param failure what the recorder threw.
     */
    @PublishedApi
    internal fun refused(failure: Throwable) {
        logger.warn(
            LogField.safe("event", "telemetry_record_failed"),
            LogField.safe("errorKind", failure.javaClass.simpleName),
        ) { "recorder refused an event" }
    }

    /**
     * The signature a capability built against an earlier core inlined into its `record`.
     *
     * @param failure what the recorder threw.
     */
    @PublishedApi
    @Deprecated("Called only from an earlier capability's inlined record.", level = DeprecationLevel.HIDDEN)
    internal fun refused(failure: RuntimeException): Unit = refused(failure as Throwable)

    /**
     * Hands [event] to the installed recorder, or does nothing.
     *
     * **[properties] is only built if something is listening.** A map assembled and then dropped is what an
     * app that never linked the module would pay on every instrumented operation, and this seam is what every
     * future call site uses, including ones on paths that make no request at all.
     *
     * **Failure is swallowed here**, which is the guarantee that lets a payment path call this on its
     * critical line. A reporting channel that can fail a charge is worse than no reporting channel.
     * An `Error` other than a linkage failure is not caught: an exhausted heap is not this layer's to absorb.
     *
     * @param event the catalog name of the event.
     * @param properties the declared properties, built only when something is listening.
     */
    public inline fun record(
        event: String,
        properties: () -> Map<String, String> = { emptyMap() },
    ) {
        val recorder = current() ?: return
        try {
            recorder.record(event, properties())
        } catch (failure: Exception) {
            refused(failure)
        } catch (failure: LinkageError) {
            refused(failure)
        }
    }
}
