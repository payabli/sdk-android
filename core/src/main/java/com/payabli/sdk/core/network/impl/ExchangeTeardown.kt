package com.payabli.sdk.core.network.impl

import com.payabli.sdk.core.logging.LogField
import com.payabli.sdk.core.logging.SdkLogger
import com.payabli.sdk.core.logging.warn
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Tears down one exchange's connection after a cancel, and keeps doing so until the exchange ends. A disconnect
 * before the connection opens does nothing, and a stream call after a disconnect can open the connection again,
 * so one disconnect can miss the connection a blocked read is waiting on.
 *
 * @property disconnect disconnects the exchange's connection.
 * @property logger where a failed disconnect, a refused runner and a hang-up that reached its cap are reported.
 */
internal class ExchangeTeardown(
    private val disconnect: () -> Unit,
    private val logger: SdkLogger,
) {
    private val lock = Any()
    private var ended = false
    private val failureReported = AtomicBoolean(false)

    /** Disconnects, unless the exchange has already ended. */
    fun hangUp() {
        synchronized(lock) {
            if (!ended) disconnectQuietly()
        }
    }

    /**
     * Hangs up at once on the cancelling thread, then again on [runner] after each wait, the wait starting at
     * [firstGap] and doubling up to [maxGap], until the exchange ends or [cap] has passed. No thread waits between
     * hang-ups, and the next wait starts only once a hang-up returns, so one exchange has at most one in flight.
     *
     * @param timer times the waits, and runs nothing else.
     * @param runner runs each repeated hang-up.
     * @param cap how long the repeats may go on if the exchange never ends.
     * @param firstGap the first wait between hang-ups.
     * @param maxGap the longest wait between hang-ups.
     */
    fun afterCancel(
        timer: ScheduledExecutorService,
        runner: Executor,
        cap: Duration,
        firstGap: Duration = FIRST_GAP,
        maxGap: Duration = MAX_GAP,
    ) {
        hangUp()
        val repeats =
            Repeats(timer, runner, System.nanoTime() + cap.inWholeNanoseconds, cap, maxGap.inWholeMilliseconds)
        repeats.scheduleAfter(firstGap.inWholeMilliseconds)
    }

    /**
     * Marks the exchange ended, disconnecting first when it failed. Under the lock, so no hang-up runs after it.
     *
     * @param failed whether the exchange threw, which leaves its stream unread and its socket not worth keeping.
     */
    fun end(failed: Boolean) {
        synchronized(lock) {
            try {
                if (failed) disconnectQuietly()
            } finally {
                ended = true
            }
        }
    }

    private fun hasEnded(): Boolean = synchronized(lock) { ended }

    private fun disconnectQuietly() {
        try {
            disconnect()
        } catch (e: RuntimeException) {
            // The JVM's disconnect reads a field the reading thread clears without a lock, and a throw on a worker
            // thread would end the app. Reported once; the next attempt goes on.
            if (failureReported.compareAndSet(false, true)) {
                logger.warn(RedactedCause.chainOf(e)) { "disconnect failed" }
            }
        }
    }

    /**
     * One cancel's chain of scheduled hang-ups, each scheduling the next.
     *
     * @property timer times the waits.
     * @property runner runs each hang-up.
     * @property stopsAt the [System.nanoTime] past which no hang-up is made.
     * @property cap the span [stopsAt] was set from, for the report when it is reached.
     * @property maxGapMillis the longest wait between hang-ups.
     */
    private inner class Repeats(
        private val timer: ScheduledExecutorService,
        private val runner: Executor,
        private val stopsAt: Long,
        private val cap: Duration,
        private val maxGapMillis: Long,
    ) {
        /**
         * Schedules the next hang-up.
         *
         * @param gapMillis how long to wait before it.
         */
        fun scheduleAfter(gapMillis: Long) {
            try {
                timer.schedule({ runOnRunner(gapMillis) }, gapMillis, TimeUnit.MILLISECONDS)
            } catch (_: RejectedExecutionException) {
                // A timer that refuses leaves the hang-ups already made.
            }
        }

        private fun runOnRunner(gapMillis: Long) {
            try {
                runner.execute { runAfter(gapMillis) }
            } catch (_: RejectedExecutionException) {
                logger.warn { "hang-up runner refused" }
            }
        }

        private fun runAfter(gapMillis: Long) {
            if (hasEnded()) return
            if (System.nanoTime() - stopsAt >= 0) {
                logger.warn(LogField.safe("timeoutMs", cap.inWholeMilliseconds)) { "hang-up stopped at its cap" }
                return
            }
            hangUp()
            scheduleAfter(minOf(gapMillis * 2, maxGapMillis))
        }
    }

    internal companion object {
        internal val FIRST_GAP: Duration = 50.milliseconds
        internal val MAX_GAP: Duration = 1.seconds

        /** Whole-call budgets the repeats may run for, so steps a disconnect cannot stop still end inside it. */
        internal const val CAP_BUDGETS: Int = 4

        /**
         * How long the repeats may run for one exchange.
         *
         * @param callTimeout the whole-call budget.
         * @param socketTimeouts the connect and read timeouts together.
         * @return [CAP_BUDGETS] whole-call budgets, and never less than [socketTimeouts].
         */
        internal fun capFor(
            callTimeout: Duration,
            socketTimeouts: Duration,
        ): Duration = maxOf(callTimeout * CAP_BUDGETS, socketTimeouts)

        /** One daemon thread that times every exchange's waits, and ends when none is pending. */
        internal val TIMER: ScheduledExecutorService by lazy {
            ScheduledThreadPoolExecutor(1, daemonThreads("payabli-hang-up-timer")).apply {
                setKeepAliveTime(IDLE_SECONDS, TimeUnit.SECONDS)
                allowCoreThreadTimeOut(true)
            }
        }

        /** Runs each hang-up on a daemon thread of its own while it lasts, so one that blocks holds back no other. */
        internal val RUNNER: ExecutorService by lazy {
            ThreadPoolExecutor(
                0,
                Int.MAX_VALUE,
                IDLE_SECONDS,
                TimeUnit.SECONDS,
                SynchronousQueue(),
                daemonThreads("payabli-hang-up"),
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
        internal fun daemonThreads(name: String): ThreadFactory =
            ThreadFactory { task ->
                Thread(task, name).apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY
                }
            }
    }
}
