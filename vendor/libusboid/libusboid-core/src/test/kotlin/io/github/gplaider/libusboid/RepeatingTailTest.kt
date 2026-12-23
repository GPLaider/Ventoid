package io.github.gplaider.libusboid

import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Random
import org.junit.Assert.*
import org.junit.Test

class RepeatingTailTest {
    private val m = 1048576L
    private val page = 8 * 1048576
    private val length = 24L * m
    private val sectors = listOf(512, 4096)
    private val span = 65536

    private fun motif(seed: Int?): ByteArray {
        val bytes = ByteArray(span)
        if (seed == null) {
            for (i in bytes.indices) bytes[i] = (1 + ((i * 37 + 11) % 251)).toByte()
        } else {
            Random(seed.toLong()).nextBytes(bytes)
            for (i in bytes.indices) {
                val value = bytes[i].toInt() and 0xff
                bytes[i] = when (value) {
                    0 -> 1.toByte()
                    255 -> 254.toByte()
                    else -> value.toByte()
                }
            }
        }
        return bytes
    }

    private class VirtualImage(val length: Long, val b: Int, val motif: ByteArray) {
        val padded = ((length + b - 1) / b) * b
        private val tailStart = padded - 65536L
        private val overrides = HashMap<Long, Byte>()
        val reads = ArrayList<Pair<Long, Int>>()

        private fun defaultByte(at: Long): Byte =
            motif[Math.floorMod(at - tailStart, 65536L).toInt()]

        fun mutate(at: Long) {
            require(at in 0 until length)
            overrides[at] = (defaultByte(at).toInt() xor 0x5A).toByte()
        }

        fun source(): SourceTail = SourceTail(length) { at, page ->
            val take = page.remaining()
            check(at >= 0 && take in 1..65536 && at + take <= length) {
                "Observation outside file: $take bytes at $at of $length"
            }
            val array = page.array()
            val base = page.arrayOffset()
            var copied = 0
            var index = Math.floorMod(at - tailStart, 65536L).toInt()
            while (copied < take) {
                val count = minOf(take - copied, 65536 - index)
                System.arraycopy(motif, index, array, base + copied, count)
                copied += count
                index = 0
            }
            for ((atByte, value) in overrides) {
                if (atByte >= at && atByte < at + take) {
                    array[base + (atByte - at).toInt()] = value
                }
            }
            reads.add(at to take)
            page.position(take)
            take
        }
    }

    @Test fun choosePatternMatchesNontrivialAndRandomMotifsAndReturnsLastMismatch() {
        val patterns = listOf(motif(null), motif(7), motif(0x5EED), motif(-19))
        for (b in sectors) {
            val last = (length - 1) / b
            val lower = (length / 2) / b
            val chunkStart = (length - span) / b
            for (pattern in patterns) {
                val image = VirtualImage(length, b, pattern)
                val target = chunkStart + (span / b) / 2
                image.mutate(target * b + b - 1)
                image.mutate((target - 17) * b)
                val source = image.source()
                assertEquals(target, source.choosePattern(0, last, lower, b, pattern))
                assertEquals(1, source.probes)
                assertEquals(span.toLong(), source.inspected)
                assertEquals(listOf((length - span) to span), image.reads)
            }
        }
    }

    @Test fun choosePatternIsSectorGranularAtEveryIntraSectorOffset() {
        val pattern = motif(11)
        for (b in sectors) {
            val last = (length - 1) / b
            val lower = (length / 2) / b
            val target = (length - span) / b + (span / b) / 3
            for (offset in listOf(0, 1, b / 2, b - 1)) {
                val image = VirtualImage(length, b, pattern)
                image.mutate(target * b + offset)
                val source = image.source()
                assertEquals(target, source.choosePattern(0, last, lower, b, pattern))
                assertEquals(1, source.probes)
                assertEquals(span.toLong(), source.inspected)
            }
        }
    }

    @Test fun choosePatternFindsExactLastByteAcrossTailChunkBoundary() {
        val pattern = motif(23)
        for (b in sectors) {
            val last = (length - 1) / b
            val lower = (length / 2) / b
            val finalByte = VirtualImage(length, b, pattern).also { it.mutate(length - 1) }
            val finalSource = finalByte.source()
            assertEquals(last, finalSource.choosePattern(0, last, lower, b, pattern))
            assertEquals(1, finalSource.probes)

            val secondChunk = last - span / b
            val boundary = VirtualImage(length, b, pattern)
                .also { it.mutate(secondChunk * b + b - 1) }
            val boundarySource = boundary.source()
            assertEquals(secondChunk, boundarySource.choosePattern(0, last, lower, b, pattern))
            assertEquals(2, boundarySource.probes)
            assertEquals(2L * span, boundarySource.inspected)
            assertEquals(
                listOf((length - span) to span, (length - 2 * span) to span),
                boundary.reads,
            )
        }
    }

