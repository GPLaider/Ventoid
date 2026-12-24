package io.github.gplaider.libusboid

import io.github.gplaider.libusboid.android.ReadRequestRing
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Random
import org.junit.Assert.*
import org.junit.Test

class GroupedReadbackTest {
    private companion object {
        const val M = 1048576
        const val PAGE = 8 * M
        val reference = ByteArray(3 * PAGE + 512).also { Random(6204771).nextBytes(it) }
        val sizes = intArrayOf(M / 16, M / 8, M / 4)
        val status = ByteArray(13) { (it * 23 + 1).toByte() }
        const val LIMIT = 2500000L
        const val LONG_DELAY = 8 * LIMIT
        val learnedSizes = setOf(65536, 131072)
    }

    private class Monitor(private val n: Int, val change: Int = 0) : TransferPortions {
        val times = ArrayList<Long>()
        override val requestBytes get() = if (change == 0 || times.size < change) n else M
        override fun transferred(bytes: Int, ns: Long) {
            assertEquals(n, bytes)
            times += ns
        }
    }

    private class Link(val available: Boolean = true) : BulkReadQueue, ReadClock {
        val ring = ReadRequestRing(2 * M, true, available)
        override val depth = ring.depth
        var time = 0L
        var corrupt = -1
        var corruptInGroup = false
        var fault = ""
        var faultAt = 0
        var extraEnqueueNs: (Int) -> Long = { 0L }
        var extraReceiveNs: (Int) -> Long = { 0L }
        var failInGroup = false
        var sent = 0
        var completed = 0
        var statusPosts = 0
        var groups = 0
        var finishes = 0
        var calls = 0
        var seen = 0
        var max = 0
        var grouped = 0
        var closed = false
        val sizes = arrayListOf<Int>()
        var inGroup = false
        val isBad: Boolean get() = calls == faultAt
        override fun nanos() = time
        override fun enableSmallRequests() = ring.enableSmallRequests()
        override fun beginReadGroup(bytes: Int): ReadGroup? {
            check(!closed && !inGroup)
            val result = ring.beginReadGroup(bytes) ?: return null
            groups++
            inGroup = true
            return result
        }
        override fun finishReadGroup() {
            check(inGroup && !closed)
            ring.finishReadGroup()
            inGroup = false
            finishes++
        }
        override fun enqueue(length: Int) {
            check(!closed)
            if (length == 13) check(!inGroup && ring.pending == 0)
            val id = ring.reserve(length)
            calls++
            max = maxOf(max, ring.pending)
            if ((isBad || (failInGroup && inGroup)) && fault == "enqueue") throw IOException("Submission")
            time += if (isBad && fault == "post") LIMIT else 9100L + extraEnqueueNs(length)
            val data = ring.buffer(id)
            check(data.remaining() == length)
            if (length == 13) {
                statusPosts++
                data.put(status)
            } else {
                sizes += length
                data.put(reference, sent, length)
                if (corrupt in sent until sent + length) {
                    if (inGroup) corruptInGroup = true
                    data.put(corrupt - sent, (reference[corrupt].toInt() xor 1).toByte())
                }
                if (inGroup) grouped += length
                sent += length
            }
        }
        override fun receive(timeoutMs: Int): ByteBuffer {
            check(timeoutMs == 1178 && !closed)
            seen++
            if (seen == faultAt && fault == "timeout") throw IOException("Timeout")
            time += if (seen == faultAt && fault == "wait") LIMIT else 54000L + extraReceiveNs(seen)
            val id = ring.reserved(0)
            val buf = ring.complete()
            assertSame(buf, ring.buffer(id))
            if (buf.remaining() != 13) completed += buf.remaining()
            if (seen == faultAt || (failInGroup && inGroup)) when (fault) {
                "short" -> buf.limit(buf.limit() - 1)
                "offset" -> buf.position(1)
                "other" -> return buf.duplicate()
                "reordered" -> return ring.buffer((id + 1) % 8)
            }
            return buf
        }
        override fun close() { closed = true }
    }
    private fun Link.group(size: Int, count: Int, changes: Int = 0, isolate: Int = 0): GroupedReadback {
        val driver = GroupedReadback(this, this, LIMIT)
        val data = Monitor(size, changes)
        val base = sent
        val was = seen
        assertTrue(driver.read(size, size * count, ReadbackComparator.portable(), reference, base, 1178, data) {
            data.times.size == isolate
        })
        assertEquals(0, ring.pending)
        assertEquals(sent, completed)
        assertEquals(sent - base, driver.used)
        assertEquals(seen - was, driver.used / size)
        assertEquals((seen - was), data.times.size)
        assertEquals(groups, finishes)
        assertFalse(inGroup)
        data.times.forEachIndexed { i, ns ->
            val slow = was + i + 1 == faultAt
            val submit = if (slow && fault == "post") LIMIT else 9100L
            val wait = if (slow && fault == "wait") LIMIT else 54000L
            assertEquals(submit + wait, ns)
        }
        return driver
    }
    private fun Link.open() = apply { assertEquals(4, enableSmallRequests()) }

