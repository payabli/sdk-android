package com.payabli.example.app.demo.net

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** The repeated hang-up a cancelled exchange gets, timed apart from the threads that run it. */
class ExchangeHangUpTest {
    /** One thread, as the shared timer has, so a hang-up that ran on it would hold back every other. */
    private val timer = ScheduledThreadPoolExecutor(1)

    @After
    fun stopTimer() {
        timer.shutdownNow()
    }

    @Test
    fun `the hang-up goes on past one budget while the exchange is still running`() {
        val started = System.nanoTime()
        val lastHangUp = AtomicLong()
        val exchangeEnded = AtomicBoolean(false)
        // The disconnect [ExchangeHangUp.end] makes is the exchange's own, not a hang-up.
        val hangUp = ExchangeHangUp { if (!exchangeEnded.get()) lastHangUp.set(System.nanoTime() - started) }
        // Ends as an exchange whose reopened connects each stall for their own timeout would.
        val ending =
            thread(isDaemon = true) {
                Thread.sleep(SHORT_BUDGET_MILLIS * 5 / 2)
                exchangeEnded.set(true)
                hangUp.end()
            }

        val cap = ExchangeHangUp.capFor(SHORT_BUDGET_MILLIS)
        hangUp.afterCancel(timer, ExchangeHangUp.RUNNER, cap, SHORT_GAP_MILLIS, SHORT_GAP_MILLIS)
        ending.join()

        assertTrue(
            "the hang-up stopped while the exchange still ran",
            lastHangUp.get() >= TimeUnit.MILLISECONDS.toNanos(SHORT_BUDGET_MILLIS * 2),
        )
    }

    @Test
    fun `the hang-up stops at its cap when the exchange never ends`() {
        val hangUps = AtomicInteger()
        val hangUp = ExchangeHangUp { hangUps.incrementAndGet() }

        hangUp.afterCancel(timer, ExchangeHangUp.RUNNER, SHORT_BUDGET_MILLIS, SHORT_GAP_MILLIS, SHORT_GAP_MILLIS)
        Thread.sleep(SHORT_BUDGET_MILLIS + SETTLE_MILLIS)
        val atCap = hangUps.get()
        Thread.sleep(SHORT_GAP_MILLIS * 6)

        assertTrue("the hang-up never repeated", atCap >= 2)
        assertEquals("the hang-up outlived its cap", atCap, hangUps.get())
    }

    @Test
    fun `no hang-up follows the end of the exchange`() {
        val hangUps = AtomicInteger()
        val hangUp = ExchangeHangUp { hangUps.incrementAndGet() }
        val handedOut = AtomicInteger()
        val runner = Executor { task -> handedOut.incrementAndGet().also { ExchangeHangUp.RUNNER.execute(task) } }

        hangUp.afterCancel(timer, runner, SHORT_BUDGET_MILLIS * 4, SHORT_GAP_MILLIS, SHORT_GAP_MILLIS)
        Thread.sleep(SHORT_GAP_MILLIS * 3)
        hangUp.end()
        val atEnd = hangUps.get()
        // One hang-up scheduled before the end may still be handed out, and finds the exchange ended.
        Thread.sleep(SHORT_GAP_MILLIS * 3)
        val settled = handedOut.get()
        Thread.sleep(SHORT_GAP_MILLIS * 6)

        assertEquals("a hang-up ran after the exchange ended", atEnd, hangUps.get())
        assertEquals("the hang-ups went on being handed out after the exchange ended", settled, handedOut.get())
    }

    @Test
    fun `two cancelled exchanges on a one-thread timer each go on hanging up while one's repeat blocks`() {
        val unblock = CountDownLatch(1)
        val slowCalls = AtomicInteger()
        // Its first hang-up returns, so its blocking one is a repeat, which is what the timer hands out.
        val slow =
            ExchangeHangUp {
                if (slowCalls.incrementAndGet() >
                    1
                ) {
                    unblock.await(BOUND_MILLIS, TimeUnit.MILLISECONDS)
                }
            }
        val quickHangUps = AtomicInteger()
        val quick = ExchangeHangUp { quickHangUps.incrementAndGet() }

        try {
            slow.afterCancel(timer, ExchangeHangUp.RUNNER, BOUND_MILLIS, SHORT_GAP_MILLIS, SHORT_GAP_MILLIS)
            quick.afterCancel(timer, ExchangeHangUp.RUNNER, BOUND_MILLIS, SHORT_GAP_MILLIS, SHORT_GAP_MILLIS)
            Thread.sleep(SHORT_GAP_MILLIS * 10)

            assertTrue("the slow exchange never repeated its hang-up", slowCalls.get() >= 2)
            assertTrue("one blocked disconnect held back the other exchange", quickHangUps.get() >= 4)
        } finally {
            unblock.countDown()
            slow.end()
            quick.end()
        }
    }

    @Test
    fun `a disconnect that throws reaches no thread, and the hang-ups go on`() {
        val attempts = AtomicInteger()
        val escaped = Collections.synchronizedList(mutableListOf<Throwable>())
        // Fails a hang-up the way a worker thread would, so a throw that is not caught is recorded.
        val runner =
            Executor { task ->
                thread(isDaemon = true) {
                    try {
                        task.run()
                    } catch (e: Throwable) {
                        escaped += e
                    }
                }
            }
        val hangUp =
            ExchangeHangUp {
                attempts.incrementAndGet()
                throw NullPointerException("the reading thread cleared the connection")
            }

        hangUp.afterCancel(timer, runner, SHORT_BUDGET_MILLIS, SHORT_GAP_MILLIS, SHORT_GAP_MILLIS)
        Thread.sleep(SHORT_GAP_MILLIS * 6)
        hangUp.end()

        assertEquals("a failed disconnect escaped", emptyList<Throwable>(), escaped.toList())
        assertTrue("one failed disconnect stopped the rest", attempts.get() >= 3)
    }

    private companion object {
        const val SHORT_BUDGET_MILLIS = 400L
        const val SHORT_GAP_MILLIS = 20L
        const val BOUND_MILLIS = 3_000L

        /** Long enough for a hang-up scheduled just before the cap to have run and returned. */
        const val SETTLE_MILLIS = 200L
    }
}