    @Test fun choosePatternUsesNonzeroStartingLbaForReadsAndResult() {
        val pattern = motif(31)
        val start = 1_000_003L
        for (b in sectors) {
            val last = start + (length - 1) / b
            val lower = start + (length / 2) / b
            val target = (length - span) / b + (span / b) / 4
            val image = VirtualImage(length, b, pattern)
            image.mutate(target * b + b - 1)
            val source = image.source()
            assertEquals(start + target, source.choosePattern(start, last, lower, b, pattern))
            assertEquals(1, source.probes)
            assertEquals(span.toLong(), source.inspected)
            assertEquals(listOf((length - span) to span), image.reads)
        }
    }

    @Test fun choosePatternIgnoresFinalPartialSectorPaddingAndNeverReadsIt() {
        val extra = 37L
        val size = length + extra
        for (b in sectors) {
            val padded = ((size + b - 1) / b) * b
            val padding = (padded - size).toInt()
            val base = motif(41)
            val pattern = base.copyOf().also {
                for (i in span - padding until span) it[i] = 0xA5.toByte()
            }
            val last = (size - 1) / b
            val lower = last - 10
            val target = last - 2
            val take = (size - lower * b).toInt()

            val image = VirtualImage(size, b, base)
            image.mutate(target * b + b - 1)
            val source = image.source()
            assertEquals(target, source.choosePattern(0, last, lower, b, pattern))
            assertEquals(1, source.probes)
            assertEquals(take.toLong(), source.inspected)
            assertEquals(listOf(lower * b to take), image.reads)
            assertTrue(image.reads.all { it.first + it.second <= size })

            val clean = VirtualImage(size, b, base)
            val cleanSource = clean.source()
            assertNull(cleanSource.choosePattern(0, last, lower, b, pattern))
            assertEquals(1, cleanSource.probes)
            assertEquals(take.toLong(), cleanSource.inspected)

            val finalByte = VirtualImage(size, b, base).also { it.mutate(size - 1) }
            assertEquals(last, finalByte.source().choosePattern(0, last, lower, b, pattern))
        }
    }

    @Test fun choosePatternAlignsClippedLowerBoundChunkToPatternSuffix() {
        for (b in sectors) {
            val pattern = motif(53)
            val last = (length - 1) / b
            val clippedSectors = 7
            val lower = last + 1 - 3 * (span / b) - clippedSectors
            val target = lower + 2
            val image = VirtualImage(length, b, pattern)
            image.mutate(target * b + b - 1)
            val source = image.source()
            assertEquals(target, source.choosePattern(0, last, lower, b, pattern))
            assertEquals(4, source.probes)
            val clippedTake = clippedSectors * b
            assertEquals(3L * span + clippedTake, source.inspected)
            assertEquals(
                listOf(
                    (length - span) to span,
                    (length - 2 * span) to span,
                    (length - 3 * span) to span,
                    lower * b to clippedTake,
                ),
                image.reads,
            )
        }
        for (b in sectors) {
            val pattern = motif(59)
            val last = (length - 1) / b
            val clippedSectors = 6
            val lower = last + 1 - clippedSectors
            val clean = VirtualImage(length, b, pattern)
            val cleanSource = clean.source()
            assertNull(cleanSource.choosePattern(0, last, lower, b, pattern))
            assertEquals(1, cleanSource.probes)
            val clippedTake = clippedSectors * b
            assertEquals(clippedTake.toLong(), cleanSource.inspected)
            assertEquals(listOf(lower * b to clippedTake), clean.reads)

            val target = lower + 1
            val image = VirtualImage(length, b, pattern)
            image.mutate(target * b + b - 1)
            assertEquals(target, image.source().choosePattern(0, last, lower, b, pattern))
        }
    }