    private fun Link.responsive(): QueuedReadback {
        val reader = QueuedReadback(this, 2 * M, true, this)
        reader.enableLongWindow()
        reader.enableResponsiveRead()
        assertEquals(2 * M, reader.selectedBytes)
        return reader
    }

    private fun Link.learnResponsive(length: Int = 3 * PAGE): QueuedReadback {
        val reader = responsive()
        extraEnqueueNs = { n -> if (n > 131072) LONG_DELAY else 0L }
        extraReceiveNs = { 0L }
        val statusBytes = ByteArray(13)
        val baseSent = sent
        val baseCompleted = completed
        val baseStatus = statusPosts
        val baseGroups = groups
        val baseGrouped = grouped
        assertEquals(-1, reader.compare(ReadbackComparator.portable(), reference, 0, length, 1178, statusBytes))
        assertArrayEquals(status, statusBytes)
        assertEquals(0, ring.pending)
        assertEquals(length, sent - baseSent)
        assertEquals(length, completed - baseCompleted)
        assertEquals(baseStatus + 1, statusPosts)
        assertTrue(groups > baseGroups)
        assertTrue(grouped > baseGrouped)
        assertEquals(groups, finishes)
        assertFalse(inGroup)
        assertEquals(2 * M, reader.selectedBytes)
        reader.verified(9_000_000L)
        assertTrue(reader.selectedBytes in learnedSizes)
        return reader
    }

    @Test fun exactRangesAndReuse() {
        val link = Link().open()
        repeat(3) { for (n in sizes) {
            val result = link.group(n, 16)
            assertEquals(-1, result.mismatch)
            assertEquals(16 * n, result.used)
            assertEquals(8, link.max)
        } }
        assertEquals(9, link.groups)
        assertEquals(21 * M, link.completed)
    }

    @Test fun detectEveryBoundaryAcrossWraps() {
        val link = Link().open()
        for (n in sizes) for (slot in 0 until 16) for (inside in listOf(0, 1, n / 2, n - 2, n - 1)) {
            link.completed = 0
            link.sent = 0
            link.corrupt = n * slot + inside
            val r = link.group(n, 16)
            assertEquals(link.corrupt, r.mismatch)
            assertTrue(r.used in (slot + 1) * n..16 * n)
        }
    }

    @Test fun stopFillingAfterSlowSubmission() {
        val link = Link().open()
        for (size in sizes) for (pending in 1..16) {
            link.sent = 0
            link.completed = 0
            link.faultAt = link.calls + pending
            link.fault = "post"
            val r = link.group(size,16)
            assertEquals(-1, r.mismatch)
            assertEquals(pending * size, r.used)
        }
    }

    @Test fun stopFillingAfterPolicyChangeOrLongWait() {
        val link = Link().open()
        for (n in sizes) for (how in 1..3) for (position in 1..16) {
            link.sent = 0
            link.completed = 0
            link.faultAt = link.calls + position
            link.fault = if (how == 1) "wait" else ""
            val result = link.group(n, 16, if (how == 2) position else 0, if (how == 3) position else 0)
            val posted = minOf(16, 8 + (position - 1) / 4 * 4)
            assertEquals(posted * n, result.used)
            assertEquals(-1, result.mismatch)
        }
    }

    @Test fun partialGroupNeverUsesStaleSuffix() {
        val link = Link().open()
        for (n in sizes) for (slot in 1..12) {
            link.completed = 0
            link.sent = 0
            link.corrupt = slot * n - 1
            link.faultAt = link.calls + slot
            link.fault = "post"
            val r = link.group(n, 16)
            assertEquals(slot * n, r.used)
            assertEquals(slot * n - 1, r.mismatch)
        }
    }

