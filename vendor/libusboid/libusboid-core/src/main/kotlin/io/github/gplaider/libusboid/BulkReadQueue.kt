package io.github.gplaider.libusboid

import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Optional, dedicated bulk IN queue. Every completed buffer remains valid until
 * the next receive, including when submitting status. Reject out-of-order completions. On
 * failure close cancels outstanding requests and retires the connection.
 */
interface BulkReadQueue : Closeable {
    val depth: Int

    /**
     * Optional opt-in, only on an idle queue with two 2 MiB slots. A return
     * value of four permits four pending requests of at most 256 KiB each.
     * After enabling, drain all pending requests before changing from the
     * small group to a larger size. Providers may keep their original depth.
     */
    fun enableSmallRequests(): Int = depth

    /**
     * Optional, only after small reads have been enabled and the queue is idle.
     * Null means no group has started. Return completions in the exact numbered
     * views, starting at zero, and hold each view until reuse or finishReadGroup.
     */
    fun beginReadGroup(bytes: Int): ReadGroup? = null

    /** End an active group with no pending requests or unfinished comparisons. */
    fun finishReadGroup(): Unit = throw IllegalStateException("Grouping not enabled")

    fun enqueue(length: Int)
    fun receive(timeoutMs: Int): ByteBuffer
}

/** Only consulted on a dedicated, explicitly qualified grouped stream. */
interface BulkReadQueueProvider {
    /** Null means the platform declined the queue before any I/O was submitted. */
    fun openReadQueue(requestBytes: Int): BulkReadQueue?
}

internal fun interface ReadClock { fun nanos(): Long }

