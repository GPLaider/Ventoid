package com.ventoid.app.install

import org.tukaani.xz.XZInputStream
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

internal data class VentoyPayloadSpec(
    val bootSize: Int = VentoyArchive.BOOT_SIZE,
    val bootSha256: String = VentoyArchive.BOOT_SHA256,
    val coreXzSize: Int = VentoyArchive.CORE_XZ_SIZE,
    val coreSize: Int = VentoyArchive.CORE_SIZE,
    val coreSha256: String = VentoyArchive.CORE_SHA256,
    val efiXzSize: Int = VentoyArchive.EFI_XZ_SIZE,
    val efiSize: Int = VentoyArchive.EFI_SIZE,
    val efiRawSha256: String = VentoyArchive.EFI_RAW_SHA256,
)

internal data class VentoyExtractedPayload(
    val bootImg: ByteArray,
    val coreImg: ByteArray,
    val ventoyDiskImg: ByteArray,
)

internal object VentoyArchive {
    internal const val BOOT_SIZE = 512
    internal const val BOOT_SHA256 =
        "b57001cea0d773ecafbb81c6f96d1ff81b5c93da3eb10f1b28f52195a382da2d"
    internal const val CORE_XZ_SIZE = 455_144
    internal const val CORE_SIZE = 1_048_064
    internal const val CORE_SHA256 =
        "6859cac8791ddddf96baa60b914efa2ef1a5b2d51c4ce91dc190eff5ffbccd23"
    internal const val EFI_XZ_SIZE = 13_397_912
    internal const val EFI_SIZE = 33_554_432
    internal const val EFI_RAW_SHA256 =
        "3fa7895d8128cd9965e674c8eeb01737d20e3271ee3f9888e2715840139b6d4f"
    internal const val EFI_CLEAN_SHA256 =
        "2d5497ef9b0d3858cf1c8bd0152f7c07d64fb6a743f5a4e38056b3b09865fa7d"
    internal const val WINDOWS_ZIP_SIZE = 16_644_654
    internal const val WINDOWS_ZIP_SHA256 =
        "08c5b2ffabcb81da89eb24fc3607842cb58ada3ee67579f16682208aef685b00"
    internal const val LINUX_TAR_GZ_SIZE = 20_287_824
    internal const val LINUX_TAR_GZ_SHA256 =
        "7eaa775fc5ecaef75ee81b5f0e98c976560db8e1d4032190ea8d70144da1e4a9"

    private const val XZ_MEMORY_LIMIT_KIB = 32_768
    private const val STREAM_BUFFER_SIZE = 64 * 1024
    private const val TAR_BLOCK_SIZE = 512
    private const val VENTOY_PREFIX = "ventoy-1.1.19/"
    private const val DOT_VENTOY_PREFIX = "./ventoy-1.1.19/"
    private const val BOOT_ENTRY = "boot/boot.img"
    private const val CORE_ENTRY = "boot/core.img.xz"
    private const val EFI_ENTRY = "ventoy/ventoy.disk.img.xz"

    private enum class EntryKind {
        BOOT,
        CORE,
        EFI,
    }

    private class BufferedArchive(
        val bytes: ByteArray,
        val size: Int,
    )

    @Throws(IOException::class)
    fun read(input: InputStream): InstallerAssets {
        val archive = readBoundedArchive(input)
        val extracted = decodeArchive(archive, VentoyPayloadSpec())
        VentoyImageFilter.cleanInPlace(extracted.ventoyDiskImg)
        val secureBootSupport = InstallerAssets.inspectSecureBootSupport(
            input = ByteArrayInputStream(extracted.ventoyDiskImg),
            expectedDigest = EFI_CLEAN_SHA256,
        )
        return InstallerAssets(
            bootImg = extracted.bootImg,
            coreImg = extracted.coreImg,
            ventoyDiskImg = extracted.ventoyDiskImg,
            secureBootSupport = secureBootSupport,
        )
    }

