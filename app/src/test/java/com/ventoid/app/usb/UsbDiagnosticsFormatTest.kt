package com.ventoid.app.usb

import io.github.gplaider.libusboid.CacheSyncUnsupportedException
import io.github.gplaider.libusboid.FakeUsbStoragePipe
import io.github.gplaider.libusboid.ScsiBlockDevice
import java.io.IOException
import java.nio.ByteBuffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val BLOCK = 512

class UsbDiagnosticsFormatTest {
    @Test
    fun formatUsbVidPidPadsMasksAndFormatsKnownDrives() {
        assertEquals("0781:5583", formatUsbVidPid(0x0781, 0x5583))
        assertEquals("0951:1666", formatUsbVidPid(0x0951, 0x1666))
        assertEquals("0001:0002", formatUsbVidPid(1, 2))
        assertEquals("0000:ffff", formatUsbVidPid(0, 0xffff))
        assertEquals("0781:5583", formatUsbVidPid(0x1_0781, 0x2_5583))
        assertEquals("ffff:0000", formatUsbVidPid(-1, 0x1_0000))
    }

    @Test
    fun usbSessionDiagnosticFormatsSingleLineTransportSummary() {
        val diagnostic = UsbSessionDiagnostic(
            vidPidHex = "0781:5583",
            interfaceId = 0,
            alternateSetting = 1,
            interfaceCount = 2,
            inMaxPacketSize = 512,
            outMaxPacketSize = 4096,
            probeBeforeReset = true,
            blockSize = BLOCK,
            blockCount = 1024L,
            openOutcome = "ok",
            cacheSyncOutcome = "supported",
        )

        val summary = diagnostic.formatSummary()

        assertTrue(summary.startsWith("USB transport:"), summary)
        assertFalse(summary.contains('\n'), "summary must stay on one line")
        listOf(
            "0781:5583",
            "iface=0",
            "alt=1",
            "ifaces=2",
            "pktIn=512",
            "pktOut=4096",
            "probeBeforeReset=true",
            "blockSize=512",
            "blocks=1024",
            "open=ok",
            "cacheSync=supported",
        ).forEach { part -> assertTrue(summary.contains(part), "missing $part in: $summary") }

        val pending = UsbSessionDiagnostic(
            vidPidHex = "0951:1666",
            interfaceId = 0,
            alternateSetting = 0,
            interfaceCount = 1,
            inMaxPacketSize = 512,
            outMaxPacketSize = 512,
            probeBeforeReset = true,
            openOutcome = "failed:IOException",
        )
        val pendingSummary = pending.formatSummary()
        assertTrue(pendingSummary.contains("open=failed:IOException"), pendingSummary)
        assertTrue(pendingSummary.contains("cacheSync=none"), pendingSummary)
        val unsupportedSummary = pending.copy(cacheSyncOutcome = "unsupported").formatSummary()
        assertTrue(unsupportedSummary.contains("cacheSync=unsupported"), unsupportedSummary)
    }

    @Test
    fun blockDeviceReportsSupportedCacheSyncOutcome() {
        val outcomes = mutableListOf<String>()
        val pipe = FakeUsbStoragePipe(63L, BLOCK)
        ScsiBlockDevice(pipe).use { disk ->
            disk.init()
            val device = LibusboidBlockDevice(disk) { outcomes += it }
            device.write(0L, ByteBuffer.wrap(ByteArray(BLOCK)))
        }

        assertEquals(listOf("supported"), outcomes)
    }

    @Test
    fun blockDeviceReportsUnsupportedCacheSyncOutcomeBeforeWriting() {
        val outcomes = mutableListOf<String>()
        val pipe = FakeUsbStoragePipe(63L, BLOCK).apply { unsupportedSyncCache = true }
        ScsiBlockDevice(pipe).use { disk ->
            disk.init()
            val device = LibusboidBlockDevice(disk) { outcomes += it }
            assertThrows(CacheSyncUnsupportedException::class.java) {
                device.write(0L, ByteBuffer.wrap(ByteArray(BLOCK)))
            }
        }

        assertEquals(listOf("unsupported"), outcomes)
        assertTrue(pipe.blocks.isEmpty(), "unsupported cache sync must not write media")
        assertTrue(pipe.commands.none {
            val opcode = it.cdb[0].toInt() and 0xff
            opcode == 0x2a || opcode == 0x8a
        }, "unsupported cache sync must not issue WRITE commands")
    }

    @Test
    fun blockDeviceReportsTransportFailureClassDuringCacheSyncPreflight() {
        val outcomes = mutableListOf<String>()
        val pipe = FakeUsbStoragePipe(63L, BLOCK)
        ScsiBlockDevice(pipe).use { disk ->
            disk.init()
            val device = LibusboidBlockDevice(disk) { outcomes += it }
            pipe.customCommandHandler = { cmd ->
                if (cmd.cdb[0].toInt() and 0xff == 0x35 || cmd.cdb[0].toInt() and 0xff == 0x91) {
                    throw IOException("simulated transport failure")
                }
                null
            }
            assertThrows(IOException::class.java) {
                device.write(0L, ByteBuffer.wrap(ByteArray(BLOCK)))
            }
        }

        assertEquals(1, outcomes.size, "outcomes=$outcomes")
        assertTrue(outcomes.single().startsWith("failed:"), "outcomes=$outcomes")
    }
}
