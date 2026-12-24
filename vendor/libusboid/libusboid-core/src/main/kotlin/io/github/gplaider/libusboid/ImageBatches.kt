package io.github.gplaider.libusboid

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

private fun InputStream.fillBatch(buffer: ByteArray, bytes: Int, base: Long) {
    var filled = 0
    while (filled < bytes) {
        val n = read(buffer, filled, bytes - filled)
        if (n == -1) throw EOFException("Source ended after ${base + filled} bytes")
        if (n !in 1..(bytes - filled)) throw IOException("Invalid source read count $n")
        filled += n
    }
}

/** Only the calling thread consumes batches. Never queue a second speculative read. */
internal fun consumeImage(
    source: InputStream,
    bytes: Long,
    prefetch: Boolean,
    consume: (ByteArray, Int, Long) -> Unit,
) {
    require(bytes >= 0)
    if (bytes == 0L) return
    val size = minOf(bytes, 2097152L).toInt()
    var current = ByteArray(size)
    var spare = if (prefetch && bytes > size) ByteArray(size) else null
    val reader = if (spare == null) null else Executors.newSingleThreadExecutor { task ->
        Thread(task, "libusboid-image-reader")
    }
    var pending: Future<*>? = null
    var offset = 0L
    try {
        while (offset < bytes) {
            val count = minOf(bytes - offset, size.toLong()).toInt()
            if (pending == null) {
                source.fillBatch(current, count, offset)
            } else {
                try {
                    pending.get()
                } catch (error: ExecutionException) {
                    throw error.cause ?: error
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Interrupted awaiting image data").apply { initCause(error) }
                }
            }
            val next = offset + count
            val destination = spare
            if (destination != null && next < bytes) {
                val length = minOf(bytes - next, size.toLong()).toInt()
                pending = reader!!.submit { source.fillBatch(destination, length, next) }
            }
            consume(current, count, offset)
            if (destination != null) {
                spare = current
                current = destination
            }
            offset = next
        }
    } finally {
        // A caller-owned stream must never be read after this method returns.
        if (reader != null) {
            reader.shutdown()
            var interrupted = false
            while (!reader.isTerminated) {
                try {
                    reader.awaitTermination(1, TimeUnit.DAYS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}