/** A single SCSI READ, with at most a bounded number of IN portions outstanding. */
internal class QueuedReadback(
    private val queue: BulkReadQueue,
    private val ceiling: Int,
    val adaptive: Boolean = false,
    private val clock: ReadClock = ReadClock(System::nanoTime),
) : Closeable {
    private val window = if (adaptive) QueuedReadWindow(ceiling) else null
    private var prefixNs = 0L
    private var largeNs = 0L
    private var trialNs = 0L
    private var repeated = false
    private var slowPairNs = 0L
    private var longRead = false
    private var longWindow: LongTransferWindow? = null
    private var responsiveWindow: ResponsiveReadWindow? = null
    private var pendingTrial: ReadPortionTrial? = null
    private var started = false
    private val durations = LongArray(8)
    private val lengths = IntArray(8)
    private val groups = GroupedReadback(queue, clock, SLOW_NS)
    val selectedBytes: Int get() =
        responsiveWindow?.selectedBytes ?: longWindow?.selectedBytes ?: window?.selectedBytes ?: ceiling

    /** Available only on a dedicated connection opted into large verified batches. */
    fun enableLongWindow() {
        check(adaptive && longWindow == null)
        if (ceiling == 2097152) {
            val limit = queue.enableSmallRequests()
            require(limit == depth || limit == 4)
            narrowDepth = limit
        }
        longWindow = LongTransferWindow(ceiling, output = false)
    }

    /** Opt into the responsive read controller only before transfers on a 2 MiB long queue. */
    internal fun enableResponsiveRead() {
        check(!started && adaptive && longWindow != null && responsiveWindow == null)
        require(ceiling == 2097152)
        responsiveWindow = ResponsiveReadWindow(ceiling)
    }

    fun suggestSmallRead() {
        val responsive = responsiveWindow
        if (responsive != null) responsive.suggestSmallRead() else longWindow?.suggestSmallRead()
    }

    private val depth = queue.depth
    private var narrowDepth = depth

    init {
        require(depth in 2..8)
        require(ceiling in 1..1048576 || (ceiling == 2097152 && adaptive && depth == 2))
    }

    fun compare(
        comparator: ReadbackComparator, expected: ByteArray, offset: Int, bytes: Int, timeoutMs: Int, status: ByteArray,
        nextPage: (() -> ReadbackPage)? = null,
    ): Int {
        if (nextPage != null) {
            require(longWindow != null && offset in 0..(expected.size - ReadbackPage.SIZE) && bytes in 8388609..25165824)
        }
        started = true
        val responsive = responsiveWindow
        if (responsive != null || longWindow != null) {
            pendingTrial = null
            val trial = responsive?.begin(bytes) ?: checkNotNull(longWindow).begin(bytes)
            val bad = compareLong(trial, comparator, expected, offset, bytes, timeoutMs, status, nextPage)
            if (bad < 0 && bytes % BATCH == 0) pendingTrial = trial
            return bad
        }
        val policy = window?.takeIf { bytes > 0 && bytes % 2097152 == 0 }
        var requestBytes = selectedBytes
        var prefix = policy?.prefix ?: 0
        prefixNs = 0L
        largeNs = 0L
        trialNs = 0L
        repeated = false
        slowPairNs = 0L
        longRead = bytes > BATCH
        var submitted = 0
        var consumed = 0
        var pending = 0
        var mismatch = -1
        var watch = policy?.watchLarge == true
        var slowSubmit = 0L
        var slowCompletion = 0L
        val started = if (watch) clock.nanos() else 0L
        var trialStart = 0L
        var trialBytes = 0
        while (consumed < bytes) {
            val sampling = prefix != 0
            val portion = if (sampling) prefix else requestBytes
            val slots = if (sampling) 1 else depth
            val start = if (sampling) clock.nanos() else 0L
            // Drain every outstanding portion before changing size. Queue depth
            // and the number of requested bytes remain bounded throughout.
            while (pending < slots && submitted < bytes && !(watch && repeated)) {
                val count = minOf(bytes - submitted, portion)
                val before = if (watch) clock.nanos() else 0L
                queue.enqueue(count)
                if (watch) {
                    val ns = clock.nanos() - before
                    if (ns >= SLOW_NS) {
                        if (slowSubmit != 0L) recordPair(slowSubmit, ns)
                        slowSubmit = ns
                    }
                }
                submitted += count
                pending++
            }
            val before = if (watch) clock.nanos() else 0L
            val buffer = queue.receive(timeoutMs)
            if (watch) {
                val ns = clock.nanos() - before
                if (ns >= SLOW_NS) {
                    if (slowCompletion != 0L) recordPair(slowCompletion, ns)
                    slowCompletion = ns
                }
            }
            if (sampling) {
                prefixNs = clock.nanos() - start
                val chooser = checkNotNull(policy)
                requestBytes = if (largeNs > 0) chooser.remainder(prefixNs, prefix, largeNs)
                    else chooser.remainder(prefixNs)
                prefix = 0
            }
            pending--
            val count = minOf(bytes - consumed, portion)
            if (buffer.remaining() != count) {
                throw IOException("Invalid queued read size: expected=$count actual=${buffer.remaining()}")
            }
            // Start CSW only after all data requests completed at the exact
            // expected sizes. Its transfer can overlap the last CPU comparison.
            if (consumed + count == bytes) queue.enqueue(status.size)
            // Drain all portions and check CSW even when an earlier byte mismatched.
            if (mismatch < 0) {
                val found = comparator.mismatch(expected, offset + consumed, buffer)
                if (found >= 0) mismatch = consumed + found
            }
            consumed += count
            if (watch && repeated && pending == 0) {
                watch = false
                if (mismatch < 0 && bytes - consumed >= BATCH) {
                    // Two separate blocking submissions or completions suggest
                    // a sustained delay. Trial fresh bytes of this same READ.
                    trialStart = clock.nanos()
                    largeNs = maxOf(slowPairNs, perBatch(trialStart - started, consumed))
                    if (largeNs >= SLOW_NS * 2) {
                        trialBytes = bytes - consumed
                        prefix = requestBytes / 4
                    } else {
                        largeNs = 0L
                    }
                }
            }
        }
        if (trialBytes != 0) trialNs = perBatch(clock.nanos() - trialStart, trialBytes)
        receiveStatus(timeoutMs, status)
        return mismatch
    }

    // Keep the actual length and submission time for each outstanding portion.
    // A change in size never retroactively changes expectations for older buffers.
    private fun compareLong(
        trial: ReadPortionTrial, comparator: ReadbackComparator, expected: ByteArray,
        offset: Int, bytes: Int, timeoutMs: Int, status: ByteArray, nextPage: (() -> ReadbackPage)?,
    ): Int {
        var reference = expected
        var base = offset
        var pageStart = 0
        var submitted = 0
        var consumed = 0
        var head = 0
        var pending = 0
        var limit = depth
        var mismatch = -1
        while (consumed < bytes) {
            // Only enter on an empty queue with stable, full-sized portions.
            // No group spans a change of source page or submits the CSW.
            val request = trial.requestBytes
            if (narrowDepth == 4 && pending == 0 && mismatch < 0 && !trial.testing &&
                (request == 65536 || request == 131072 || request == 262144)) {
                if (nextPage != null && consumed - pageStart == ReadbackPage.SIZE) {
                    val page = nextPage()
                    reference = page.bytes
                    base = page.offset
                    pageStart = consumed
                }
                val room = if (nextPage == null) bytes - consumed
                    else minOf(bytes - consumed, ReadbackPage.SIZE - (consumed - pageStart))
                val width = 4 * request
                val capacity = room - room % width
                if (capacity >= 2 * width && groups.read(request, capacity, comparator, reference,
                        base + consumed - pageStart, timeoutMs, trial) { trial.testing }) {
                    if (groups.mismatch >= 0) mismatch = consumed + groups.mismatch
                    consumed += groups.used
                    submitted = consumed
                    head = 0
                    if (consumed == bytes) queue.enqueue(status.size)
                    continue
                }
            }
            // Already-outstanding portions drained because testing is true must
            // keep exact accounting without letting stale timing feed a responsive
            // sample. A fresh isolated request starts only when pending is zero.
            val draining = responsiveWindow != null && trial.testing && pending > 0
            // Drain the existing queue before an isolated trial. A blocking
            // submission is also a reason to reap a completion before adding work.
            while (submitted < bytes && pending < limit && (pending == 0 || !trial.testing)) {
                val slot = (head + pending) % narrowDepth
                // A data request must never span two reference pages. A policy
                // can change its request size on either side of the boundary.
                val available = if (nextPage == null) bytes else ReadbackPage.SIZE - submitted % ReadbackPage.SIZE
                val n = minOf(bytes - submitted, trial.requestBytes, available)
                // A trial can change the desired size while a response is in
                // flight. Never put a large request in a small-buffer slot.
                if (pending == 0) limit = if (n <= 262144) narrowDepth else depth
                else if (limit > depth && n > 262144) break
                lengths[slot] = n
                val start = clock.nanos()
                queue.enqueue(n)
                durations[slot] = clock.nanos() - start
                submitted += n
                pending++
                if (durations[slot] >= SLOW_NS) break
            }
            val start = clock.nanos()
            val buffer = queue.receive(timeoutMs)
            val elapsed = clock.nanos() - start + durations[head]
            val n = lengths[head]
            if (buffer.remaining() != n) {
                throw IOException("Invalid queued read size: expected=$n actual=${buffer.remaining()}")
            }
            pending--
            head = (head + 1) % narrowDepth
            if (consumed + n == bytes) {
                check(pending == 0)
                queue.enqueue(status.size)
            }
            if (mismatch < 0) {
                if (nextPage != null && consumed - pageStart == ReadbackPage.SIZE) {
                    val page = nextPage()
                    reference = page.bytes
                    base = page.offset
                    pageStart = consumed
                }
                val bad = comparator.mismatch(reference, base + consumed - pageStart, buffer)
                if (bad >= 0) mismatch = consumed + bad
            }
            trial.transferred(n, if (draining) 0L else elapsed)
            consumed += n
        }
        receiveStatus(timeoutMs, status)
        return mismatch
    }

    private fun receiveStatus(timeoutMs: Int, status: ByteArray) {
        val completion = queue.receive(timeoutMs)
        if (completion.remaining() != status.size) {
            throw IOException("Invalid queued status size: expected=${status.size} actual=${completion.remaining()}")
        }
        completion.get(status)
    }

    /** Called only after the final CSW is parsed and the full comparison passes. */
    fun verified(elapsedNs: Long) {
        if (longWindow != null) {
            checkNotNull(pendingTrial).verified()
            pendingTrial = null
            return
        }
        if (largeNs > 0) window?.verifiedTrial(largeNs, trialNs, prefixNs)
        else window?.let {
            it.verified(maxOf(elapsedNs, slowPairNs), prefixNs, repeated,
                sampled = it.watchLarge, longRead = longRead)
        }
    }

    private fun recordPair(first: Long, second: Long) {
        // Only the 1 MiB cap is monitored. A late slowdown inside a long
        // read can be hidden by fast earlier portions. Scale the quicker
        // of two distinct delays to 2 MiB. Never add a submission and
        // completion of the same request or extrapolate a hard stall.
        repeated = true
        val quicker = minOf(first, second)
        if (longRead && quicker < 100_000_000L) slowPairNs = maxOf(slowPairNs, 2L * quicker)
    }

    private fun perBatch(ns: Long, bytes: Int): Long = (ns.toDouble() * BATCH / bytes).toLong()

    private companion object {
        const val SLOW_NS = 2500000L
        const val BATCH = 2097152
    }

    private var closed = false

    override fun close() {
        if (!closed) {
            closed = true
            queue.close()
        }
    }
}

/** One bounded 8 MiB reference. Keep its contents stable until the next page is requested. */
class ReadbackPage(val bytes: ByteArray, val offset: Int) {
    init {
        require(offset >= 0 && offset <= bytes.size - SIZE)
    }

    companion object { const val SIZE = 8388608 }
}