    @Test fun choosePatternScansOverFourGiBWithLongOffsetsAndSixteenMiBCap() {
        val pattern = motif(67)
        val size = 4294967296L + 37
        for (b in sectors) {
            val padded = ((size + b - 1) / b) * b
            val padding = (padded - size).toInt()
            val last = (size - 1) / b
            val lower = 1L

            val targetByte = padded - 131072L - 3L * b + (b - 1)
            val image = VirtualImage(size, b, pattern)
            image.mutate(targetByte)
            val source = image.source()
            assertEquals(targetByte / b, source.choosePattern(0, last, lower, b, pattern))
            assertEquals(3, source.probes)
            assertEquals(3L * span - padding, source.inspected)
            assertTrue(image.reads.all { it.first > 4_000_000_000L && it.first + it.second <= size })

            val clean = VirtualImage(size, b, pattern)
            val capped = clean.source()
            assertNull(capped.choosePattern(0, last, lower, b, pattern))
            assertEquals(256, capped.probes)
            assertEquals(256L * span - padding, capped.inspected)
            assertEquals(256, clean.reads.size)
            assertTrue(
                clean.reads.all {
                    it.first > 4_000_000_000L && it.second <= span && it.first + it.second <= size
                },
            )
            assertEquals(
                256L * span - padding,
                clean.reads.fold(0L) { total, read -> total + read.second },
            )
        }
    }

    @Test fun choosePatternRejectsBadReadsWithoutRetry() {
        val size = length + 37
        val pattern = motif(71)
        val b = 512
        val last = (size - 1) / b
        val lower = (length / 2) / b
        for (mode in 0..3) {
            var calls = 0
            val source = SourceTail(size) { _, page ->
                calls++
                val take = page.remaining()
                when (mode) {
                    0 -> {
                        page.position(take)
                        take - 1
                    }
                    1 -> {
                        page.position(take - 1)
                        take
                    }
                    2 -> {
                        page.limit(take + 1)
                        page.position(take)
                        take
                    }
                    else -> throw IOException("Read dropped")
                }
            }
            val failure = assertThrows(IOException::class.java) {
                source.choosePattern(0, last, lower, b, pattern)
            }
            if (mode == 3) assertEquals("Read dropped", failure.message)
            assertEquals(1, calls)
            assertEquals(1, source.probes)
            assertEquals(0L, source.inspected)
        }
    }

    @Test fun choosePatternValidatesTemplateAndExistingConstraints() {
        val pattern = motif(73)
        val b = 512
        val last = (length - 1) / b
        val lower = (length / 2) / b
        for (size in listOf(0, 1, span - 1, span + 1, 2 * span)) {
            val source = SourceTail(length) { _, _ -> throw AssertionError("No read for invalid template") }
            assertThrows(IllegalArgumentException::class.java) {
                source.choosePattern(0, last, lower, b, ByteArray(size))
            }
            assertEquals(0, source.probes)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SourceTail(length) { _, _ -> throw AssertionError("No read") }
                .choosePattern(0, (length - 1) / 1024, 1, 1024, pattern)
        }
        val invalid = listOf(
            Triple(-1L, 10L, last),
            Triple(5L, 5L, 5L + (length - 1) / b),
            Triple(0L, last + 1L, last),
            Triple(0L, lower, (length - 1) / b - 1),
            Triple(0L, lower, 4294967296L),
        )
        for ((start, boundary, end) in invalid) {
            val source = SourceTail(length) { _, _ -> throw AssertionError("No read") }
            assertThrows(IllegalArgumentException::class.java) {
                source.choosePattern(start, end, boundary, b, pattern)
            }
            assertEquals(0, source.probes)
        }
        val image = VirtualImage(length, b, pattern)
        val reuse = image.source()
        assertNull(reuse.choosePattern(0, last, last, b, pattern))
        assertEquals(1, reuse.probes)
        assertThrows(IllegalStateException::class.java) {
            reuse.choosePattern(0, last, last, b, pattern)
        }
        assertEquals(1, image.reads.size)
    }

