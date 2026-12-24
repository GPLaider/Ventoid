package com.ventoid.app.installer

import com.ventoid.app.usb.ConnectedBlockDevice
import com.ventoid.app.usb.LibusboidBlockDevice
import io.github.gplaider.libusboid.FakeUsbStoragePipe
import io.github.gplaider.libusboid.Scsi
import io.github.gplaider.libusboid.ScsiBlockDevice
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

class VentoyUsbIntegrationTest {

    @Test
    fun `fresh MBR and GPT installs keep exact EFI bytes and updates preserve data`() {
        val boot = readAsset("boot/boot.img")
        val core = readAsset("boot/core.img")
        val image = readAsset("ventoy/ventoy.disk.img")
        for (useGpt in booleanArrayOf(false, true)) {
            val pipe = fakePipe()
            ScsiBlockDevice(pipe).use { disk ->
                disk.init()
                val device = LibusboidBlockDevice(disk)
                val layout = VentoyInstaller(device).calculateLayout(DISK_SECTORS, useGpt)
                VentoyInstaller(device).install(boot, core, image, useGpt)
                val efiSectors = (VentoyConstants.VENTOY_EFI_PART_SIZE_BYTES / VentoyConstants.SECTOR_SIZE).toInt()
                for (sector in 0 until efiSectors) {
                    val block = pipe.getBlock(layout.part2StartSector.toLong() + sector.toLong())
                    val base = sector * VentoyConstants.SECTOR_SIZE
                    for (offset in 0 until VentoyConstants.SECTOR_SIZE) {
                        if (block[offset] != image[base + offset]) {
                            throw AssertionError("EFI mismatch gpt=$useGpt sector=$sector offset=$offset")
                        }
                    }
                }
                val markers = longArrayOf(10240L, 10241L, 40960L)
                for ((n, lba) in markers.withIndex()) {
                    pipe.setBlock(lba, ByteArray(VentoyConstants.SECTOR_SIZE) { i -> ((i * 7 + n * 53) % 251).toByte() })
                }
                val tailStart = VentoyUpdater.RESERVED_TAIL_SECTOR.toLong()
                for (i in 0 until TAIL_SECTORS) {
                    pipe.setBlock(tailStart + i.toLong(), ByteArray(VentoyConstants.SECTOR_SIZE) { j -> ((i * 29 + j) % 251).toByte() })
                }
                val dataBefore = markers.map { pipe.getBlock(it) }
                val sector0 = readPipe(pipe, 0L, 1)
                val tableBefore = sector0.copyOfRange(446, 512)
                val uuidBefore = sector0.copyOfRange(384, 400)
                val gptBefore = if (useGpt) readPipe(pipe, 1L, 33) else ByteArray(0)
                val tailBefore = readPipe(pipe, tailStart, TAIL_SECTORS)
                pipe.commands.clear()
                assertTrue(VentoyUpdater(device).update(boot, core, image).wasAlreadyCurrent)
                for ((n, lba) in markers.withIndex()) assertArrayEquals(dataBefore[n], pipe.getBlock(lba))
                val sector0After = readPipe(pipe, 0L, 1)
                assertArrayEquals(tableBefore, sector0After.copyOfRange(446, 512))
                assertArrayEquals(uuidBefore, sector0After.copyOfRange(384, 400))
                if (useGpt) assertArrayEquals(gptBefore, readPipe(pipe, 1L, 33))
                assertArrayEquals(tailBefore, readPipe(pipe, tailStart, TAIL_SECTORS))
                var writes = 0
                for (cmd in pipe.commands) {
                    if (cmd.opcode != Scsi.WRITE_10) continue
                    writes++
                    val lba = ByteBuffer.wrap(cmd.cdb).getInt(2).toLong() and 0xffff_ffffL
                    val sectors = cmd.dataLength.toLong() / VentoyConstants.SECTOR_SIZE
                    assertTrue(lba + sectors <= PART1_START || lba >= layout.part2StartSector.toLong()) {
                        "update wrote data partition: lba=$lba sectors=$sectors"
                    }
                    assertTrue(lba + sectors <= tailStart || lba >= tailStart + TAIL_SECTORS) {
                        "update wrote reserved tail: lba=$lba sectors=$sectors"
                    }
                }
                assertTrue(pipe.commands.none { it.opcode == Scsi.WRITE_16 }) {
                    "unexpected WRITE_16 for small fake disk"
                }
                assertTrue(writes > 0)
            }
        }
    }

