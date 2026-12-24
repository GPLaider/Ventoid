package com.ventoid.app.usb

import io.github.gplaider.libusboid.*
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

private typealias Command = FakeUsbStoragePipe.RecordedCommand
private const val BLOCK = 512

class LibusboidBlockDeviceTest {
    private fun withAdapter(pipe: FakeUsbStoragePipe, action: (LibusboidBlockDevice) -> Unit) =
        ScsiBlockDevice(pipe).use { disk ->
            disk.init()
            action(LibusboidBlockDevice(disk))
        }

    private fun bytes(size: Int, seed: Int) = ByteArray(size) { i ->
        ((i * 37 + seed * 53 + (i ushr 7)) and 0xff).toByte()
    }

    private fun assertStored(pipe: FakeUsbStoragePipe, lba: Long, data: ByteArray, offset: Int = 0) =
        assertEquals(
            ByteBuffer.wrap(data, offset, pipe.reportedBlockSize),
            ByteBuffer.wrap(pipe.getBlock(lba)),
            "block $lba"
        )

    private fun assertStoredBlocks(pipe: FakeUsbStoragePipe, lba: Long, data: ByteArray, count: Int) =
        (0 until count).forEach {
            assertStored(pipe, lba + it, data, it * pipe.reportedBlockSize)
        }

    private fun sense(key: Int, asc: Int) = ByteArray(18).also {
        it[0] = 0x70.toByte()
        it[2] = key.toByte()
        it[7] = 10
        it[12] = asc.toByte()
    }

    private val Command.isWrite get() = opcode == Scsi.WRITE_10 || opcode == Scsi.WRITE_16
    private val Command.isRead get() = opcode == Scsi.READ_10 || opcode == Scsi.READ_16
    private val Command.isSync get() = opcode == Scsi.SYNCHRONIZE_CACHE_10 || opcode == Scsi.SYNCHRONIZE_CACHE_16
    private val Command.view get() = ByteBuffer.wrap(cdb).order(ByteOrder.BIG_ENDIAN)
    private val Command.lba
        get() = if (opcode == Scsi.READ_10 || opcode == Scsi.WRITE_10) {
            view.getInt(2).toLong() and 0xffff_ffffL
        } else {
            view.getLong(2)
        }
    private val Command.blockCount
        get() = if (opcode == Scsi.READ_10 || opcode == Scsi.WRITE_10) {
            view.getShort(7).toInt() and 0xffff
        } else {
            view.getInt(10)
        }

    private fun FakeUsbStoragePipe.since(mark: Int) = commands.subList(mark, commands.size).toList()

    private fun List<Command>.writes() = filter { it.isWrite }

    private fun List<Command>.reads() = filter { it.isRead }

    private fun List<Command>.syncs() = filter { it.isSync }

    private fun assertReadbackCovers(cmds: List<Command>, start: Long, count: Int) {
        val reads = cmds.reads()
        for (lba in start until start + count) {
            assertTrue(reads.any { lba >= it.lba && lba < it.lba + it.blockCount }, "missing readback $lba")
        }
    }

    private fun assertContiguousWrites(cmds: List<Command>, start: Long, count: Int) {
        val writes = cmds.writes()
        assertTrue(writes.isNotEmpty(), "missing writes at $start")
        var next = start
        for (write in writes) {
            assertEquals(next, write.lba, "contiguous write")
            next += write.blockCount
        }
        assertEquals(start + count, next, "write range")
    }

    private fun assertExactReadback(cmds: List<Command>, start: Long, count: Int) {
        for (read in cmds.reads()) {
            assertTrue(read.lba >= start && read.lba + read.blockCount <= start + count, "readback outside range")
        }
        assertReadbackCovers(cmds, start, count)
    }

    private fun assertBatch(issued: List<Command>, start: Long, count: Int, preflights: Int = 1) {
        val firstWrite = issued.indexOfFirst { it.isWrite }
        val syncs = issued.withIndex().filter { it.value.isSync }.map { it.index }
        assertEquals(preflights, syncs.count { it < firstWrite }, "preflight count")
        assertTrue(
            firstWrite >= 0 &&
                syncs.any { it > firstWrite } &&
                syncs.last() > issued.indexOfLast { it.isWrite }
        )
        val after = issued.drop(firstWrite + 1)
        assertTrue(after.indexOfFirst { it.isRead } > after.indexOfFirst { it.isSync }, "readback must follow sync")
        assertReadbackCovers(after, start, count)
    }