    @Test fun repeatedTailTargetIsReadTwiceAndConfirmedAfterSecondBatch() {
        val pattern = motif(101)
        for (b in sectors) for (extra in listOf(0L, 37L)) {
            val size = length + extra
            val padded = ((size + b - 1) / b) * b
            val padding = (padded - size).toInt()
            val start = 83L
            val target = start + (padded - 131072L) / b - 1
            withImage(size, pattern, b) { input ->
                val media = medium(b)
                media.installRepeatedTail(start, size, b, pattern)
                media.start(start, size).use { disk ->
                    checkNotNull(disk.observeLocalImage(input.channel, size) {}).use {
                        val first = ByteArray(page).also { it[0] = 83 }
                        disk.writeVerified(start, first, 0, page, true)
                        assertNull(disk.confirmedSourceLba)
                        assertEquals(1, media.commands.count { it.at(target) })
                        assertEquals(3L * span - padding, disk.inspectedSourceBytes)
                        disk.writeVerified(start + page / b, ByteArray(page), 0, page, true)
                        assertEquals(target, disk.confirmedSourceLba)
                        val reads = media.commands.filter { it.at(target) }
                        assertEquals(2, reads.size)
                        assertEquals(
                            listOf(1, 1),
                            reads.map { (ByteBuffer.wrap(it.cdb).getShort(7).toInt() and 0xffff) },
                        )
                        assertEquals(2, media.flushCount)
                    }
                }
            }
        }
    }

    @Test fun repeatedTailWithErasedEdgesStillFindsExactSkippedTarget() {
        for (b in sectors) for (fill in listOf(0x00, 0xFF)) {
            val pattern = motif(113).also {
                for (i in 0 until 8) {
                    it[i] = fill.toByte()
                    it[span - 1 - i] = fill.toByte()
                }
                it[span - 9] = 0x5A
            }
            val size = length
            val start = 83L
            val target = start + (size - 131072L) / b - 1
            withImage(size, pattern, b) { input ->
                val media = medium(b)
                media.installRepeatedTail(start, size, b, pattern)
                media.start(start, size).use { disk ->
                    checkNotNull(disk.observeLocalImage(input.channel, size) {}).use {
                        val first = ByteArray(page).also { it[0] = 83 }
                        disk.writeVerified(start, first, 0, page, true)
                        assertNull(disk.confirmedSourceLba)
                        assertEquals(1, media.commands.count { it.at(target) })
                        assertEquals(3L * span, disk.inspectedSourceBytes)
                        disk.writeVerified(start + page / b, ByteArray(page), 0, page, true)
                        assertEquals(target, disk.confirmedSourceLba)
                        val reads = media.commands.filter { it.at(target) }
                        assertEquals(2, reads.size)
                        assertEquals(
                            listOf(1, 1),
                            reads.map { (ByteBuffer.wrap(it.cdb).getShort(7).toInt() and 0xffff) },
                        )
                        assertEquals(2, media.flushCount)
                    }
                }
            }
        }
    }

    @Test fun unexpectedChangeAtPatternTargetLatchesFailure() {
        val pattern = motif(103)
        for (b in sectors) {
            val size = length
            val start = 83L
            val target = start + (size - 131072L) / b - 1
            withImage(size, pattern, b) { input ->
                val media = medium(b)
                media.installRepeatedTail(start, size, b, pattern)
                media.start(start, size).use { disk ->
                    checkNotNull(disk.observeLocalImage(input.channel, size) {}).use {
                        val first = ByteArray(page).also { it[0] = 83 }
                        disk.writeVerified(start, first, 0, page, true)
                        assertEquals(1, media.commands.count { it.at(target) })
                        assertNull(disk.confirmedSourceLba)
                        media.blocks[target] = ByteArray(b).also { it[37] = 83 }
                        val failure = assertThrows(WriteUncertainException::class.java) {
                            disk.writeVerified(start + page / b, ByteArray(page), 0, page, true)
                        }
                        val cause = failure.cause as UnexpectedSectorChangeException
                        assertEquals(target * b + 37, cause.byteOffset)
                        assertEquals(target, cause.lba)
                        assertNull(disk.confirmedSourceLba)
                        assertTrue(disk.isFaulted)
                        assertEquals(2, media.commands.count { it.at(target) })
                        val count = media.commands.size
                        assertThrows(IOException::class.java) { disk.writeVerified(start, first) }
                        assertThrows(IOException::class.java) { disk.flush() }
                        assertEquals(count, media.commands.size)
                    }
                }
            }
        }
    }

