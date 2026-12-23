package io.github.gplaider.libusboid

import java.io.IOException
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.TimeoutException
import org.junit.Assert.*
import org.junit.Test

class QueuedReadbackTest {
    private class Rig(
        val limit: Int = 262144, val direct: Boolean = false, val fault: String = "",
        val disk: FakeUsbStoragePipe = FakeUsbStoragePipe(lastBlockAddress = 0x100004000L),
        override val maxWriteRequestBytes: Int = limit,
        val outFault: Int = 0,
    ) : UsbBulkPipe by disk, BulkReadLimit, BulkWriteLimit, BulkReadQueueProvider {
        private var sent = 0
        override fun bulkOut(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
            val n = disk.bulkOut(buffer, offset, length, timeoutMs)
            return if (length >= 512 && ++sent == outFault) n-1 else n
        }
        override val maxReadRequestBytes = limit
        val sizes = mutableListOf<Int>()
        var closes = 0
        var peak = 0
        var opens = 0
        var receives = 0
        private val pending = ArrayDeque<ByteBuffer>()

        override fun openReadQueue(requestBytes: Int): BulkReadQueue? {
            opens++
            assertEquals(limit, requestBytes)
            if (fault == "unsupported") return null
            return object : BulkReadQueue {
                override val depth = if (fault == "depth") 0 else 2

                override fun enqueue(length: Int) {
                    if (length == 13) check(pending.isEmpty())
                    sizes.add(length)
                    if (fault == "queue" && sizes.size == 2) throw IOException("submission failed")
                    val data = ByteArray(length + 18)
                    check(disk.bulkIn(data, 7, length, 5000) == length)
                    val buf = if (direct) ByteBuffer.allocateDirect(length + 18).apply {
                        position(7)
                        put(data, 7, length)
                        position(7)
                    } else ByteBuffer.wrap(data).apply { position(3) }.slice().apply { position(4) }
                    buf.limit(buf.position() + length)
                    pending.addLast(buf)
                    check(pending.size <= depth)
                    peak = maxOf(peak, pending.size)
                }

                override fun receive(timeoutMs: Int): ByteBuffer {
                    assertEquals(5291, timeoutMs)
                    val buf = pending.removeFirst()
                    if (buf.remaining() == 13) when (fault) {
                        "short-status" -> buf.limit(buf.limit() - 1)
                        "lost-status" -> throw TimeoutException()
                        "bad-tag" -> buf.put(buf.position() + 4, (buf.get(buf.position() + 4).toInt() xor 1).toByte())
                        "bad-signature" -> buf.put(buf.position(), 0)
                        "residue" -> buf.put(buf.position() + 8, 1)
                        "failed" -> buf.put(buf.position() + 12, 1)
                        "phase" -> buf.put(buf.position() + 12, 2)
                        "unknown" -> buf.put(buf.position() + 12, 3)
                    }
                    if (++receives == 1) when (fault) {
                        "corrupt" -> buf.put(buf.position() + 517, (buf.get(buf.position() + 517).toInt() xor 1).toByte())
                        "short" -> buf.limit(buf.limit() - 1)
                        "large" -> buf.limit(buf.limit() + 1)
                        "timeout" -> throw TimeoutException()
                        "order" -> throw IOException("not FIFO")
                        "cancel" -> throw InterruptedException()
                        "empty" -> buf.limit(buf.position())
                    }
                    return buf
                }

                override fun close() {
                    closes++
                    pending.clear()
                }
            }
        }

        fun open(blocks: Int = 4096) = ScsiBlockDevice(this, ScsiBlockDeviceConfig(
            maxReadBlocksPerCommand = blocks, timeoutMs = 5291, cswRetryDelayMs = 0,
        )).apply { init(); enableGroupedStreaming(limit) }
    }

    private val lba = 0x100000001L

    private fun Rig.large() = ScsiBlockDevice(this, ScsiBlockDeviceConfig(
        maxReadBlocksPerCommand = 16384, timeoutMs = 5291, cswRetryDelayMs = 0,
    )).apply { init() }

    private fun Rig.pages() = ScsiBlockDevice(this, ScsiBlockDeviceConfig(
        maxReadBlocksPerCommand = 49152, timeoutMs = 5291, cswRetryDelayMs = 0,
    )).apply {
        init()
        enableLargeVerifiedWrites(1048576, 8388608, limit)
        enableLongFinalComparison(25165824)
    }

    @Test fun streamedFinalReadUsesOneCommandAndReusesTheOriginalPage() {
        val page = 8388608
        val ref = ByteArray(page)
        for (sector in listOf(512,4096)) {
            val rig = Rig(2097152, disk=FakeUsbStoragePipe(lastBlockAddress=65535,reportedBlockSize=sector))
            rig.pages().use { disk ->
                val before = rig.disk.commands.size
                assertThrows(IllegalArgumentException::class.java) { disk.compareVerifiedPages(0,page,ref) { ref } }
                assertThrows(IllegalArgumentException::class.java) { disk.compareVerifiedPages(0,page+1,ref) { ref } }
                assertThrows(IllegalArgumentException::class.java) { disk.compareVerifiedPages(0,page*3+sector,ref) { ref } }
                assertThrows(IllegalArgumentException::class.java) { disk.compareVerifiedPages(0,2*page,ByteArray(16)) { ref } }
                assertThrows(IOException::class.java) { disk.compareVerifiedPages(65535,2*page,ref) { ref } }
                assertEquals(before,rig.disk.commands.size)
                for (n in listOf(page+sector,2*page,2*page+sector,3*page)) {
                    var calls=0
                    val previous=rig.disk.commands.size
                    assertEquals(-1,disk.compareVerifiedPages(0,n,ref) { calls++; ref })
                    assertEquals((n-1)/page,calls)
                    assertEquals(previous+1,rig.disk.commands.size)
                    assertEquals(n,rig.disk.commands.last().dataLength)
                    assertEquals(Scsi.READ_10,rig.disk.commands.last().opcode)
                }
                assertFalse(disk.isFaulted)
                assertEquals(4,rig.sizes.count { it==13 })
                assertTrue(rig.disk.outChunkSizes.isEmpty())
            }
        }
    }

