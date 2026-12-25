package com.payabli.sdk.core.telemetry

import androidx.annotation.RestrictTo

/**
 * The property keys an event may carry.
 *
 * Narrow by design: a key holds values from a small closed set or a number, and anything needing a wide
 * value space belongs in the event name instead.
 *
 * **An enum so a key cannot be misspelled into existence.** [key] is derived from the constant name, and
 * Kotlin's convention for one is `SCREAMING_SNAKE_CASE`, so lowercasing it is snake_case by construction.
 * The far side groups by key, and it accepts `^[a-z][A-Za-z0-9_]{0,31}$` — both spellings — so a `retryCount`
 * beside a `retry_count` would be two columns for one thing and neither complete.
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public enum class TelemetryProperty {
    /** How the operation the event names ended. Values come from [TelemetryProperties.Outcome]. */
    OUTCOME,

    /** A numeric service or platform code, as text. */
    CODE,

    /** Why, from a fixed vocabulary. Never free text and never text a server supplied. */
    REASON,

    /** Elapsed milliseconds for the operation the event names. */
    DURATION_MS,

    /** 1-based attempt number. */
    ATTEMPT,

    /** A lifecycle state name, from the emitting machine's own fixed set. */
    STATE,

    /** The state a transition left. */
    FROM,

    /** The state a transition reached. */
    TO,

    /** A named step within a multi-step flow. */
    STEP,

    /** Which input a form event is about, by name. Never what was typed into one. */
    FIELD,

    /** Which path started the operation. Values come from [TelemetryProperties.Origin], per event. */
    ORIGIN,

    /** The failure's number in the SDK's error catalog, as text. */
    ERROR_NUMBER,

    /**
     * The failing type's simple name at a public entry point, as its own source spells it. Never a message, a
     * package, a stack or a cause chain.
     *
     * R8 minifies library classes when the host app is minified, so the name is a hint rather than a diagnosis.
     */
    FAILURE_TYPE,

    /** How many events the queue evicted, as text. */
    DROPPED,

    /** Whether a card-present payment took money, as the host's error says: `charged`, `unknown` or `not_charged`. */
    CAPTURE,

    /** The HTTP status that answered the call, as text. Absent when nothing answered. */
    HTTP_STATUS,

    /**
     * Whether the host passed the form a postal code callback. Values come from
     * [TelemetryProperties.PostalCallback]. Never the postal code.
     */
    POSTAL_CALLBACK,
    ;

    /** The key as it goes on the wire. */
    public val key: String get() = name.lowercase()
}

/**
 * The fixed vocabularies a property value comes from.
 *
 * Values, not keys: [TelemetryProperty] is the key half. Nothing here ever carries an instrument, a payer, a
 * credential, a resolved request path or text supplied by a server. `TelemetryCatalog` enforces the key half
 * of that; the value half is the emitting site's, which is why every value below comes from a constant.
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public object TelemetryProperties {
    /** The values [OUTCOME] may take. Each family uses the subset its own KDoc names. */
    public object Outcome {
        /** The call answered as asked. Device routes and card-present lifecycle. */
        public const val SUCCEEDED: String = "succeeded"

        /** The payment was declined. Money path and card-present lifecycle. */
        public const val DECLINED: String = "declined"

        /** The request was refused before it could do what it asked. Device routes. */
        public const val REFUSED: String = "refused"

        /** The call did not complete. Device routes and card-present lifecycle. */
        public const val FAILED: String = "failed"

        /** The payment was taken. Money path. */
        public const val APPROVED: String = "approved"

        /** Refused by the SDK without a request being sent. Money path. */
        public const val REFUSED_LOCALLY: String = "refused_locally"

        /** Cancelled, or the caller went away before an outcome arrived. Money path. */
        public const val INTERRUPTED: String = "interrupted"

        /** The outcomes that mean the operation did what it was asked. Everything else forces a send. */
        public val SUCCESSFUL: Set<String> = setOf(SUCCEEDED, APPROVED)
    }

    /** The values [ORIGIN] may take. */
    public object Origin {
        /** The SDK's payment form submitted it. */
        public const val FORM: String = "form"

        /** A host called the member directly. */
        public const val DIRECT: String = "direct"

        /** A card-present charge closed its own payment. */
        public const val CHARGE: String = "charge"

        /** A host retried a retained payment's close. */
        public const val RETRY: String = "retry"
    }

    /** The values [POSTAL_CALLBACK] may take, read as the form appears: a callback passed later isn't counted. */
    public object PostalCallback {
        /** The form appeared with a callback to give the postal code to. */
        public const val PROVIDED: String = "provided"

        /** The form appeared with none, so the host learns no postal code from it. */
        public const val ABSENT: String = "absent"
    }
}
