package com.ventoid.app.install

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

class InstallerAssetsTest {
    @Test
    fun `sha256 matches known vector`() {
        val hash = InstallerAssets.sha256("abc".toByteArray())

        assertEquals(
            "BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD",
            hash
        )
    }

    @Test
    fun `verifyDigest rejects unexpected asset payload`() {
        assertThrows(IOException::class.java) {
            InstallerAssets.verifyDigest("boot/boot.img", "tampered".toByteArray())
        }
    }

    @Test
    fun `verifyDigest rejects unknown asset path`() {
        assertThrows(IllegalArgumentException::class.java) {
            InstallerAssets.verifyDigest("boot/unknown.img", byteArrayOf())
        }
    }

    @Test
    fun `parseDigestFile accepts sha256sum output`() {
        val digest = InstallerAssets.parseDigestFile(
            "02046e5ee6a0030fe2ecb225a6a2ebbf0ef7971cd4bb82a2bd691fe68cb61e9b  ventoy.disk.img\n"
        )

        assertEquals(
            "02046E5EE6A0030FE2ECB225A6A2EBBF0EF7971CD4BB82A2BD691FE68CB61E9B",
            digest
        )
    }

    @Test
    fun `detectSecureBootSupport reports support when all markers are present`() {
        val bytes = buildString {
            append("BOOTX64.EFI")
            append('\u0000')
            append("fbx64.efi")
            append('\u0000')
            append("grubx64_real.efi")
        }.toByteArray() + "mmx64.efi".toByteArray(Charsets.UTF_16LE)

        val support = InstallerAssets.detectSecureBootSupport(bytes)

        assertTrue(support.supported)
        assertEquals(4, support.verifiedMarkers.size)
    }

    @Test
    fun `detectSecureBootSupport reports missing markers`() {
        val support = InstallerAssets.detectSecureBootSupport("BOOTX64.EFI".toByteArray())

        assertFalse(support.supported)
        assertTrue(support.missingMarkers.contains("mmx64.efi"))
        assertTrue(support.missingMarkers.contains("fbx64.efi"))
    }

    @Test
    fun `detectSecureBootSupport reports support on real bundled ventoy disk image`() {
        val imageFile = resolveBundledVentoyAsset("ventoy.disk.img")
        val digestFile = resolveBundledVentoyAsset("ventoy.disk.img.sha256")
        val expectedDigest = InstallerAssets.parseDigestFile(digestFile.readText())
        val support = imageFile.inputStream().use { stream ->
            InstallerAssets.inspectSecureBootSupport(stream, expectedDigest)
        }

        assertTrue(
            support.supported,
            "Expected full Secure Boot support on bundled image; missing=${support.missingMarkers}"
        )
        assertEquals(
            listOf("BOOTX64.EFI", "fbx64.efi", "mmx64.efi", "grubx64_real.efi"),
            support.verifiedMarkers
        )
        assertTrue(support.missingMarkers.isEmpty())
    }

    @Test
    fun `inspectSecureBootSupport streams across chunk boundaries and verifies digest`() {
        val payload = ByteArray(11) { 0x55 } +
            "BOOTX64.EFI".toByteArray(Charsets.US_ASCII) +
            ByteArray(9) { 0x00 } +
            "fbx64.efi".toByteArray(Charsets.UTF_16LE) +
            ByteArray(13) { 0x22 } +
            "mmx64.efi".toByteArray(Charsets.UTF_16LE) +
            ByteArray(5) { 0x11 } +
            "grubx64_real.efi".toByteArray(Charsets.UTF_16LE) +
            ByteArray(17) { 0x77 }
        val expectedDigest = InstallerAssets.sha256(payload)

        val support = InstallerAssets.inspectSecureBootSupport(
            input = payload.inputStream(),
            expectedDigest = expectedDigest,
            chunkSize = 7,
        )

        assertTrue(support.supported)
        assertEquals(
            listOf("BOOTX64.EFI", "fbx64.efi", "mmx64.efi", "grubx64_real.efi"),
            support.verifiedMarkers
        )
        assertTrue(support.missingMarkers.isEmpty())
    }

    @Test
    fun `inspectSecureBootSupport rejects digest mismatch when streaming`() {
        val payload = "BOOTX64.EFI".toByteArray(Charsets.US_ASCII)

        assertThrows(IOException::class.java) {
            InstallerAssets.inspectSecureBootSupport(
                input = payload.inputStream(),
                expectedDigest = "0".repeat(64),
                chunkSize = 4,
            )
        }
    }

    private fun resolveBundledVentoyAsset(fileName: String): java.io.File {
        val candidates = listOf(
            // Running from :app unit tests: cwd is typically app/
            java.io.File("src/main/assets/ventoy/$fileName"),
            java.io.File("app/src/main/assets/ventoy/$fileName"),
            java.io.File("../app/src/main/assets/ventoy/$fileName"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error(
                "Could not locate bundled $fileName for Secure Boot test. " +
                    "Tried: ${candidates.map { it.absolutePath }}"
            )
    }

    @Test
    fun `inspectSecureBootSupport handles zero length reads`() {
        val payload = buildString {
            append("BOOTX64.EFI")
            append('\u0000')
            append("fbx64.efi")
            append('\u0000')
            append("mmx64.efi")
            append('\u0000')
            append("grubx64_real.efi")
        }.toByteArray()
        val expectedDigest = InstallerAssets.sha256(payload)
        val stream = ZeroReadInputStream(ByteArrayInputStream(payload))

        val support = InstallerAssets.inspectSecureBootSupport(
            input = stream,
            expectedDigest = expectedDigest,
            chunkSize = 5,
        )

        assertTrue(support.supported)
        assertTrue(support.missingMarkers.isEmpty())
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
}