    @Test fun lateDifferencesReturnTheAbsoluteOffsetWithinTheReadAndDrainStatus() {
        val page=8388608
        val ref=ByteArray(page)
        val rig=Rig(2097152, direct=true, disk=FakeUsbStoragePipe(lastBlockAddress=lba+65535))
        rig.pages().use { disk ->
            val sent=rig.disk.commands.size
            val points=listOf(0,page-1,page,page+1,2*page-1,2*page,3*page-1)
            for (position in points) {
                var index=0
                ref.fill(0)
                if (position<page) ref[position]=42
                val found=disk.compareVerifiedPages(lba,3*page,ref) {
                    index++
                    ref.fill(0)
                    if (index==position/page) ref[position%page]=42
                    ref
                }
                assertEquals(position,found)
                assertEquals(position/page,index)
                assertEquals(13,rig.sizes.last())
            }
            assertEquals(sent+points.size,rig.disk.commands.size)
            assertEquals(points.size,rig.sizes.count { it==13 })
            assertTrue(rig.disk.outChunkSizes.isEmpty())
        }
    }

    @Test fun noCommandsCanFollowTruncatedOrReentrantPageSources() {
        val ref=ByteArray(8388608)
        for (stage in 1..2) for (fault in listOf("io","bad-size","reentry","interrupt")) {
            val rig=Rig(1048576, disk=FakeUsbStoragePipe(lastBlockAddress=lba+65535))
            rig.pages().use { disk ->
                var calls=0
                val before=rig.disk.commands.size
                try {
                    val failure=runCatching {
                        disk.compareVerifiedPages(lba,3*ref.size,ref) {
                            if (++calls!=stage) ref else when (fault) {
                                "io" -> throw IOException("Truncated source")
                                "bad-size" -> ByteArray(128)
                                "reentry" -> { disk.flush();ref }
                                else -> throw InterruptedException()
                            }
                        }
                    }.exceptionOrNull()
                    assertTrue(when (fault) {
                        "io" -> failure is IOException
                        "bad-size" -> failure is IllegalArgumentException
                        "reentry" -> failure is IllegalStateException
                        else -> failure is InterruptedException && Thread.currentThread().isInterrupted
                    })
                } finally { Thread.interrupted() }
                assertEquals(stage,calls)
                assertTrue(disk.isFaulted)
                assertTrue(rig.closes>0)
                assertThrows(TransportFaultedException::class.java) { disk.writeVerifiedBatch(lba,ref,0,512) }
                assertEquals(before+1,rig.disk.commands.size)
            }
        }
    }

    @Test fun corruptedFinalStatusAlwaysOutranksAnEarlierDifference() {
        val ref=ByteArray(8388608)
        for (fault in listOf("short-status","bad-tag","bad-signature","lost-status")) {
            val rig=Rig(2097152,fault=fault, disk=FakeUsbStoragePipe(lastBlockAddress=lba+65535))
            rig.pages().use { disk ->
                ref[42]=42
                val old=rig.disk.commands.size
                val failure=runCatching {
                    disk.compareVerifiedPages(lba,3*ref.size,ref) { error("Mismatch should stop input consumption") }
                }.exceptionOrNull()
                assertTrue(failure is IOException || failure is TimeoutException)
                assertTrue(disk.isFaulted)
                assertTrue(rig.closes>0)
                assertThrows(TransportFaultedException::class.java) { disk.flush() }
                assertEquals(old+1,rig.disk.commands.size)
            }
        }
    }

    @Test fun independentReadCeilingKeepsWriteLimitAndChecksBothPasses() {
        val full = 8388608
        val stock = Rig(1048576)
        stock.large().use { dev ->
            val before = stock.disk.commands.size
            assertThrows(IllegalArgumentException::class.java) { dev.enableLargeVerifiedWrites(1048576, full, 2097152) }
            assertEquals(before, stock.disk.commands.size)
            assertEquals(0, stock.opens)
        }
        val rig = Rig(2097152, direct = true)
        rig.large().use { dev ->
            assertThrows(IllegalArgumentException::class.java) { dev.enableLargeVerifiedWrites(1048576, full/2, 2097152) }
            assertThrows(IllegalArgumentException::class.java) { dev.enableLargeVerifiedWrites(262144, full, 2097152) }
            dev.enableLargeVerifiedWrites(1048576, full, 2097152)
            val src = ByteArray(full+9).also { java.util.Random(2048L).nextBytes(it) }
            dev.writeVerifiedBatch(lba, src, 7, full)
            assertEquals(-1,dev.compareVerifiedBatch(lba,src,7,full))
            assertTrue(rig.disk.outChunkSizes.all { it in 1..1048576 })
            assertEquals(full,rig.disk.outChunkSizes.sum())
            assertEquals(1,rig.disk.flushCount)
            assertEquals(2097152,rig.sizes.first())
            assertTrue(rig.sizes.all { it == 13 || it in 512..2097152 && it % 512 == 0 })
            assertEquals(2,rig.sizes.count { it == 13 })
            assertEquals(2*full,rig.sizes.filter { it!=13 }.sum())
            assertFalse(dev.isFaulted)
        }
    }

    @Test fun failedWideInputAfterWritePoisonsHandle() {
        val size = 8388608
        val source = ByteArray(size) { 42 }
        for (stage in listOf("short","timeout","queue","corrupt","order","large")) {
            val rig = Rig(2097152, direct = true, fault = stage)
            rig.large().use { dev ->
                dev.enableLargeVerifiedWrites(1048576, size, 2097152)
                assertThrows(WriteUncertainException::class.java) {
                    dev.writeVerifiedBatch(lba, source, 0, size)
                }
                assertTrue(dev.isFaulted)
                val before = rig.disk.commands.size
                assertThrows(TransportFaultedException::class.java) { dev.writeVerifiedBatch(lba, source, 0, 512) }
                assertThrows(TransportFaultedException::class.java) { dev.compareVerifiedBatch(lba, source, 0, 512) }
                assertEquals(before, rig.disk.commands.size)
            }
        }
    }

