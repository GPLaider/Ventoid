package io.github.gplaider.libusboid

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class PrefetchTest {
    private val batch = 2097152
    private val caller = Thread.currentThread()

    @Test fun overlapsSourceReadWithWriteAndKeepsDiskOnCaller() {
        val disk = FakeUsbStoragePipe(lastBlockAddress = 16383)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val data = ByteArray(2 * batch + 512 + 3) { (it / 512 + it / batch * 17).toByte() }
        val input = object : ByteArrayInputStream(data) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos == batch) {
                    assertNotSame(caller, Thread.currentThread())
                    entered.countDown()
                    check(resume.await(5, TimeUnit.SECONDS))
                }
                return super.read(b, off, minOf(len, 3071))
            }
        }
        val progress = mutableListOf<Long>()
        ScsiBlockDevice(disk).use { dev ->
            dev.init()
            disk.customCommandHandler = {
                assertSame(caller, Thread.currentThread())
                if (it.opcode == Scsi.WRITE_10 && resume.count != 0L) {
                    check(entered.await(5, TimeUnit.SECONDS))
                    resume.countDown()
                }
                null
            }
            val total = dev.writeVerifiedPrefetched(input, 9, 8193) {
                assertSame(caller, Thread.currentThread())
                progress += it
                assertEquals(progress.size, disk.flushCount)
            }
            assertEquals(2L * batch + 512, total)
            assertEquals(listOf(batch.toLong(), batch * 2L, total), progress)
            assertEquals(3, input.available())
            assertEquals(0L, dev.positionBytes)
            for (i in 0 until 8193) {
                assertArrayEquals(data.copyOfRange(i*512, (i+1)*512), disk.blocks[9L + i])
            }
        }
    }

    @Test fun incompleteReadAheadNeverReachesUsb() {
        val disk = FakeUsbStoragePipe(lastBlockAddress = 8191)
        val input = ByteArrayInputStream(ByteArray(batch + 511))
        ScsiBlockDevice(disk).use { dev ->
            dev.init()
            val progress = mutableListOf<Long>()
            assertThrows(EOFException::class.java) {
                dev.writeVerifiedPrefetched(input, 0, 4097) { progress += it }
            }
            assertEquals(listOf(batch.toLong()), progress)
            assertEquals(4096, disk.blocks.size)
            assertFalse(dev.isFaulted)
        }
    }

    @Test fun failedWriteTakesPrecedenceOverReadAheadError() {
        val disk = FakeUsbStoragePipe(lastBlockAddress = 8191)
        val stopped = CountDownLatch(1)
        val input = object : ByteArrayInputStream(ByteArray(batch)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos == batch) {
                    stopped.countDown()
                    throw IOException("speculative read")
                }
                return super.read(b, off, len)
            }
        }
        ScsiBlockDevice(disk).use { dev ->
            dev.init()
            disk.bulkOutOverrides.addLast { _,_,_ -> null }
            disk.bulkOutOverrides.addLast { _,_,_ -> -1 }
            assertThrows(WriteUncertainException::class.java) {
                dev.writeVerifiedPrefetched(input, 0, 8192) { fail() }
            }
            assertEquals(0L, stopped.count)
            assertTrue(dev.isFaulted)
            assertEquals(1, disk.commands.count { it.opcode == Scsi.WRITE_10 })
            assertEquals(0, disk.flushCount)
        }
    }

    @Test fun interruptedWaitRestoresFlagAndJoinsTheSourceReader() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val input = object : ByteArrayInputStream(ByteArray(batch + 512)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos == batch) {
                    started.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    completed.countDown()
                }
                return super.read(b, off, len)
            }
        }
        val calls = mutableListOf<Long>()
        val result = java.util.concurrent.FutureTask {
            assertThrows(java.io.InterruptedIOException::class.java) {
                consumeImage(input, batch + 512L, true) { _, _, offset ->
                    calls += offset
                    check(started.await(5, TimeUnit.SECONDS))
                    Thread.currentThread().interrupt()
                    interrupted.countDown()
                }
            }
            Thread.currentThread().isInterrupted && completed.count == 0L
        }
        val owner = Thread(result)
        owner.start()
        try {
            assertTrue(interrupted.await(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (owner.state != Thread.State.TIMED_WAITING && !result.isDone && System.nanoTime() < deadline) {
                Thread.sleep(1)
            }
            assertFalse(result.isDone)
        } finally {
            release.countDown()
        }
        assertTrue(result.get(5, TimeUnit.SECONDS))
        assertEquals(listOf(0L), calls)
    }

    @Test fun callbackFailureStopsAfterOnePrefetch() {
        val disk = FakeUsbStoragePipe(lastBlockAddress = 16383)
        val input = ByteArrayInputStream(ByteArray(3 * batch))
        ScsiBlockDevice(disk).use { dev ->
            dev.init()
            val failure = IOException("stop")
            assertSame(failure, assertThrows(IOException::class.java) {
                dev.writeVerifiedPrefetched(input, 0, 12288) { throw failure }
            })
            assertEquals(batch, input.available())
            assertEquals(4096, disk.blocks.size)
            assertEquals(1, disk.flushCount)
            assertFalse(dev.isFaulted)
        }
    }
}
