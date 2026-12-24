package com.payabli.example.app.demo.net

import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Disconnects one exchange's connection after its caller is cancelled, and again until the exchange ends. A write
 * after a disconnect opens the connection again, so one disconnect can miss a read that a slow server keeps alive.
 *
 * @property disconnect disconnects the exchange's connection.
 */
internal class ExchangeHangUp(
    private val disconnect: () -> Unit,
) {
    private val lock = Any()
    private var ended = false

    /** Disconnects, unless the exchange has ended. */
    fun hangUp() {
        synchronized(lock) {
            if (!ended) disconnectQuietly()
        }
    }

    /** Disconnects the exchange that has just returned, and stops every later hang-up. */
    fun end() {
        synchronized(lock) {
            try {
                disconnectQuietly()
            } finally {
                ended = true
            }
        }
    }

    /**
     * Hangs up on [runner] at once, then again after each wait, the wait starting at [firstGapMillis] and doubling up
     * to [maxGapMillis], until the exchange ends or [capMillis] has passed. No thread waits between hang-ups, and the
     * next wait starts only once a hang-up returns, so one exchange has at most one in flight.
     *
     * @param timer times the waits, and runs nothing else.
     * @param runner runs each hang-up, off the cancelling thread.
     * @param capMillis how long the hang-ups may go on if the exchange never ends.
     * @param firstGapMillis the first wait between hang-ups.
     * @param maxGapMillis the longest wait between hang-ups.
     */
    fun afterCancel(
        timer: ScheduledExecutorService,
        runner: Executor,
        capMillis: Long,
        firstGapMillis: Long = FIRST_GAP_MILLIS,
        maxGapMillis: Long = MAX_GAP_MILLIS,
    ) {
        val stopsAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(capMillis)
        Repeats(timer, runner, stopsAt, maxGapMillis).run(firstGapMillis)
    }

    private fun hasEnded(): Boolean = synchronized(lock) { ended }

    private fun disconnectQuietly() {
        try {
            disconnect()
        } catch (_: RuntimeException) {
            // The JVM's disconnect can throw when it races the reading thread, which would end the app from a worker.
        }
    }

    /**
     * One cancellation's chain of hang-ups, each scheduling the next.
     *
     * @property timer times the waits.
     * @property runner runs each hang-up.
     * @property stopsAt the [System.nanoTime] past which no hang-up is made.
     * @property maxGapMillis the longest wait between hang-ups.
     */
    private inner class Repeats(
        private val timer: ScheduledExecutorService,
        private val runner: Executor,
        private val stopsAt: Long,
        private val maxGapMillis: Long,
    ) {
        /**
         * Hangs up on the runner, then schedules the next.
         *
         * @param gapMillis the wait before the next hang-up.
         */
        fun run(gapMillis: Long) {
            try {
                runner.execute { hangUpThenWait(gapMillis) }
            } catch (_: RejectedExecutionException) {
                // A runner that refuses leaves the hang-ups already made.
            }
        }

        private fun hangUpThenWait(gapMillis: Long) {
            if (System.nanoTime() - stopsAt >= 0) return
            hangUp()
            if (hasEnded()) return
            try {
                timer.schedule({ run(minOf(gapMillis * 2, maxGapMillis)) }, gapMillis, TimeUnit.MILLISECONDS)
            } catch (_: RejectedExecutionException) {
                // A timer that refuses leaves the hang-ups already made.
            }
        }
    }

    internal companion object {
        const val FIRST_GAP_MILLIS = 50L
        const val MAX_GAP_MILLIS = 1_000L

        /** How many budgets a cancelled exchange gets to end, each reopened connect costing at most its timeout. */
        private const val CAP_BUDGETS = 4L

        /**
         * How long the hang-ups may go on for one exchange.
         *
         * @param budgetMillis the exchange's whole budget.
         * @return [CAP_BUDGETS] budgets.
         */
        fun capFor(budgetMillis: Long): Long = budgetMillis * CAP_BUDGETS

        /** One daemon thread that times every exchange's waits, and ends when none is pending. */
        val TIMER: ScheduledExecutorService by lazy {
            ScheduledThreadPoolExecutor(1, daemonThreads("token-server-hang-up-timer")).apply {
                setKeepAliveTime(IDLE_SECONDS, TimeUnit.SECONDS)
                allowCoreThreadTimeOut(true)
            }
        }

        /** Runs each hang-up on a daemon thread of its own while it lasts, so one that blocks holds back no other. */
        val RUNNER: ExecutorService by lazy {
            ThreadPoolExecutor(
                0,
                Int.MAX_VALUE,
                IDLE_SECONDS,
                TimeUnit.SECONDS,
                SynchronousQueue(),
                daemonThreads("token-server-hang-up"),
            )
        }

        private const val IDLE_SECONDS = 10L

        /**
         * Makes the hang-up threads as daemons at normal priority, which each would otherwise copy from the thread that
         * first needed one.
         *
         * @param name each thread's name.
         * @return the factory.
         */
        private fun daemonThreads(name: String): ThreadFactory =
            ThreadFactory { task ->
                Thread(task, name).apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY
                }
            }
    }
}