    @Test fun failedFinalStatusRetiresTheHandleAfterRecovery() {
        val m = 1048576
        for (size in listOf(8*m,24*m)) for (err in listOf("bad-tag","bad-signature","short-status")) {
            val rig=Rig(m,fault=err,disk=FakeUsbStoragePipe(lastBlockAddress=65535))
            ScsiBlockDevice(rig, ScsiBlockDeviceConfig(maxReadBlocksPerCommand=49152,
                timeoutMs=5291,cswRetryDelayMs=0)).use { disk ->
                disk.init()
                disk.enableLargeVerifiedWrites(m,8*m)
                if (size>8*m) disk.enableLongFinalComparison(size)
                val data=ByteArray(size)
                assertThrows(IOException::class.java) { disk.compareVerifiedBatch(0,data,0,size) }
                assertTrue(disk.isFaulted)
                val sent=rig.disk.commands.size
                assertThrows(TransportFaultedException::class.java) { disk.writeVerifiedBatch(0,data,0,512) }
                assertThrows(TransportFaultedException::class.java) { disk.compareVerifiedBatch(0,data,0,size) }
                assertEquals(sent,rig.disk.commands.size)
            }
        }
    }

    @Test fun extendingTheFinalComparisonDoesNotExtendWrites() {
        val m = 1048576
        for (sector in listOf(512,4096)) {
            val rig=Rig(m,disk=FakeUsbStoragePipe(lastBlockAddress=65535,reportedBlockSize=sector))
            ScsiBlockDevice(rig, ScsiBlockDeviceConfig(maxReadBlocksPerCommand=49152,timeoutMs=5291,
                cswRetryDelayMs=0)).use { disk ->
                disk.init()
                assertThrows(IllegalStateException::class.java) { disk.enableLongFinalComparison(24*m) }
                disk.enableLargeVerifiedWrites(m,8*m)
                val data=ByteArray(24*m+sector+7)
                for (size in listOf(12*m,24*m)) {
                    disk.enableLongFinalComparison(size)
                    assertEquals(8*m,disk.verifiedWriteLimitBytes)
                    val before=rig.disk.commands.size
                    assertThrows(IllegalArgumentException::class.java) { disk.writeVerifiedBatch(0,data,7,size) }
                    assertThrows(IllegalArgumentException::class.java) { disk.compareVerifiedBatch(0,data,7,size+sector) }
                    assertEquals(before,rig.disk.commands.size)
                    assertEquals(-1,disk.compareVerifiedBatch(0,data,7,size))
                    assertEquals(before+1,rig.disk.commands.size)
                    assertEquals(size,rig.disk.commands.last().dataLength)
                    assertEquals(Scsi.READ_10,rig.disk.commands.last().opcode)
                    for (point in listOf(8*m, size-1)) {
                        data[7+point]=35
                        assertEquals(point,disk.compareVerifiedBatch(0,data,7,size))
                        data[7+point]=0
                    }
                }
            }
        }
    }

    @Test fun extendedFinalCommandRejectsADeviceLimitOrAnInvalidStatus() {
        val m = 1048576
        val rig=Rig(m,disk=FakeUsbStoragePipe(lastBlockAddress=65535))
        rig.large().use { disk ->
            disk.enableLargeVerifiedWrites(m,8*m)
            assertThrows(IllegalArgumentException::class.java) { disk.enableLongFinalComparison(24*m) }
            assertEquals(8*m,disk.comparisonLimitBytes)
        }
        val other=Rig(m,fault="bad-tag",disk=FakeUsbStoragePipe(lastBlockAddress=65535))
        ScsiBlockDevice(other, ScsiBlockDeviceConfig(maxReadBlocksPerCommand=49152,
            timeoutMs=5291,cswRetryDelayMs=0)).use { disk ->
            disk.init()
            disk.enableLargeVerifiedWrites(m,8*m)
            disk.enableLongFinalComparison(24*m)
            val reference=ByteArray(24*m)
            reference[24*m-1]=11
            assertThrows(IOException::class.java) { disk.compareVerifiedBatch(0,reference,0,24*m) }
            assertTrue(disk.isFaulted)
            val n=other.disk.commands.size
            assertThrows(TransportFaultedException::class.java) { disk.writeVerifiedBatch(0,reference,0,512) }
            assertEquals(n,other.disk.commands.size)
        }
    }

    @Test fun selectingLargerWritesNeedsASeparateHandleAndAWorkingQueueBeforeIo() {
        val rig = Rig()
        rig.large().use { dev ->
            val before = rig.disk.commands.size
            assertEquals(2097152, dev.verifiedWriteLimitBytes)
            for (size in listOf(2097152,4194303,4194305,8388609,16777216)) {
                assertThrows(IllegalArgumentException::class.java) { dev.enableLargeVerifiedWrites(rig.limit, size) }
            }
            assertThrows(IllegalArgumentException::class.java) { dev.enableLargeVerifiedWrites(65536, 8388608) }
            assertEquals(before,rig.disk.commands.size)
            dev.enableGroupedStreaming(rig.limit)
            assertThrows(IllegalStateException::class.java) { dev.enableLargeVerifiedWrites(rig.limit, 4194304) }
            assertEquals(0,rig.opens)
            assertEquals(before,rig.disk.commands.size)
        }
        val declined = Rig(fault = "unsupported")
        declined.large().use { dev ->
            val before = declined.disk.commands.size
            assertThrows(IllegalStateException::class.java) { dev.enableLargeVerifiedWrites(declined.limit, 8388608) }
            assertThrows(Exception::class.java) { dev.writeVerifiedBatch(0,ByteArray(512),0,512) }
            assertEquals(before,declined.disk.commands.size)
        }
    }

