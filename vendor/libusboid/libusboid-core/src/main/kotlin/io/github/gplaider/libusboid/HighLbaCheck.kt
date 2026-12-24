package io.github.gplaider.libusboid

import java.io.IOException

/** The device offered no evidence it could distinguish this address from its low 32 bits. */
class IndistinguishableAddressException(val lba: Long) :
    IOException("No distinguishable high and low sectors before write at LBA $lba")

/** A sector outside a verified write changed during that write. */
class UnexpectedSectorChangeException(val byteOffset: Long, val lba: Long) :
    IOException("Unexpected change outside the written range at byte $byteOffset (LBA $lba)")

/**
 * Watch a future sector during the opening write and check for loss of
 * the upper 32 address bits on subsequent high writes. Check one distinguishing low sector per contiguous projected range.
 * All observations are reads. There is no test write, rollback or replay.
 *
 * This detects a whole-range wrap when at least one byte would change. It cannot
 * prove placement on arbitrary media or detect a drive lying about both locations.
 * When the projected contents already match the source, require an observable
 * difference between high and low sectors before sending the command. This can
 * conservatively reject a genuine device containing identical data.
 */
internal class HighLbaCheck(private val device: ScsiBlockDevice) {
    private val sectorBytes = device.blockSize
    private val scanBlocks = maxOf(1, 1048576 / sectorBytes)
    // A nonmatching boot sector is common. Only reserve the scan buffer
    // before writing if more than one sector actually needs inspection.
    private var scratch = ByteArray(sectorBytes)
    private val comparator = ReadbackComparator()

    private var distinct = -1L

    private fun read(lba: Long, bytes: ByteArray, length: Int) {
        if (device.supportsDirectVerifiedWrites) device.readDirectObservation(lba, bytes, 0, length)
        else device.readBlocks(lba, bytes, 0, length)
    }

    /** A matching displacement can expose a shorter power-of-two address space. */
    internal data class Opening(val start: Long, val watch: Long, val count: Int, val tail: Long = -1L)
    private class Follow(
        val point: Long,
        val snapshot: Snapshot,
        var next: Long,
        var earlier: Snapshot? = null,
        val due: Long = 0L,
    )
    private var follow: Follow? = null

    internal class Observation(val lba: Long, val data: ByteArray, val fromFile: Boolean = false)
    internal class Snapshot(
        val lba: Long,
        val data: ByteArray,
        val high: Long = -1L,
        val extra: List<Observation> = emptyList(),
        val fromFile: Boolean = false,
    )

    /**
     * Observe a future sector in the supplied image. If its current data
     * differs from the opening bytes, an address wrap may make it change
     * on the first synced write. No extra data is written. Matching data
     * provides no evidence and must never count as a successful probe.
     */
    fun capturePrefix(opening: Opening, source: ByteArray, offset: Int, blocks: Int): List<Snapshot> {
        check(blocks > 0 && opening.watch - opening.start >= blocks)
        follow = null
        val before = ArrayList<Snapshot>(2)
        val sample = observe(opening.watch, source, offset, minOf(opening.count, blocks))
        if (sample != null) before.add(Snapshot(sample.lba, sample.data, sample.lba))
        if (opening.tail >= 0) {
            // One blank sector can hide a change to its neighbors. A
            // 128 KiB span fits within a single Direct READ command.
            val first = maxOf(opening.watch, opening.tail + 1L - 131072 / sectorBytes)
            val last = if (first == opening.tail && opening.tail == sample?.lba) sample else {
                val data = ByteArray((opening.tail + 1L - first).toInt() * sectorBytes)
                if (scratch.size < data.size) scratch = ByteArray(data.size)
                read(first, data, data.size)
                Snapshot(first, data).also { before.add(it) }
            }
            val middle = opening.start + (opening.tail - opening.start + 1L) / 2
            val end = opening.start + blocks
            if (end < middle) {
                val extra = sparseObservations(opening, last, sample, source, offset, blocks, middle)
                val ordinary = opening.start + ((middle - opening.start + blocks - 1L) / blocks) * blocks
                val selected = localObservation(opening, last, extra, middle, blocks)
                val due = if (selected == null) 0L else {
                    val relative = selected.lba - opening.start
                    minOf(ordinary, opening.start + (relative / blocks) * blocks)
                }
                if (selected != null && due == end) before.add(selected)
                val atMidpoint = if (selected != null && due == ordinary) {
                    extra + Observation(selected.lba, selected.data, fromFile = true)
                } else extra
                val later = if (atMidpoint.isEmpty()) last else Snapshot(last.lba, last.data, extra = atMidpoint)
                val earlier = selected?.takeIf { due > end && due < ordinary }
                follow = Follow(middle, later, end, earlier, due)
            }
        }
        return before
    }