    @Throws(IOException::class)
    internal fun parseZip(
        bytes: ByteArray,
        size: Int,
        spec: VentoyPayloadSpec,
    ): VentoyExtractedPayload {
        var boot: ByteArray? = null
        var core: ByteArray? = null
        var efi: ByteArray? = null
        val seenNames = HashSet<String>()
        val selectedSeen = BooleanArray(EntryKind.entries.size)

        ZipInputStream(ByteArrayInputStream(bytes, 0, size)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name ?: throw IOException("Ventoy ZIP entry is malformed")
                validateArchivePath(name)
                val kind = selectedKind(name)
                if (kind != null) {
                    if (selectedSeen[kind.ordinal]) {
                        throw IOException("Ventoy ZIP contains a duplicate required entry")
                    }
                    selectedSeen[kind.ordinal] = true
                }
                if (!seenNames.add(name)) {
                    throw IOException("Ventoy ZIP contains a duplicate entry")
                }
                if (entry.isDirectory) {
                    if (kind != null) {
                        throw IOException("Ventoy ZIP required entry is a directory")
                    }
                    drainEntry(zip)
                    continue
                }
                when (kind) {
                    EntryKind.BOOT -> {
                        boot = readFixedEntry(zip, spec.bootSize, spec.bootSha256, "boot image")
                    }
                    EntryKind.CORE -> {
                        core = readXzEntry(
                            zip,
                            spec.coreXzSize,
                            spec.coreSize,
                            spec.coreSha256,
                            "core image",
                        )
                    }
                    EntryKind.EFI -> {
                        efi = readXzEntry(
                            zip,
                            spec.efiXzSize,
                            spec.efiSize,
                            spec.efiRawSha256,
                            "ventoy disk image",
                        )
                    }
                    null -> drainEntry(zip)
                }
            }
        }