    @Test fun extendedWritesKeepOneSyncAndOneImmediateFullComparisonWithFixedCeilings() {
        for (size in listOf(4194304,8388608)) for (cap in listOf(262144,1048576)) {
            val source = ByteArray(size+524).also { java.util.Random(803L).nextBytes(it) }
            val rig = Rig(cap)
            rig.large().use { dev ->
                dev.enableLargeVerifiedWrites(cap,size)
                assertEquals(8388608,dev.comparisonLimitBytes)
                assertEquals(size,dev.verifiedWriteLimitBytes)
                val before = rig.disk.commands.size
                assertThrows(IllegalArgumentException::class.java) { dev.writeVerifiedBatch(lba,source,3,size+512) }
                val rangeError = assertThrows(IOException::class.java) {
                    dev.writeVerifiedBatch(dev.blockCount-1,source,3,size)
                }
                assertTrue(rangeError.message.orEmpty().contains("exceeds device capacity"))
                assertThrows(IllegalArgumentException::class.java) { dev.writeVerifiedBatch(lba,source,3,size-1) }
                assertEquals(before,rig.disk.commands.size)
                dev.writeVerifiedBatch(lba,source,3,size)
                val observed = rig.disk.commands.drop(before)
                assertEquals(listOf(Scsi.WRITE_16,Scsi.SYNCHRONIZE_CACHE_16,Scsi.READ_16), observed.map { it.opcode })
                assertEquals(listOf(size,0,size),observed.map { it.dataLength })
                assertEquals(1,rig.disk.flushCount)
                assertEquals(size,rig.disk.outChunkSizes.sum())
                assertTrue(rig.disk.outChunkSizes.all { it in 1..cap })
                assertTrue(rig.sizes.all { it in 1..cap })
                assertEquals(size,rig.sizes.dropLast(1).sum())
                assertEquals(13,rig.sizes.last())
                assertEquals(-1,dev.compareVerifiedBatch(lba,source,3,size))
                assertEquals(0L,dev.positionBytes)
                assertFalse(dev.isFaulted)
            }
        }
    }

    @Test fun aFailedLargeWriteClosesTheEntireRangeToReplay() {
        val size = 8388608
        for (stage in listOf("out","status","sync","first","last","timeout","short-status")) {
            val rig = Rig(1048576, fault = stage)
            rig.large().use { dev ->
                dev.enableLargeVerifiedWrites(rig.limit,size)
                val changes = rig.disk
                changes.customCommandHandler = { cmd ->
                    if (cmd.opcode == Scsi.WRITE_16 && stage == "out") {
                        // Let the first OUT complete. A short second OUT must
                        // terminate the entire command without replaying a byte.
                        changes.bulkOutOverrides.addLast { _,_,_ -> null }
                        changes.bulkOutOverrides.addLast { data,offset,n ->
                            changes.bulkOut(data,offset,n/2,5291)
                        }
                    }
                    if ((cmd.opcode == Scsi.WRITE_16 && stage == "status") ||
                        (cmd.opcode == Scsi.SYNCHRONIZE_CACHE_16 && stage == "sync")) {
                        changes.nextCswTransform = { csw -> csw.apply { this[8] = 1 } }
                    }
                    if (cmd.opcode == Scsi.READ_16 && stage in listOf("first","last")) {
                        val at = if (stage == "first") 0 else size-1
                        changes.blocks.getValue(lba+at/512)[at%512]++
                    }
                    null
                }
                val ex = assertThrows(WriteUncertainException::class.java) {
                    dev.writeVerifiedBatch(lba,ByteArray(size) { 4 },0,size)
                }
                assertTrue(dev.isFaulted)
                assertEquals(lba,ex.lba)
                assertEquals(size/512,ex.blocks)
                if (stage == "first" || stage == "last") {
                    assertEquals(lba*512+(if (stage == "first") 0 else size-1),
                        (ex.cause as ReadbackMismatchException).byteOffset)
                }
                if (stage == "out") assertTrue(changes.outChunkSizes.sum() in 1 until size)
                else assertEquals(size,changes.outChunkSizes.sum())
                assertEquals(1,changes.commands.count { it.opcode == Scsi.WRITE_16 })
                val before = changes.commands.size
                assertThrows(TransportFaultedException::class.java) { dev.writeVerifiedBatch(lba,ByteArray(512),0,512) }
                assertThrows(TransportFaultedException::class.java) { dev.compareVerifiedBatch(lba,ByteArray(512),0,512) }
                assertEquals(before, changes.commands.size)
            }
        }
    }

    @Test fun extendedComparisonNeedsExplicitQualificationAndDoesNotEnlargeWrites() {
        val bytes = 8388608
        val reference = ByteArray(bytes + 520)
        val rig = Rig(1048576, disk = FakeUsbStoragePipe(lastBlockAddress = 65535L))
        rig.open().use { disk ->
            assertThrows(IllegalStateException::class.java) { disk.enableExtendedReadback() }
            assertTrue(disk.enableQueuedReadback())
            assertThrows(IllegalArgumentException::class.java) { disk.enableExtendedReadback() }
            assertEquals(2097152, disk.comparisonLimitBytes)
        }
        for (sector in listOf(512,4096)) {
            val target = Rig(1048576, disk = FakeUsbStoragePipe(lastBlockAddress = 65535L, reportedBlockSize = sector))
            target.open(bytes / sector).use { disk ->
                assertTrue(disk.enableQueuedReadback(adaptive = true))
                val before = target.disk.commands.size
                assertThrows(IllegalArgumentException::class.java) { disk.compareVerifiedBatch(0,reference,4,bytes) }
                disk.enableExtendedReadback()
                assertEquals(bytes,disk.comparisonLimitBytes)
                assertThrows(IllegalArgumentException::class.java) { disk.writeVerifiedBatch(0,reference,4,bytes) }
                assertThrows(IllegalArgumentException::class.java) { disk.compareVerifiedBatch(0,reference,4,bytes+512) }
                assertEquals(before,target.disk.commands.size)
                reference[3] = 42
                reference[bytes+4] = 43
                assertEquals(-1,disk.compareVerifiedBatch(0,reference,4,bytes))
                assertEquals(before+1,target.disk.commands.size)
                assertEquals(Scsi.READ_10, target.disk.commands.last().opcode)
                assertEquals(bytes, target.disk.commands.last().dataLength)
                assertEquals(13,target.sizes.last())
                assertEquals(bytes,target.sizes.dropLast(1).sum())
                assertTrue(target.sizes.all { it <= 1048576 })
                for (bad in listOf(0,2097151,2097152,4194305,bytes-1)) {
                    reference[bad+4] = 1
                    assertEquals(bad,disk.compareVerifiedBatch(0,reference,4,bytes))
                    reference[bad+4] = 0
                }
                assertEquals(0L,disk.positionBytes)
                assertEquals(0,target.disk.flushCount)
                assertTrue(target.disk.outChunkSizes.isEmpty())
            }
        }
    }

