package io.github.gplaider.libusboid

import java.io.IOException
import java.nio.ByteBuffer

/**
 * One optional, idle-only bank of USB buffers, used by one command on one
 * thread. The eight-slot layout is always width four. Only 64 KiB reads may
 * use sixteen slots (width four or eight); their slots still fit in the same
 * 2 MiB shared group storage. Each aligned span is compared before any slot
 * in it is reused, and the queue must use these exact views for submissions.
 */
class ReadGroup(val bytes: Int, storage: ByteBuffer, val depth: Int, val width: Int) {
    /** Preserve the original eight-slot, width-four public layout. */
    constructor(bytes: Int, storage: ByteBuffer) : this(bytes, storage, 8, 4)

    init {
        require(bytes == 65536 || bytes == 131072 || bytes == 262144)
        require((depth == 8 && width == 4) ||
            (bytes == 65536 && depth == 16 && (width == 4 || width == 8)))
        require(storage.isDirect && !storage.isReadOnly && storage.capacity() >= bytes * depth)
    }

    private fun view(first: Int, count: Int): ByteBuffer {
        val item = storageView.duplicate()
        item.clear().position(first * bytes).limit((first + count) * bytes)
        return item.slice()
    }

    private val storageView = storage
    private val slots = Array(depth) { view(it, 1) }
    // Precreate read-only width-sized aligned spans for full or partial compares.
    private val spans = Array(depth / width) { view(width * it, width).asReadOnlyBuffer() }

    fun buffer(index: Int): ByteBuffer = slots[index]

    internal fun validate(index: Int, actual: ByteBuffer) {
        if (actual !== slots[index] || actual.position() != 0 || actual.remaining() != bytes) {
            throw IOException("Unexpected grouped IN completion at slot " + index)
        }
    }

    internal fun span(first: Int, count: Int): ByteBuffer {
        check(first in 0 until depth && first % width == 0 && count in 1..width &&
            first + count <= depth)
        val buffer = spans[first / width]
        buffer.clear().limit(count * bytes)
        return buffer
    }
}

/** Drain posted requests before returning control to the ordinary scheduler. */
internal class GroupedReadback(
    private val queue: BulkReadQueue,
    private val clock: ReadClock,
    private val slowNs: Long,
) {
    // Sixteen entries cover both the original eight-slot and deep layouts.
    private val cost = LongArray(16)
    var used = 0
        private set
    var mismatch = -1
        private set

    fun read(
        requested: Int,
        limit: Int,
        comparator: ReadbackComparator,
        reference: ByteArray,
        offset: Int,
        timeoutMs: Int,
        feedback: TransferPortions,
        testing: () -> Boolean,
    ): Boolean {
        // Keep the existing caller contract even for sixteen slots and width eight.
        require(limit >= 8 * requested && limit % (4 * requested) == 0)
        require(offset >= 0 && offset <= reference.size - limit)
        val group = queue.beginReadGroup(requested) ?: return false
        check(group.bytes == requested)
        val depth = group.depth
        val width = group.width
        var submitted = 0
        var head = 0
        var pending = 0
        var drain = false
        used = 0
        mismatch = -1
        do {
            while (!drain && pending < depth && submitted < limit) {
                val slot = (head + pending) % depth
                val start = clock.nanos()
                queue.enqueue(requested)
                val ns = clock.nanos() - start
                cost[slot] = ns
                submitted += requested
                pending++
                if (ns >= slowNs) drain = true
            }
            // Slow submission may leave a short group. Compare exactly the
            // completed prefix, including a final partial span if necessary.
            val count = minOf(pending, width)
            check(count > 0)
            repeat(count) { i ->
                val slot = (head + i) % depth
                val wasTesting = testing()
                val start = clock.nanos()
                val actual = queue.receive(timeoutMs)
                val elapsed = clock.nanos() - start + cost[slot]
                group.validate(slot, actual)
                val accounted = if (feedback is ResponsiveReadWindow.Trial && wasTesting) 0L else elapsed
                feedback.transferred(requested, accounted)
                if (elapsed >= slowNs || feedback.requestBytes != requested || testing()) drain = true
            }
            if (mismatch < 0) {
                val index = comparator.mismatch(reference, offset + used, group.span(head, count))
                if (index >= 0) {
                    mismatch = used + index
                    drain = true
                }
            }
            pending -= count
            used += count * requested
            head = (head + count) % depth
        } while (pending > 0 || (!drain && submitted < limit))
        check(used == submitted && pending == 0)
        // Exceptions deliberately leave the queue owned by its close path.
        queue.finishReadGroup()
        return true
    }
}
