package com.payabli.sdk.core.network.impl

import com.payabli.sdk.core.logging.LogCategory
import com.payabli.sdk.core.logging.LogLevel
import com.payabli.sdk.core.logging.RecordingLogSink
import com.payabli.sdk.core.logging.impl.DefaultSdkLogger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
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

        val repeated = awaitUntil(3_000) { disconnects.get() >= 3 }
        teardown.end(failed = false)
        runner.join(2_000)

        assertTrue("hung up ${disconnects.get()} times", repeated)
        assertEquals(true, result.get())
    }

    @Test
    fun `the repeats stop at their cap and say so`() {
        val (runner, result) = loop(cap = 200.milliseconds, firstGap = 20.milliseconds, maxGap = 40.milliseconds)

        runner.join(3_000)

        assertFalse("the repeats were still running after 3s", runner.isAlive)
        assertEquals(false, result.get())
        assertEquals(1, sink.records.count { it.level == LogLevel.WARN && it.message.contains("cap") })
    }

    @Test
    fun `the repeats stop as soon as the exchange ends`() {
        val (runner, result) = loop(cap = 60.seconds, firstGap = 5.seconds, maxGap = 5.seconds)

        Thread.sleep(100)
        teardown.end(failed = false)
        runner.join(3_000)

        assertFalse("the repeats waited out their 5s gap", runner.isAlive)
        assertEquals(true, result.get())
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
        var disconnectsAtHandOff = -1

        teardown.afterCancel({
            disconnectsAtHandOff = disconnects.get()
            ran += it
        }, 1.seconds)

        assertEquals(1, disconnectsAtHandOff)
        assertEquals(1, ran.size)
    }

    @Test
    fun `an executor that runs the task inline does not hold the cancelling thread`() {
        val startedAt = System.nanoTime()

        teardown.afterCancel({ it.run() }, 10.seconds)

        assertTrue("afterCancel held its caller", System.nanoTime() - startedAt < 2_000_000_000L)
        assertEquals(1, disconnects.get())
    }

    @Test
    fun `an executor that fails with something other than a refusal leaves one hang-up`() {
        teardown.afterCancel({ throw IllegalStateException("dispatcher failed") }, 1.seconds)

        assertEquals(1, disconnects.get())
    }

    @Test
    fun `an interrupt ends the repeats without throwing and leaves the flag set`() {
        val result = AtomicReference<Boolean?>(null)
        val thrown = AtomicReference<Throwable?>(null)
        val flagAfter = AtomicReference<Boolean?>(null)
        val runner =
            thread {
                Thread.currentThread().interrupt()
                try {
                    result.set(teardown.hangUpUntilEnded(10.seconds))
                } catch (e: Throwable) {
                    thrown.set(e)
                }
                flagAfter.set(Thread.currentThread().isInterrupted)
            }
        runner.join(2_000)

        assertNull(thrown.get())
        assertEquals(false, result.get())
        assertEquals(true, flagAfter.get())
    }

    @Test
    fun `the end waits for a hang-up that is still disconnecting`() {
        val inDisconnect = CountDownLatch(1)
        val release = CountDownLatch(1)
        val held =
            ExchangeTeardown(
                {
                    inDisconnect.countDown()
                    release.await(5, TimeUnit.SECONDS)
                },
                DefaultSdkLogger(LogCategory.NETWORK, sink),
            )
        val hanger = thread { held.hangUp() }
        assertTrue(inDisconnect.await(2, TimeUnit.SECONDS))

        val ender = thread { held.end(failed = false) }
        ender.join(300)
        val endWaited = ender.isAlive
        release.countDown()
        ender.join(2_000)
        hanger.join(2_000)

        assertTrue("the end returned while a hang-up was still disconnecting", endWaited)
        assertFalse(ender.isAlive)
    }
}