    @Test fun badCompletionOrSubmissionCannotFinishTheGroup() {
        for (f in listOf("enqueue","timeout","other","short","offset","reordered")) for (pos in 1..12) {
            val link = Link().open()
            link.faultAt = pos
            link.fault = f
            assertThrows(IOException::class.java) { link.group(65536, 16) }
            assertEquals(0, link.finishes)
            assertTrue(link.inGroup)
            if (f == "timeout" || f == "enqueue") assertTrue(link.ring.pending > 0)
            link.close()
            assertThrows(IllegalStateException::class.java) { link.enqueue(13) }
        }
    }

    @Test fun noNewGroupsBeforeClosingOrBeforeEnablingSmallRequests() {
        val a = Link()
        val b = Link(false)
        assertEquals(8, a.ring.handles)
        assertEquals(4, b.ring.handles)
        assertThrows(IllegalStateException::class.java) { a.ring.beginReadGroup(M / 4) }
        assertNull(b.open().ring.beginReadGroup(M / 4))
        a.open()
        assertThrows(IllegalArgumentException::class.java) { a.ring.beginReadGroup(M) }
        a.enqueue(13)
        assertThrows(IllegalStateException::class.java) { a.ring.beginReadGroup(M / 4) }
        a.receive(1178)
        a.beginReadGroup(M / 8)
        assertThrows(IllegalStateException::class.java) { a.ring.enableSmallRequests() }
        assertThrows(IllegalStateException::class.java) { a.ring.reserve(13) }
        assertThrows(IllegalStateException::class.java) { a.ring.reserve(M / 4) }
        repeat(8) { a.enqueue(M / 8) }
        assertThrows(IllegalStateException::class.java) { a.enqueue(M / 8) }
        repeat(8) {
            assertThrows(IllegalStateException::class.java) { a.finishReadGroup() }
            a.receive(1178)
        }
        a.finishReadGroup()
        assertThrows(IllegalStateException::class.java) { a.ring.finishReadGroup() }
        a.enqueue(2 * M)
        a.enqueue(2 * M)
        repeat(2) { assertEquals(2 * M, a.receive(1178).remaining()) }
    }

    @Test fun optionalBankRequiresASeparateWritableDirectArea() {
        for (n in listOf(0, 16384, M, -1)) {
            assertThrows(IllegalArgumentException::class.java) { ReadGroup(n, ByteBuffer.allocateDirect(8)) }
        }
        val buf = ByteBuffer.allocateDirect(2 * M)
        assertThrows(IllegalArgumentException::class.java) { ReadGroup(M / 4, buf.asReadOnlyBuffer()) }
        assertThrows(IllegalArgumentException::class.java) { ReadGroup(M / 4, ByteBuffer.allocate(8)) }
        assertThrows(IllegalArgumentException::class.java) { ReadGroup(M / 4, ByteBuffer.allocateDirect(2 * M - 1)) }
    }

    private fun Link.comparison(length: Int, grouped: Boolean = true): Int {
        val pipe = object : BulkReadQueue by this {}
        val reader = QueuedReadback(pipe, 2 * M, true, this)
        reader.enableLongWindow()
        if (grouped) reader.suggestSmallRead()
        val received = ByteArray(13)
        val errors = reader.compare(ReadbackComparator.portable(), reference, 0, length, 1178, received)
        assertArrayEquals(status, received)
        assertEquals(1, statusPosts)
        assertEquals(0, ring.pending)
        assertEquals(length, sent)
        assertEquals(length, completed)
        if (errors < 0) reader.verified(9000000L)
        return errors
    }

    @Test fun integratedReadWithAnUnalignedStartAndFullStatus() {
        for (badByte in listOf(-1,0,262143,262144,262145,1048576,4194304, PAGE - 1)) {
            val link = Link()
            link.corrupt = badByte
            assertEquals(badByte,link.comparison(PAGE))
            if (badByte !in 0..262143) assertTrue("Expected group at $badByte",link.groups > 0)
        }
    }

    @Test fun noChangeOnWideOrDeclinedPath() {
        for (expand in listOf(false, true)) {
            val link = Link(expand)
            assertEquals(-1,link.comparison(PAGE,false))
            assertEquals(0,link.groups)
            assertEquals(listOf(2 * M, 2 * M, 2 * M, 2 * M),link.sizes)
        }
        val link = Link(false)
        assertEquals(-1,link.comparison(PAGE))
        assertEquals(0,link.groups)
        assertTrue(link.sizes.all { it == M / 4 })
    }