    // The final changed sector can lie in the batch containing the exact
    // midpoint. Read that sector again before that batch can overwrite it.
    // Only a byte change on the destination can stop the writer here.
    private fun localObservation(
        opening: Opening, last: Snapshot, extra: List<Observation>, middle: Long, blocks: Int,
    ): Snapshot? {
        val input = device.localTail ?: return null
        if (blocks != 8388608 / sectorBytes) return null
        val bytes = last.data
        val fill = bytes[0]
        val repeated = bytes.size == 131072 && bytes[0] == bytes[65536] &&
            comparator.mismatch(bytes, 0, bytes, 65536, 65536) == -1
        var blank = fill.toInt() == 0 || fill.toInt() == -1
        if (blank) {
            for (i in 0..3) {
                if (bytes[i] != fill || bytes[bytes.lastIndex - i] != fill) {
                    blank = false
                    break
                }
            }
        }
        if (!repeated && !blank) return null
        val pattern = if (repeated) bytes.copyOfRange(65536, 131072) else null
        val point = try {
            if (pattern != null) {
                input.choosePattern(opening.start, opening.tail, middle, sectorBytes, pattern)
            } else {
                input.choose(opening.start, opening.tail, middle, sectorBytes, fill)
            }
        } finally {
            device.inspectedSourceBytes = input.inspected
        } ?: return null
        if (point >= last.lba || extra.any { it.lba == point }) return null
        val data = ByteArray(sectorBytes)
        read(point, data, sectorBytes)
        return Snapshot(point, data, fromFile = true)
    }

    // Try one more sector only when the opening page exhibits a pattern
    // of blank runs not covered by the fixed pair. These samples only guide
    // extra observations. They never replace a byte comparison.
    private fun additionalStep(ink: BooleanArray): Int {
        val count = ink.count { it }
        if (count < 4 || count > ink.size - 4) return 0
        val scores = IntArray(121)
        for (end in 3 until ink.size) {
            if (ink[end - 1] || ink[end - 2]) continue
            if ((end >= 32 && ink[end - 32]) || (end >= 64 && ink[end - 64])) continue
            for (step in 3..minOf(120, end)) {
                if (ink[end - step]) scores[step]++
            }
        }
        var best = 0
        for (step in 3..120) {
            if (scores[step] >= 4 && scores[step] > scores[best]) best = step
        }
        return best
    }

    // Repeated areas of unwritten data can hide an address wrap during both
    // full comparisons. In a sparse image, observe up to three additional sectors before
    // the first write. Only compare them when the stream reaches its midpoint.
    private fun sparseObservations(
        opening: Opening, last: Snapshot, sample: Snapshot?, source: ByteArray,
        offset: Int, blocks: Int, middle: Long,
    ): List<Observation> {
        if (blocks != 8388608 / sectorBytes) return emptyList()
        val fill = last.data[0]
        if (fill.toInt() != 0 && fill.toInt() != -1) return emptyList()
        fun blank(data: ByteArray, at: Int) = data[at] == fill && data[at + 1] == fill &&
            data[at + 2] == fill && data[at + 3] == fill
        if (!blank(last.data, 0) || !blank(last.data, last.data.size - 4)) return emptyList()
        val ink = BooleanArray(128) { !blank(source, offset + it * 65536) }
        if (ink.all { it }) return emptyList()
        val limit = opening.start + ((middle - opening.start + blocks - 1L) / blocks) * blocks
        val extra = additionalStep(ink)
        val steps = if (extra > 0) intArrayOf(32, 64, extra) else intArrayOf(32, 64)
        val observations = ArrayList<Observation>(steps.size)
        for (step in steps) {
            val distance = step * 65536
            val lba = maxOf(limit, opening.tail + 1L - distance / sectorBytes)
            if (lba >= last.lba || lba == sample?.lba || observations.any { it.lba == lba }) continue
            val bytes = ByteArray(sectorBytes)
            read(lba, bytes, sectorBytes)
            observations.add(Observation(lba, bytes))
        }
        return observations
    }

