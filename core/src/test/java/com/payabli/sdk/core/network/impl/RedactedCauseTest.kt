package com.payabli.sdk.core.network.impl

import com.payabli.sdk.core.logging.LogCategory
import com.payabli.sdk.core.logging.RecordingLogSink
import com.payabli.sdk.core.logging.error
import com.payabli.sdk.core.logging.impl.DefaultSdkLogger
import com.payabli.sdk.core.logging.impl.ThrowableRenderer
import com.payabli.sdk.core.model.RedactedFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException

/**
 * The producer half of the redaction contract. The consumer is in `:payin`, where a carrier wrapping a
 * failure asks whether the message has already been taken off.
 *
 * Both halves are needed because neither module can see the other's answer: this class is `internal` to
 * `:core`, so `:payin` can only recognise it through [RedactedFailure], and nothing in `:payin` fails if
 * this class stops carrying it. What breaks then is silent — a second redaction naming this SDK's own
 * wrapper in place of the type that failed.
 */
class RedactedCauseTest {
    @Test
    fun `a redacted cause announces itself as one`() {
        assertTrue(RedactedCause(IllegalStateException("could not parse 4111111111111111")) is RedactedFailure)
    }

    @Test
    fun `it keeps the type and the frames, and drops the message`() {
        val original = IllegalStateException("could not parse 4111111111111111")

        val redacted = RedactedCause(original)

        assertTrue("${redacted.message}", redacted.message?.contains("IllegalStateException") == true)
        assertFalse("${redacted.message}", redacted.message?.contains("4111111111111111") == true)
        assertTrue(redacted.stackTrace.contentEquals(original.stackTrace))
    }

    @Test
    fun `a cause built with the constructor ends the chain`() {
        assertNull(RedactedCause(IOException("outer", IOException("inner"))).cause)
    }

    @Test
    fun `a redacted chain keeps every link's type and frames, in order`() {
        val innermost = IllegalStateException("c")
        val middle = SocketTimeoutException("b").apply { initCause(innermost) }
        val outer = IOException("a", middle)

        val links = generateSequence<Throwable>(RedactedCause.chainOf(outer)) { it.cause }.toList()

        assertEquals(listOf(outer, middle, innermost).map { it.javaClass.name }, links.map { it.message })
        listOf(outer, middle, innermost).zip(links).forEach { (original, redacted) ->
            assertTrue(redacted.stackTrace.contentEquals(original.stackTrace))
        }
    }

    @Test
    fun `a cyclic chain ends at the link that repeats`() {
        val first = IOException("a")
        val second = IOException("b", first)
        first.initCause(second)

        assertEquals(2, generateSequence<Throwable>(RedactedCause.chainOf(first)) { it.cause }.count())
    }

    @Test
    fun `a chain deeper than the renderer's cap is cut at the cap`() {
        val deep =
            (1..ThrowableRenderer.MAX_CAUSE_DEPTH + 3).fold(
                IOException("root"),
            ) { inner, n -> IOException("$n", inner) }

        val links = generateSequence<Throwable>(RedactedCause.chainOf(deep)) { it.cause }.count()

        assertEquals(ThrowableRenderer.MAX_CAUSE_DEPTH + 1, links)
    }

    @Test
    fun `a logged redacted chain names every type and quotes no link's path or query`() {
        val path = "/api/v2/MoneyIn/capture/9999999999?entry=pp1"
        val sink = RecordingLogSink()
        val failure = IOException("GET $path failed", SSLHandshakeException("handshake for $path"))

        DefaultSdkLogger(LogCategory.NETWORK, sink).error(RedactedCause.chainOf(failure)) { "request failed" }

        val logged = sink.single().message
        assertTrue(logged, logged.contains("java.io.IOException"))
        assertTrue(logged, logged.contains("javax.net.ssl.SSLHandshakeException"))
        assertFalse(logged, logged.contains("9999999999"))
        assertFalse(logged, logged.contains("entry=pp1"))
    }
}
