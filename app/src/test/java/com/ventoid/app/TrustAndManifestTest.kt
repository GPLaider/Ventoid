package com.ventoid.app

import com.ventoid.app.install.InstallerAssets
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TrustAndManifestTest {
    @Test
    fun `release manifest stays offline and disables backup`() {
        val manifest = resolveAndroidManifest().readText()

        assertFalse(
            manifest.contains("android.permission.INTERNET"),
            "Manifest must not request INTERNET permission",
        )
        assertFalse(
            manifest.contains("android.permission.ACCESS_NETWORK_STATE"),
            "Manifest must not request ACCESS_NETWORK_STATE permission",
        )
        assertFalse(
            manifest.contains("android.permission.MANAGE_EXTERNAL_STORAGE"),
            "Manifest must not request MANAGE_EXTERNAL_STORAGE permission",
        )
        assertTrue(
            manifest.contains("android:allowBackup=\"false\""),
            "Manifest must keep android:allowBackup=\"false\"",
        )
    }

    @Test
    fun `inspectSecureBootSupport reports the verified ventoy digest`() {
        val payload = "BOOTX64.EFI".toByteArray(Charsets.US_ASCII) +
            "fbx64.efi".toByteArray(Charsets.UTF_16LE) +
            "mmx64.efi".toByteArray(Charsets.UTF_16LE) +
            "grubx64_real.efi".toByteArray(Charsets.UTF_16LE)
        val expectedDigest = InstallerAssets.sha256(payload)

        val support = InstallerAssets.inspectSecureBootSupport(
            input = payload.inputStream(),
            expectedDigest = expectedDigest,
            chunkSize = 8,
        )

        assertEquals(expectedDigest, support.ventoyDiskSha256)
    }

    private fun resolveAndroidManifest(): File {
        val candidates = listOf(
            // Running from :app unit tests: cwd is typically app/
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
            File("../app/src/main/AndroidManifest.xml"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error(
                "Could not locate AndroidManifest.xml. " +
                    "Tried: ${candidates.map { it.absolutePath }}"
            )
    }
}
