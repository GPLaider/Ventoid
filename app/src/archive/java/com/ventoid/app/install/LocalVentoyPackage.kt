package com.ventoid.app.install

import android.content.Context
import android.util.AtomicFile
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

internal object LocalVentoyPackage {
    private const val PACKAGE_FILE_NAME = "ventoy-package.bin"
    private const val BACKUP_SUFFIX = ".bak"
    private const val STREAM_BUFFER_SIZE = 64 * 1024
    private val lock = Any()

    internal data class CacheSpec(
        val bootSize: Int,
        val bootSha256: String,
        val coreSize: Int,
        val coreSha256: String,
        val efiSize: Int,
        val efiSha256: String,
    ) {
        val totalSize: Int
            get() = bootSize + coreSize + efiSize
    }

    private val pinnedCache = CacheSpec(
        bootSize = VentoyArchive.BOOT_SIZE,
        bootSha256 = VentoyArchive.BOOT_SHA256,
        coreSize = VentoyArchive.CORE_SIZE,
        coreSha256 = VentoyArchive.CORE_SHA256,
        efiSize = VentoyArchive.EFI_SIZE,
        efiSha256 = VentoyArchive.EFI_CLEAN_SHA256,
    )

    fun isPresent(context: Context): Boolean = synchronized(lock) {
        val file = packageFile(context)
        val atomic = AtomicFile(file)
        try {
            atomic.openRead().use { }
            true
        } catch (e: IOException) {
            // Keep damaged packages removable even if they cannot be opened.
            file.exists() || File(file.path + BACKUP_SUFFIX).exists()
        }
    }

    @Throws(IOException::class)
    fun importFrom(context: Context, input: InputStream): InstallerAssets = synchronized(lock) {
        val assets = VentoyArchive.read(input)
        val file = packageFile(context)
        val atomic = AtomicFile(file)
        val out = try {
            atomic.startWrite()
        } catch (e: IOException) {
            throw IOException("Unable to store Ventoy package")
        }
        var committed = false
        try {
            writeCache(out, assets.bootImg, assets.coreImg, assets.ventoyDiskImg)
            out.flush()
            atomic.finishWrite(out)
            committed = true
        } finally {
            if (!committed) {
                atomic.failWrite(out)
            }
        }
        assets
    }

    @Throws(IOException::class)
    fun load(context: Context): InstallerAssets = synchronized(lock) {
        openRead(context).use { input ->
            readCache(input, pinnedCache)
        }
    }

    @Throws(IOException::class)
    fun inspect(context: Context): InstallerAssets.SecureBootSupport = synchronized(lock) {
        openRead(context).use { input ->
            inspectCache(input, pinnedCache)
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            val file = packageFile(context)
            AtomicFile(file).delete()
            file.delete()
            File(file.path + BACKUP_SUFFIX).delete()
            File(file.path + ".new").delete()
            if (isPresent(context) || File(file.path + ".new").exists()) {
                throw IOException("Could not remove the stored Ventoy package")
            }
        }
    }

    internal fun writeCache(
        out: OutputStream,
        bootImg: ByteArray,
        coreImg: ByteArray,
        ventoyDiskImg: ByteArray,
    ) {
        out.write(bootImg)
        out.write(coreImg)
        out.write(ventoyDiskImg)
    }

    @Throws(IOException::class)
    internal fun readCache(input: InputStream, spec: CacheSpec): InstallerAssets {
        val boot = ByteArray(spec.bootSize)
        readFully(input, boot, 0, boot.size)
        verifyDigest(boot, spec.bootSha256, "boot image")
        val core = ByteArray(spec.coreSize)
        readFully(input, core, 0, core.size)
        verifyDigest(core, spec.coreSha256, "core image")
        val efi = ByteArray(spec.efiSize)
        readFully(input, efi, 0, efi.size)
        if (input.read() != -1) {
            throw IOException("Stored Ventoy package has unexpected trailing data")
        }
        val support = InstallerAssets.inspectSecureBootSupport(
            input = ByteArrayInputStream(efi),
            expectedDigest = spec.efiSha256,
        )
        return InstallerAssets(
            bootImg = boot,
            coreImg = core,
            ventoyDiskImg = efi,
            secureBootSupport = support,
        )
    }

    @Throws(IOException::class)
    internal fun inspectCache(
        input: InputStream,
        spec: CacheSpec,
    ): InstallerAssets.SecureBootSupport {
        verifySegment(input, spec.bootSize, spec.bootSha256, "boot image")
        verifySegment(input, spec.coreSize, spec.coreSha256, "core image")
        val bounded = BoundedInputStream(input, spec.efiSize.toLong())
        val support = InstallerAssets.inspectSecureBootSupport(
            input = bounded,
            expectedDigest = spec.efiSha256,
        )
        if (bounded.bytesRead != spec.efiSize.toLong()) {
            throw IOException("Stored Ventoy package is truncated")
        }
        if (input.read() != -1) {
            throw IOException("Stored Ventoy package has unexpected trailing data")
        }
        return support
    }

    private fun packageFile(context: Context): File {
        return File(context.noBackupFilesDir, PACKAGE_FILE_NAME)
    }

    private fun openRead(context: Context): InputStream {
        val atomic = AtomicFile(packageFile(context))
        return try {
            atomic.openRead()
        } catch (e: FileNotFoundException) {
            throw IOException("Stored Ventoy package is missing")
        }
    }

    @Throws(IOException::class)
    private fun verifyDigest(bytes: ByteArray, expectedSha256: String, label: String) {
        val actual = InstallerAssets.sha256(bytes)
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            throw IOException("Stored Ventoy $label is corrupt")
        }
    }

    @Throws(IOException::class)
    private fun verifySegment(
        input: InputStream,
        size: Int,
        expectedSha256: String,
        label: String,
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(minOf(size.coerceAtLeast(1), STREAM_BUFFER_SIZE))
        var remaining = size
        while (remaining > 0) {
            val wanted = minOf(remaining, buffer.size)
            val read = input.read(buffer, 0, wanted)
            if (read < 0) {
                throw IOException("Stored Ventoy package is truncated")
            }
            if (read == 0) {
                val single = input.read()
                if (single < 0) {
                    throw IOException("Stored Ventoy package is truncated")
                }
                buffer[0] = single.toByte()
                digest.update(buffer, 0, 1)
                remaining--
            } else {
                digest.update(buffer, 0, read)
                remaining -= read
            }
        }
        val actual = InstallerAssets.formatDigest(digest.digest())
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            throw IOException("Stored Ventoy $label is corrupt")
        }
    }

    private fun readFully(input: InputStream, out: ByteArray, offset: Int, length: Int) {
        var position = offset
        val end = offset + length
        while (position < end) {
            val read = input.read(out, position, end - position)
            if (read < 0) {
                throw EOFException("Stored Ventoy package is truncated")
            }
            if (read == 0) {
                val single = input.read()
                if (single < 0) {
                    throw EOFException("Stored Ventoy package is truncated")
                }
                out[position++] = single.toByte()
            } else {
                position += read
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