    @Test fun incompleteExtendedReadRetiresOutstandingRequestsAndNeverWrites() {
        for (fault in listOf("short", "large", "order", "short-status")) {
            val rig = Rig(1048576, fault = fault, disk = FakeUsbStoragePipe(lastBlockAddress = 65535L))
            rig.open(16384).use { d ->
                assertTrue(d.enableQueuedReadback(adaptive = true))
                d.enableExtendedReadback()
                assertThrows(IOException::class.java) { d.compareVerifiedBatch(0,ByteArray(8388608),0,8388608) }
                val sent = rig.disk.commands.size
                assertThrows(TransportFaultedException::class.java) { d.writeVerifiedBatch(0,ByteArray(512),0,512) }
                assertEquals(sent,rig.disk.commands.size)
                assertTrue(rig.disk.outChunkSizes.isEmpty())
                assertEquals(1,rig.closes)
            }
        }
    }

    @Test fun readbackPairsAlternateAndNeverIssueWritesOrSync() {
        for (cap in listOf(262144, 1048576)) {
            val rig = Rig(limit = cap)
            rig.open().use { dev ->
                dev.seek(512)
                val sequence = mutableListOf<ReadbackPath>()
                val result = dev.compareReadbackPaths { path, completed, total ->
                    assertEquals(27, total)
                    assertEquals(sequence.size, completed)
                    sequence += path
                }
                assertEquals(27, sequence.size)
                sequence.chunked(3).forEachIndexed { i, group ->
                    assertEquals(ReadbackPath.REFERENCE, group[0])
                    val queuedFirst = i % 2 == 0
                    assertEquals(queuedFirst, group[1] == ReadbackPath.QUEUED)
                    assertEquals(!queuedFirst, group[2] == ReadbackPath.QUEUED)
                }
                assertEquals(512L, dev.positionBytes)
                assertEquals(cap, result.queued.requestBytes)
                assertEquals(8, result.synchronous.rounds)
                assertTrue(result.pairedSpeedup > 0.0)
                assertTrue(result.queuedWins in 0..8)
                assertEquals(9 * 18, rig.disk.commands.count { it.opcode == Scsi.READ_16 })
                assertTrue(rig.disk.outChunkSizes.isEmpty())
                assertEquals(0, rig.disk.flushCount)
            }
            assertEquals(1, rig.closes)
        }
    }

    @Test fun pairedReadsStopOnMismatchUnavailableQueueOrCancellation() {
        for (fault in listOf("corrupt", "unsupported", "stop", "bad-tag", "short")) {
            val rig = Rig(fault = fault)
            val dev = rig.open()
            val ex = assertThrows(IOException::class.java) {
                dev.compareReadbackPaths { _, done, _ -> if (done >= 1 && fault == "stop") throw IOException("Stop") }
            }
            if (fault == "corrupt") {
                val expected = (dev.blockCount - 4096L) / 2 * 512 + 517
                assertEquals(expected, (ex as ReadbackMismatchException).byteOffset)
            }
            assertTrue(rig.disk.closed)
            assertTrue(rig.disk.outChunkSizes.isEmpty())
            assertEquals(0, rig.disk.flushCount)
            assertTrue(rig.disk.commands.count { it.opcode == Scsi.READ_16 } <= 17)
        }
    }

    @Test fun exactComparisonAcrossRequestsIncludesSmallTailsAndLargeAddresses() {
        for (direct in listOf(true, false)) for (cap in listOf(262144,1048576)) {
            val rig = Rig(limit = cap, direct = direct)
            rig.open().use { d ->
                assertTrue(d.enableQueuedReadback())
                assertTrue(d.enableQueuedReadback())
                assertEquals(1, rig.opens)
                val n = cap + 512
                val bytes = ByteArray(n + 13) { (it * 11 + it / 1711).toByte() }
                val original = bytes.clone()
                d.seek(512)
                d.writeVerifiedBatch(lba, bytes, 9, n)
                assertEquals(listOf(cap, 512, 13), rig.sizes)
                assertEquals(2, rig.peak)
                assertEquals(-1, d.compareVerifiedBatch(lba, bytes, 9, n))
                for (place in listOf(0, 65535, cap - 1, cap, n - 1)) {
                    val sector = rig.disk.blocks.getValue(lba + place / 512)
                    sector[place % 512]++
                    assertEquals(place, d.compareVerifiedBatch(lba, bytes, 9, n))
                    sector[place % 512]--
                }
                assertArrayEquals(original, bytes)
                assertEquals(512L, d.positionBytes)
                assertEquals(rig.sizes.size, rig.receives)
                assertEquals(1, rig.disk.flushCount)
                assertFalse(d.isFaulted)
            }
            assertEquals(1, rig.closes)
        }
    }