    @Test fun halfTemplateMustBeByteIdenticalWithoutScanningForIneligibleEdges() {
        val pattern = motif(107)
        for (b in sectors) {
            val size = length
            val start = 83L
            val target = start + (size - 131072L) / b - 1
            val changedByte = size - 65536L + 32768L + 13L
            withImage(size, pattern, b) { input ->
                val media = medium(b)
                media.installRepeatedTail(start, size, b, pattern)
                val changedLba = start + changedByte / b
                val block = media.getBlock(changedLba)
                val index = (changedByte % b).toInt()
                block[index] = (block[index].toInt() xor 0x5A).toByte()
                media.setBlock(changedLba, block)
                media.start(start, size).use { disk ->
                    checkNotNull(disk.observeLocalImage(input.channel, size) {}).use {
                        val first = ByteArray(page).also { it[0] = 83 }
                        disk.writeVerified(start, first, 0, page, true)
                        assertNull(disk.confirmedSourceLba)
                        assertEquals(0L, disk.inspectedSourceBytes)
                        assertEquals(0, media.commands.count { it.at(target) })
                        disk.writeVerified(start + page / b, ByteArray(page), 0, page, true)
                        assertNull(disk.confirmedSourceLba)
                        assertEquals(0L, disk.inspectedSourceBytes)
                        assertEquals(0, media.commands.count { it.at(target) })
                    }
                }
            }
        }
    }

    @Test fun repeatedTailTemplateRequiresFull128KiB() {
        val pattern = motif(109)
        for (b in sectors) {
            val size = length
            val tail = (size - 1) / b
            val watch = tail + 1 - 65536 / b
            withImage(size, null, b) { input ->
                val media = medium(b)
                media.installRepeatedTail(0, size, b, pattern)
                media.start(0, size).use { disk ->
                    checkNotNull(disk.observeLocalImage(input.channel, size) {}).use {
                        val source = media.getBlock(watch)
                        val before = HighLbaCheck(disk).capturePrefix(
                            HighLbaCheck.Opening(0L, watch, 1, tail),
                            source,
                            0,
                            8388608 / b,
                        )
                        assertEquals(0L, disk.inspectedSourceBytes)
                        assertEquals(1, before.size)
                        assertEquals(65536, before[0].data.size)
                        assertTrue(before.none { it.fromFile || it.extra.isNotEmpty() })
                    }
                }
            }
        }
    }

    private fun medium(b: Int) =
        FakeUsbStoragePipe(lastBlockAddress = 256L * m / b - 1, reportedBlockSize = b)

    private fun FakeUsbStoragePipe.start(offset: Long = 0, n: Long = length) =
        ScsiBlockDevice(this).apply {
            init()
            enableImageAddressChecks(n, offset)
        }

    private fun FakeUsbStoragePipe.RecordedCommand.at(lba: Long) =
        opcode == Scsi.READ_10 && ByteBuffer.wrap(cdb).getInt(2).toLong() == lba

    private fun FakeUsbStoragePipe.installRepeatedTail(start: Long, size: Long, b: Int, motif: ByteArray) {
        val padded = ((size + b - 1) / b) * b
        val tailStart = padded - 131072L
        var done = 0L
        while (done < 131072L) {
            val at = tailStart + done
            val sector = ByteArray(b)
            for (i in 0 until b) {
                val physical = at + i
                sector[i] = motif[Math.floorMod(physical - (padded - 65536L), 65536L).toInt()]
            }
            setBlock(start + at / b, sector)
            done += b
        }
    }

    private fun withImage(size: Long, tail: ByteArray? = null, b: Int = 512, body: (FileInputStream) -> Unit) {
        val path = Files.createTempFile("rufid-repeat-", ".img")
        val identity = Files.readAttributes(
            path,
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS,
        ).fileKey()
        try {
            RandomAccessFile(path.toFile(), "rw").use { file ->
                file.setLength(size)
                file.seek(0)
                file.write(83)
                if (tail != null) writeRepeatedTail(file, size, b, tail)
                FileInputStream(path.toFile()).use(body)
            }
        } finally {
            check(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            check(
                Files.readAttributes(
                    path,
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                ).fileKey() == identity,
            )
            Files.delete(path)
        }
    }

    private fun writeRepeatedTail(file: RandomAccessFile, size: Long, b: Int, motif: ByteArray) {
        val padded = ((size + b - 1) / b) * b
        var at = padded - 131072L
        while (at < size) {
            val count = minOf(65536L, size - at).toInt()
            val bytes = ByteArray(count)
            for (i in 0 until count) {
                val physical = at + i
                bytes[i] = motif[Math.floorMod(physical - (padded - 65536L), 65536L).toInt()]
            }
            file.seek(at)
            file.write(bytes)
            at += count
        }
    }
}
