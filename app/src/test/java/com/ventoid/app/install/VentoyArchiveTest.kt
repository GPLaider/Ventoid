package com.ventoid.app.install

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class VentoyArchiveTest {
    @Test
    fun `read rejects empty input`() {
        assertThrows(IOException::class.java) {
            VentoyArchive.read(ByteArrayInputStream(ByteArray(0)))
        }
    }

    @Test
    fun `read rejects short archive`() {
        assertThrows(IOException::class.java) {
            VentoyArchive.read(ByteArrayInputStream(ByteArray(128) { 0x5A }))
        }
    }

    @Test
    fun `read rejects wrong-length archives with official sizes`() {
        assertThrows(IOException::class.java) {
            VentoyArchive.read(GeneratedZeroInputStream(VentoyArchive.WINDOWS_ZIP_SIZE.toLong()))
        }
        assertThrows(IOException::class.java) {
            VentoyArchive.read(GeneratedZeroInputStream(VentoyArchive.LINUX_TAR_GZ_SIZE.toLong()))
        }
    }

    @Test
    fun `read rejects oversized stream`() {
        assertThrows(IOException::class.java) {
            VentoyArchive.read(GeneratedZeroInputStream(VentoyArchive.LINUX_TAR_GZ_SIZE.toLong() + 1L))
        }
    }

    @Test
    fun `read propagates stream errors`() {
        val failure = IOException("stream failed")
        val stream = FailingInputStream("partial archive bytes".toByteArray(), failure)

        val thrown = assertThrows(IOException::class.java) {
            VentoyArchive.read(stream)
        }

        assertEquals("stream failed", thrown.message)
    }

    @Test
    fun `read handles zero-length reads before a stream error`() {
        val failure = IOException("after zero read")
        val stream = ZeroThenThrowInputStream(failure)

        val thrown = assertThrows(IOException::class.java) {
            VentoyArchive.read(stream)
        }

        assertEquals("after zero read", thrown.message)
    }

    @Test
    fun `parseZip extracts required entries and ignores other files`() {
        val payload = testPayload()
        val zip = buildZip(
            listOf(
                "ventoy-1.1.19/ventoy/readme.txt" to "ignored".toByteArray(),
                "ventoy-1.1.19/boot/" to ByteArray(0),
                "ventoy-1.1.19/${CORE_ENTRY}" to payload.coreXz,
                "ventoy-1.1.19/${BOOT_ENTRY}" to payload.boot,
                "ventoy-1.1.19/${EFI_ENTRY}" to payload.efiXz,
            )
        )

        val extracted = VentoyArchive.parseZip(zip, zip.size, payload.spec)

        assertArrayEquals(payload.boot, extracted.bootImg)
        assertArrayEquals(payload.core, extracted.coreImg)
        assertArrayEquals(payload.efi, extracted.ventoyDiskImg)
    }

    @Test
    fun `parseZip accepts dot-prefixed required entries`() {
        val payload = testPayload()
        val zip = buildZip(
            listOf(
                "./ventoy-1.1.19/${BOOT_ENTRY}" to payload.boot,
                "./ventoy-1.1.19/${CORE_ENTRY}" to payload.coreXz,
                "./ventoy-1.1.19/${EFI_ENTRY}" to payload.efiXz,
            )
        )

        val extracted = VentoyArchive.parseZip(zip, zip.size, payload.spec)

        assertArrayEquals(payload.boot, extracted.bootImg)
        assertArrayEquals(payload.core, extracted.coreImg)
        assertArrayEquals(payload.efi, extracted.ventoyDiskImg)
    }

    @Test
    fun `parseZip rejects missing required entry`() {
        val payload = testPayload()
        val zip = buildZip(
            listOf(
                "ventoy-1.1.19/${BOOT_ENTRY}" to payload.boot,
                "ventoy-1.1.19/${CORE_ENTRY}" to payload.coreXz,
            )
        )

        assertThrows(IOException::class.java) {
            VentoyArchive.parseZip(zip, zip.size, payload.spec)
        }
    }

    @Test
    fun `parseZip rejects duplicate required entry across prefixes`() {
        val payload = testPayload()
        val zip = buildZip(
            listOf(
                "ventoy-1.1.19/${BOOT_ENTRY}" to payload.boot,
                "./ventoy-1.1.19/${BOOT_ENTRY}" to payload.boot,
                "ventoy-1.1.19/${CORE_ENTRY}" to payload.coreXz,
                "ventoy-1.1.19/${EFI_ENTRY}" to payload.efiXz,
            )
        )

        assertThrows(IOException::class.java) {
            VentoyArchive.parseZip(zip, zip.size, payload.spec)
        }
    }

    @Test
    fun `parseZip rejects tampered boot bytes`() {
        val payload = testPayload()
        val tamperedBoot = payload.boot.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val zip = buildZip(
            listOf(
                "ventoy-1.1.19/${BOOT_ENTRY}" to tamperedBoot,
                "ventoy-1.1.19/${CORE_ENTRY}" to payload.coreXz,
                "ventoy-1.1.19/${EFI_ENTRY}" to payload.efiXz,
            )
        )

        assertThrows(IOException::class.java) {
            VentoyArchive.parseZip(zip, zip.size, payload.spec)
        }
    }

    @Test
    fun `parseZip rejects malformed or truncated zip`() {
        val payload = testPayload()
        val zip = buildZip(
            listOf(
                "ventoy-1.1.19/${BOOT_ENTRY}" to payload.boot,
                "ventoy-1.1.19/${CORE_ENTRY}" to payload.coreXz,
                "ventoy-1.1.19/${EFI_ENTRY}" to payload.efiXz,
            )
        )

        assertThrows(IOException::class.java) {
            VentoyArchive.parseZip(zip, zip.size / 2, payload.spec)
        }
        assertThrows(IOException::class.java) {
            VentoyArchive.parseZip(ByteArray(16), 16, payload.spec)
        }
    }

    @Test
    fun `parseTarGz extracts dot-prefixed entries and ignores extra files`() {
        val payload = testPayload()
        val tarGz = buildTarGz(
            listOf(
                TarTestEntry("./ventoy-1.1.19/", ByteArray(0), '5'),
                TarTestEntry("./ventoy-1.1.19/ventoy/readme.txt", "ignored".toByteArray()),
                TarTestEntry("./ventoy-1.1.19/${CORE_ENTRY}", payload.coreXz),
                TarTestEntry("./ventoy-1.1.19/${EFI_ENTRY}", payload.efiXz),
                TarTestEntry("./ventoy-1.1.19/${BOOT_ENTRY}", payload.boot),
            )
        )

        val extracted = VentoyArchive.parseTarGz(tarGz, tarGz.size, payload.spec)

        assertArrayEquals(payload.boot, extracted.bootImg)
        assertArrayEquals(payload.core, extracted.coreImg)
        assertArrayEquals(payload.efi, extracted.ventoyDiskImg)
    }

    @Test
    fun `parseZip rejects wrong boot entry size`() {
        val payload = testPayload()
        val zip = buildZip(
            listOf(
                "ventoy-1.1.19/${BOOT_ENTRY}" to (payload.boot + byteArrayOf(0x7F)),
                "ventoy-1.1.19/${CORE_ENTRY}" to payload.coreXz,
                "ventoy-1.1.19/${EFI_ENTRY}" to payload.efiXz,
            )
        )

        assertThrows(IOException::class.java) {
            VentoyArchive.parseZip(zip, zip.size, payload.spec)
        }
    }

    @Test
    fun `parseTarGz rejects tampered decoded payload and wrong entry size`() {
        val payload = testPayload()
        val valid = buildTarGz(
            listOf(
                TarTestEntry("ventoy-1.1.19/${BOOT_ENTRY}", payload.boot),
                TarTestEntry("ventoy-1.1.19/${CORE_ENTRY}", payload.coreXz),
                TarTestEntry("ventoy-1.1.19/${EFI_ENTRY}", payload.efiXz),
            )
        )
        val badSpec = payload.spec.copy(coreSha256 = "0".repeat(64))
        assertThrows(IOException::class.java) {
            VentoyArchive.parseTarGz(valid, valid.size, badSpec)
        }

        val wrongBootSize = buildTarGz(
            listOf(
                TarTestEntry("ventoy-1.1.19/${BOOT_ENTRY}", payload.boot + byteArrayOf(0x7F)),
                TarTestEntry("ventoy-1.1.19/${CORE_ENTRY}", payload.coreXz),
                TarTestEntry("ventoy-1.1.19/${EFI_ENTRY}", payload.efiXz),
            )
        )
        assertThrows(IOException::class.java) {
            VentoyArchive.parseTarGz(wrongBootSize, wrongBootSize.size, payload.spec)
        }
    }

    @Test
    fun `parseTarGz rejects duplicate entries`() {
        val payload = testPayload()
        val duplicate = buildTarGz(
            listOf(
                TarTestEntry("ventoy-1.1.19/${BOOT_ENTRY}", payload.boot),
                TarTestEntry("ventoy-1.1.19/${CORE_ENTRY}", payload.coreXz),
                TarTestEntry("ventoy-1.1.19/${EFI_ENTRY}", payload.efiXz),
                TarTestEntry("ventoy-1.1.19/ventoy/readme.txt", "one".toByteArray()),
                TarTestEntry("ventoy-1.1.19/ventoy/readme.txt", "two".toByteArray()),
            )
        )

        assertThrows(IOException::class.java) {
            VentoyArchive.parseTarGz(duplicate, duplicate.size, payload.spec)
        }
    }

    @Test
    fun `parseTarGz rejects duplicate required entry`() {
        val payload = testPayload()
        val duplicate = buildTarGz(
            listOf(
                TarTestEntry("ventoy-1.1.19/${BOOT_ENTRY}", payload.boot),
                TarTestEntry("./ventoy-1.1.19/${BOOT_ENTRY}", payload.boot),
                TarTestEntry("ventoy-1.1.19/${CORE_ENTRY}", payload.coreXz),
                TarTestEntry("ventoy-1.1.19/${EFI_ENTRY}", payload.efiXz),
            )
        )

        assertThrows(IOException::class.java) {
            VentoyArchive.parseTarGz(duplicate, duplicate.size, payload.spec)
        }
    }

    @Test
    fun `parseTarGz rejects malformed checksum and truncation`() {
        val payload = testPayload()
        val tar = buildTar(
            listOf(
                TarTestEntry("ventoy-1.1.19/${BOOT_ENTRY}", payload.boot),
                TarTestEntry("ventoy-1.1.19/${CORE_ENTRY}", payload.coreXz),
                TarTestEntry("ventoy-1.1.19/${EFI_ENTRY}", payload.efiXz),
            )
        )
        val corruptedTar = tar.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val corruptedGzip = gzip(corruptedTar)
        assertThrows(IOException::class.java) {
            VentoyArchive.parseTarGz(corruptedGzip, corruptedGzip.size, payload.spec)
        }

        val missingEndMarker = gzip(
            buildTar(
                listOf(
                    TarTestEntry("ventoy-1.1.19/${BOOT_ENTRY}", payload.boot),
                    TarTestEntry("ventoy-1.1.19/${CORE_ENTRY}", payload.coreXz),
                    TarTestEntry("ventoy-1.1.19/${EFI_ENTRY}", payload.efiXz),
                ),
                endBlocks = 0,
            )
        )
        assertThrows(IOException::class.java) {
            VentoyArchive.parseTarGz(missingEndMarker, missingEndMarker.size, payload.spec)
        }

        val payloadWithExtra = buildTar(
            listOf(
                TarTestEntry("ventoy-1.1.19/${BOOT_ENTRY}", payload.boot),
                TarTestEntry("ventoy-1.1.19/${CORE_ENTRY}", payload.coreXz),
                TarTestEntry("ventoy-1.1.19/${EFI_ENTRY}", payload.efiXz),
            ),
            extraAfterEnd = byteArrayOf(0x01),
        )
        val extraGzip = gzip(payloadWithExtra)
        assertThrows(IOException::class.java) {
            VentoyArchive.parseTarGz(extraGzip, extraGzip.size, payload.spec)
        }
    }

    @Test
    fun `readCache writes and reads exact boot core efi concatenation`() {
        val cache = testCache()
        val expected = cache.boot + cache.core + cache.efi

        assertArrayEquals(expected, cache.bytes)
        assertEquals(cache.spec.totalSize, cache.bytes.size)

        val loaded = LocalVentoyPackage.readCache(ByteArrayInputStream(cache.bytes), cache.spec)

        assertArrayEquals(cache.boot, loaded.bootImg)
        assertArrayEquals(cache.core, loaded.coreImg)
        assertArrayEquals(cache.efi, loaded.ventoyDiskImg)
        assertTrue(loaded.secureBootSupport.supported)
        assertEquals(
            listOf("BOOTX64.EFI", "fbx64.efi", "mmx64.efi", "grubx64_real.efi"),
            loaded.secureBootSupport.verifiedMarkers,
        )
        assertTrue(loaded.secureBootSupport.missingMarkers.isEmpty())
    }

    @Test
    fun `readCache rejects truncated trailing and tampered data`() {
        val cache = testCache()
        val cuts = listOf(
            0,
            cache.boot.size - 1,
            cache.boot.size,
            cache.boot.size + cache.core.size - 1,
            cache.boot.size + cache.core.size,
            cache.bytes.size - 1,
        )
        for (cut in cuts) {
            assertThrows(IOException::class.java) {
                LocalVentoyPackage.readCache(ByteArrayInputStream(cache.bytes.copyOf(cut)), cache.spec)
            }
        }

        val withTrailing = cache.bytes + byteArrayOf(0x01)
        assertThrows(IOException::class.java) {
            LocalVentoyPackage.readCache(ByteArrayInputStream(withTrailing), cache.spec)
        }

        val tamperedOffsets = listOf(
            0,
            cache.boot.size,
            cache.bytes.size - 1,
        )
        for (offset in tamperedOffsets) {
            val tampered = cache.bytes.copyOf().also { it[offset] = (it[offset].toInt() xor 1).toByte() }
            assertThrows(IOException::class.java) {
                LocalVentoyPackage.readCache(ByteArrayInputStream(tampered), cache.spec)
            }
        }
    }

    @Test
    fun `readCache rejects unsupported cache format`() {
        val cache = testCache()

        assertThrows(IOException::class.java) {
            LocalVentoyPackage.readCache(ByteArrayInputStream(ByteArray(3)), cache.spec)
        }
        val extended = cache.bytes.copyOf(cache.bytes.size + 1)
        assertThrows(IOException::class.java) {
            LocalVentoyPackage.readCache(ByteArrayInputStream(extended), cache.spec)
        }
    }

    @Test
    fun `inspectCache streams valid cache and handles zero-length reads`() {
        val cache = testCache()

        val support = LocalVentoyPackage.inspectCache(
            ZeroReadInputStream(ByteArrayInputStream(cache.bytes)),
            cache.spec,
        )

        assertTrue(support.supported)
        assertEquals(
            listOf("BOOTX64.EFI", "fbx64.efi", "mmx64.efi", "grubx64_real.efi"),
            support.verifiedMarkers,
        )
        assertTrue(support.missingMarkers.isEmpty())
    }

    @Test
    fun `inspectCache rejects truncated trailing and tampered cache`() {
        val cache = testCache()
        val cuts = listOf(
            0,
            cache.boot.size - 1,
            cache.boot.size,
            cache.boot.size + cache.core.size - 1,
            cache.boot.size + cache.core.size,
            cache.bytes.size - 1,
        )
        for (cut in cuts) {
            assertThrows(IOException::class.java) {
                LocalVentoyPackage.inspectCache(
                    ByteArrayInputStream(cache.bytes.copyOf(cut)),
                    cache.spec,
                )
            }
        }

        val withTrailing = cache.bytes + byteArrayOf(0x01)
        assertThrows(IOException::class.java) {
            LocalVentoyPackage.inspectCache(ByteArrayInputStream(withTrailing), cache.spec)
        }

        val tamperedOffsets = listOf(0, cache.boot.size, cache.bytes.size - 1)
        for (offset in tamperedOffsets) {
            val tampered = cache.bytes.copyOf().also { it[offset] = (it[offset].toInt() xor 1).toByte() }
            assertThrows(IOException::class.java) {
                LocalVentoyPackage.inspectCache(ByteArrayInputStream(tampered), cache.spec)
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "VENTOID_TEST_ARCHIVE", matches = ".+")
    fun `real official archive yields exact cleaned assets and secure boot support`() {
        val archivePath = requireNotNull(System.getenv("VENTOID_TEST_ARCHIVE"))
        val assets = File(archivePath).inputStream().use { input ->
            VentoyArchive.read(input)
        }

        assertEquals(VentoyArchive.BOOT_SIZE, assets.bootImg.size)
        assertEquals(VentoyArchive.CORE_SIZE, assets.coreImg.size)
        assertEquals(VentoyArchive.EFI_SIZE, assets.ventoyDiskImg.size)
        assertEquals(
            "B57001CEA0D773ECAFBB81C6F96D1FF81B5C93DA3EB10F1B28F52195A382DA2D",
            InstallerAssets.sha256(assets.bootImg),
        )
        assertEquals(
            "6859CAC8791DDDDF96BAA60B914EFA2EF1A5B2D51C4CE91DC190EFF5FFBCCD23",
            InstallerAssets.sha256(assets.coreImg),
        )
        assertEquals(
            "2D5497EF9B0D3858CF1C8BD0152F7C07D64FB6A743F5A4E38056B3B09865FA7D",
            InstallerAssets.sha256(assets.ventoyDiskImg),
        )
        assertTrue(assets.secureBootSupport.supported)
        assertEquals(
            listOf("BOOTX64.EFI", "fbx64.efi", "mmx64.efi", "grubx64_real.efi"),
            assets.secureBootSupport.verifiedMarkers,
        )
        assertTrue(assets.secureBootSupport.missingMarkers.isEmpty())
    }

    private data class TestPayload(
        val boot: ByteArray,
        val core: ByteArray,
        val efi: ByteArray,
        val coreXz: ByteArray,
        val efiXz: ByteArray,
        val spec: VentoyPayloadSpec,
    )

    private data class TestCache(
        val boot: ByteArray,
        val core: ByteArray,
        val efi: ByteArray,
        val spec: LocalVentoyPackage.CacheSpec,
        val bytes: ByteArray,
    )

    private data class TarTestEntry(
        val name: String,
        val data: ByteArray,
        val typeFlag: Char = '0',
    )

    private fun testPayload(): TestPayload {
        val boot = ByteArray(9) { (0x11 + it).toByte() }
        val core = ByteArray(37) { (0x40 + it).toByte() }
        val efi = ByteArray(61) { (0x80 + it).toByte() }
        val coreXz = xzCompress(core)
        val efiXz = xzCompress(efi)
        val spec = VentoyPayloadSpec(
            bootSize = boot.size,
            bootSha256 = InstallerAssets.sha256(boot),
            coreXzSize = coreXz.size,
            coreSize = core.size,
            coreSha256 = InstallerAssets.sha256(core),
            efiXzSize = efiXz.size,
            efiSize = efi.size,
            efiRawSha256 = InstallerAssets.sha256(efi),
        )
        return TestPayload(boot, core, efi, coreXz, efiXz, spec)
    }

    private fun testCache(): TestCache {
        val boot = ByteArray(6) { (0x20 + it).toByte() }
        val core = ByteArray(9) { (0x50 + it).toByte() }
        val efi = (
            "BOOTX64.EFI\u0000fbx64.efi\u0000mmx64.efi\u0000grubx64_real.efi"
            ).toByteArray(Charsets.US_ASCII) + byteArrayOf(0x55, 0x66, 0x77)
        val spec = LocalVentoyPackage.CacheSpec(
            bootSize = boot.size,
            bootSha256 = InstallerAssets.sha256(boot),
            coreSize = core.size,
            coreSha256 = InstallerAssets.sha256(core),
            efiSize = efi.size,
            efiSha256 = InstallerAssets.sha256(efi),
        )
        val output = ByteArrayOutputStream()
        LocalVentoyPackage.writeCache(output, boot, core, efi)
        return TestCache(boot, core, efi, spec, output.toByteArray())
    }

    private fun xzCompress(data: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        XZOutputStream(output, LZMA2Options()).use { xz ->
            xz.write(data)
        }
        return output.toByteArray()
    }

    private fun buildZip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                if (data.isNotEmpty()) {
                    zip.write(data)
                }
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun buildTar(
        entries: List<TarTestEntry>,
        endBlocks: Int = 2,
        extraAfterEnd: ByteArray = ByteArray(0),
    ): ByteArray {
        val output = ByteArrayOutputStream()
        for (entry in entries) {
            val header = ByteArray(512)
            val nameBytes = entry.name.toByteArray(Charsets.UTF_8)
            require(nameBytes.size < 100) { "test TAR entry name is too long" }
            System.arraycopy(nameBytes, 0, header, 0, nameBytes.size)
            putAscii(header, 100, "0000644\u0000")
            putAscii(header, 108, "0000000\u0000")
            putAscii(header, 116, "0000000\u0000")
            putAscii(header, 124, entry.data.size.toString(8).padStart(11, '0') + "\u0000")
            putAscii(header, 136, "00000000000\u0000")
            for (index in 148..155) {
                header[index] = ' '.code.toByte()
            }
            header[156] = entry.typeFlag.code.toByte()
            putAscii(header, 257, "ustar\u0000" + "00")
            var sum = 0
            for (byte in header) {
                sum += byte.toInt() and 0xFF
            }
            val checksum = sum.toString(8).padStart(6, '0') + "\u0000 "
            putAscii(header, 148, checksum)
            output.write(header)
            if (entry.data.isNotEmpty()) {
                output.write(entry.data)
                val padding = (512 - (entry.data.size % 512)) % 512
                output.write(ByteArray(padding))
            }
        }
        repeat(endBlocks) {
            output.write(ByteArray(512))
        }
        output.write(extraAfterEnd)
        return output.toByteArray()
    }

    private fun putAscii(header: ByteArray, offset: Int, value: String) {
        val bytes = value.toByteArray(Charsets.US_ASCII)
        System.arraycopy(bytes, 0, header, offset, bytes.size)
    }

    private fun buildTarGz(entries: List<TarTestEntry>): ByteArray {
        return gzip(buildTar(entries))
    }

    private fun gzip(data: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { gzip ->
            gzip.write(data)
        }
        return output.toByteArray()
    }

    private class GeneratedZeroInputStream(private var remaining: Long) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            remaining--
            return 0
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining <= 0L) return -1
            val toRead = minOf(length.toLong(), remaining).toInt()
            java.util.Arrays.fill(buffer, offset, offset + toRead, 0.toByte())
            remaining -= toRead
            return toRead
        }
    }

    private class FailingInputStream(
        private val prefix: ByteArray,
        private val failure: IOException,
    ) : InputStream() {
        private var position = 0

        override fun read(): Int {
            if (position >= prefix.size) throw failure
            return prefix[position++].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (position >= prefix.size) throw failure
            val toRead = minOf(length, prefix.size - position)
            System.arraycopy(prefix, position, buffer, offset, toRead)
            position += toRead
            return toRead
        }
    }

    private class ZeroThenThrowInputStream(private val failure: IOException) : InputStream() {
        private var returnedZero = false

        override fun read(): Int = throw failure

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (!returnedZero) {
                returnedZero = true
                return 0
            }
            throw failure
        }
    }

    private class ZeroReadInputStream(private val delegate: InputStream) : InputStream() {
        private var returnedZero = false

        override fun read(): Int = delegate.read()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!returnedZero && length > 1) {
                returnedZero = true
                return 0
            }
            return delegate.read(buffer, offset, length)
        }
    }

    private companion object {
        const val BOOT_ENTRY = "boot/boot.img"
        const val CORE_ENTRY = "boot/core.img.xz"
        const val EFI_ENTRY = "ventoy/ventoy.disk.img.xz"
    }
}