    @Test fun shortDelayedAndAmbiguousCompletionsRetireThePipe() {
        for (fault in listOf("empty", "short", "large", "queue", "timeout", "order", "cancel", "short-status", "lost-status")) {
            val rig = Rig(fault = fault)
            rig.open().use { dev ->
                dev.enableQueuedReadback()
                val bytes = ByteArray(1048576) { 42 }
                val e = assertThrows(WriteUncertainException::class.java) {
                    dev.writeVerifiedBatch(lba, bytes, 0, bytes.size)
                }
                assertEquals(fault == "cancel", Thread.interrupted())
                assertEquals(lba, e.lba)
                assertEquals(2048, e.blocks)
                assertTrue(dev.isFaulted)
                assertEquals(1, rig.closes)
                val n = rig.disk.commands.size
                assertEquals(1, rig.disk.commands.count { it.opcode == Scsi.WRITE_16 })
                assertThrows(TransportFaultedException::class.java) { dev.compareVerifiedBatch(lba, bytes, 0, 512) }
                assertThrows(TransportFaultedException::class.java) { dev.writeBlocks(lba, bytes) }
                assertEquals(n, rig.disk.commands.size)
                assertTrue(bytes.all { it == 42.toByte() })
            }
            assertEquals(1, rig.closes)
        }
    }

    @Test fun drainsOnMismatchAndValidatesTheStatusBeforeReportingAnOffset() {
        for (corruptStatus in listOf(false, true)) {
            val rig = Rig()
            rig.open().use { dev ->
                dev.enableQueuedReadback()
                rig.disk.customCommandHandler = { c ->
                    if (c.opcode == Scsi.READ_16) {
                        rig.disk.blocks.getValue(lba)[13]++
                        rig.disk.blocks.getValue(lba+1024)[8]++
                        if (corruptStatus) rig.disk.nextCswTransform = { it.apply { this[8] = 1 } }
                    }
                    null
                }
                val cause = assertThrows(WriteUncertainException::class.java) {
                    dev.writeVerifiedBatch(lba, ByteArray(2097152), 0, 2097152)
                }.cause
                assertEquals(9, rig.receives)
                if (corruptStatus) {
                    assertTrue(cause is IOException && cause !is ReadbackMismatchException)
                } else {
                    assertEquals(lba * 512 + 13, (cause as ReadbackMismatchException).byteOffset)
                }
                assertTrue(dev.isFaulted)
            }
        }
    }

    @Test fun aCompletePayloadDoesNotExcuseInvalidStatus() {
        for (fault in listOf("bad-tag", "bad-signature")) {
            val rig = Rig(fault = fault)
            rig.open().use { d ->
                d.enableQueuedReadback()
                assertThrows(WriteUncertainException::class.java) {
                    d.writeVerifiedBatch(lba, ByteArray(512), 0, 512)
                }
                assertEquals(listOf(512, 13), rig.sizes)
                assertTrue(d.isFaulted)
            }
        }
    }

    @Test fun unsupportedQueuesFallBackOnlyBeforeSubmission() {
        val rig = Rig(fault = "unsupported")
        rig.open().use { d ->
            assertFalse(d.enableQueuedReadback())
            val bytes = ByteArray(524800) { (it + 1).toByte() }
            d.writeVerifiedBatch(lba, bytes, 0, bytes.size)
            assertEquals(-1, d.compareVerifiedBatch(lba, bytes, 0, bytes.size))
            bytes[524799]++
            assertEquals(524799, d.compareVerifiedBatch(lba, bytes, 0, bytes.size))
            assertEquals(0, rig.receives)
        }
        val invalid = Rig(fault = "depth")
        invalid.open().use { dev ->
            assertThrows(IllegalArgumentException::class.java) { dev.enableQueuedReadback() }
            assertEquals(1, invalid.closes)
        }
        val plain = Rig()
        ScsiBlockDevice(plain).use {
            it.init()
            assertThrows(IllegalStateException::class.java) { it.enableQueuedReadback() }
            assertEquals(0, plain.opens)
        }
    }

    @Test fun badRangesNeverSendACommandAndReadOnlyFailuresBlockWrites() {
        val rig = Rig(fault = "short")
        rig.open().use { d ->
            d.enableQueuedReadback()
            val bytes = ByteArray(2097664)
            val n = rig.disk.commands.size
            for (length in listOf(-1, 0, 513, bytes.size)) {
                assertThrows(IllegalArgumentException::class.java) { d.compareVerifiedBatch(0, bytes, 0, length) }
            }
            assertThrows(IOException::class.java) { d.compareVerifiedBatch(d.blockCount, bytes, 0, 512) }
            assertEquals(n, rig.disk.commands.size)
            assertThrows(IOException::class.java) { d.compareVerifiedBatch(0, bytes, 0, 512) }
            assertThrows(TransportFaultedException::class.java) { d.writeBlocks(0, bytes, 0, 512) }
            assertTrue(rig.disk.blocks.isEmpty())
        }
    }

    @Test fun pairedSizesAlternateWithFourMeasuredRegionsAndNoWrites() {
        for (cap in listOf(262144, 1048576)) {
            val rig = Rig(limit = cap)
            rig.open(16384).use { dev ->
                assertTrue(dev.enableQueuedReadback())
                dev.enableExtendedReadback()
                dev.seek(1024)
                val stages = mutableListOf<ReadSizePath>()
                val start = rig.disk.commands.size
                val timing = dev.compareReadSizes { path, done, total ->
                    assertEquals(15, total)
                    assertEquals(stages.size, done)
                    stages += path
                }
                assertEquals(15, stages.size)
                stages.chunked(3).forEachIndexed { i, steps ->
                    assertEquals(ReadSizePath.REFERENCE, steps.first())
                    assertEquals(i % 2 == 0, steps[1] == ReadSizePath.ONE_LONG)
                    assertEquals(i % 2 == 1, steps[2] == ReadSizePath.ONE_LONG)
                }
                val commands = rig.disk.commands.drop(start)
                assertEquals(45, commands.size)
                assertTrue(commands.all { it.opcode == Scsi.READ_16 })
                assertEquals(40, commands.count { it.dataLength == 2097152 })
                assertEquals(5, commands.count { it.dataLength == 8388608 })
                assertTrue(rig.sizes.all { it == cap || it == 13 })
                assertTrue(rig.disk.outChunkSizes.isEmpty())
                assertEquals(0, rig.disk.flushCount)
                assertEquals(1024L, dev.positionBytes)
                assertEquals(8388608, timing.fourShort.regionBytes)
                assertEquals(cap, timing.oneLong.requestBytes)
                assertEquals(4, timing.oneLong.rounds)
                assertTrue(timing.longWins in 0..4)
                assertTrue(timing.pairedSpeedup > 0.0)
            }
        }
    }

