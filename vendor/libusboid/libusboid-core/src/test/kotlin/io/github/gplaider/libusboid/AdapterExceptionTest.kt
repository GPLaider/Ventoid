package io.github.gplaider.libusboid

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class AdapterExceptionTest {
    @Test fun fatalAdapterFailureIsRethrownButHandleIsRetiredFirst() {
        for (phase in listOf("header", "payload", "status", "sync", "read", "readStatus")) {
            val pipe = FakeUsbStoragePipe()
            val injected = AssertionError("adapter stopped during $phase")
            ScsiBlockDevice(pipe).use { dev ->
                dev.init()
                val resets = pipe.controlTransfers.size
                if (phase == "header" || phase == "payload") {
                    if (phase == "payload") pipe.bulkOutOverrides.addLast { _, _, _ -> null }
                    pipe.bulkOutOverrides.addLast { _, _, _ -> throw injected }
                } else {
                    repeat(listOf("status", "sync", "read", "readStatus").indexOf(phase)) {
                        pipe.bulkInOverrides.addLast { _, _, _ -> null }
                    }
                    pipe.bulkInOverrides.addLast { _, _, _ -> throw injected }
                }
                val data = ByteArray(512) { 7 }
                assertSame(injected, assertThrows(AssertionError::class.java) {
                    dev.writeVerifiedBatch(9, data, 0, data.size)
                })
                assertTrue(dev.isFaulted)
                assertEquals(resets, pipe.controlTransfers.size)
                val commands = pipe.commands.size
                assertEquals(if (phase == "header") 0 else 1, pipe.commands.count { it.opcode == Scsi.WRITE_10 })
                assertThrows(TransportFaultedException::class.java) { dev.writeBlocks(10, data) }
                assertThrows(TransportFaultedException::class.java) { dev.readBlocks(9, data) }
                assertEquals(commands, pipe.commands.size)
            }
        }
    }

    @Test fun thrownReadResetsOnceAndClearsOnlyRequestedRange() {
        for (phase in listOf("cbw", "data", "status", "secondStatus")) {
            val pipe = FakeUsbStoragePipe()
            val failure = IOException("adapter failed during $phase")
            val transport = BulkOnlyTransport(pipe, ScsiBlockDeviceConfig(cswRetryDelayMs = 0))
            val dst = ByteArray(516) { 42 }
            pipe.setBlock(2, ByteArray(512) { 37 })
            if (phase == "cbw") {
                pipe.bulkOutOverrides.addLast { _,_,_ -> throw failure }
            } else {
                if (phase != "data") pipe.bulkInOverrides.addLast { _,_,_ -> null }
                if (phase == "secondStatus") pipe.bulkInOverrides.addLast { _,_,_ -> -1 }
                pipe.bulkInOverrides.addLast { _,_,_ -> throw failure }
            }
            assertSame(failure, assertThrows(IOException::class.java) {
                transport.command(Scsi.read10(2, 1), dst, 512, true, 2)
            })
            assertArrayEquals(ByteArray(516) { if (it in 2..513) 0 else 42 }, dst)
            assertEquals(1, pipe.controlTransfers.count { it.request == BulkOnlyConstants.MASS_STORAGE_RESET })
            assertFalse(transport.isFaulted)
            transport.command(Scsi.read10(2, 1), dst, 512, true, 2)
            assertArrayEquals(ByteArray(516) { if (it in 2..513) 37 else 42 }, dst)
        }
    }

    @Test fun failedResetOrHaltClearBlocksFurtherCommands() {
        repeat(3) { step ->
            val pipe = FakeUsbStoragePipe()
            when(step) {
                0 -> pipe.resetControlResult = -1
                1 -> pipe.clearHaltInResult = -1
                2 -> pipe.clearHaltOutResult = -1
            }
            val transport = BulkOnlyTransport(pipe)
            pipe.bulkInOverrides.addLast { _,_,_ -> throw IllegalStateException("detached") }
            assertThrows(IllegalStateException::class.java) {
                transport.command(Scsi.read10(2,1), ByteArray(512), 512, true)
            }
            assertTrue(transport.isFaulted)
            assertThrows(TransportFaultedException::class.java) {
                transport.command(Scsi.testUnitReady(), null, 0, false)
            }
            assertEquals(1, pipe.commands.size)
        }
    }

    @Test fun thrownWriteNeverReplaysEvenWhenResetSucceeds() {
        for (afterCommit in listOf(false, true)) {
            val pipe = FakeUsbStoragePipe()
            ScsiBlockDevice(pipe).use { dev ->
                dev.init()
                val cause = IOException("disconnect")
                if (afterCommit) {
                    pipe.bulkInOverrides.addLast { _,_,_ -> throw cause }
                } else {
                    pipe.bulkOutOverrides.addLast { _,_,_ -> null }
                    pipe.bulkOutOverrides.addLast { _,_,_ -> throw cause }
                }
                val err = assertThrows(WriteUncertainException::class.java) {
                    dev.writeBlocks(7, ByteArray(512) { 31 })
                }
                assertSame(cause, err.cause)
                assertEquals(afterCommit, pipe.blocks.containsKey(7L))
                assertThrows(TransportFaultedException::class.java) { dev.readBlocks(7, ByteArray(512)) }
                assertEquals(1, pipe.commands.count { it.opcode == Scsi.WRITE_10 })
            }
        }
    }
}
