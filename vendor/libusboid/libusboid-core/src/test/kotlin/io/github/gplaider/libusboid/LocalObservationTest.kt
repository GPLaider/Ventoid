package io.github.gplaider.libusboid

import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LocalObservationTest {
    private val m = 1048576
    private val page = 8 * m
    private val length = 24L * m
    private val marker = 21L * m + 37
    private val sectors = listOf(512, 4096)

    private fun image(size: Long = length, mark: Long = marker,
                      body: (RandomAccessFile, FileInputStream) -> Unit) {
        val path = Files.createTempFile("rufid-local-", ".img")
        val identity = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS).fileKey()
        try {
            RandomAccessFile(path.toFile(), "rw").use { out ->
                out.setLength(size)
                out.write(83)
                out.seek(mark)
                out.write(19)
                FileInputStream(path.toFile()).use { body(out, it) }
            }
        } finally {
            check(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            check(Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS).fileKey() == identity)
            Files.delete(path)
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

    private fun opening() = ByteArray(page).also { it[0] = 83 }

    @Test fun twoReadsPerSelectedSectorAndNoCursorChange() {
        for (b in sectors) for (extra in listOf(0, 37)) image(length + extra) { _, input ->
            val media = medium(b)
            val start = 83L
            val target = start + marker / b
            val data = opening()
            media.start(start, length + extra).use { disk ->
                val binding = checkNotNull(disk.observeLocalImage(input.channel, length + extra) {})
                binding.use {
                    input.channel.position(412621)
                    disk.writeVerified(start, data, 0, page, true)
                    assertNull(disk.localTail)
                    assertEquals(412621L, input.channel.position())
                    val chunks = ((length + extra + b - 1) / b - marker / b + 65536 / b - 1) / (65536 / b)
                    val padding = (b - extra) % b
                    assertEquals(chunks * 65536 - padding, disk.inspectedSourceBytes)
                    assertNull(disk.confirmedSourceLba)
                    assertEquals(1, media.commands.count { it.at(target) })
                    disk.writeVerified(start + page / b, ByteArray(page), 0, page, true)
                    assertEquals(target, disk.confirmedSourceLba)
                    assertEquals(2, media.commands.count { it.at(target) })
                    assertEquals(2, media.flushCount)
                }
                assertTrue(input.channel.isOpen)
                assertEquals(412621L, input.channel.position())
                disk.enableImageAddressChecks(length + extra)
                assertNull(disk.confirmedSourceLba)
                assertEquals(0L, disk.inspectedSourceBytes)
            }
        }
    }

    @Test fun displacedBytesLatchEvenAfterTwoSuccessfulBatches() {
        for (b in sectors) image { _, input ->
            val media = medium(b)
            media.start().use { d ->
                val lba = marker / b
                val data = opening()
                checkNotNull(d.observeLocalImage(input.channel, length) {}).use {
                    d.writeVerified(0, data, 0, page, true)
                    media.blocks[lba] = ByteArray(b).also { it[37] = 83 }
                    val problem = assertThrows(WriteUncertainException::class.java) {
                        d.writeVerified((page / b).toLong(), data, 0, page, true)
                    }
                    assertEquals(marker, (problem.cause as UnexpectedSectorChangeException).byteOffset)
                    assertNull(d.confirmedSourceLba)
                    assertTrue(d.isFaulted)
                    val count = media.commands.size
                    assertThrows(IOException::class.java) { d.flush() }
                    assertThrows(IOException::class.java) { d.readBlocks(0, ByteArray(b)) }
                    assertThrows(IOException::class.java) { d.writeVerified(0, data) }
                    assertEquals(count, media.commands.size)
                }
            }
        }
    }

    @Test fun eitherTargetReadMayFailWithoutRetry() {
        for (pass in 1..2) for (b in sectors) image { _, input ->
            val media = medium(b)
            val data = opening()
            media.start().use { d ->
                var hits = 0
                media.customCommandHandler = {
                    if (it.at(marker / b) && ++hits == pass) throw IOException("Read dropped")
                    null
                }
                checkNotNull(d.observeLocalImage(input.channel, length) {}).use {
                    val issue = assertThrows(IOException::class.java) {
                        d.writeVerified(0, data, 0, page, true)
                        d.writeVerified((page / b).toLong(), data, 0, page, true)
                    }
                    assertEquals(pass == 2, issue is WriteUncertainException)
                    assertNull(d.confirmedSourceLba)
                    assertEquals(pass, hits)
                    assertEquals(if (pass == 1) 0 else 2, media.flushCount)
                    if (pass == 1) assertTrue(media.blocks.isEmpty())
                    val count = media.commands.size
                    assertThrows(IOException::class.java) { d.writeVerified(0, data) }
                    assertThrows(IOException::class.java) { d.flush() }
                    assertEquals(count, media.commands.size)
                }
            }
        }
    }

    @Test fun shrinkingGrowingOrClosedFileStopsBeforeWriting() {
        for (action in 0..2) image { file, input ->
            val media = medium(512)
            media.start().use { d ->
                checkNotNull(d.observeLocalImage(input.channel, length) {}).use {
                    when (action) {
                        0 -> file.setLength(length - 29)
                        1 -> file.setLength(length + 1)
                        else -> input.close()
                    }
                    assertThrows(IOException::class.java) { d.writeVerified(0, opening(), 0, page, true) }
                    assertTrue(media.blocks.isEmpty())
                    assertEquals(0, media.flushCount)
                    assertNull(d.localTail)
                    assertNull(d.confirmedSourceLba)
                }
            }
        }
    }

    @Test fun cancellationBetweenReadsOrDuringTheLastObservationPreventsWriting() {
        for (during in listOf(false, true)) image { _, input ->
            val media = medium(4096)
            media.start().use { d ->
                var checks = 0
                var cancel = false
                media.customCommandHandler = {
                    if (it.at(marker / 4096)) cancel = true
                    null
                }
                val binding = d.observeLocalImage(input.channel, length) {
                    checks++
                    if ((during && cancel) || (!during && checks == 6)) throw IOException("Cancelled")
                }
                checkNotNull(binding).use {
                    val e = assertThrows(IOException::class.java) { d.writeVerified(0, opening(), 0, page, true) }
                    assertEquals("Cancelled", e.message)
                    assertTrue(media.blocks.isEmpty())
                    assertEquals(0, media.flushCount)
                    assertNull(d.localTail)
                    assertEquals(during, cancel)
                    assertNull(d.confirmedSourceLba)
                }
            }
        }
    }

    @Test fun bindingCannotLeakAcrossPlansOrBeReplacedInUse() {
        image { _, input ->
            val media = medium(512)
            media.start().use { d ->
                val channel = input.channel
                assertNull(d.observeLocalImage(channel, length - 1) {})
                channel.position(7)
                assertNull(d.observeLocalImage(channel, length) {})
                channel.position(0)
                val initial = checkNotNull(d.observeLocalImage(channel, length) {})
                assertThrows(IllegalStateException::class.java) { d.observeLocalImage(channel, length) {} }
                d.enableImageAddressChecks(length)
                val replacement = checkNotNull(d.observeLocalImage(channel, length) {})
                initial.close()
                assertNotNull(d.localTail)
                replacement.close()
                replacement.close()
                assertNull(d.localTail)
                d.enableImageAddressChecks(length - 1)
                assertNull(d.observeLocalImage(channel, length) {})
                d.enableHighLbaChecks(length)
                assertNull(d.observeLocalImage(channel, length) {})
                d.enableImageAddressChecks(length)
                checkNotNull(d.observeLocalImage(channel, length) {})
                d.close()
                assertNull(d.localTail)
                assertTrue(channel.isOpen)
                assertTrue(media.blocks.isEmpty())
            }
        }
    }

    @Test fun denseOpeningStillRequiresAnUncoveredObservation() {
        for (b in sectors) for (point in listOf(20L * m, 22L * m, length - 1, marker)) image(mark = point) { _, input ->
            val media = medium(b)
            media.start().use { d ->
                val data = if (point == marker) ByteArray(page) { 33 } else opening()
                checkNotNull(d.observeLocalImage(input.channel, length) {}).use {
                    d.writeVerified(0, data, 0, page, true)
                    d.writeVerified((page / b).toLong(), data, 0, page, true)
                    assertTrue(d.inspectedSourceBytes > 0L)
                    if (point == marker) assertEquals(point / b, d.confirmedSourceLba)
                    else assertNull(d.confirmedSourceLba)
                    val count = if (point == length - 1) 0 else 2
                    assertEquals(count, media.commands.count { it.at(point / b) })
                }
            }
        }
    }

    @Test fun checkBeforeTheSecondBatchAndPreserveOrdinaryObservations() {
        for (b in sectors) for (partial in listOf(0L,37L)) {
            val point = 15L * m + 37
            val size = length + partial
            image(size, point) { _, input ->
                val media = medium(b)
                val origin = 62L
                media.start(origin, size).use { d ->
                    val lba = origin + point / b
                    checkNotNull(d.observeLocalImage(input.channel, size) {}).use {
                        d.writeVerified(origin, opening(), 0, page, true)
                        assertEquals(lba, d.confirmedSourceLba)
                        assertEquals(2, media.commands.count { it.at(lba) })
                        val scan = if (partial == 0L) 9L * m else 145L * 65536 - b + 37
                        assertEquals(scan, d.inspectedSourceBytes)
                        d.writeVerified(origin + page / b, opening(), 0, page, true)
                        val all = media.commands.filter { it.at(lba) }
                        // One full payload comparison can start at this same address.
                        val lengths = all.map { ByteBuffer.wrap(it.cdb).getShort(7).toInt() and 0xffff }
                        assertEquals(3, lengths.size)
                        assertEquals(listOf(1, 1), lengths.take(2))
                        assertTrue(lengths.last() > 1)
                        val first = origin + (size + b - 1) / b - 131072 / b
                        assertEquals(3, media.commands.count { it.at(first) })
                    }
                }
            }
        }
    }

    @Test fun droppedEarlyObservationDoesNotSendSecondPayload() {
        for (b in sectors) {
            val point = 15L * m + 37
            image(mark = point) { _, input ->
                val media = medium(b)
                media.start().use { d ->
                    var hits = 0
                    media.customCommandHandler = {
                        if (it.at(point / b) && ++hits == 2) throw IOException("Read dropped after first sync")
                        null
                    }
                    checkNotNull(d.observeLocalImage(input.channel, length) {}).use {
                        assertThrows(WriteUncertainException::class.java) {
                            d.writeVerified(0, opening(), 0, page, true)
                        }
                        assertNull(d.confirmedSourceLba)
                        assertTrue(d.isFaulted)
                        assertEquals(2, hits)
                        assertEquals(1, media.flushCount)
                        val count = media.commands.size
                        assertThrows(IOException::class.java) { d.writeVerified((page / b).toLong(), opening()) }
                        assertThrows(IOException::class.java) { d.flush() }
                        assertEquals(count, media.commands.size)
                    }
                }
            }
        }
    }

    @Test fun intermediateChangePrecedesThirdBatch() {
        val size = 40L * m
        for (b in sectors) image(size, marker) { _, input ->
            val media = medium(b)
            media.start(0, size).use { d ->
                val target = marker / b
                // At 40 MiB the 16 MiB search limit excludes 21 MiB.
                checkNotNull(d.observeLocalImage(input.channel, size) {}).use {
                    d.writeVerified(0, opening(), 0, page, true)
                    assertEquals(16L * m, d.inspectedSourceBytes)
                    assertNull(d.confirmedSourceLba)
                    assertEquals(0, media.commands.count { it.at(target) })
                }
            }
        }
        // Just over 32 MiB rounds to the next batch. The observation
        // at 21 MiB must still run at 16 MiB, before the third batch.
        val midSize = 33L * m
        for (b in sectors) image(midSize, marker) { _, input ->
            val media = medium(b)
            media.start(0, midSize).use { d ->
                checkNotNull(d.observeLocalImage(input.channel, midSize) {}).use {
                    d.writeVerified(0, opening(), 0, page, true)
                    assertNull(d.confirmedSourceLba)
                    media.blocks[marker / b] = ByteArray(b).also { it[37] = 77 }
                    val err = assertThrows(WriteUncertainException::class.java) {
                        d.writeVerified((page / b).toLong(), opening(), 0, page, true)
                    }
                    assertEquals(marker, (err.cause as UnexpectedSectorChangeException).byteOffset)
                    assertTrue(d.isFaulted)
                    assertNull(d.confirmedSourceLba)
                    assertEquals(2, media.flushCount)
                }
            }
        }
    }

    @Test fun gapOrReplayCannotSilentlyRemoveAnArmedCheck() {
        for (b in sectors) for (jump in listOf(0,2)) image { _, input ->
            val media = medium(b)
            media.start().use { d ->
                checkNotNull(d.observeLocalImage(input.channel, length) {}).use {
                    d.writeVerified(0, opening(), 0, page, true)
                    val previous = media.commands.size
                    val next = opening()
                    assertThrows(IOException::class.java) {
                        d.writeVerified(jump * page.toLong() / b, next, 0, page, true)
                    }
                    assertEquals(1, media.flushCount)
                    assertThrows(IOException::class.java) { d.flush() }
                    assertEquals(previous, media.commands.size)
                }
            }
        }
    }

    @Test fun positionalReadsAndSequentialReadAheadCanOverlap() {
        image { _, input ->
            val ch = input.channel
            val pool = Executors.newSingleThreadExecutor()
            try {
                val future = pool.submit<Int> {
                    val bytes = ByteArray(32768)
                    var count = 0
                    var sum = 0
                    while (true) {
                        val n = synchronized(ch) { input.read(bytes) }
                        if (n < 0) break
                        for (i in 0 until n) sum += bytes[i]
                        count += n
                    }
                    check(sum == 102)
                    count
                }
                repeat(12) {
                    val hint = SourceTail.fromStart(ch, length) {}
                    assertEquals(marker / 512, hint.choose(0, length/512-1, 16L*m/512, 512, 0))
                    assertEquals(48, hint.probes)
                }
                assertEquals(length.toInt(), future.get(10, TimeUnit.SECONDS))
                assertEquals(length, ch.position())
            } finally {
                pool.shutdownNow()
                assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun overFourGiBUsesLongFileOffsetsAndTheFixedReadBudget() {
        val end = 4294967296L + 37
        for (b in sectors) for (gap in listOf(3, 17)) {
            val high = end - gap.toLong() * m
            var prior = Long.MAX_VALUE
            val source = SourceTail(end) { at, page ->
                check(at > 4000000000L && at + page.remaining() <= prior)
                val n = page.remaining()
                if (high in at until at+n) page.put((high-at).toInt(), 23)
                prior = at
                page.position(n)
                n
            }
            val result = source.choose(0, (end-1)/b, 2147483648L/b, b, 0)
            if (gap == 3) assertEquals(high/b, result) else {
                assertNull(result)
                assertEquals(256, source.probes)
                assertEquals(16L*m - b + 37, source.inspected)
            }
        }
    }
}
