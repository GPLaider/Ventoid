package io.github.gplaider.libusboid.android

import io.github.gplaider.libusboid.ReadGroup
import java.nio.ByteBuffer

/**
 * Each slot owns one buffer and one Android request. Two extra 256 KiB slots
 * can be used only when every pending request fits that limit. The large
 * buffers are never aliased. Allocate the entire ring before the first WRITE.
 */
internal class ReadRequestRing(
    private val bytes: Int,
    expand: Boolean = bytes == LARGE,
    grouped: Boolean = false,
    deepWidth: Int = 0,
) {
    init {
        require(bytes == SMALL || bytes == 1048576 || bytes == LARGE)
        require(!expand || bytes == LARGE)
        require(!grouped || expand)
        // Zero keeps the original eight-slot groups; nonzero deep width applies
        // only to grouped rings and only to the 64 KiB layout.
        require(deepWidth == 0 || (grouped && (deepWidth == 4 || deepWidth == 8)))
    }
    val depth = if (bytes == LARGE) 2 else minOf(4, LARGE / bytes)
    val narrowDepth = if (expand) 4 else depth
    private val data = Array(narrowDepth) { ByteBuffer.allocateDirect(if (it < depth) bytes else SMALL) }
    // This separate 2 MiB allocation is never used for status or an ordinary
    // request. At most one of its three layouts is active; the 16-slot 64 KiB
    // layout uses only its first 1 MiB and keeps 128/256 KiB at eight slots.
    private val groups = if (grouped) {
        val storage = ByteBuffer.allocateDirect(8 * SMALL)
        Array(3) { index ->
            val size = SMALL shr index
            if (size == 65536 && deepWidth > 0) ReadGroup(size, storage, 16, deepWidth)
            else ReadGroup(size, storage)
        }
    } else null
    // Sixteen request handles are needed only for the deep 64 KiB layout.
    val handles = if (!grouped) narrowDepth else if (deepWidth > 0) 16 else 8
    private var group: ReadGroup? = null
    private var maxSmall = depth
    private var active = depth
    fun enableSmallRequests(): Int {
        check(pending == 0 && group == null)
        maxSmall = narrowDepth
        return maxSmall
    }
    private var head = 0
    var pending = 0
        private set

    fun reserved(index: Int): Int {
        check(index in 0 until pending)
        return (head + index) % active
    }

    fun buffer(slot: Int): ByteBuffer = group?.buffer(slot) ?: data[slot]

    fun beginReadGroup(size: Int): ReadGroup? {
        check(pending == 0 && group == null)
        val layouts = groups ?: return null
        check(maxSmall == 4)
        val layout = layouts.firstOrNull { it.bytes == size } ?: throw IllegalArgumentException("Group size")
        head = 0
        active = layout.depth
        group = layout
        return layout
    }

    fun finishReadGroup() {
        check(pending == 0 && group != null)
        group = null
        head = 0
        active = depth
    }

    fun reserve(length: Int): Int {
        require(length in 1..bytes)
        // Status follows the final data completion. Keep its ring so the
        // completed buffer can still be compared while status is in flight.
        val current = group
        if (current != null) {
            check(length == current.bytes)
        } else if (pending == 0 && length != 13) {
            active = if (length <= SMALL) maxSmall else depth
            head %= active
        }
        check(pending < active)
        check(active == depth || length <= SMALL)
        val slot = (head + pending) % active
        val dst = buffer(slot)
        dst.clear()
        dst.limit(length)
        // A throwing or declined submission may already be in the kernel.
        // Keep it reserved so closing the queue retires the connection.
        pending++
        return slot
    }

    fun complete(): ByteBuffer {
        check(pending > 0)
        val buffer = buffer(head)
        buffer.flip()
        head = (head + 1) % active
        pending--
        return buffer
    }

    private companion object {
        const val LARGE = 2097152
        const val SMALL = 262144
    }
}