    @Test fun sizeCheckClosesOnCancellationInvalidStatusOrMismatch() {
        for (fault in listOf("stop", "bad-tag", "corrupt", "short", "unqualified", "adaptive")) {
            val rig = Rig(limit = 1048576, fault = fault)
            val dev = rig.open(16384)
            assertTrue(dev.enableQueuedReadback(adaptive = fault == "adaptive"))
            if (fault != "unqualified") dev.enableExtendedReadback()
            val expected = (dev.blockCount - 16384L) / 2 * 512 + 517
            val failure = runCatching {
                dev.compareReadSizes { _, done, _ -> if (fault == "stop" && done == 1) throw IOException("Stop") }
            }.exceptionOrNull()
            when (fault) {
                "unqualified", "adaptive" -> assertTrue(failure is IllegalStateException)
                "corrupt" -> assertEquals(expected, (failure as ReadbackMismatchException).byteOffset)
                else -> assertTrue(failure is IOException)
            }
            assertTrue(rig.disk.closed)
            assertTrue(rig.disk.outChunkSizes.isEmpty())
            assertEquals(0, rig.disk.flushCount)
            assertTrue(rig.disk.commands.count { it.opcode == Scsi.READ_16 } <= 5)
        }
    }

    @Test fun pairedTimesUseRatiosBeforeSorting() {
        val result = summarizePair(1048576,8388608,longArrayOf(7,9,20,100),longArrayOf(2,9,40,50))
        assertEquals(2, result.wins)
        assertEquals(1.5, result.speedup, 0.0)
        assertEquals(14L, result.first.medianNs)
        assertEquals(24L, result.second.medianNs)
    }

    private fun assertReadQuarantined(rig: Rig, dev: ScsiBlockDevice, bytes: ByteArray) {
        assertTrue(dev.isFaulted)
        assertEquals(1, rig.closes)
        val commands = rig.disk.commands.size
        val controls = rig.disk.controlTransfers.size
        assertThrows(TransportFaultedException::class.java) { dev.writeBlocks(lba, bytes) }
        assertThrows(TransportFaultedException::class.java) { dev.writeVerifiedBatch(lba, bytes, 0, bytes.size) }
        assertThrows(TransportFaultedException::class.java) { dev.compareVerifiedBatch(lba, bytes, 0, bytes.size) }
        assertThrows(TransportFaultedException::class.java) { dev.readBlocks(lba, bytes) }
        assertThrows(TransportFaultedException::class.java) { dev.flush() }
        assertThrows(TransportFaultedException::class.java) { dev.execute(Scsi.testUnitReady(), null, 0, false) }
        assertEquals(commands, rig.disk.commands.size)
        assertEquals(controls, rig.disk.controlTransfers.size)
        assertTrue(rig.disk.blocks.isEmpty())
    }

    @Test fun malformedStandaloneStatusCannotBeClearedByABotReset() {
        for (direct in listOf(false, true)) for (fault in listOf(
            "bad-tag", "bad-signature", "residue", "unknown", "phase", "failed", "lost-status", "short-status",
        )) {
            val rig = Rig(direct = direct, fault = fault)
            rig.open().use { dev ->
                dev.enableQueuedReadback(adaptive = true)
                val bytes = ByteArray(1024)
                // Both an exact payload and one with a known difference still need a valid CSW.
                if (direct) bytes[2] = 1
                val commandCount = rig.disk.commands.size
                val before = rig.disk.controlTransfers.size
                val failure = assertThrows(Exception::class.java) { dev.compareVerifiedBatch(lba, bytes, 0, bytes.size) }
                if (fault == "lost-status") assertTrue(failure is TimeoutException)
                else assertTrue(failure is IOException)
                if (fault in listOf("bad-tag", "bad-signature", "residue", "unknown", "phase")) {
                    assertEquals(before + 3, rig.disk.controlTransfers.size)
                } else assertEquals(before, rig.disk.controlTransfers.size)
                if (fault == "phase") {
                    assertEquals(commandCount + 1, rig.disk.commands.size)
                    assertTrue(rig.disk.commands.last().opcode in listOf(Scsi.READ_10, Scsi.READ_16))
                }
                assertReadQuarantined(rig, dev, bytes)
            }
            assertEquals(1, rig.closes)
        }
    }

    @Test fun failedQueuedCommandHeaderNeverLeavesTheHandleReusable() {
        for (fault in listOf("short", "error", "interrupt", "negative")) {
            val rig = Rig()
            rig.large().use { dev ->
                dev.enableLargeVerifiedWrites(rig.limit, 8388608)
                val bytes = ByteArray(512)
                val before = rig.disk.controlTransfers.size
                rig.disk.bulkOutOverrides.addLast { _, _, length ->
                    when (fault) {
                        "short" -> length - 1
                        "error" -> throw IOException("USB command header lost")
                        "interrupt" -> throw InterruptedException()
                        else -> -1
                    }
                }
                val failure = assertThrows(Exception::class.java) { dev.compareVerifiedBatch(lba, bytes, 0, bytes.size) }
                assertEquals(fault == "interrupt", Thread.interrupted())
                if (fault == "interrupt") assertTrue(failure is InterruptedException)
                else assertTrue(failure is IOException)
                assertEquals(before + 3, rig.disk.controlTransfers.size)
                assertTrue(rig.sizes.isEmpty())
                assertReadQuarantined(rig, dev, bytes)
            }
            assertEquals(1, rig.closes)
        }
    }