    @Test
    fun `corrupted EFI readback fails without replay or later writes`() {
        val pipe = fakePipe()
        ScsiBlockDevice(pipe).use { disk ->
            disk.init()
            val device = LibusboidBlockDevice(disk)
            val middle = VentoyInstaller(device).calculateLayout(DISK_SECTORS, false).part2StartSector.toLong() + 2048L
            var corrupted = false
            var mark = -1
            pipe.customCommandHandler = { cmd ->
                if (!corrupted && cmd.opcode == Scsi.READ_10) {
                    val lba = ByteBuffer.wrap(cmd.cdb).getInt(2).toLong() and 0xffff_ffffL
                    val sectors = cmd.dataLength.toLong() / VentoyConstants.SECTOR_SIZE
                    if (lba <= middle && middle < lba + sectors) {
                        val bad = pipe.getBlock(middle)
                        bad[17] = (bad[17].toInt() xor 0xff).toByte()
                        pipe.setBlock(middle, bad)
                        corrupted = true
                        mark = pipe.commands.size
                    }
                }
                null
            }
            assertThrows<IOException> {
                VentoyInstaller(device).install(
                    readAsset("boot/boot.img"),
                    readAsset("boot/core.img"),
                    readAsset("ventoy/ventoy.disk.img"),
                )
            }
            assertTrue(corrupted)
            assertTrue(pipe.commands.drop(mark).none { it.opcode == Scsi.WRITE_10 || it.opcode == Scsi.WRITE_16 })
        }
    }

    @Test
    fun `detach after first EFI chunk aborts without next batch`() {
        val pipe = fakePipe()
        var connected = true
        ScsiBlockDevice(pipe).use { disk ->
            disk.init()
            val device = ConnectedBlockDevice(LibusboidBlockDevice(disk)) { connected }
            var writesAtDetach = -1
            var ticks = 0
            val error = assertThrows<IOException> {
                VentoyInstaller(device).install(
                    readAsset("boot/boot.img"),
                    readAsset("boot/core.img"),
                    readAsset("ventoy/ventoy.disk.img"),
                    progress = { step, current, _ ->
                        if (step == "ventoy" && current > 0) {
                            ticks++
                            if (writesAtDetach < 0) {
                                connected = false
                                writesAtDetach = writeCommands(pipe)
                            }
                        }
                    },
                )
            }
            assertTrue(error.message!!.contains("disconnected"))
            assertTrue(writesAtDetach > 0)
            assertEquals(1, ticks)
            assertEquals(writesAtDetach, writeCommands(pipe))
        }
    }

    private fun fakePipe() = FakeUsbStoragePipe(
        lastBlockAddress = DISK_SECTORS - 1L,
        reportedBlockSize = VentoyConstants.SECTOR_SIZE,
    )

    private fun writeCommands(pipe: FakeUsbStoragePipe) =
        pipe.commands.count { it.opcode == Scsi.WRITE_10 }

    private fun readPipe(pipe: FakeUsbStoragePipe, start: Long, count: Int): ByteArray {
        val out = ByteArray(count * VentoyConstants.SECTOR_SIZE)
        for (i in 0 until count) {
            System.arraycopy(pipe.getBlock(start + i.toLong()), 0, out, i * VentoyConstants.SECTOR_SIZE, VentoyConstants.SECTOR_SIZE)
        }
        return out
    }

    private fun readAsset(relativePath: String): ByteArray {
        val asset = listOf(
            File("src/main/assets", relativePath),
            File("app/src/main/assets", relativePath),
            File("../app/src/main/assets", relativePath),
        ).firstOrNull(File::isFile)
            ?: error("Could not locate bundled asset $relativePath")
        return asset.readBytes()
    }

    private companion object {
        const val DISK_SECTORS = 64L * 1024 * 1024 / 512
        const val PART1_START = 2048L
        const val TAIL_SECTORS = 8
    }
}