    private fun assertLatched(pipe: FakeUsbStoragePipe, adapter: LibusboidBlockDevice) {
        val mark = pipe.commands.size
        assertThrows(IOException::class.java) {
            adapter.read(0L, ByteBuffer.allocate(adapter.blockSize))
        }
        assertThrows(IOException::class.java) {
            adapter.write(0L, ByteBuffer.wrap(ByteArray(adapter.blockSize)))
        }
        assertEquals(mark, pipe.commands.size, "latched adapter must not issue commands")
    }

    private fun assertIllegalBoundary(pipe: FakeUsbStoragePipe, adapter: LibusboidBlockDevice, offset: Long) {
        val mark = pipe.commands.size
        assertThrows(IllegalArgumentException::class.java) {
            adapter.read(offset, ByteBuffer.allocate(adapter.blockSize))
        }
        assertThrows(IllegalArgumentException::class.java) {
            adapter.write(offset, ByteBuffer.wrap(bytes(adapter.blockSize, 23)))
        }
        assertEquals(mark, pipe.commands.size, "invalid block $offset must not issue commands")
    }

    private fun assertBoundaryMedium(last: Long, lbas: List<Long>, wide: Boolean) {
        val pipe = FakeUsbStoragePipe(last, BLOCK)
        for ((i, lba) in lbas.withIndex()) pipe.setBlock(lba, bytes(BLOCK, 40 + i))
        val readOpcode = if (wide) Scsi.READ_16 else Scsi.READ_10
        val writeOpcode = if (wide) Scsi.WRITE_16 else Scsi.WRITE_10
        val width = if (wide) 16 else 10
        withAdapter(pipe) { adapter ->
            assertEquals(last + 1, adapter.blocks)
            for ((i, lba) in lbas.withIndex()) {
                val out = ByteBuffer.allocate(BLOCK).also { adapter.read(lba, it) }
                assertArrayEquals(bytes(BLOCK, 40 + i), out.array())
                val read = pipe.since(0).reads().last { it.lba == lba }
                assertEquals(listOf(readOpcode, width, 1), listOf(read.opcode, read.cdb.size, read.blockCount))
            }
            assertIllegalBoundary(pipe, adapter, adapter.blocks)
            for ((i, lba) in lbas.withIndex()) {
                val payload = bytes(BLOCK, 50 + i)
                val mark = pipe.commands.size
                adapter.write(lba, ByteBuffer.wrap(payload))
                val write = pipe.since(mark).writes().last { it.lba == lba }
                assertEquals(listOf(writeOpcode, width, 1), listOf(write.opcode, write.cdb.size, write.blockCount))
                assertStored(pipe, lba, payload)
            }
        }
    }

    private class HeapSlice(val prefix: Int, val length: Int, suffix: Int, val sentinel: Int = 0xa5) {
        val start = prefix - prefix / 2
        val array = ByteArray(prefix + length + suffix) { sentinel.toByte() }
        val buffer = ByteBuffer.wrap(array, prefix - start, start + length).slice()
            .apply { position(start) }
        fun fill(data: ByteArray) = System.arraycopy(data, 0, array, prefix, length)
        fun region() = array.copyOfRange(prefix, prefix + length)
        fun assertSentinels() = array.indices.forEach {
            if (it !in prefix until prefix + length) assertEquals(sentinel, array[it].toInt() and 0xff)
        }
    }

    private fun directSlice(prefix: Int, length: Int, suffix: Int, sentinel: Int) =
        ByteBuffer.allocateDirect(prefix + length + suffix).apply {
            repeat(capacity()) { put(it, sentinel.toByte()) }
            position(prefix)
            limit(prefix + length)
        }

    private fun ByteBuffer.fill(offset: Int, data: ByteArray) = data.forEachIndexed { i, b -> put(offset + i, b) }

    private fun ByteBuffer.bytesAt(offset: Int, length: Int): ByteArray {
        val view = duplicate()
        view.clear()
        return ByteArray(length).also { view.get(offset, it) }
    }

    private fun ByteBuffer.assertOutside(offset: Int, length: Int, sentinel: Int) {
        val view = duplicate()
        view.clear()
        (0 until capacity()).filter { it !in offset until offset + length }.forEach {
            assertEquals(sentinel, view.get(it).toInt() and 0xff)
        }
    }

    private fun sync16FailPipe(last: Long, key: Int, asc: Int) = FakeUsbStoragePipe(last, BLOCK).apply {
        customCommandHandler = { cmd ->
            if (cmd.opcode == Scsi.SYNCHRONIZE_CACHE_16) {
                FakeUsbStoragePipe.CustomResponse(status = 1, sense = sense(key, asc))
            } else {
                null
            }
        }
    }

