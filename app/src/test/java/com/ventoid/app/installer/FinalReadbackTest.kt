package com.ventoid.app.installer

import com.ventoid.app.MemoryBlockDeviceDriver
import com.ventoid.app.usb.BlockDeviceDriver
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class FinalReadbackTest {
    @Test
    fun `fresh GPT install catches late backup GPT fault`() {
        val device = disk()
        val sector = device.blocks - 1
        val abs = sector * 512 + 16
        var hookRan = false
        val error = assertThrows(IOException::class.java) {
            VentoyInstaller(device).install(boot, core, ventoy, useGpt = true) { step, _, _ ->
                if (step == "verify" && !hookRan) {
                    hookRan = true
                    device.backingBuffer[abs.toInt()] =
                        (device.backingBuffer[abs.toInt()].toInt() xor 0xFF).toByte()
                }
            }
        }
        assertTrue(hookRan)
        assertTrue(error.message!!.contains("absolute byte $abs (sector $sector)"))
    }

    @Test
    fun `current MBR update catches late EFI fault missed by sampling`() {
        val device = disk()
        VentoyInstaller(device).install(boot, core, ventoy)
        val efiStart = device.blocks - VentoyConstants.VENTOY_SECTOR_NUM
        val sector = efiStart + VentoyConstants.VENTOY_SECTOR_NUM - 100
        val abs = sector * 512 + 123
        var hookRan = false
        val error = assertThrows(IOException::class.java) {
            VentoyUpdater(device).update(boot, core, ventoy) { step, _, _ ->
                if (step == "verify" && !hookRan) {
                    hookRan = true
                    device.backingBuffer[abs.toInt()] =
                        (device.backingBuffer[abs.toInt()].toInt() xor 0xFF).toByte()
                }
            }
        }
        assertTrue(hookRan)
        assertTrue(error.message!!.contains("absolute byte $abs (sector $sector)"))
    }

    @Test
    fun `fake short final read is rejected`() {
        val device = ShortReadDriver(MemoryBlockDeviceDriver(MEMORY_DISK_BYTES, 512))
        val error = assertThrows(IOException::class.java) {
            FinalReadback(device).verify(0, ByteArray(2048))
        }
        assertTrue(error.message!!.contains("invalid buffer state at sector 0"))
        assertTrue(error.message!!.contains("position=1536 limit=2048 expected=2048"))
    }

    @Test
    fun `FinalReadback prevalidates ranges before IO and never writes`() {
        val rec = RecordingDriver(MemoryBlockDeviceDriver(MEMORY_DISK_BYTES, 512))
        val readback = FinalReadback(rec)
        val expected = ByteArray(1024)
        assertThrows(IllegalArgumentException::class.java) { readback.verify(-1, expected) }
        assertThrows(IllegalArgumentException::class.java) { readback.verify(0, expected, 0) }
        assertThrows(IllegalArgumentException::class.java) { readback.verify(0, expected, 513) }
        assertThrows(IllegalArgumentException::class.java) { readback.verify(0, expected, 1025) }
        assertThrows(IllegalArgumentException::class.java) { readback.verify(rec.blocks, expected) }
        assertEquals(0, rec.reads)
        assertEquals(0, rec.writes)
        readback.verify(0, expected)
        assertEquals(1, rec.reads)
        assertEquals(0, rec.writes)
    }

    @Test
    fun `writeSectorsChunked rejects bad ranges without partial writes`() {
        val rec = RecordingDriver(MemoryBlockDeviceDriver(MEMORY_DISK_BYTES, 512))
        assertThrows(IllegalArgumentException::class.java) {
            rec.writeSectorsChunked(0, ByteArray(1024), 512, 1024)
        }
        val big = ByteArray(5 * 1024 * 1024)
        assertThrows(IllegalArgumentException::class.java) {
            rec.writeSectorsChunked(rec.blocks - 4096, big, 0, big.size)
        }
        assertEquals(0, rec.writes)
    }
    private class ShortReadDriver(private val d: BlockDeviceDriver) : BlockDeviceDriver by d {
        override fun read(deviceOffset: Long, buffer: ByteBuffer) {
            val len = buffer.remaining()
            val bytes = ByteArray(len)
            d.read(deviceOffset, ByteBuffer.wrap(bytes))
            bytes.fill(0, len - blockSize, len)
            val start = buffer.position()
            buffer.put(bytes)
            buffer.position(start + len - blockSize)
        }
    }

    private class RecordingDriver(private val d: BlockDeviceDriver) : BlockDeviceDriver by d {
        var reads = 0
        var writes = 0
        override fun read(deviceOffset: Long, buffer: ByteBuffer) {
            reads++
            d.read(deviceOffset, buffer)
        }
        override fun write(deviceOffset: Long, buffer: ByteBuffer) {
            writes++
            d.write(deviceOffset, buffer)
        }
    }

    private companion object {
        const val DISK_BYTES = 64L * 1024 * 1024
        const val MEMORY_DISK_BYTES = 8L * 1024 * 1024
        val boot by lazy { readAsset("boot/boot.img") }
        val core by lazy { readAsset("boot/core.img") }
        val ventoy by lazy { readAsset("ventoy/ventoy.disk.img") }
        fun disk() = MemoryBlockDeviceDriver(DISK_BYTES, 512)
        fun readAsset(path: String): ByteArray =
            listOf("src/main/assets", "app/src/main/assets", "../app/src/main/assets")
                .map { File(it, path) }.firstOrNull(File::isFile)?.readBytes()
                ?: error("Could not locate bundled asset $path")
    }
}