    @Test fun partialStatusCannotPassAfterCompleteData() {
        val ok = Link()
        assertEquals(-1,ok.comparison(PAGE))
        for (f in listOf("short","offset","timeout","enqueue")) {
            val link = Link()
            link.faultAt = ok.calls
            link.fault = f
            assertThrows(IOException::class.java) { link.comparison(PAGE) }
            assertEquals(PAGE, link.sent)
        }
    }

    @Test fun pageBoundariesAndOffsetsSurviveAWholeSourceReread() {
        val expected = Array(3) { i ->
            ByteArray(PAGE + (i + 1) * 37).also {
                reference.copyInto(it, (i + 1) * 37, i * PAGE, (i + 1) * PAGE)
            }
        }
        for (length in listOf(PAGE + 512, PAGE * 2, PAGE * 2 + M + 512, PAGE * 3)) {
            for (fault in listOf(-1, PAGE - 1, PAGE, length - 1).distinct()) {
                val link = Link()
                val q = QueuedReadback(link, 2 * M, true, link)
                q.enableLongWindow()
                q.suggestSmallRead()
                val cmp = ReadbackComparator.portable()
                val csw = ByteArray(13)
                assertEquals(-1, q.compare(cmp, reference, 0, PAGE, 1178, csw))
                q.verified(4000000)
                link.sent = 0
                link.completed = 0
                val prior = link.grouped
                link.corrupt = fault
                var calls = 0
                val bad = q.compare(cmp, expected[0], 37, length, 1178, csw) {
                    calls++
                    ReadbackPage(expected[calls], 37 * (calls + 1))
                }
                assertEquals(fault, bad)
                assertArrayEquals(status,csw)
                assertEquals((if (fault<0) length-1 else fault) / PAGE, calls)
                assertEquals(2,link.statusPosts)
                assertEquals(length,link.sent)
                assertEquals(length,link.completed)
                assertTrue(link.grouped > prior)
                assertEquals(link.groups,link.finishes)
                assertEquals(0,link.ring.pending)
                if (bad >= 0) assertThrows(IllegalStateException::class.java) { q.verified(4000000) }
                q.close()
                assertTrue(link.closed)
            }
        }
    }

    @Test fun failedPageSupplierStopsWithoutAcceptingTheCommand() {
        val link = Link()
        val q = QueuedReadback(link, 2 * M, true, link)
        q.enableLongWindow()
        q.suggestSmallRead()
        val cmp = ReadbackComparator.portable()
        val data = ByteArray(13)
        assertEquals(-1,q.compare(cmp,reference,0,PAGE,1178,data))
        q.verified(3330000)
        link.sent = 0
        link.completed = 0
        assertThrows(IOException::class.java) {
            q.compare(cmp,reference,0,PAGE*2,1178,data) { throw IOException("No next page") }
        }
        assertEquals(1,link.statusPosts)
        assertThrows(IllegalStateException::class.java) { q.verified(4000000) }
        q.close()
        assertTrue(link.closed)
    }

    @Test fun controllerLosesAllProvisionalEvidenceOnBadGroup() {
        for (fault in listOf("timeout", "enqueue", "other", "reordered", "offset", "short")) for (slot in 2..17) {
            val link = Link()
            val q = QueuedReadback(link,2 * M,true,link)
            q.enableLongWindow()
            q.suggestSmallRead()
            link.faultAt = slot
            link.fault = fault
            assertThrows(IOException::class.java) {
                q.compare(ReadbackComparator.portable(),reference,0,PAGE,1178,ByteArray(13))
            }
            assertTrue(link.groups > 0)
            assertEquals(0,link.statusPosts)
            assertEquals(2 * M,q.selectedBytes)
            assertThrows(IllegalStateException::class.java) { q.verified(4000000) }
            q.close()
            assertTrue(link.closed)
        }
    }

    @Test fun delayedSlotsStillRequireTheExactLastByteAndStatus() {
        for (fault in listOf("wait","post")) for (position in 2..10) {
            val link = Link()
            link.fault = fault
            link.faultAt = position
            link.corrupt = PAGE - 1
            assertEquals(PAGE - 1, link.comparison(PAGE))
            assertTrue(link.grouped > 0)
        }
    }