    private fun assertPreflightRejected(pipe: FakeUsbStoragePipe) {
        withAdapter(pipe) { adapter ->
            val src = HeapSlice(5, BLOCK, 3, 0x77).apply { fill(bytes(BLOCK, 7)) }
            val mark = pipe.commands.size
            assertThrows(IOException::class.java) { adapter.write(3L, src.buffer) }
            assertEquals(src.start, src.buffer.position())
            src.assertSentinels()
            val rejected = pipe.since(mark)
            assertTrue(
                rejected.syncs().isNotEmpty() &&
                    rejected.none { c -> c.isWrite } &&
                    pipe.blocks.isEmpty()
            )
            assertLatched(pipe, adapter)
        }
    }

    @Test
    fun slicesPreserveOffsetsSentinelsAndReadOnlyInput() {
        val pipe = FakeUsbStoragePipe(63L, BLOCK)
        pipe.setBlock(3L, bytes(BLOCK, 1))
        withAdapter(pipe) { adapter ->
            val heap = HeapSlice(6, BLOCK, 7, 0xa5)
            assertTrue(heap.start > 0 && heap.buffer.position() == heap.start && heap.buffer.arrayOffset() > 0)
            adapter.read(3L, heap.buffer)
            assertEquals(heap.start + BLOCK, heap.buffer.position())
            assertArrayEquals(pipe.getBlock(3L), heap.region())
            heap.assertSentinels()
            val direct = directSlice(4, BLOCK, 6, 0x5a)
            adapter.read(3L, direct)
            assertEquals(4 + BLOCK, direct.position())
            assertArrayEquals(pipe.getBlock(3L), direct.bytesAt(4, BLOCK))
            direct.assertOutside(4, BLOCK, 0x5a)
            val data = bytes(2 * BLOCK, 7)
            fun checkWrite(lba: Long, src: ByteBuffer, end: Int, check: () -> Unit) {
                adapter.write(lba, src)
                assertEquals(end, src.position())
                check()
                assertStoredBlocks(pipe, lba, data, 2)
            }
            val heapSource = HeapSlice(5, data.size, 6, 0xcc).apply { fill(data) }
            checkWrite(12L, heapSource.buffer, heapSource.buffer.limit(), heapSource::assertSentinels)
            assertBatch(pipe.since(0), 12L, 2)
            val directSource = directSlice(5, data.size, 7, 0x6b).apply { fill(5, data) }
            val mark = pipe.commands.size
            checkWrite(20L, directSource, 5 + data.size) {
                directSource.assertOutside(5, data.size, 0x6b)
            }
            assertBatch(pipe.since(mark), 20L, 2, preflights = 0)
            val ro = HeapSlice(4, data.size, 4, 0x44).apply { fill(data) }
            checkWrite(30L, ro.buffer.asReadOnlyBuffer(), ro.start + data.size, ro::assertSentinels)
        }
    }

    @Test
    fun largeWritesUseSinglePreflightPerBatchSyncAndCompleteReadback() {
        for ((blockSize, totalBlocks) in listOf(512 to 4104, 4096 to 513)) {
            val start = 10L
            val firstBlocks = 2 * 1024 * 1024 / blockSize
            val remainingBlocks = totalBlocks - firstBlocks
            val pipe = FakeUsbStoragePipe(start + totalBlocks - 1, blockSize)
            val payload = bytes(totalBlocks * blockSize, 13)
            withAdapter(pipe) { adapter ->
                assertEquals(blockSize, adapter.blockSize)
                adapter.write(start, ByteBuffer.wrap(payload))
                val issued = pipe.since(0)
                assertBatch(issued, start, totalBlocks)
                val syncs = issued.withIndex().filter { it.value.isSync }.map { it.index }
                assertEquals(3, syncs.size, "one preflight plus two batch syncs")
                val writes = issued.withIndex().filter { it.value.isWrite }.map { it.index }
                assertTrue(writes.all { it > syncs[0] && it < syncs[2] }, "writes only between batch syncs")
                assertContiguousWrites(issued.subList(syncs[0] + 1, syncs[1]), start, firstBlocks)
                assertContiguousWrites(issued.subList(syncs[1] + 1, syncs[2]), start + firstBlocks, remainingBlocks)
                val nextBatch = writes.first { it > syncs[1] }
                assertExactReadback(issued.subList(syncs[1] + 1, nextBatch), start, firstBlocks)
                assertExactReadback(issued.subList(syncs[2] + 1, issued.size), start + firstBlocks, remainingBlocks)
                assertStoredBlocks(pipe, start, payload, totalBlocks)
            }
        }
    }

