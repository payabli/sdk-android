package com.payabli.sdk.core.network.impl

import com.payabli.sdk.core.logging.LogCategory
import com.payabli.sdk.core.logging.LogLevel
import com.payabli.sdk.core.logging.RecordingLogSink
import com.payabli.sdk.core.logging.impl.DefaultSdkLogger
import com.payabli.sdk.testutils.network.elapsedMillisSince
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ExchangeTeardownTest {
    private val sink = RecordingLogSink()
    private val disconnects = AtomicInteger()
    private val teardown =
        ExchangeTeardown({ disconnects.incrementAndGet() }, DefaultSdkLogger(LogCategory.NETWORK, sink))

    private fun loop(
        cap: kotlin.time.Duration,
        firstGap: kotlin.time.Duration,
        maxGap: kotlin.time.Duration,
    ): Pair<Thread, AtomicReference<Boolean?>> {
        val result = AtomicReference<Boolean?>(null)
        val runner = thread { result.set(teardown.hangUpUntilEnded(cap, firstGap, maxGap)) }
        return runner to result
    }

    @Test
    fun `the repeats go on hanging up while the exchange runs`() {
        val (runner, result) = loop(cap = 10.seconds, firstGap = 20.milliseconds, maxGap = 40.milliseconds)

        Thread.sleep(400)
        val seen = disconnects.get()
        teardown.end(failed = false)
        runner.join(2_000)

        assertTrue("hung up $seen times in 400ms", seen >= 3)
        assertEquals(true, result.get())
    }

    @Test
    fun `the repeats stop at their cap and say so`() {
        val startedAt = System.nanoTime()
        val (runner, result) = loop(cap = 200.milliseconds, firstGap = 20.milliseconds, maxGap = 40.milliseconds)

        runner.join(3_000)

        assertFalse("the repeats were still running after 3s", runner.isAlive)
        assertEquals(false, result.get())
        assertTrue(elapsedMillisSince(startedAt) < 2_000)
        assertEquals(1, sink.records.count { it.level == LogLevel.WARN && it.message.contains("cap") })
    }

    @Test
    fun `the repeats stop as soon as the exchange ends`() {
        val (runner, result) = loop(cap = 60.seconds, firstGap = 5.seconds, maxGap = 5.seconds)

        Thread.sleep(100)
        val endedAt = System.nanoTime()
        teardown.end(failed = false)
        runner.join(3_000)

        assertFalse(runner.isAlive)
        assertEquals(true, result.get())
        assertTrue(elapsedMillisSince(endedAt) < 1_000)
        assertEquals(0, disconnects.get())
    }

    @Test
    fun `a hang-up after the end disconnects nothing`() {
        teardown.end(failed = false)

        teardown.hangUp()

        assertEquals(0, disconnects.get())
    }

    @Test
    fun `a failed end disconnects once and a succeeded one does not`() {
        val failed = AtomicInteger()
        ExchangeTeardown({ failed.incrementAndGet() }, DefaultSdkLogger(LogCategory.NETWORK, sink)).end(failed = true)
        teardown.end(failed = false)

        assertEquals(1, failed.get())
        assertEquals(0, disconnects.get())
    }

    @Test
    fun `a disconnect that throws is reported once and never thrown`() {
        val tries = AtomicInteger()
        val throwing =
            ExchangeTeardown(
                { tries.incrementAndGet().also { throw IllegalStateException("refused") } },
                DefaultSdkLogger(LogCategory.NETWORK, sink),
            )

        repeat(3) { throwing.hangUp() }
        throwing.end(failed = true)

        assertEquals(4, tries.get())
        assertEquals(1, sink.records.count { it.message.contains("disconnect failed") })
    }

    @Test
    fun `an executor that refuses leaves the one hang-up made on the cancelling thread`() {
        val refusing = Executor { throw RejectedExecutionException("shut down") }

        teardown.afterCancel(refusing, 1.seconds)

        assertEquals(1, disconnects.get())
    }

    @Test
    fun `the first hang-up is made before the repeats are handed off`() {
        val ran = mutableListOf<Runnable>()

        teardown.afterCancel({ ran += it }, 1.seconds)

        assertEquals(1, disconnects.get())
        assertEquals(1, ran.size)
    }
}