        val bootImg = boot ?: throw IOException("Ventoy ZIP is missing the boot image")
        val coreImg = core ?: throw IOException("Ventoy ZIP is missing the core image")
        val ventoyDiskImg = efi ?: throw IOException("Ventoy ZIP is missing the disk image")
        return VentoyExtractedPayload(bootImg, coreImg, ventoyDiskImg)
    }

    @Throws(IOException::class)
    internal fun parseTarGz(
        bytes: ByteArray,
        size: Int,
        spec: VentoyPayloadSpec,
    ): VentoyExtractedPayload {
        return GZIPInputStream(ByteArrayInputStream(bytes, 0, size), STREAM_BUFFER_SIZE).use { tar ->
            parseTarStream(tar, spec)
        }
    }

    @Throws(IOException::class)
    private fun readBoundedArchive(input: InputStream): BufferedArchive {
        val maxSize = maxOf(WINDOWS_ZIP_SIZE, LINUX_TAR_GZ_SIZE)
        val buffer = ByteArray(maxSize + 1)
        var size = 0
        while (size < buffer.size) {
            val read = input.read(buffer, size, buffer.size - size)
            if (read < 0) break
            if (read == 0) {
                val single = input.read()
                if (single < 0) break
                buffer[size++] = single.toByte()
            } else {
                size += read
            }
        }
        if (size > maxSize) {
            throw IOException("Ventoy archive exceeds the supported size")
        }
        return BufferedArchive(buffer, size)
    }

    @Throws(IOException::class)
    private fun decodeArchive(
        archive: BufferedArchive,
        spec: VentoyPayloadSpec,
    ): VentoyExtractedPayload {
        val digest = InstallerAssets.sha256(archive.bytes, archive.size)
        return when {
            archive.size == WINDOWS_ZIP_SIZE &&
                digest.equals(WINDOWS_ZIP_SHA256, ignoreCase = true) -> parseZip(
                archive.bytes,
                archive.size,
                spec,
            )
            archive.size == LINUX_TAR_GZ_SIZE &&
                digest.equals(LINUX_TAR_GZ_SHA256, ignoreCase = true) -> parseTarGz(
                archive.bytes,
                archive.size,
                spec,
            )
            else -> throw IOException("Unsupported or modified Ventoy archive")
        }
    }

    private fun selectedKind(name: String): EntryKind? {
        val relative = when {
            name.startsWith(VENTOY_PREFIX) -> name.substring(VENTOY_PREFIX.length)
            name.startsWith(DOT_VENTOY_PREFIX) -> name.substring(DOT_VENTOY_PREFIX.length)
            else -> return null
        }
        return when (relative) {
            BOOT_ENTRY -> EntryKind.BOOT
            CORE_ENTRY -> EntryKind.CORE
            EFI_ENTRY -> EntryKind.EFI
            else -> null
        }
    }

    @Throws(IOException::class)
    private fun validateArchivePath(name: String) {
        if (name.isEmpty() ||
            name.startsWith("/") ||
            name.contains('\\') ||
            name.contains('\u0000')
        ) {
            throw IOException("Ventoy archive entry path is malformed")
        }
        if (name.split('/').any { it == ".." }) {
            throw IOException("Ventoy archive entry path is malformed")
        }
    }

    @Throws(IOException::class)
    private fun readFixedEntry(
        input: InputStream,
        expectedSize: Int,
        expectedSha256: String,
        label: String,
    ): ByteArray {
        val bytes = ByteArray(expectedSize)
        readFully(input, bytes, 0, expectedSize)
        if (input.read() != -1) {
            throw IOException("Ventoy $label has unexpected extra data")
        }
        verifySha256(bytes, expectedSha256, label)
        return bytes
    }

    @Throws(IOException::class)
    private fun readXzEntry(
        input: InputStream,
        expectedCompressedSize: Int,
        expectedDecodedSize: Int,
        expectedDecodedSha256: String,
        label: String,
    ): ByteArray {
        val bounded = BoundedInputStream(input, expectedCompressedSize.toLong())
        val decoded = decodeXz(
            bounded,
            expectedDecodedSize,
            expectedDecodedSha256,
            label,
        )
        if (bounded.bytesRead != expectedCompressedSize.toLong()) {
            throw IOException("Ventoy $label compressed size mismatch")
        }
        if (input.read() != -1) {
            throw IOException("Ventoy $label has unexpected extra data")
        }
        return decoded
    }

    @Throws(IOException::class)
    private fun decodeXz(
        compressed: InputStream,
        expectedDecodedSize: Int,
        expectedDecodedSha256: String,
        label: String,
    ): ByteArray {
        val decoded = ByteArray(expectedDecodedSize)
        val xz = XZInputStream(compressed, XZ_MEMORY_LIMIT_KIB)
        try {
            var offset = 0
            while (offset < expectedDecodedSize) {
                val read = xz.read(decoded, offset, expectedDecodedSize - offset)
                if (read < 0) {
                    throw IOException("Ventoy $label is truncated")
                }
                if (read == 0) {
                    val single = xz.read()
                    if (single < 0) {
                        throw IOException("Ventoy $label is truncated")
                    }
                    decoded[offset++] = single.toByte()
                } else {
                    offset += read
                }
            }
            if (xz.read() != -1) {
                throw IOException("Ventoy $label is larger than expected")
            }
        } finally {
            xz.close()
        }
        verifySha256(decoded, expectedDecodedSha256, label)
        return decoded
    }

    @Throws(IOException::class)
    private fun verifySha256(bytes: ByteArray, expectedSha256: String, label: String) {
        val actual = InstallerAssets.sha256(bytes)
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            throw IOException(
                "Ventoy $label integrity check failed. " +
                    "Expected SHA-256 $expectedSha256 but found $actual."
            )
        }
    }

    @Throws(IOException::class)
    private fun drainEntry(input: InputStream) {
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) {
                val single = input.read()
                if (single < 0) break
            }
        }
    }

    @Throws(IOException::class)
    private fun readFully(input: InputStream, out: ByteArray, offset: Int, length: Int) {
        var position = offset
        val end = offset + length
        while (position < end) {
            val read = input.read(out, position, end - position)
            if (read < 0) {
                throw EOFException("Ventoy archive is truncated")
            }
            if (read == 0) {
                val single = input.read()
                if (single < 0) {
                    throw EOFException("Ventoy archive is truncated")
                }
                out[position++] = single.toByte()
            } else {
                position += read
            }
        }
    }

    @Throws(IOException::class)
    private fun parseTarStream(
        tar: InputStream,
        spec: VentoyPayloadSpec,
    ): VentoyExtractedPayload {
        val header = ByteArray(TAR_BLOCK_SIZE)
        val discard = ByteArray(STREAM_BUFFER_SIZE)
        val seenNames = HashSet<String>()
        val selectedSeen = BooleanArray(EntryKind.entries.size)
        var boot: ByteArray? = null
        var core: ByteArray? = null
        var efi: ByteArray? = null

        while (true) {
            if (!readBlock(tar, header)) {
                throw IOException("Ventoy TAR archive is truncated")
            }
            if (isZeroBlock(header)) {
                if (!readBlock(tar, header) || !isZeroBlock(header)) {
                    throw IOException("Ventoy TAR archive has a malformed end marker")
                }
                drainTarZeroPadding(tar, discard)
                break
            }

            validateTarChecksum(header)
            val typeFlag = header[156].toInt().toChar()
            val entrySize = parseTarOctal(header, 124, 12)
            if (typeFlag == 'L' || typeFlag == 'x' || typeFlag == 'g') {
                skipTarData(tar, entrySize, discard)
                continue
            }

            val name = parseTarName(header)
            validateArchivePath(name)
            val kind = selectedKind(name)
            if (kind != null) {
                if (selectedSeen[kind.ordinal]) {
                    throw IOException("Ventoy TAR archive contains a duplicate required entry")
                }
                selectedSeen[kind.ordinal] = true
            }
            if (!seenNames.add(name)) {
                throw IOException("Ventoy TAR archive contains a duplicate entry")
            }

            val isDirectory = typeFlag == '5' || name.endsWith("/")
            val isRegular = typeFlag == '0' || typeFlag == '\u0000' || typeFlag == '7'
            if (kind == null) {
                skipTarData(tar, entrySize, discard)
                continue
            }
            if (!isRegular || isDirectory) {
                throw IOException("Ventoy TAR archive required entry is not a regular file")
            }

            when (kind) {
                EntryKind.BOOT -> {
                    if (entrySize != spec.bootSize.toLong()) {
                        throw IOException("Ventoy TAR archive boot image size mismatch")
                    }
                    val data = ByteArray(spec.bootSize)
                    readFully(tar, data, 0, data.size)
                    verifySha256(data, spec.bootSha256, "boot image")
                    skipTarPadding(tar, entrySize, discard)
                    boot = data
                }
                EntryKind.CORE -> {
                    if (entrySize != spec.coreXzSize.toLong()) {
                        throw IOException("Ventoy TAR archive core image size mismatch")
                    }
                    val bounded = BoundedInputStream(tar, entrySize)
                    val data = decodeXz(
                        bounded,
                        spec.coreSize,
                        spec.coreSha256,
                        "core image",
                    )
                    if (bounded.bytesRead != entrySize) {
                        throw IOException("Ventoy TAR archive core image size mismatch")
                    }
                    skipTarPadding(tar, entrySize, discard)
                    core = data
                }
                EntryKind.EFI -> {
                    if (entrySize != spec.efiXzSize.toLong()) {
                        throw IOException("Ventoy TAR archive disk image size mismatch")
                    }
                    val bounded = BoundedInputStream(tar, entrySize)
                    val data = decodeXz(
                        bounded,
                        spec.efiSize,
                        spec.efiRawSha256,
                        "ventoy disk image",
                    )
                    if (bounded.bytesRead != entrySize) {
                        throw IOException("Ventoy TAR archive disk image size mismatch")
                    }
                    skipTarPadding(tar, entrySize, discard)
                    efi = data
                }
            }
        }

        val bootImg = boot ?: throw IOException("Ventoy TAR archive is missing the boot image")
        val coreImg = core ?: throw IOException("Ventoy TAR archive is missing the core image")
        val ventoyDiskImg = efi ?: throw IOException("Ventoy TAR archive is missing the disk image")
        return VentoyExtractedPayload(bootImg, coreImg, ventoyDiskImg)
    }

    @Throws(IOException::class)
    private fun readBlock(input: InputStream, block: ByteArray): Boolean {
        var offset = 0
        while (offset < block.size) {
            val read = input.read(block, offset, block.size - offset)
            if (read < 0) {
                if (offset == 0) return false
                throw EOFException("Ventoy TAR archive is truncated")
            }
            if (read == 0) {
                val single = input.read()
                if (single < 0) {
                    if (offset == 0) return false
                    throw EOFException("Ventoy TAR archive is truncated")
                }
                block[offset++] = single.toByte()
            } else {
                offset += read
            }
        }
        return true
    }

    private fun isZeroBlock(block: ByteArray): Boolean {
        for (byte in block) {
            if (byte.toInt() != 0) return false
        }
        return true
    }

    @Throws(IOException::class)
    private fun drainTarZeroPadding(tar: InputStream, buffer: ByteArray) {
        while (true) {
            val read = tar.read(buffer)
            if (read < 0) break
            if (read == 0) {
                val single = tar.read()
                if (single < 0) break
                if (single != 0) {
                    throw IOException("Ventoy TAR archive has unexpected trailing data")
                }
                continue
            }
            for (index in 0 until read) {
                if (buffer[index].toInt() != 0) {
                    throw IOException("Ventoy TAR archive has unexpected trailing data")
                }
            }
        }
    }

    @Throws(IOException::class)
    private fun validateTarChecksum(header: ByteArray) {
        val stored = parseTarOctal(header, 148, 8)
        var unsignedSum = 0
        var signedSum = 0
        for (index in header.indices) {
            val value = if (index in 148..155) ' '.code else header[index].toInt() and 0xFF
            unsignedSum += value
            val signedValue = if (index in 148..155) ' '.code else header[index].toInt()
            signedSum += signedValue
        }
        if (stored != unsignedSum.toLong() && stored != signedSum.toLong()) {
            throw IOException("Ventoy TAR header checksum is invalid")
        }
    }

    @Throws(IOException::class)
    private fun parseTarOctal(header: ByteArray, offset: Int, length: Int): Long {
        val end = offset + length
        var index = offset
        while (index < end && (header[index].toInt() == 0 || header[index].toInt() == ' '.code)) {
            index++
        }
        if (index == end) return 0L
        var value = 0L
        var digits = 0
        while (index < end) {
            val byte = header[index].toInt() and 0xFF
            if (byte == 0 || byte == ' '.code) break
            if (byte < '0'.code || byte > '7'.code) {
                throw IOException("Ventoy TAR header has a malformed numeric field")
            }
            val digit = (byte - '0'.code).toLong()
            if (value > (Long.MAX_VALUE - digit) / 8L) {
                throw IOException("Ventoy TAR header numeric field overflow")
            }
            value = value * 8L + digit
            digits++
            index++
        }
        while (index < end) {
            val byte = header[index].toInt() and 0xFF
            if (byte != 0 && byte != ' '.code) {
                throw IOException("Ventoy TAR header has a malformed numeric field")
            }
            index++
        }
        if (digits == 0) {
            throw IOException("Ventoy TAR header has an empty numeric field")
        }
        return value
    }

    @Throws(IOException::class)
    private fun parseTarName(header: ByteArray): String {
        val name = readNullTerminated(header, 0, 100)
        val posixUstar = header[257] == 'u'.code.toByte() &&
            header[258] == 's'.code.toByte() &&
            header[259] == 't'.code.toByte() &&
            header[260] == 'a'.code.toByte() &&
            header[261] == 'r'.code.toByte() &&
            header[262].toInt() == 0
        val prefix = if (posixUstar) readNullTerminated(header, 345, 155) else ""
        val fullName = if (prefix.isEmpty()) name else "$prefix/$name"
        if (fullName.isEmpty()) {
            throw IOException("Ventoy TAR entry has an empty path")
        }
        return fullName
    }

    private fun readNullTerminated(header: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val limit = offset + length
        while (end < limit && header[end].toInt() != 0) {
            end++
        }
        return String(header, offset, end - offset, Charsets.UTF_8)
    }

    @Throws(IOException::class)
    private fun skipTarData(tar: InputStream, size: Long, buffer: ByteArray) {
        var remaining = size
        while (remaining > 0L) {
            val wanted = minOf(remaining, buffer.size.toLong()).toInt()
            val read = tar.read(buffer, 0, wanted)
            if (read < 0) {
                throw EOFException("Ventoy TAR archive is truncated")
            }
            if (read == 0) {
                val single = tar.read()
                if (single < 0) {
                    throw EOFException("Ventoy TAR archive is truncated")
                }
                remaining--
            } else {
                remaining -= read.toLong()
            }
        }
        skipTarPadding(tar, size, buffer)
    }

    @Throws(IOException::class)
    private fun skipTarPadding(tar: InputStream, size: Long, buffer: ByteArray) {
        val padding = ((TAR_BLOCK_SIZE - (size % TAR_BLOCK_SIZE)) % TAR_BLOCK_SIZE).toInt()
        if (padding == 0) return
        readFully(tar, buffer, 0, padding)
        for (index in 0 until padding) {
            if (buffer[index].toInt() != 0) {
                throw IOException("Ventoy TAR archive has non-zero padding")
            }
        }
    }

    private class BoundedInputStream(
        private val input: InputStream,
        private val limit: Long,
    ) : InputStream() {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            if (bytesRead >= limit) return -1
            val value = input.read()
            if (value < 0) return -1
            bytesRead++
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (bytesRead >= limit) return -1
            val allowed = minOf(length.toLong(), limit - bytesRead).toInt()
            val read = input.read(buffer, offset, allowed)
            if (read <= 0) return read
            bytesRead += read
            return read
        }

        override fun close() {
            // Keep the shared underlying stream open.
        }
    }
}