    @Test
    fun lbaBoundariesUseCorrectCdbWidthAndRejectFirstIllegalBlock() {
        val last = 0x1_0000_0007L
        val highPipe = FakeUsbStoragePipe(last, BLOCK)
        highPipe.setBlock(last - 1, bytes(BLOCK, 5))
        highPipe.setBlock(last, bytes(BLOCK, 3))
        withAdapter(highPipe) { adapter ->
            val out = ByteBuffer.allocate(BLOCK).also { adapter.read(last, it) }
            assertArrayEquals(highPipe.getBlock(last), out.array())
            val read = highPipe.since(0).reads().first { it.lba == last }
            assertEquals(listOf(Scsi.READ_16, 16, 1), listOf(read.opcode, read.cdb.size, read.blockCount))
            assertIllegalBoundary(highPipe, adapter, last + 1)
            val payload = bytes(BLOCK, 11)
            val mark = highPipe.commands.size
            adapter.write(last, ByteBuffer.wrap(payload))
            val issued = highPipe.since(mark)
            val write = issued.writes().first { it.lba == last }
            assertEquals(listOf(Scsi.WRITE_16, 16, 1), listOf(write.opcode, write.cdb.size, write.blockCount))
            val firstWrite = issued.indexOfFirst { it.isWrite }
            val preflight = issued.take(firstWrite)
            assertTrue(
                preflight.any { it.opcode == Scsi.SYNCHRONIZE_CACHE_16 } &&
                    preflight.none { it.opcode == Scsi.SYNCHRONIZE_CACHE_10 }
            )
            val after = issued.drop(firstWrite + 1)
            assertTrue(after.any { it.isSync } && after.reads().any { it.lba == last }, "sync then readback")
            assertStored(highPipe, last, payload)
            assertEquals(last + 1, adapter.blocks)
        }
        val high = 0x8000_0000L
        assertBoundaryMedium(0xffff_ffffL, listOf(high, 0xffff_ffffL), wide = true)
        assertBoundaryMedium(0xffff_fffeL, listOf(high, 0xffff_fffeL), wide = false)
    }

    @Test
    fun preflightFallsBackOnInvalidOpcodeButMediumErrorsRejectAndLatch() {
        val target = 0x1_0000_0005L
        val ok = sync16FailPipe(target, 5, 0x20)
        withAdapter(ok) { adapter ->
            adapter.write(target, ByteBuffer.wrap(bytes(BLOCK, 21)))
            assertStored(ok, target, bytes(BLOCK, 21))
            val before = ok.commands.take(ok.commands.indexOfFirst { it.isWrite })
            assertTrue(
                before.let { b ->
                    val s = b.indexOfFirst { it.opcode == Scsi.SYNCHRONIZE_CACHE_16 }
                    s >= 0 && b.indexOfFirst { it.opcode == Scsi.SYNCHRONIZE_CACHE_10 } > s
                },
                "16 -> 10 fallback"
            )
        }
        val bad = sync16FailPipe(target, 3, 0x11)
        withAdapter(bad) { adapter ->
            assertThrows(IOException::class.java) { adapter.write(0L, ByteBuffer.wrap(ByteArray(BLOCK))) }
            val issued = bad.since(0)
            assertEquals(Scsi.SYNCHRONIZE_CACHE_16, issued.syncs().single().opcode)
            val noWriteOrFallback = issued.none { it.isWrite || it.opcode == Scsi.SYNCHRONIZE_CACHE_10 }
            assertTrue(noWriteOrFallback && bad.blocks.isEmpty())
            assertLatched(bad, adapter)
        }
        assertPreflightRejected(FakeUsbStoragePipe(63L, BLOCK).apply { unsupportedSyncCache = true })
        assertPreflightRejected(FakeUsbStoragePipe(63L, BLOCK).apply {
            customCommandHandler = { cmd ->
                if (cmd.opcode == Scsi.SYNCHRONIZE_CACHE_10) {
                    FakeUsbStoragePipe.CustomResponse(status = 0, residue = 1L)
                } else {
                    null
                }
            }
        })
    }

