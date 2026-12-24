package io.github.gplaider.libusboid

import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Single outstanding bulk OUT on an exclusively owned connection. Implementations
 * must keep the submitted buffer alive, advance it by the actual transfer count
 * and return the platform's request object. retire must close the connection even
 * if cancellation fails. A declined or thrown submission may have reached USB.
 */
interface BulkWriteRequest : Closeable {
    val request: Any
    fun submit(buffer: ByteBuffer): Boolean
    fun waitFor(timeoutMs: Int): Any?
    fun retire()
}

/** Optional capability for large, explicitly qualified verified WRITEs only. */
interface BulkWriteRequestProvider {
    fun openWriteRequest(): BulkWriteRequest?
}

/**
 * Each send waits for *its own* exact completion before another OUT, IN, or
 * status request can be issued. The scratch path and the source view path
 * are selected before the WRITE header and never interchanged mid-command.
 */
internal class VerifiedOutput(
    private val endpoint: BulkWriteRequest,
    private val capacity: Int,
) : Closeable {
    init { require(capacity == 4194304 || capacity == 8388608) }
    private var copy: ByteBuffer? = null
    private var active = false
    private var closed = false

    fun prepare(bytes: ByteArray, start: Int, length: Int, source: ByteBuffer?): Command {
        check(!active && !closed)
        require(length in 512..8388608 && length % 512 == 0 && start in 0..bytes.size - length)
        if (source == null) {
            if (copy == null) copy = ByteBuffer.allocateDirect(capacity)
        } else {
            require(source.isDirect && source.hasArray() && !source.isReadOnly)
            require(source.array() === bytes && source.arrayOffset() == start)
            require(source.position() == 0 && source.limit() >= length)
        }
        return Command(bytes, start, length, source?.duplicate()).also { active = true }
    }

    inner class Command internal constructor(
        private val bytes: ByteArray,
        private val start: Int,
        private val length: Int,
        private val source: ByteBuffer?,
    ) {
        private var sent = 0
        private var waiting = false
        private var finished = false

        fun send(data: ByteArray, offset: Int, count: Int, timeoutMs: Int): Int {
            check(!closed && active && !finished && !waiting)
            waiting = true
            try {
                check(data === bytes && offset == start + sent)
                check(count in 512..capacity && count % 512 == 0 && count <= length - sent && timeoutMs > 0)
                val buffer = if (source != null) {
                    source.limit(sent + count)
                    source.position(sent)
                    source.slice().also {
                        check(it.isDirect && it.array() === bytes && it.arrayOffset() == offset)
                    }
                } else {
                    checkNotNull(copy).apply {
                        clear()
                        put(data, offset, count)
                        flip()
                    }
                }
                check(buffer.position() == 0 && buffer.limit() == count)
                val expected = endpoint.request
                if (!endpoint.submit(buffer)) throw IOException("USB OUT submission failed")
                if (endpoint.waitFor(timeoutMs) !== expected ||
                    buffer.position() != count || buffer.limit() != count) {
                    throw IOException("Missing, unexpected or incomplete USB OUT completion")
                }
                sent += count
                waiting = false
                return count
            } catch (failure: Throwable) {
                // No reset, CSW, retry or other USB operation after ambiguity.
                runCatching { close() }
                if (failure is InterruptedException) Thread.currentThread().interrupt()
                throw failure
            }
        }

        fun finish() {
            check(!closed && active && !finished && !waiting && sent == length)
            finished = true
            active = false
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        if (active) endpoint.retire() else endpoint.close()
        copy = null
    }
}
