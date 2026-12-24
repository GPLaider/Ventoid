package io.github.gplaider.libusboid

import io.github.gplaider.libusboid.android.ReadRequestRing
import java.io.IOException
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class DeepGroupTest {
    private companion object {
        const val M = 1048576; const val K = 65536; const val LIMIT = 2500000L
        const val TIMEOUT = 1178; const val SUBMIT = 1000L; const val WAIT = 54000L
        val sizes = intArrayOf(K, 131072, 262144)
        val STATUS = ByteArray(13) { (it * 23 + 1).toByte() }
        val REF = ByteArray(4 * M + 512) { ((it * 31) xor (it ushr 7) xor (it ushr 19)).toByte() }
    }

    private class Feedback(val bytes: Int, private val changeAt: Int = 0) : TransferPortions {
        val times = ArrayList<Long>()
        override val requestBytes get() = if (changeAt > 0 && times.size >= changeAt) M else bytes
        override fun transferred(bytes: Int, ns: Long) { assertEquals(this.bytes, bytes); times += ns }
    }

    private class Link(val deepWidth: Int) : BulkReadQueue, ReadClock {
        val ring = ReadRequestRing(2 * M, true, true, deepWidth)
        override val depth get() = ring.depth
        var time = 0L; var offset = 0; var sent = 0; var submits = 0; var receives = 0; var activeSlots = 8
        var corrupt = emptyList<Int>(); var fault = ""; var faultAt = 0
        var extraSubmit: (Int) -> Long = { 0L }; var extraReceive: (Int) -> Long = { 0L }
        var groups = 0; var starts = 0; var finishes = 0; var maxPending = 0; var inGroup = false; var closed = false
        override fun nanos() = time
        override fun enableSmallRequests() = ring.enableSmallRequests()
        fun open() = apply { assertEquals(4, enableSmallRequests()) }
        fun prepare(off: Int, bad: List<Int> = emptyList()) {
            check(ring.pending == 0 && !inGroup)
            offset = off; sent = 0; submits = 0; receives = 0; corrupt = bad; maxPending = 0
        }
        override fun beginReadGroup(bytes: Int): ReadGroup? {
            check(!closed && !inGroup); starts++
            val group = ring.beginReadGroup(bytes) ?: return null
            groups++; inGroup = true; activeSlots = group.depth
            return group
        }
        override fun finishReadGroup() { check(inGroup && !closed); ring.finishReadGroup(); inGroup = false; finishes++ }
        override fun enqueue(length: Int) {
            check(!closed)
            val id = ring.reserve(length)
            maxPending = maxOf(maxPending, ring.pending)
            if (length == STATUS.size) { check(!inGroup && ring.pending == 1); ring.buffer(id).put(STATUS); return }
            submits++
            if (inGroup && fault == "declined" && submits == faultAt) throw IOException("declined")
            time += SUBMIT + extraSubmit(submits)
            val data = ring.buffer(id)
            data.put(REF, offset + sent, length)
            for (bad in corrupt) if (bad in sent until sent + length) {
                data.put(bad - sent, (REF[offset + bad].toInt() xor 1).toByte())
            }
            sent += length
        }
        override fun receive(timeoutMs: Int): ByteBuffer {
            check(!closed && timeoutMs == TIMEOUT); receives++
            if (inGroup && fault == "failed" && receives == faultAt) throw IOException("failed")
            time += WAIT + extraReceive(receives)
            val id = ring.reserved(0); val data = ring.complete()
            assertSame(data, ring.buffer(id))
            if (inGroup && receives == faultAt) when (fault) {
                "wrong" -> return ring.buffer((id + 1) % activeSlots)
                "early" -> data.limit(0)
                "short" -> data.limit(data.limit() - 1)
            }
            return data
        }
        override fun close() { closed = true }
    }

    private fun Link.read(
        size: Int, slots: Int, off: Int, bad: List<Int> = emptyList(),
        fb: Feedback = Feedback(size), testingAt: Int = 0,
    ): GroupedReadback {
        prepare(off, bad)
        val driver = GroupedReadback(this, this, LIMIT)
        val g = groups; val s = starts
        assertTrue(driver.read(size, size * slots, ReadbackComparator.portable(), REF, off, TIMEOUT, fb) {
            testingAt > 0 && receives >= testingAt
        })
        assertEquals(0, ring.pending); assertEquals(sent, driver.used); assertEquals(receives * size, sent)
        assertEquals(receives, fb.times.size); assertEquals(g + 1, groups); assertEquals(s + 1, starts)
        assertEquals(groups, finishes); assertFalse(inGroup); assertTrue(maxPending <= activeSlots)
        return driver
    }

    private fun Link.fault(d: GroupedReadback = GroupedReadback(this, this, LIMIT)): GroupedReadback {
        assertThrows(IOException::class.java) {
            d.read(K, 32 * K, ReadbackComparator.portable(), REF, offset, TIMEOUT, Feedback(K)) { false }
        }
        return d
    }

    @Test fun constructorsValidateDefaultsDeepLayoutsAndStorage() {
        for (size in sizes) {
            val g = ReadGroup(size, ByteBuffer.allocateDirect(8 * size))
            assertEquals(8, g.depth); assertEquals(4, g.width)
        }
        for (width in listOf(4, 8)) {
            val storage = ByteBuffer.allocateDirect(16 * K)
            val g = ReadGroup(K, storage, 16, width)
            assertEquals(16, g.depth); assertEquals(width, g.width)
            for (i in 0 until 16) { assertEquals(K, g.buffer(i).remaining()); g.buffer(i).put(0, i.toByte()) }
            for (i in 0 until 16) assertEquals(i.toLong(), storage.get(i * K).toLong())
        }
        val bad = listOf(
            Triple(131072, 16, 4), Triple(262144, 16, 8), Triple(131072, 8, 8), Triple(262144, 8, 8),
            Triple(K, 4, 4), Triple(K, 32, 4), Triple(K, 16, 2), Triple(K, 16, 16), Triple(32768, 8, 4),
        )
        for ((size, depth, width) in bad) assertThrows(IllegalArgumentException::class.java) {
            ReadGroup(size, ByteBuffer.allocateDirect(maxOf(depth, 8) * size), depth, width)
        }
        for (storage in listOf(
            ByteBuffer.allocateDirect(16 * K - 1), ByteBuffer.allocateDirect(16 * K).asReadOnlyBuffer(),
            ByteBuffer.allocate(16 * K),
        )) assertThrows(IllegalArgumentException::class.java) { ReadGroup(K, storage, 16, 8) }
    }

    @Test fun ringDeepWidthsAndFallbackGroups() {
        val old = ReadRequestRing(2 * M, true, true)
        assertEquals(8, old.handles)
        assertThrows(IllegalStateException::class.java) { old.beginReadGroup(K) }
        assertEquals(4, old.enableSmallRequests())
        for (size in sizes) {
            val g = old.beginReadGroup(size)!!
            assertEquals(8, g.depth); assertEquals(4, g.width); old.finishReadGroup()
        }
        for (width in listOf(4, 8)) {
            val r = ReadRequestRing(2 * M, true, true, width)
            assertEquals(16, r.handles)
            assertEquals(4, r.enableSmallRequests())
            val deep = r.beginReadGroup(K)!!
            assertEquals(16, deep.depth); assertEquals(width, deep.width); r.finishReadGroup()
            for (size in listOf(131072, 262144)) {
                val g = r.beginReadGroup(size)!!
                assertEquals(8, g.depth); assertEquals(4, g.width); r.finishReadGroup()
            }
        }
    }

    @Test fun ringOneBoundedGroupThenOrdinaryRequests() {
        val r = ReadRequestRing(2 * M, true, true, 8)
        assertEquals(4, r.enableSmallRequests())
        val g = r.beginReadGroup(K)!!
        assertEquals(16, g.depth); assertEquals(8, g.width)
        assertThrows(IllegalStateException::class.java) { r.beginReadGroup(K) }
        assertThrows(IllegalStateException::class.java) { r.enableSmallRequests() }
        for (i in 0 until 16) assertEquals(i, r.reserve(K))
        assertEquals(16, r.pending); assertEquals((0 until 16).toList(), (0 until 16).map { r.reserved(it) })
        assertThrows(IllegalStateException::class.java) { r.reserve(K) }
        assertThrows(IllegalStateException::class.java) { r.finishReadGroup() }
        repeat(16) { val id = r.reserved(0); assertSame(g.buffer(id), r.complete()) }
        r.finishReadGroup()
        assertThrows(IllegalStateException::class.java) { r.finishReadGroup() }
        val g2 = r.beginReadGroup(131072)!!
        assertEquals(8, g2.depth); assertEquals(4, g2.width)
        repeat(8) { assertEquals(it, r.reserve(131072)) }
        assertThrows(IllegalStateException::class.java) { r.reserve(131072) }
        repeat(8) { r.complete() }; r.finishReadGroup()
        assertEquals(0, r.reserve(STATUS.size)); r.buffer(0).put(STATUS)
        val got = ByteArray(STATUS.size); r.complete().get(got); assertArrayEquals(STATUS, got)
        r.reserve(2 * M); r.reserve(2 * M)
        assertThrows(IllegalStateException::class.java) { r.reserve(2 * M) }
    }

    @Test fun widthsAcrossBanksPartialsAndEightByFourFallbacks() {
        for (width in listOf(4, 8)) {
            val link = Link(width).open()
            for ((slots, off) in listOf(32 to 0, 20 to 37, 12 to 3, 8 to 19)) {
                val d = link.read(K, slots, off)
                assertEquals(-1, d.mismatch); assertEquals(slots * K, d.used); assertTrue(link.maxPending <= 16)
            }
            assertEquals(4, link.groups); assertEquals(link.groups, link.finishes)
        }
        for (width in listOf(0, 4, 8)) {
            val link = Link(width).open()
            for (size in listOf(131072, 262144)) {
                val d = link.read(size, 16, 37)
                assertEquals(-1, d.mismatch); assertEquals(16 * size, d.used); assertTrue(link.maxPending <= 8)
            }
            assertEquals(2, link.groups); assertEquals(link.groups, link.finishes)
            if (width == 0) { assertEquals(16 * K, link.read(K, 16, 37).used); assertTrue(link.maxPending <= 8) }
        }
    }

    @Test fun exactBoundariesAcrossWrapAndFirstOfSeveralMismatches() {
        for (width in listOf(4, 8)) {
            val link = Link(width).open()
            val slots = 24
            val positions = (listOf(0, K - 1) + (1 until slots).map { it * K } + listOf(slots * K - 1)).distinct()
            for (bad in positions) {
                val d = link.read(K, slots, 37, listOf(bad))
                assertEquals(bad, d.mismatch); assertTrue(d.used >= (bad / K + 1) * K); assertEquals(0, d.used % K)
            }
            assertEquals(K + 5, link.read(K, 20, 37, listOf(K + 5, 9 * K + 11, 20 * K - 1)).mismatch)
            assertEquals(15 * K, link.read(K, 20, 11, listOf(15 * K, 16 * K + 1, 20 * K - 1)).mismatch)
        }
    }

    @Test fun limitRulesIgnoreWidthAndAllowShortReads() {
        for (width in listOf(4, 8)) {
            val link = Link(width).open()
            val driver = GroupedReadback(link, link, LIMIT)
            for (limit in listOf(4 * K, 9 * K, 8 * K + 1, 0)) {
                assertThrows(IllegalArgumentException::class.java) {
                    driver.read(K, limit, ReadbackComparator.portable(), REF, 0, TIMEOUT, Feedback(K)) { false }
                }
            }
            assertEquals(0, link.groups); assertEquals(0, link.starts); assertEquals(0, link.sent)
            assertEquals(8 * K, link.read(K, 8, 37).used)
            assertEquals(12 * K, link.read(K, 12, 3).used)
        }
    }

    @Test fun slowSubmitSlowReceivePolicyChangeAndTestingDrain() {
        for (width in listOf(4, 8)) {
            val link = Link(width).open()
            for (p in listOf(1, width, 16, 17, 16 + width + 1)) {
                link.extraSubmit = { n -> if (n == p) LIMIT else 0L }
                val d = link.read(K, 32, 37)
                assertEquals(-1, d.mismatch); assertEquals(p * K, d.used)
            }
            link.extraSubmit = { 0L }
            for (mode in 0..2) for (p in listOf(1, width / 2 + 1, width, width + 1, 16, 17)) {
                val fb = Feedback(K, if (mode == 1) p else 0)
                link.extraReceive = { n -> if (mode == 0 && n == p) LIMIT else 0L }
                val d = link.read(K, 32, 37, fb = fb, testingAt = if (mode == 2) p else 0)
                val posted = minOf(32, 16 + (p - 1) / width * width)
                assertEquals(-1, d.mismatch); assertEquals(posted * K, d.used)
                assertEquals(posted * K, link.sent); assertEquals(posted, fb.times.size)
                if (mode == 0) assertEquals(SUBMIT + WAIT + LIMIT, fb.times[p - 1])
            }
        }
    }

    @Test fun faultsAndDeclinedSubmitsKeepEverySlotAccounted() {
        for (width in listOf(4, 8)) {
            for (fault in listOf("wrong", "early", "short", "failed")) for (pos in listOf(1, width)) {
                val l = Link(width).open()
                l.prepare(37); l.fault = fault; l.faultAt = pos; l.fault()
                val done = if (fault == "failed") pos - 1 else pos
                assertEquals(16 - done, l.ring.pending)
                assertEquals((done until 16).toList(), (0 until l.ring.pending).map { l.ring.reserved(it) })
                assertEquals(0, l.finishes); assertTrue(l.inGroup)
                assertThrows(IllegalStateException::class.java) { l.finishReadGroup() }
                assertThrows(IllegalStateException::class.java) { l.beginReadGroup(K) }
                l.close(); assertThrows(IllegalStateException::class.java) { l.enqueue(K) }
            }
            for (p in listOf(1, 16, 17)) {
                val l = Link(width).open()
                l.prepare(37); l.fault = "declined"; l.faultAt = p
                val d = l.fault()
                val done = if (p <= 16) 0 else width; val pending = if (p <= 16) p else 17 - width
                assertEquals(done * K, d.used); assertEquals(pending, l.ring.pending)
                assertEquals((done until done + pending).map { it % 16 }, (0 until pending).map { l.ring.reserved(it) })
                assertEquals(0, l.finishes); assertTrue(l.inGroup)
                assertThrows(IllegalStateException::class.java) { l.finishReadGroup() }
                l.close(); assertThrows(IllegalStateException::class.java) { l.enqueue(K) }
            }
        }
    }
}