    @Test fun validatedMismatchIsStillAResultAndTheQueueDrains() {
        val rig = Rig(direct = true)
        rig.large().use { dev ->
            dev.enableLargeVerifiedWrites(rig.limit, 8388608)
            val bytes = ByteArray(512)
            bytes[511] = 17
            assertEquals(511, dev.compareVerifiedBatch(lba, bytes, 0, bytes.size))
            assertFalse(dev.isFaulted)
            bytes[511] = 0
            assertEquals(-1, dev.compareVerifiedBatch(lba, bytes, 0, bytes.size))
            assertEquals(listOf(512, 13, 512, 13), rig.sizes)
            assertTrue(rig.disk.blocks.isEmpty())
        }
        assertEquals(1, rig.closes)
    }

    private fun Rig.wide(outputBytes: Int) = ScsiBlockDevice(this, ScsiBlockDeviceConfig(
        maxReadBlocksPerCommand=49152, cswRetryDelayMs=0, timeoutMs=5291
    )).apply {
        init()
        enableWideOutput(outputBytes, limit)
        enableLongFinalComparison(25165824)
    }

    @Test fun guardedFourMiBOutUsesOneWriteAndAllThreeComparisonsKeepTheirOffsets() {
        val m = 1048576
        val size = 8*m
        val data = ByteArray(size+23) { (it * 137).toByte() }
        for (sector in listOf(512,4096)) for (out in listOf(2*m,4*m)) {
            val device = FakeUsbStoragePipe(lastBlockAddress=65535,reportedBlockSize=sector)
            val rig = Rig(2*m, direct=true, disk=device, maxWriteRequestBytes=out)
            val base = listOf(1,9,22)
            rig.wide(out).use { disk ->
                for (i in 0..2) {
                    disk.writeVerifiedBatch(i.toLong()*(size/sector), data, base[i], size)
                }
                assertEquals(size, disk.verifiedWriteLimitBytes)
                assertEquals(3, device.flushCount)
                assertEquals(3,device.commands.count { it.opcode==Scsi.WRITE_10 })
                assertEquals(size*3,device.outChunkSizes.sum())
                assertTrue(device.outChunkSizes.all { it in 512..out && it%512==0 })
                var page = 0
                fun compare(): Int {
                    page=0
                    return disk.compareVerifiedSlices(0,3*size,ReadbackPage(data,base[0])) {
                        ReadbackPage(data,base[++page])
                    }
                }
                assertEquals(-1,compare())
                assertEquals(2,page)
                val last = base.last()+size-1
                val saved=data[last]
                data[last]=(saved.toInt() xor 1).toByte()
                assertEquals(3*size-1,compare())
                data[last]=saved
                val first=data[base.first()]
                data[base.first()]=(first.toInt() xor 1).toByte()
                assertEquals(0,compare())
                assertEquals(0,page)
                data[base.first()]=first
                assertEquals(-1,compare())
                assertEquals(3,device.flushCount)
            }
        }
    }

    @Test fun wideOutputNeverContinuesAfterAShortRequest() {
        val m=1048576
        val data=ByteArray(8*m+7)
        for (out in listOf(2*m,4*m)) for (n in 1..3) {
            val rig=Rig(2*m,maxWriteRequestBytes=out,outFault=n)
            rig.wide(out).use { disk ->
                val e=assertThrows(WriteUncertainException::class.java) {
                    disk.writeVerifiedBatch(0,data,7,8*m)
                }
                assertEquals(8*m/512, e.blocks)
                assertEquals(n,rig.disk.outChunkSizes.size)
                assertEquals(1,rig.disk.commands.count { it.opcode==Scsi.WRITE_16 })
                assertEquals(0,rig.disk.flushCount)
                val commands=rig.disk.commands.size
                assertTrue(disk.isFaulted)
                assertThrows(TransportFaultedException::class.java) { disk.writeVerifiedBatch(0,data,7,8*m) }
                assertThrows(TransportFaultedException::class.java) { disk.flush() }
                assertThrows(TransportFaultedException::class.java) { disk.readBlocks(0,data,0,512) }
                assertEquals(commands,rig.disk.commands.size)
            }
        }
    }

    @Test fun offsetPageBoundsAreCheckedBeforeUseAndFailureAfterSubmissionRetiresTheQueue() {
        val bytes = ByteArray(ReadbackPage.SIZE+11)
        for (bad in listOf(-1,12,Int.MIN_VALUE,Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { ReadbackPage(bytes,bad) }
        }
        val rig=Rig(2097152)
        rig.pages().use { disk ->
            assertThrows(IllegalArgumentException::class.java) {
                disk.compareVerifiedSlices(0,2*ReadbackPage.SIZE,ReadbackPage(bytes,11)) { ReadbackPage(bytes,12) }
            }
            assertTrue(disk.isFaulted)
            assertEquals(1,rig.closes)
            val commands=rig.disk.commands.size
            assertThrows(TransportFaultedException::class.java) { disk.flush() }
            assertEquals(commands,rig.disk.commands.size)
        }
    }

    @Test fun newOutputRemainsOptInAndRequiresAPipeThatAllowsIt() {
        val m=1048576
        for (cap in listOf(m,2*m,3*m,4*m,8*m,0)) {
            val rig=Rig(2*m,maxWriteRequestBytes=m)
            rig.large().use { disk ->
                assertThrows(IllegalArgumentException::class.java) { disk.enableWideOutput(cap,2*m) }
                assertEquals(2*m,disk.verifiedWriteLimitBytes)
                assertEquals(0,rig.opens)
                assertTrue(rig.disk.outChunkSizes.isEmpty())
            }
        }
    }
}
