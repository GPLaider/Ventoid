package com.ventoid.app.install

import android.content.Context
import android.content.res.AssetManager
import com.ventoid.app.InstallerSource
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

data class InstallerAssets(
    val bootImg: ByteArray,
    val coreImg: ByteArray,
    val ventoyDiskImg: ByteArray,
    val secureBootSupport: SecureBootSupport,
) {
    data class SecureBootSupport(
        val verifiedMarkers: List<String>,
        val missingMarkers: List<String>,
        val ventoyDiskSha256: String? = null,
    ) {
        val supported: Boolean
            get() = missingMarkers.isEmpty()
    }

    private class MarkerPattern(
        val name: String,
        val ascii: ByteArray,
        val utf16Le: ByteArray,
    )

    companion object {
        private const val VENTOY_DISK_ASSET_PATH = "ventoy/ventoy.disk.img"
        private const val STREAM_CHUNK_SIZE = 64 * 1024
        private const val ventoyDigestAssetPath = "ventoy/ventoy.disk.img.sha256"
        private val requiredDigests = mapOf(
            "boot/boot.img" to "B57001CEA0D773ECAFBB81C6F96D1FF81B5C93DA3EB10F1B28F52195A382DA2D",
            "boot/core.img" to "6859CAC8791DDDDF96BAA60B914EFA2EF1A5B2D51C4CE91DC190EFF5FFBCCD23",
        )
        // Ventoy 1.1.x x86_64 Secure Boot chain (Rocky-signed shim + MOK manager,
        // Ventoy fallback and signed GRUB payload). Legacy names fallback.efi / MokManager.efi
        // are no longer present on the VTOYEFI image.
        private val secureBootMarkers = listOf(
            "BOOTX64.EFI",
            "fbx64.efi",
            "mmx64.efi",
            "grubx64_real.efi",
        )
        private val secureBootPatterns = secureBootMarkers.map { marker ->
            MarkerPattern(
                name = marker,
                ascii = marker.toByteArray(Charsets.US_ASCII),
                utf16Le = marker.toByteArray(Charsets.UTF_16LE),
            )
        }
        private val maxMarkerPatternLength = secureBootPatterns.maxOf {
            maxOf(it.ascii.size, it.utf16Le.size)
        }

        @Throws(IOException::class)
        internal fun load(context: Context): InstallerAssets = InstallerSource.load(context)

        @Throws(IOException::class)
        fun load(assetManager: AssetManager): InstallerAssets {
            val missing = requiredDigests.keys.filterNot { path ->
                runCatching { assetManager.open(path).use { } }.isSuccess
            }
            if (missing.isNotEmpty()) {
                throw IOException("Required asset files are missing: ${missing.joinToString()}")
            }

            val bootImg = assetManager.open("boot/boot.img").use { it.readBytes() }
            val coreImg = assetManager.open("boot/core.img").use { it.readBytes() }
            val ventoyDiskImg = assetManager.open(VENTOY_DISK_ASSET_PATH).use { it.readBytes() }
            val expectedVentoyDigest = loadVentoyDigest(assetManager)

            verifyDigest("boot/boot.img", bootImg)
            verifyDigest("boot/core.img", coreImg)
            verifyDigest(VENTOY_DISK_ASSET_PATH, ventoyDiskImg, expectedVentoyDigest)
            val secureBootSupport = detectSecureBootSupport(ventoyDiskImg).copy(
                ventoyDiskSha256 = expectedVentoyDigest,
            )

            return InstallerAssets(
                bootImg = bootImg,
                coreImg = coreImg,
                ventoyDiskImg = ventoyDiskImg,
                secureBootSupport = secureBootSupport,
            )
        }

        @Throws(IOException::class)
        fun inspectSecureBootSupport(assetManager: AssetManager): SecureBootSupport {
            val expectedDigest = loadVentoyDigest(assetManager)
            return assetManager.open(VENTOY_DISK_ASSET_PATH).use { stream ->
                inspectSecureBootSupport(stream, expectedDigest)
            }
        }

        @Throws(IOException::class)
        internal fun inspectSecureBootSupport(
            input: InputStream,
            expectedDigest: String,
            chunkSize: Int = STREAM_CHUNK_SIZE,
        ): SecureBootSupport {
            require(chunkSize > 0) { "chunkSize must be positive: $chunkSize" }
            val digest = MessageDigest.getInstance("SHA-256")
            val overlapSize = (maxMarkerPatternLength - 1).coerceAtLeast(0)
            val window = ByteArray(overlapSize + chunkSize)
            val found = BooleanArray(secureBootPatterns.size)
            var remaining = secureBootPatterns.size
            var carry = 0

            while (true) {
                var read = input.read(window, carry, chunkSize)
                if (read < 0) break
                if (read == 0) {
                    val single = input.read()
                    if (single < 0) break
                    window[carry] = single.toByte()
                    read = 1
                }

                digest.update(window, carry, read)
                val windowLength = carry + read
                if (remaining > 0) {
                    for (index in secureBootPatterns.indices) {
                        if (!found[index]) {
                            val pattern = secureBootPatterns[index]
                            if (indexOf(window, windowLength, pattern.ascii) >= 0 ||
                                indexOf(window, windowLength, pattern.utf16Le) >= 0
                            ) {
                                found[index] = true
                                remaining--
                            }
                        }
                    }
                    if (remaining > 0 && overlapSize > 0) {
                        val nextCarry = minOf(windowLength, overlapSize)
                        System.arraycopy(window, windowLength - nextCarry, window, 0, nextCarry)
                        carry = nextCarry
                    } else {
                        carry = 0
                    }
                }
            }

            val actual = formatDigest(digest.digest())
            if (!actual.equals(expectedDigest, ignoreCase = true)) {
                throw IOException(
                    "Asset integrity check failed for $VENTOY_DISK_ASSET_PATH. " +
                        "Expected SHA-256 $expectedDigest but found $actual."
                )
            }

            val verified = mutableListOf<String>()
            val missing = mutableListOf<String>()
            for (index in secureBootPatterns.indices) {
                if (found[index]) {
                    verified += secureBootPatterns[index].name
                } else {
                    missing += secureBootPatterns[index].name
                }
            }

            return SecureBootSupport(
                verifiedMarkers = verified,
                missingMarkers = missing,
                ventoyDiskSha256 = actual,
            )
        }

        internal fun verifyDigest(path: String, bytes: ByteArray) {
            val expected = requiredDigests[path]
                ?: throw IllegalArgumentException("No integrity policy defined for asset: $path")
            verifyDigest(path, bytes, expected)
        }

        internal fun verifyDigest(path: String, bytes: ByteArray, expected: String) {
            val actual = sha256(bytes)
            if (!actual.equals(expected, ignoreCase = true)) {
                throw IOException(
                    "Asset integrity check failed for $path. " +
                        "Expected SHA-256 $expected but found $actual."
                )
            }
        }

        internal fun sha256(bytes: ByteArray, length: Int = bytes.size): String {
            require(length in 0..bytes.size) { "length out of bounds: $length" }
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(bytes, 0, length)
            return formatDigest(digest.digest())
        }

        internal fun formatDigest(digest: ByteArray): String {
            return digest.joinToString(separator = "") { byte ->
                "%02x".format(Locale.US, byte)
            }.uppercase(Locale.US)
        }

        @Throws(IOException::class)
        internal fun loadVentoyDigest(assetManager: AssetManager): String {
            val raw = assetManager.open(ventoyDigestAssetPath).bufferedReader().use { it.readText() }
            return parseDigestFile(raw)
        }

        internal fun parseDigestFile(raw: String): String {
            val digest = Regex("""\b([A-Fa-f0-9]{64})\b""").find(raw)?.groupValues?.get(1)
                ?.uppercase(Locale.US)
            require(!digest.isNullOrBlank()) {
                "Unable to parse SHA-256 digest from $ventoyDigestAssetPath"
            }
            return digest
        }

        internal fun detectSecureBootSupport(bytes: ByteArray): SecureBootSupport {
            val verified = mutableListOf<String>()
            val missing = mutableListOf<String>()

            for (pattern in secureBootPatterns) {
                if (indexOf(bytes, bytes.size, pattern.ascii) >= 0 ||
                    indexOf(bytes, bytes.size, pattern.utf16Le) >= 0
                ) {
                    verified += pattern.name
                } else {
                    missing += pattern.name
                }
            }

            return SecureBootSupport(
                verifiedMarkers = verified,
                missingMarkers = missing,
            )
        }

        private fun indexOf(haystack: ByteArray, haystackLength: Int, needle: ByteArray): Int {
            if (needle.isEmpty() || haystackLength < needle.size) {
                return -1
            }
            val last = haystackLength - needle.size
            for (index in 0..last) {
                var matched = true
                for (offset in needle.indices) {
                    if (haystack[index + offset] != needle[offset]) {
                        matched = false
                        break
                    }
                }
                if (matched) {
                    return index
                }
            }
            return -1
        }
    }
}
