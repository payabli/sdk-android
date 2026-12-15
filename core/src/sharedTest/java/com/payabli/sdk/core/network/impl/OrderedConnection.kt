package com.payabli.sdk.core.network.impl

import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A real connection with a hook in front of one call, so a test can put a cancel at an exact point of the exchange.
 *
 * Forwards every member the transport touches. A member it misses would land on this wrapper's own fields instead of
 * the real connection's, which `assertTheWrapperForwardsWhatTheServiceSets` checks.
 *
 * @property delegate the platform's connection, which does the work.
 * @property at the call the hook runs in front of.
 * @property hook runs once, before [at] reaches the real connection.
 */
internal class OrderedConnection(
    val delegate: HttpURLConnection,
    private val at: Step,
    private val hook: (OrderedConnection) -> Unit,
) : HttpURLConnection(delegate.url) {
    /** The calls a hook can run in front of. [OPENING] is whichever call reaches the network first. */
    enum class Step { OPENING, CONNECT, OUTPUT, RESPONSE_CODE }

    private val hooked = AtomicBoolean(false)
    private val opened = AtomicBoolean(false)

    /** When, by `System.nanoTime`, each `disconnect()` began. */
    val disconnects: MutableList<Long> = CopyOnWriteArrayList()

    /** The name of the thread each disconnect ran on, in the order of [disconnects]. */
    val disconnectThreads: MutableList<String> = CopyOnWriteArrayList()

    /** When the hooked call went on to the real connection, or null if it never did. */
    @Volatile
    var proceededAt: Long? = null
        private set

    /** Set to make `disconnect()` throw after recording, as a platform's own race could. */
    @Volatile
    var disconnectThrows: Boolean = false

    private fun before(step: Step) {
        val first = opened.compareAndSet(false, true)
        val matches = at == step || (at == Step.OPENING && first)
        if (matches && hooked.compareAndSet(false, true)) {
            hook(this)
            proceededAt = System.nanoTime()
        }
    }

    override fun connect() {
        before(Step.CONNECT)
        delegate.connect()
    }

    override fun getOutputStream(): OutputStream {
        before(Step.OUTPUT)
        return delegate.outputStream
    }

    override fun getResponseCode(): Int {
        before(Step.RESPONSE_CODE)
        return delegate.responseCode
    }

    /** Runs once when the body's last byte has been read, before the stream is closed. */
    @Volatile
    var onEndOfBody: ((OrderedConnection) -> Unit)? = null

    override fun getInputStream(): InputStream {
        before(Step.RESPONSE_CODE)
        val stream = delegate.inputStream
        return object : FilterInputStream(stream) {
            override fun read(
                b: ByteArray,
                off: Int,
                len: Int,
            ): Int = super.read(b, off, len).also { if (it < 0) endOfBody() }

            override fun read(): Int = super.read().also { if (it < 0) endOfBody() }
        }
    }

    private fun endOfBody() {
        onEndOfBody?.also { onEndOfBody = null }?.invoke(this)
    }

    override fun getErrorStream(): InputStream? = delegate.errorStream

    override fun getHeaderFields(): MutableMap<String?, MutableList<String>> = delegate.headerFields

    override fun disconnect() {
        disconnects += System.nanoTime()
        disconnectThreads += Thread.currentThread().name
        if (disconnectThrows) throw IllegalStateException("disconnect failed on purpose")
        delegate.disconnect()
    }

    override fun usingProxy(): Boolean = delegate.usingProxy()

    override fun setRequestMethod(method: String) {
        delegate.requestMethod = method
    }

    override fun getRequestMethod(): String = delegate.requestMethod

    override fun setConnectTimeout(timeout: Int) {
        delegate.connectTimeout = timeout
    }

    override fun getConnectTimeout(): Int = delegate.connectTimeout

    override fun setReadTimeout(timeout: Int) {
        delegate.readTimeout = timeout
    }

    override fun getReadTimeout(): Int = delegate.readTimeout

    override fun setUseCaches(usecaches: Boolean) {
        delegate.useCaches = usecaches
    }

    override fun getUseCaches(): Boolean = delegate.useCaches

    override fun setInstanceFollowRedirects(followRedirects: Boolean) {
        delegate.instanceFollowRedirects = followRedirects
    }

    override fun getInstanceFollowRedirects(): Boolean = delegate.instanceFollowRedirects

    override fun setRequestProperty(
        key: String,
        value: String?,
    ) {
        delegate.setRequestProperty(key, value)
    }

    override fun getRequestProperty(key: String): String? = delegate.getRequestProperty(key)

    override fun setDoOutput(dooutput: Boolean) {
        delegate.doOutput = dooutput
    }

    override fun getDoOutput(): Boolean = delegate.doOutput

    override fun setFixedLengthStreamingMode(contentLength: Int) {
        delegate.setFixedLengthStreamingMode(contentLength)
    }

    override fun setFixedLengthStreamingMode(contentLength: Long) {
        delegate.setFixedLengthStreamingMode(contentLength)
    }
}