    @Test fun responsiveReadLearnsSmallGroupsAndCommitsOnlyWhenVerified() {
        val link = Link()
        val reader = link.learnResponsive()
        val learned = reader.selectedBytes
        link.sent = 0
        link.completed = 0
        val statusBytes = ByteArray(13)
        val groupsBefore = link.groups
        val groupedBefore = link.grouped
        val statusBefore = link.statusPosts
        val length = 3 * PAGE
        assertEquals(-1, reader.compare(ReadbackComparator.portable(), reference, 0, length, 1178, statusBytes))
        assertArrayEquals(status, statusBytes)
        assertEquals(0, link.ring.pending)
        assertEquals(length, link.sent)
        assertEquals(length, link.completed)
        assertEquals(statusBefore + 1, link.statusPosts)
        assertTrue(link.groups > groupsBefore)
        assertTrue(link.grouped > groupedBefore)
        assertEquals(link.groups, link.finishes)
        assertFalse(link.inGroup)
        assertEquals(learned, reader.selectedBytes)
        reader.verified(9_000_000L)
        assertEquals(learned, reader.selectedBytes)
        reader.close()
        assertTrue(link.closed)
    }

    @Test fun responsiveGroupMismatchIsAbsoluteAndRejectsVerification() {
        // Ungrouped trial reads and the partial tail are not groups, so only count confirmed in-group corruptions.
        var groupedHits = 0
        for (pos in listOf(0, 65535, 65536, 131071, 131072, PAGE - 1, PAGE, 3 * PAGE - 1, 3 * M, 4 * M + 1, 11 * M, 17 * M)) {
            val link = Link()
            val reader = link.learnResponsive()
            val learned = reader.selectedBytes
            link.sent = 0
            link.completed = 0
            link.corrupt = pos
            val statusBytes = ByteArray(13)
            val statusBefore = link.statusPosts
            val groupedBefore = link.grouped
            val length = 3 * PAGE
            assertEquals(pos, reader.compare(ReadbackComparator.portable(), reference, 0, length, 1178, statusBytes))
            assertArrayEquals(status, statusBytes)
            assertEquals(0, link.ring.pending)
            assertEquals(length, link.sent)
            assertEquals(length, link.completed)
            assertEquals(statusBefore + 1, link.statusPosts)
            if (link.corruptInGroup) {
                assertTrue(link.grouped > groupedBefore)
                groupedHits++
            }
            assertEquals(link.groups, link.finishes)
            assertFalse(link.inGroup)
            assertEquals(learned, reader.selectedBytes)
            assertThrows(IllegalStateException::class.java) { reader.verified(9_000_000L) }
            assertEquals(learned, reader.selectedBytes)
            reader.close()
            assertTrue(link.closed)
        }
        assertTrue(groupedHits >= 3)
    }

    @Test fun responsiveDelayInFailedReadIsNotCommitted() {
        val link = Link()
        val reader = link.responsive()
        link.extraEnqueueNs = { LONG_DELAY }
        link.extraReceiveNs = { LONG_DELAY }
        val length = 2 * PAGE
        link.corrupt = length - 1
        val statusBytes = ByteArray(13)
        assertEquals(length - 1, reader.compare(ReadbackComparator.portable(), reference, 0, length, 1178, statusBytes))
        assertArrayEquals(status, statusBytes)
        assertEquals(0, link.ring.pending)
        assertEquals(length, link.sent)
        assertEquals(length, link.completed)
        assertEquals(1, link.statusPosts)
        assertEquals(2 * M, reader.selectedBytes)
        assertThrows(IllegalStateException::class.java) { reader.verified(9_000_000L) }
        assertEquals(2 * M, reader.selectedBytes)
        reader.close()
        assertTrue(link.closed)
    }

    @Test fun responsiveShortGroupOrRefusedSubmitLeavesNothingAccepted() {
        for (fault in listOf("short", "enqueue")) {
            val link = Link()
            val reader = link.learnResponsive()
            val learned = reader.selectedBytes
            link.sent = 0
            link.completed = 0
            link.fault = fault
            link.failInGroup = true
            val groupsBefore = link.groups
            val finishesBefore = link.finishes
            val statusBefore = link.statusPosts
            assertThrows(IOException::class.java) {
                reader.compare(ReadbackComparator.portable(), reference, 0, 3 * PAGE, 1178, ByteArray(13))
            }
            assertTrue(link.groups > groupsBefore)
            assertEquals(finishesBefore, link.finishes)
            assertEquals(statusBefore, link.statusPosts)
            assertTrue(link.inGroup)
            assertTrue(link.ring.pending > 0)
            assertEquals(learned, reader.selectedBytes)
            assertThrows(IllegalStateException::class.java) { reader.verified(9_000_000L) }
            assertEquals(learned, reader.selectedBytes)
            reader.close()
            assertTrue(link.closed)
        }
    }
}