    /**
     * For a shorter modulo-mapped device, the last requested sector
     * projects into the first half of the image. Check for change once
     * more at the first verified batch covering that point. A gap, a jump
     * or a batch covering the watched sector invalidates the observation.
     */
    fun midpoint(lba: Long, blocks: Int): Snapshot? {
        val item = follow ?: return null
        val end = lba + blocks
        // An explicitly selected file check must not disappear if a caller
        // jumps, repeats a batch or crosses the last valid comparison point.
        if (item.earlier != null || item.snapshot.extra.any { it.fromFile }) {
            if (lba != item.next || end > item.due) {
                throw IOException("Discontinuous write before pending image observation")
            }
        }
        if (lba == item.next && end < item.point) {
            item.next = end
            val scheduled = item.earlier ?: return null
            if (end < item.due) return null
            item.earlier = null
            return scheduled.takeIf { end == item.due && end <= it.lba }
        }
        follow = null
        val snapshot = item.snapshot
        if (lba != item.next || end > snapshot.lba) return null
        if (snapshot.extra.all { end <= it.lba }) return snapshot
        return Snapshot(snapshot.lba, snapshot.data, extra = snapshot.extra.filter { end <= it.lba })
    }

    fun capture(lba: Long, source: ByteArray, offset: Int, blocks: Int): List<Snapshot> {
        val end = lba + blocks
        var next = maxOf(lba, BOUNDARY)
        val before = ArrayList<Snapshot>(2)
        while (next < end) {
            val low = next % BOUNDARY
            // Even a verified batch straddling a second wrap has two disjoint low ranges.
            val count = minOf(end - next, BOUNDARY - low).toInt()
            val at = offset + ((next - lba) * sectorBytes).toInt()
            val sample = observe(low, source, at, count)
            if (sample != null) {
                before.add(Snapshot(sample.lba, sample.data, next + (sample.lba - low)))
            } else if (!stillDistinct(next) && observe(next, source, at, count) == null) {
                // Matching bytes cannot expose a wrap. Refuse before this WRITE.
                throw IndistinguishableAddressException(next)
            }
            next += count
        }
        return before
    }

    // Re-read both locations. A previous decision on its own is insufficient.
    private fun stillDistinct(high: Long): Boolean {
        if (distinct < 0 || distinct / BOUNDARY != high / BOUNDARY) return false
        val lowBytes = ByteArray(sectorBytes)
        device.readBlocks(distinct % BOUNDARY, lowBytes, 0, sectorBytes)
        device.readBlocks(distinct, scratch, 0, sectorBytes)
        return comparator.mismatch(lowBytes, 0, scratch, 0, sectorBytes) >= 0
    }

    private fun observe(first: Long, data: ByteArray, offset: Int, blocks: Int): Snapshot? {
        var done = 0
        while (done < blocks) {
            // Distinct data normally takes just one sector. When the beginning
            // matches, find a difference anywhere else, including the last byte.
            val count = if (done == 0) 1 else minOf(blocks - done, scanBlocks)
            val bytes = count * sectorBytes
            if (scratch.size < bytes) scratch = ByteArray(bytes)
            read(first + done, scratch, bytes)
            val bad = comparator.mismatch(data, offset + done * sectorBytes, scratch, 0, bytes)
            if (bad >= 0) {
                val block = bad / sectorBytes
                val start = block * sectorBytes
                return Snapshot(first + done + block, scratch.copyOfRange(start, start + sectorBytes))
            }
            done += count
        }
        return null
    }

    private fun unchanged(lba: Long, data: ByteArray) {
        read(lba, scratch, data.size)
        val changed = comparator.mismatch(data, 0, scratch, 0, data.size)
        if (changed >= 0) {
            throw UnexpectedSectorChangeException(lba * sectorBytes + changed, lba + changed / sectorBytes)
        }
    }

    fun verify(before: List<Snapshot>) {
        for (s in before) {
            unchanged(s.lba, s.data)
            if (s.fromFile) device.confirmedSourceLba = s.lba
            for (other in s.extra) {
                unchanged(other.lba, other.data)
                if (other.fromFile) device.confirmedSourceLba = other.lba
            }
            if (s.high >= BOUNDARY) distinct = s.high
        }
    }

    companion object {
        const val BOUNDARY = 4294967296L
    }
}
