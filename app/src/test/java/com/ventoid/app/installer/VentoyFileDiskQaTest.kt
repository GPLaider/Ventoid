package com.ventoid.app.installer

import com.ventoid.app.usb.BlockDeviceDriver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption

class VentoyFileDiskQaTest {

    @Test
    fun `install GPT ventoy image into sparse 12 GiB file`() {
        val configuredPath = System.getProperty("ventoid.iso.qa.image", "")
        assumeTrue(configuredPath.isNotBlank(), "Set -PventoidIsoQaImage to a new ventoy-iso.img path")
        val output = File(configuredPath).absoluteFile
        require(output.name == "ventoy-iso.img") {
            "Output filename must be exactly ventoy-iso.img"
        }
        val parent = output.parentFile ?: error("Output path has no parent directory")
        require(parent.exists() && parent.isDirectory) {
            "Output parent directory must already exist"
        }
        val path = output.toPath()
        require(!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            "Output path must not already exist"
        }

        FileChannel.open(
            path,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
            StandardOpenOption.SPARSE,
        ).use { channel ->
            if (channel.size() < IMAGE_SIZE_BYTES) {
                val zero = ByteBuffer.wrap(byteArrayOf(0))
                val written = channel.write(zero, IMAGE_SIZE_BYTES - 1)
                check(written == 1) { "Could not extend sparse image to $IMAGE_SIZE_BYTES bytes" }
            }
            check(channel.size() == IMAGE_SIZE_BYTES) {
                "Initial image size is ${channel.size()}, expected $IMAGE_SIZE_BYTES"
            }

            FileBlockDeviceDriver(
                channel = channel,
                blockSize = SECTOR_SIZE,
                blocks = IMAGE_SIZE_BYTES / SECTOR_SIZE,
            ).use { driver ->
                VentoyInstaller(driver).install(
                    bootImg = readAsset("boot/boot.img"),
                    coreImg = readAsset("boot/core.img"),
                    ventoyDiskImg = readAsset("ventoy/ventoy.disk.img"),
                    useGpt = true,
                )

                val gptHeader = readSector(driver, GPT_HEADER_LBA)
                assertEquals(
                    GPT_SIGNATURE,
                    String(gptHeader, 0, GPT_SIGNATURE.length, Charsets.US_ASCII),
                )

                val entryLba = readLittleEndianLong(gptHeader, GPT_PARTITION_ENTRY_LBA_OFFSET)
                assertTrue(
                    entryLba > 0 && entryLba < driver.blocks,
                    "GPT partition entry LBA $entryLba is outside the disk",
                )
                val entries = readSector(driver, entryLba)
                val firstLba = readLittleEndianLong(entries, GPT_FIRST_LBA_OFFSET)
                assertTrue(
                    firstLba > 0 && firstLba < driver.blocks,
                    "GPT first partition LBA $firstLba is outside the disk",
                )
                val bootSector = readSector(driver, firstLba)
                assertEquals(
                    EXFAT_SIGNATURE,
                    String(bootSector, EXFAT_SIGNATURE_OFFSET, EXFAT_SIGNATURE.length, Charsets.US_ASCII),
                )
            }
        }

        assertEquals(IMAGE_SIZE_BYTES, Files.size(path))
    }

    private fun readSector(driver: BlockDeviceDriver, lba: Long): ByteArray {
        val buffer = ByteBuffer.allocate(SECTOR_SIZE)
        driver.read(lba, buffer)
        check(!buffer.hasRemaining()) { "Sector read at $lba did not consume the buffer" }
        return buffer.array()
    }

    private fun readLittleEndianLong(bytes: ByteArray, offset: Int): Long {
        require(offset >= 0 && offset + 8 <= bytes.size) {
            "Little endian long at $offset is outside ${bytes.size} bytes"
        }
        var value = 0L
        for (index in 0 until 8) {
            value = value or ((bytes[offset + index].toLong() and 0xFFL) shl (index * 8))
        }
        return value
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

    private class FileBlockDeviceDriver(
        private val channel: FileChannel,
        override val blockSize: Int,
        override val blocks: Long,
    ) : BlockDeviceDriver, Closeable {
        private var closed = false

        init {
            require(blockSize > 0) { "Block size must be positive" }
            require(blocks >= 0) { "Block count must be non-negative" }
        }

        override fun read(deviceOffset: Long, buffer: ByteBuffer) {
            require(!buffer.isReadOnly) { "Read destination buffer must be writable" }
            transfer(deviceOffset, buffer, read = true)
        }

        override fun write(deviceOffset: Long, buffer: ByteBuffer) {
            transfer(deviceOffset, buffer, read = false)
        }

        private fun transfer(deviceOffset: Long, buffer: ByteBuffer, read: Boolean) {
            check(!closed) { "Driver is closed" }
            val length = buffer.remaining()
            require(length % blockSize == 0) {
                "Transfer length $length is not a multiple of block size $blockSize"
            }
            require(deviceOffset in 0..blocks) {
                "Block offset $deviceOffset is outside 0..$blocks"
            }
            val blockCount = length / blockSize.toLong()
            require(blockCount <= blocks - deviceOffset) {
                "Transfer of $blockCount blocks at $deviceOffset exceeds disk blocks $blocks"
            }
            val startByte = Math.multiplyExact(deviceOffset, blockSize.toLong())
            val endByte = Math.addExact(startByte, length.toLong())
            val initialPosition = buffer.position()
            var position = startByte
            try {
                while (buffer.hasRemaining()) {
                    val before = buffer.position()
                    val transferred = if (read) {
                        channel.read(buffer, position)
                    } else {
                        channel.write(buffer, position)
                    }
                    if (transferred <= 0) {
                        throw IOException("Transfer made no progress at byte $position")
                    }
                    val consumed = buffer.position() - before
                    if (consumed != transferred) {
                        throw IOException("Transfer consumed $consumed bytes after $transferred moved")
                    }
                    position += transferred
                    if (position > endByte) {
                        throw IOException("Transfer advanced past byte $endByte")
                    }
                }
                if (position != endByte || buffer.remaining() != 0) {
                    throw IOException(
                        "Transfer ended at byte $position with ${buffer.remaining()} bytes remaining",
                    )
                }
            } catch (failure: Throwable) {
                buffer.position(initialPosition)
                throw failure
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            try {
                channel.force(true)
            } finally {
                channel.close()
            }
        }
    }

    private companion object {
        const val SECTOR_SIZE = 512
        const val IMAGE_SIZE_BYTES = 12884901888L
        const val GPT_HEADER_LBA = 1L
        const val GPT_SIGNATURE = "EFI PART"
        const val GPT_PARTITION_ENTRY_LBA_OFFSET = 72
        const val GPT_FIRST_LBA_OFFSET = 32
        const val EXFAT_SIGNATURE_OFFSET = 3
        const val EXFAT_SIGNATURE = "EXFAT   "
    }
}
