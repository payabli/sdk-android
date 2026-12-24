package com.payabli.sdk.core.network.impl

import com.payabli.sdk.core.logging.LogCategory
import com.payabli.sdk.core.logging.LogLevel
import com.payabli.sdk.core.logging.RecordingLogSink
import com.payabli.sdk.core.logging.impl.DefaultSdkLogger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ExchangeTeardownTest {
    private val sink = RecordingLogSink()
    private val disconnects = AtomicInteger()
    private val teardown =
        ExchangeTeardown({ disconnects.incrementAndGet() }, DefaultSdkLogger(LogCategory.NETWORK, sink))
    private val timer = ScheduledThreadPoolExecutor(1)
    private val runner = Executors.newCachedThreadPool()

    @After
    fun stopTimer() {
        timer.shutdownNow()
        runner.shutdownNow()
    }

    private fun awaitUntil(
        millis: Long,
        condition: () -> Boolean,
    ): Boolean {
        val stopsAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
        while (System.nanoTime() - stopsAt < 0) {
            if (condition()) return true
            Thread.sleep(5)
        }
        return condition()
    }

    @Test
    fun `the repeats go on hanging up while the exchange runs`() {
        teardown.afterCancel(timer, runner, cap = 10.seconds, firstGap = 20.milliseconds, maxGap = 40.milliseconds)

        val repeated = awaitUntil(3_000) { disconnects.get() >= 4 }
        teardown.end(failed = false)

        assertTrue("hung up ${disconnects.get()} times", repeated)
    }

    @Test
    fun `the repeats stop at their cap and say so`() {
        teardown.afterCancel(
            timer,
            runner,
            cap = 200.milliseconds,
            firstGap = 20.milliseconds,
            maxGap = 40.milliseconds,
        )

        val reported =
            awaitUntil(3_000) { sink.records.any { it.level == LogLevel.WARN && it.message.contains("cap") } }
        val atCap = disconnects.get()
        Thread.sleep(300)

        assertTrue("the cap was never reported", reported)
        assertEquals("hang-ups after the cap", atCap, disconnects.get())
        assertEquals(1, sink.records.count { it.level == LogLevel.WARN && it.message.contains("cap") })
    }

    @Test
    fun `the repeats stop as soon as the exchange ends`() {
        val counting = CountingTimer()
        try {
            teardown.afterCancel(
                counting,
                runner,
                cap = 10.seconds,
                // Far longer than any pause before the end below, so no tick is under way when it lands.
                firstGap = 500.milliseconds,
                maxGap = 50.milliseconds,
            )

            teardown.end(failed = false)
            val scheduledAtEnd = counting.scheduled.get()
            Thread.sleep(900)

            assertEquals("repeats scheduled after the end", scheduledAtEnd, counting.scheduled.get())
            assertEquals("hang-ups after the end", 1, disconnects.get())
        } finally {
            counting.shutdownNow()
        }
    }

    @Test
    fun `no thread waits between hang-ups, so one exchange that never ends cannot hold back another's`() {
        val stuck = ExchangeTeardown({}, DefaultSdkLogger(LogCategory.NETWORK, sink))
        stuck.afterCancel(timer, runner, cap = 10.seconds, firstGap = 20.milliseconds, maxGap = 40.milliseconds)

        teardown.afterCancel(timer, runner, cap = 10.seconds, firstGap = 20.milliseconds, maxGap = 40.milliseconds)
        val repeated = awaitUntil(3_000) { disconnects.get() >= 4 }
        teardown.end(failed = false)
        stuck.end(failed = false)

        assertTrue("the second exchange hung up ${disconnects.get()} times on a one-thread timer", repeated)
    }

    @Test
    fun `a disconnect that blocks holds back no other exchange's hang-ups, and holds one thread at most`() {
        val canceller = Thread.currentThread()
        val release = CountDownLatch(1)
        val blocking =
            ExchangeTeardown(
                { if (Thread.currentThread() !== canceller) release.await(5, TimeUnit.SECONDS) },
                DefaultSdkLogger(LogCategory.NETWORK, sink),
            )
        // Counts the blocked exchange's own runner tasks that are under way at once.
        val running = AtomicInteger()
        val mostRunning = AtomicInteger()
        val blockingRunner =
            Executor { task ->
                ExchangeTeardown.RUNNER.execute {
                    mostRunning.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                    try {
                        task.run()
                    } finally {
                        running.decrementAndGet()
                    }
                }
            }
        try {
            blocking.afterCancel(
                timer,
                blockingRunner,
                cap = 10.seconds,
                firstGap = 20.milliseconds,
                maxGap = 40.milliseconds,
            )
            teardown.afterCancel(
                timer,
                ExchangeTeardown.RUNNER,
                cap = 10.seconds,
                firstGap = 20.milliseconds,
                maxGap = 40.milliseconds,
            )

            // Several of the blocked exchange's gaps pass first, so a second hang-up thread has time to start.
            val repeated = awaitUntil(3_000) { disconnects.get() >= 8 }

            assertTrue("the other exchange hung up ${disconnects.get()} times", repeated)
            assertEquals("the blocked exchange's hang-up threads at once", 1, mostRunning.get())
        } finally {
            release.countDown()
            blocking.end(failed = false)
            teardown.end(failed = false)
        }
    }

    @Test
    fun `the shared timer and runner keep no thread alive while idle, and their threads are daemons`() {
        val timer = ExchangeTeardown.TIMER as ScheduledThreadPoolExecutor
        val runner = ExchangeTeardown.RUNNER as ThreadPoolExecutor
        val daemons = mutableListOf<Boolean>()
        timer
            .schedule(
                { daemons += Thread.currentThread().isDaemon },
                0,
                TimeUnit.MILLISECONDS,
            ).get(2, TimeUnit.SECONDS)
        runner.submit { daemons += Thread.currentThread().isDaemon }.get(2, TimeUnit.SECONDS)

        assertTrue("the timer keeps its thread when idle", timer.allowsCoreThreadTimeOut())
        assertEquals("threads the runner keeps when idle", 0, runner.corePoolSize)
        assertEquals(listOf(true, true), daemons)
    }

    @Test
    fun `a hang-up thread made for a low-priority caller runs at normal priority`() {
        var made: Thread? = null
        val caller = Thread { made = ExchangeTeardown.daemonThreads("payabli-hang-up").newThread {} }
        caller.priority = Thread.MIN_PRIORITY
        caller.start()
        caller.join(5_000)

        val thread = checkNotNull(made)
        assertEquals("priority", Thread.NORM_PRIORITY, thread.priority)
        assertTrue("daemon", thread.isDaemon)
        assertEquals("name", "payabli-hang-up", thread.name)
    }

    @Test
    fun `a runner that refuses leaves the hang-ups already made, and says so`() {
        val refusing = Executor { throw RejectedExecutionException("refused") }

        teardown.afterCancel(timer, refusing, cap = 10.seconds, firstGap = 10.milliseconds, maxGap = 10.milliseconds)
        val reported =
            awaitUntil(
                3_000,
            ) { sink.records.any { it.level == LogLevel.WARN && it.message.contains("runner refused") } }

        assertTrue("the refusal was never reported", reported)
        assertEquals("hang-ups", 1, disconnects.get())
    }

    @Test
    fun `an end whose disconnect throws an error still ends the exchange`() {
        val calls = AtomicInteger()
        val failing =
            ExchangeTeardown({
                calls.incrementAndGet()
                throw TeardownError()
            }, DefaultSdkLogger(LogCategory.NETWORK, sink))

        assertThrows(TeardownError::class.java) { failing.end(failed = true) }
        failing.hangUp()

        assertEquals("disconnects, the end's included", 1, calls.get())
    }

    private class TeardownError : Error("disconnect failed on purpose")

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
    fun `a timer that refuses leaves the one hang-up made on the cancelling thread`() {
        timer.shutdown()

        teardown.afterCancel(timer, runner, cap = 1.seconds)

        assertEquals(1, disconnects.get())
    }

    /** A one-thread timer that counts the tasks scheduled on it. */
    private class CountingTimer : ScheduledThreadPoolExecutor(1) {
        val scheduled = AtomicInteger()

        override fun schedule(
            command: Runnable,
            delay: Long,
            unit: TimeUnit,
        ): ScheduledFuture<*> {
            scheduled.incrementAndGet()
            return super.schedule(command, delay, unit)
        }
    }

    @Test
    fun `the wait between hang-ups doubles up to its ceiling`() {
        val delays = CopyOnWriteArrayList<Long>()
        val recording =
            object : ScheduledThreadPoolExecutor(1) {
                override fun schedule(
                    command: Runnable,
                    delay: Long,
                    unit: TimeUnit,
                ): ScheduledFuture<*> {
                    delays += unit.toMillis(delay)
                    return super.schedule(command, delay, unit)
                }
            }
        try {
            teardown.afterCancel(
                recording,
                runner,
                cap = 10.seconds,
                firstGap = 10.milliseconds,
                maxGap = 40.milliseconds,
            )
            awaitUntil(3_000) { delays.size >= 5 }
        } finally {
            teardown.end(failed = false)
            recording.shutdownNow()
        }

        assertEquals(listOf(10L, 20L, 40L, 40L, 40L), delays.take(5))
    }

    @Test
    fun `the repeats run for four whole-call budgets, never less than the socket timeouts`() {
        assertEquals(40.seconds, ExchangeTeardown.capFor(10.seconds, 25.seconds))
        assertEquals(25.seconds, ExchangeTeardown.capFor(1.seconds, 25.seconds))
    }

    @Test
    fun `the first hang-up is made before the repeats are scheduled`() {
        var disconnectsAtSchedule = -1
        val recording =
            object : ScheduledThreadPoolExecutor(1) {
                override fun schedule(
                    command: Runnable,
                    delay: Long,
                    unit: TimeUnit,
                ): ScheduledFuture<*> {
                    if (disconnectsAtSchedule < 0) disconnectsAtSchedule = disconnects.get()
                    return super.schedule(command, delay, unit)
                }
            }
        try {
            teardown.afterCancel(recording, runner, cap = 1.seconds)
            teardown.end(failed = false)

            assertEquals(1, disconnectsAtSchedule)
        } finally {
            recording.shutdownNow()
        }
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
