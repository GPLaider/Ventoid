package io.github.gplaider.libusboid

import java.io.IOException
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class SparseAddressTest {
    private companion object {
        const val M = 1048576
        const val BATCH = 8 * M
        const val TOTAL = 24L * M
        val SIZES = listOf(512, 4096)
    }

    private fun medium(b: Int) =
        FakeUsbStoragePipe(lastBlockAddress = 256L * M / b - 1, reportedBlockSize = b)

    private val FakeUsbStoragePipe.RecordedCommand.lba: Long
        get() = ByteBuffer.wrap(cdb).getInt(2).toLong() and 0xffffffffL

    private fun FakeUsbStoragePipe.watch(start: Long = 0L) =
        ScsiBlockDevice(this).apply {
            init()
            enableImageAddressChecks(TOTAL, start)
        }

    private fun blankAt(at: Int = M, offset: Int = 0, marker: Byte = 0) =
        ByteArray(BATCH + offset + 4) { 77 }.also { it.fill(marker, at + offset, at + offset + 4) }

    private fun FakeUsbStoragePipe.probes(x: Long, y: Long) =
        commands.filter { it.opcode == Scsi.READ_10 && (it.lba == x || it.lba == y) }.map { it.lba }

    @Test fun additionalSectorsAreReadOnlyOnTheFirstOpeningAndMidpoint() {
        for (b in SIZES) {
            val media = medium(b)
            val base = 43L
            val x = base + 22L * M / b
            val y = base + 20L * M / b
            media.watch(base).use { d ->
                val src = blankAt(BATCH - 65536, 17)
                val original = src.clone()
                d.writeVerified(base, src, 17, BATCH, true)
                assertEquals(listOf(x,y), media.probes(x,y))
                d.writeVerified(base + BATCH/b, src, 17, BATCH, true)
                assertEquals(listOf(x,y,x,y), media.probes(x,y))
                assertArrayEquals(original,src)
                assertEquals(2, media.flushCount)
                assertFalse(d.isFaulted)
            }
        }
    }

    @Test fun gateIgnoresBytesOutsideTheSliceOrPartialOrNonMatchingWords() {
        for (b in SIZES) {
            val media = medium(b)
            val n = BATCH/b
            val plan = HighLbaCheck.Opening(0,2L*n,n,3L*n-1)
            val x = 22L*M/b
            val y = 20L*M/b
            media.watch().use { d ->
                for (at in listOf(-4,1,65537,BATCH,3*M)) {
                    val src = blankAt(at, 9)
                    if (at == 3*M) src[9+at+3] = 1
                    val check = HighLbaCheck(d)
                    check.capturePrefix(plan,src,9,n)
                    assertTrue(media.probes(x,y).isEmpty())
                }
                val fill = blankAt(65536, 9, -1)
                HighLbaCheck(d).capturePrefix(plan,fill,9,n)
                assertTrue(media.probes(x,y).isEmpty())
                val tail = 3L*n - 131072/b
                for (i in 0 until 131072/b) media.blocks[tail+i] = ByteArray(b){ -1 }
                media.blocks[3L*n-1]!![b-1] = 7
                HighLbaCheck(d).capturePrefix(plan,fill,9,n)
                assertTrue(media.probes(x,y).isEmpty())
                media.blocks[3L*n-1]!![b-1] = -1
                HighLbaCheck(d).capturePrefix(plan,fill,9,n)
                assertEquals(listOf(x,y), media.probes(x,y))
            }
        }
    }

    @Test fun noDuplicateAndNoRecheckOfCoveredSectorsOrAfterAJump() {
        val b=4096
        val n=BATCH/b
        val plan=HighLbaCheck.Opening(0,2L*n,n,3L*n-1)
        val x=22L*M/b
        val y=20L*M/b
        val media=medium(b)
        media.watch().use { d ->
            val zero=ByteArray(BATCH)
            for (special in listOf(x,y)) {
                zero[((special-2L*n)*b).toInt()]=1
                val guard=HighLbaCheck(d)
                val before=guard.capturePrefix(plan,zero,0,n)
                assertEquals(special,before.first().lba)
                assertEquals(listOf(if (special==x) y else x),guard.midpoint(n.toLong(),n)!!.extra.map { it.lba })
                zero.fill(0)
            }
            for ((m,expected) in listOf(20 to listOf(x,y), 21 to listOf(x), 22 to listOf(x), 23 to emptyList())) {
                val guard=HighLbaCheck(d)
                guard.capturePrefix(plan,blankAt(),0,n)
                assertEquals(expected,guard.midpoint(n.toLong(),m*M/b-n)!!.extra.map { it.lba })
                assertNull(guard.midpoint(n.toLong(),n))
            }
            val guard=HighLbaCheck(d)
            guard.capturePrefix(plan,blankAt(),0,n)
            assertNull(guard.midpoint(n+1L,n))
            assertNull(guard.midpoint(n.toLong(),n))
        }
    }

    @Test fun anyChangedByteStopsBeforeTheThirdWriteAndAllSubsequentCommands() {
        for (b in SIZES) for (location in listOf(20,22)) {
            val src=blankAt()
            val media=medium(b)
            val at=location.toLong()*M/b
            media.watch().use { d ->
                d.writeVerified(0,src,0,BATCH,true)
                media.blocks[at]=ByteArray(b).also { it[b-1]=13 }
                val problem=assertThrows(WriteUncertainException::class.java) {
                    d.writeVerified((BATCH/b).toLong(),src,0,BATCH,true)
                }
                val why=problem.cause as UnexpectedSectorChangeException
                assertEquals(at,why.lba)
                assertEquals(at*b+b-1,why.byteOffset)
                assertEquals(2,media.flushCount)
                assertTrue(d.isFaulted)
                val done=media.commands.size
                assertThrows(IOException::class.java) { d.writeVerified(2L*BATCH/b,src,0,BATCH,true) }
                assertThrows(IOException::class.java) { d.readBlocks(0,ByteArray(b)) }
                assertThrows(IOException::class.java) { d.flush() }
                assertEquals(done,media.commands.size)
            }
        }
    }

    @Test fun lostObservationBeforeWriteClosesAndAfterSyncLatches() {
        val src=blankAt()
        val b=4096
        for (location in listOf(20,22)) for (pass in 1..2) {
            val media=medium(b)
            val at=location.toLong()*M/b
            media.watch().use { d ->
                var hits=0
                media.customCommandHandler={
                    if (it.opcode==Scsi.READ_10 && it.lba==at && ++hits==pass) throw IOException("No observation")
                    null
                }
                val err=assertThrows(IOException::class.java) {
                    d.writeVerified(0,src,0,BATCH,true)
                    d.writeVerified((BATCH/b).toLong(),src,0,BATCH,true)
                }
                assertEquals(pass,hits)
                assertEquals(pass==2,err is WriteUncertainException)
                if (pass==1) assertTrue(media.closed) else assertTrue(d.isFaulted)
                assertEquals(if(pass==1) 0 else 2,media.flushCount)
                if (pass==1) assertTrue(media.commands.none { it.opcode==Scsi.WRITE_10 })
                val done=media.commands.size
                assertThrows(IOException::class.java) { d.flush() }
                assertEquals(done,media.commands.size)
            }
        }
    }

    private fun stripes(period: Int, nonBlank: Int, offset: Int, blank: Byte) =
        ByteArray(BATCH + offset + 4) { 77 }.also { bytes ->
            repeat(128) { index ->
                if (index % period >= nonBlank) {
                    val at = offset + index * 65536
                    bytes.fill(blank, at, at + 4)
                }
            }
        }

    @Test fun anAdditionalReadUsesAVoteThresholdAndTheNearestOffsetOnTies() {
        for (b in SIZES) for (blank in listOf<Byte>(0, -1)) {
            val n = BATCH / b
            val base = 37L
            val end = base + 3L * n
            val plan = HighLbaCheck.Opening(base, base + 2L * n, n, end - 1)
            val media = medium(b)
            if (blank.toInt() != 0) {
                for (lba in (end - 131072 / b) until end) media.blocks[lba] = ByteArray(b) { blank }
            }
            media.watch(base).use { d ->
                // The last two patterns have too few votes or too few nonblank samples.
                for ((period, count, distance) in listOf(
                    Triple(8, 2, 4), Triple(5, 1, 3), Triple(24, 4, 12),
                    Triple(37, 29, 0), Triple(64, 1, 0),
                )) {
                    val data = stripes(period, count, 11, blank)
                    val guard = HighLbaCheck(d)
                    guard.capturePrefix(plan, data, 11, n)
                    val later = guard.midpoint(base + n, n)!!
                    val expected = mutableListOf(end - 2 * M / b, end - 4 * M / b)
                    if (distance != 0) expected.add(end - distance * 65536 / b)
                    assertEquals(expected, later.extra.map { it.lba })
                    assertTrue(later.extra.all { it.data.size == b })
                    assertNull(guard.midpoint(base + n, n))
                }
            }
        }
    }

    @Test fun aThirdObservationMustStillBeOutsideTheCompletedRange() {
        val b = 512
        val n = BATCH / b
        val end = 3L * n
        val plan = HighLbaCheck.Opening(0, 2L * n, n, end - 1)
        val position = end - 4 * 65536 / b
        val media = medium(b)
        media.watch().use { d ->
            for (through in listOf(position, position + 1)) {
                val guard = HighLbaCheck(d)
                guard.capturePrefix(plan, stripes(8, 2, 0, 0), 0, n)
                val snapshot = guard.midpoint(n.toLong(), (through - n).toInt())!!
                assertEquals(if (through == position) listOf(position) else emptyList<Long>(),
                    snapshot.extra.map { it.lba })
            }
        }
    }

    @Test fun aThirdObservationDetectsChangesAndRetiresTheDevice() {
        for (b in SIZES) {
            val media = medium(b)
            val data = stripes(8, 2, 23, 0)
            val position = (TOTAL - 4 * 65536) / b
            media.watch().use { d ->
                d.writeVerified(0, data, 23, BATCH, true)
                media.blocks[position] = ByteArray(b).also { it[b - 1] = 29 }
                val issue = assertThrows(WriteUncertainException::class.java) {
                    d.writeVerified((BATCH / b).toLong(), data, 23, BATCH, true)
                }
                val reason = issue.cause as UnexpectedSectorChangeException
                assertEquals(position, reason.lba)
                assertEquals((position + 1) * b - 1, reason.byteOffset)
                assertEquals(2, media.flushCount)
                assertTrue(d.isFaulted)
                val done = media.commands.size
                assertThrows(IOException::class.java) { d.writeVerified(2L * BATCH / b, data, 23, BATCH, true) }
                assertThrows(IOException::class.java) { d.flush() }
                assertEquals(done, media.commands.size)
            }
        }
    }
}
