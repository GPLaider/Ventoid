package com.ventoid.app.copy

import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/** Fingerprints of the unpacked images. The standard and GRUB ISOs can have the same name. */
enum class IsoBootWarning(private val sizeBytes: Long, private val sha256: String) {
    MEMTEST_9_20_X86_64_LEGACY_BIOS(
        6_256_640L,
        "7ae9da32c9bf42bc9eb6fe53c5137e3619d9e2618d42a11f601ea4af25c7e555",
    );

    companion object {
        fun identify(sizeBytes: Long, sourceSha256: String): IsoBootWarning? =
            entries.firstOrNull { it.sizeBytes == sizeBytes && it.sha256.equals(sourceSha256, ignoreCase = true) }

        /** Best effort, on the picker IO thread. Bound reads even if the provider reports a false size. */
        fun inspect(sizeBytes: Long, openSource: () -> InputStream?): IsoBootWarning? {
            if (entries.none { it.sizeBytes == sizeBytes }) return null
            return try {
                openSource()?.use { input ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(64 * 1024)
                    var remaining = sizeBytes
                    while (remaining > 0) {
                        val read = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                        if (read <= 0) return null
                        digest.update(buffer, 0, read)
                        remaining -= read
                    }
                    if (input.read() != -1) return null
                    identify(sizeBytes, IsoCopyEngine.formatDigest(digest.digest()))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Some document providers cannot be probed. The copy still checks the actual bytes.
                null
            }
        }
    }
}