    @Test
    fun postWriteSyncAndMidBatchCorruptionFailWithoutReplayAndLatch() {
        val syncPipe = FakeUsbStoragePipe(63L, BLOCK)
        syncPipe.customCommandHandler = { cmd ->
            if (cmd.isWrite) syncPipe.failSyncCacheMediumError = true
            null
        }
        withAdapter(syncPipe) { adapter ->
            val payload = bytes(2 * BLOCK, 41)
            val src = HeapSlice(4, payload.size, 5, 0x99).apply { fill(payload) }
            val pos = src.buffer.position()
            val mark = syncPipe.commands.size
            val error = assertThrows(IOException::class.java) { adapter.write(8L, src.buffer) }
            assertTrue(error is WriteUncertainException, "got ${error.javaClass.name}")
            assertEquals(pos, src.buffer.position())
            val issued = syncPipe.since(mark)
            assertEquals(1, issued.writes().size, "write must not replay")
            val w = issued.indexOfFirst { it.isWrite }
            val afterWrite = issued.drop(w + 1)
            assertTrue(
                issued.take(w).any { it.isSync } &&
                    afterWrite.any { it.isSync } &&
                    afterWrite.none { it.isRead }
            )
            assertStoredBlocks(syncPipe, 8L, payload, 2)
            assertLatched(syncPipe, adapter)
        }
        val corruptPipe = FakeUsbStoragePipe(63L, BLOCK)
        var writeSeen = false
        var corrupted = false
        corruptPipe.customCommandHandler = { cmd ->
            if (cmd.isWrite) writeSeen = true
            if (writeSeen && !corrupted && cmd.opcode == Scsi.READ_10) {
                corruptPipe.blocks[22L]!!.apply {
                    this[BLOCK / 2] = (this[BLOCK / 2].toInt() xor 0x01).toByte()
                }.also { corrupted = true }
            }
            null
        }
        withAdapter(corruptPipe) { adapter ->
            val payload = bytes(4 * BLOCK, 31)
            val src = HeapSlice(6, payload.size, 7, 0xbb).apply { fill(payload) }
            val pos = src.buffer.position()
            val mark = corruptPipe.commands.size
            val error = assertThrows(IOException::class.java) { adapter.write(20L, src.buffer) }
            assertEquals(pos, src.buffer.position())
            assertEquals(1, corruptPipe.since(mark).writes().size, "corrupted verification must not replay write")
            assertTrue(error is WriteUncertainException || error is ReadbackMismatchException ||
                generateSequence(error.cause) { it.cause }.any { it is ReadbackMismatchException }, "got ${error.javaClass.name}")
            assertEquals((payload[2 * BLOCK + BLOCK / 2].toInt() xor 0x01).toByte(), corruptPipe.getBlock(22L)[BLOCK / 2])
            assertLatched(corruptPipe, adapter)
        }
    }

    @Test
    fun invalidArgumentsOverflowAlignmentAndEmptyWritesIssueNoIo() {
        val pipe = FakeUsbStoragePipe(63L, BLOCK)
        withAdapter(pipe) { adapter ->
            val (blocks, mark) = adapter.blocks to pipe.commands.size
            val invalid = listOf(
                -1L to BLOCK,
                Long.MIN_VALUE to BLOCK,
                blocks to BLOCK,
                blocks + 1L to 0,
                blocks - 1L to 2 * BLOCK,
                Long.MAX_VALUE to BLOCK,
                Long.MAX_VALUE / BLOCK + 1 to BLOCK,
                Long.MAX_VALUE to 0,
                1L to BLOCK - 1,
                1L to BLOCK + 1,
                1L to 2 * BLOCK - 1,
                blocks + 1L to BLOCK
            )
            for ((offset, length) in invalid) {
                val buf = ByteBuffer.wrap(ByteArray(length + 2), 1, length)
                assertThrows(IllegalArgumentException::class.java) { adapter.read(offset, buf) }
                assertThrows(IllegalArgumentException::class.java) { adapter.write(offset, buf) }
                assertEquals(1, buf.position(), "offset=$offset length=$length")
            }
            val ro = ByteBuffer.wrap(ByteArray(BLOCK + 2), 1, BLOCK).asReadOnlyBuffer()
            assertThrows(IllegalArgumentException::class.java) { adapter.read(0L, ro) }
            assertEquals(listOf(1, mark, 0, 0), listOf(ro.position(), pipe.commands.size, pipe.flushCount, pipe.blocks.size))
            for ((lba, buf) in listOf(0L to ByteBuffer.allocate(0), 32L to ByteBuffer.allocateDirect(0), blocks to ByteBuffer.allocate(0))) adapter.write(lba, buf)
            assertEquals(mark, pipe.commands.size)
            val out = ByteBuffer.allocate(BLOCK).also { adapter.read(0L, it) }
            assertArrayEquals(ByteArray(BLOCK), out.array())
        }
    }
}
