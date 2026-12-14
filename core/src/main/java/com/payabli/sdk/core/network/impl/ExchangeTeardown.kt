package com.payabli.sdk.core.network.impl

import com.payabli.sdk.core.logging.LogField
import com.payabli.sdk.core.logging.SdkLogger
import com.payabli.sdk.core.logging.warn
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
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
 * @property logger where a failed disconnect and a hang-up that reached its cap are reported.
 */
internal class ExchangeTeardown(
    private val disconnect: () -> Unit,
    private val logger: SdkLogger,
) {
    private val lock = Any()
    private var ended = false
    private val endedSignal = CountDownLatch(1)
    private val failureReported = AtomicBoolean(false)

    /** Disconnects, unless the exchange has already ended: a connection it handed back is no longer its own. */
    fun hangUp() {
        synchronized(lock) {
            if (!ended) disconnectQuietly()
        }
    }

    /**
     * Hangs up at once on the cancelling thread, then hands the repeats to [executor] so that thread is not held.
     *
     * @param executor where the repeated hang-ups run; it must run a task beside the blocked exchange, as an IO pool does.
     * @param cap how long the repeats may run if the exchange never ends.
     */
    fun afterCancel(
        executor: Executor,
        cap: Duration,
    ) {
        hangUp()
        val canceller = Thread.currentThread()
        val handingOff = AtomicBoolean(true)
        try {
            executor.execute {
                // An executor that runs the task inline would hold the cancelling thread until the exchange ends.
                if (!(handingOff.get() && Thread.currentThread() === canceller)) hangUpUntilEnded(cap)
            }
        } catch (_: Exception) {
            // A refusal, or a dispatcher's own failure wrapped by kotlinx, leaves the one hang-up above.
        } finally {
            handingOff.set(false)
        }
    }

    /**
     * Marks the exchange ended, disconnecting first when it failed. Under the lock, so no hang-up runs after it.
     *
     * @param failed whether the exchange threw, which leaves its stream unread and its socket not worth keeping.
     */
    fun end(failed: Boolean) {
        synchronized(lock) {
            if (failed) disconnectQuietly()
            ended = true
        }
        endedSignal.countDown()
    }

    /**
     * Waits for the end and hangs up after each wait that it outlasts, the wait starting at [firstGap] and doubling
     * up to [maxGap], until the exchange ends or [cap] has passed.
     *
     * @param cap how long to keep going if the exchange never ends.
     * @param firstGap the first wait between hang-ups.
     * @param maxGap the longest wait between hang-ups.
     * @return whether the exchange ended before the cap, false too when the thread was interrupted.
     */
    fun hangUpUntilEnded(
        cap: Duration,
        firstGap: Duration = FIRST_GAP,
        maxGap: Duration = MAX_GAP,
    ): Boolean {
        val stopsAt = System.nanoTime() + cap.inWholeNanoseconds
        var gapMillis = firstGap.inWholeMilliseconds
        while (true) {
            val ended =
                try {
                    endedSignal.await(gapMillis, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    // An interrupt left on a shared worker ends the repeats, never the app; the flag stays for its owner.
                    Thread.currentThread().interrupt()
                    return false
                }
            if (ended) return true
            if (System.nanoTime() - stopsAt >= 0) {
                logger.warn(LogField.safe("timeoutMs", cap.inWholeMilliseconds)) { "hang-up stopped at its cap" }
                return false
            }
            hangUp()
            gapMillis = minOf(gapMillis * 2, maxGap.inWholeMilliseconds)
        }
    }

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

    internal companion object {
        internal val FIRST_GAP: Duration = 50.milliseconds
        internal val MAX_GAP: Duration = 1.seconds

        /** Whole-call budgets the repeats may run for, so steps a disconnect cannot stop still end inside it. */
        internal const val CAP_BUDGETS: Int = 4
    }
}
