package io.github.gplaider.libusboid.android

import io.github.gplaider.libusboid.ReadMeasurement
import io.github.gplaider.libusboid.ScsiBlockDevice
import io.github.gplaider.libusboid.ScsiBlockDeviceConfig
import java.io.IOException

object UsbDeviceOpener {
    /** Call before opening a disk. Null means the device did not report a maximum. */
    fun probeMaxLun(device: UsbMassStorageDevice): Int? =
        ScsiBlockDevice.probeMaxLun(connect(device))

    fun open(
        device: UsbMassStorageDevice,
        config: ScsiBlockDeviceConfig = ScsiBlockDeviceConfig(),
    ): ScsiBlockDevice {
        return openInternal(device, config, 0)
    }

    /** The caller must have validated this transfer size on the entire USB path. */
    fun openQualifiedStream(device: UsbMassStorageDevice, bytes: Int): ScsiBlockDevice =
        openQualifiedStream(device, bytes, 0)

    fun openQualifiedStream(device: UsbMassStorageDevice, bytes: Int, lun: Byte): ScsiBlockDevice {
        require(android.os.Build.VERSION.SDK_INT >= 28)
        require(bytes == 262144 || bytes == 1048576)
        return openInternal(device, ScsiBlockDeviceConfig(lun = lun), bytes)
    }

    /** For a host, adapter and drive qualified for 2 MiB commands and this USB request size. */
    fun openGroupedStream(device: UsbMassStorageDevice, bytes: Int, lun: Byte = 0): ScsiBlockDevice {
        require(android.os.Build.VERSION.SDK_INT >= 28)
        require(bytes == 262144 || bytes == 1048576)
        return openInternal(device, ScsiBlockDeviceConfig(lun = lun, maxReadBlocksPerCommand = 4096), bytes, true)
    }

    /**
     * Dedicated opt-in handle for 8 MiB verification READs. The transport still
     * caps requests at [bytes] and uses 2 MiB grouped WRITEs. Close on failure.
     */
    @JvmOverloads
    fun openExtendedReadback(
        device: UsbMassStorageDevice, lun: Byte = 0, adaptive: Boolean = true, bytes: Int = 1048576,
    ): ScsiBlockDevice {
        require(android.os.Build.VERSION.SDK_INT >= 28)
        require(bytes == 262144 || bytes == 1048576)
        val disk = openInternal(device, ScsiBlockDeviceConfig(lun = lun,
            maxReadBlocksPerCommand = 16384), bytes, true)
        return try {
            check(disk.enableQueuedReadback(adaptive = adaptive)) { "Queued USB reads unavailable" }
            disk.enableExtendedReadback()
            disk
        } catch (failure: Throwable) {
            runCatching { disk.close() }
            throw failure
        }
    }

    /**
     * Lab-only, explicit opt-in for a qualified 8 MiB WRITE, full-cache sync
     * and immediate 8 MiB comparison. No larger USB requests or queued OUT.
     */
    fun openLargeVerifiedWrites(device: UsbMassStorageDevice, bytes: Int, lun: Byte = 0): ScsiBlockDevice {
        require(android.os.Build.VERSION.SDK_INT >= 28)
        require(bytes == 262144 || bytes == 1048576)
        return openInternal(device, ScsiBlockDeviceConfig(lun = lun, maxReadBlocksPerCommand = 16384),
            bytes, largeWrites = true)
    }

    /**
     * Explicit lab mode for a fully qualified connection. No USB data is
     * written by this factory. Opening or initialization failure is final.
     */
    fun openDirectImage(device: UsbMassStorageDevice, lun: Byte = 0): ScsiBlockDevice =
        openPaged(device, lun, readOnly = false)

    /** Dedicated 24 MiB read check with no OUT request or passthrough. */
    fun openPagedReadOnly(device: UsbMassStorageDevice, lun: Byte = 0): ScsiBlockDevice =
        openPaged(device, lun, readOnly = true)

    private fun openPaged(device: UsbMassStorageDevice, lun: Byte, readOnly: Boolean): ScsiBlockDevice {
        require(android.os.Build.VERSION.SDK_INT >= 28)
        val pipe = connect(device)
        val disk = try {
            ScsiBlockDevice(pipe.directImagePipe(), ScsiBlockDeviceConfig(lun = lun,
                maxReadBlocksPerCommand = 49152))
        } catch (failure: Throwable) {
            runCatching { pipe.close() }
            throw failure
        }
        try {
            disk.init()
            if (readOnly) disk.enablePagedReadOnly() else disk.enableDirectVerifiedWrites()
            return disk
        } catch (failure: Throwable) {
            runCatching { disk.close() }
            throw failure
        }
    }

    /** Opens a dedicated handle, compares reads and closes it. Never configures or issues writes. */
    fun compareReadRequests(
        device: UsbMassStorageDevice,
        maxRequestBytes: Int,
        lun: Byte = 0,
        beforeRead: (requestBytes: Int, completed: Int, total: Int) -> Unit = { _, _, _ -> },
    ): List<ReadMeasurement> {
        require(maxRequestBytes in listOf(16384, 65536, 131072, 262144, 1048576))
        require(android.os.Build.VERSION.SDK_INT >= 28 || maxRequestBytes == 16384)
        val config = ScsiBlockDeviceConfig(lun = lun, maxReadBlocksPerCommand = 4096)
        val pipe = connect(device)
        val disk = try {
            ScsiBlockDevice(if (maxRequestBytes > pipe.maxReadRequestBytes) {
                pipe.qualifiedStreamPipe(maxRequestBytes)
            } else pipe, config)
        } catch (error: Throwable) {
            pipe.close()
            throw error
        }
        return disk.use {
            it.init()
            it.compareReadRequests(maxRequestBytes, beforeRead)
        }
    }

    private fun connect(device: UsbMassStorageDevice): AndroidUsbPipe {
        if (!device.manager.hasPermission(device.device)) {
            throw SecurityException("Missing USB permission for ${device.label}")
        }

        val connection = device.manager.openDevice(device.device)
            ?: throw IOException("Failed to open ${device.label}")

        return try {
            AndroidUsbPipe(connection, device)
        } catch (failure: Throwable) {
            connection.close()
            throw failure
        }
    }

    private fun openInternal(
        device: UsbMassStorageDevice, config: ScsiBlockDeviceConfig, bytes: Int, grouped: Boolean = false,
        largeWrites: Boolean = false,
    ): ScsiBlockDevice {
        val pipe = connect(device)
        val disk = try {
            ScsiBlockDevice(if (bytes == 0) pipe else pipe.qualifiedStreamPipe(bytes), config)
        } catch (error: Throwable) {
            pipe.close()
            throw error
        }
        try {
            disk.init()
            when {
                largeWrites -> disk.enableLargeVerifiedWrites(bytes, 8388608)
                grouped -> disk.enableGroupedStreaming(bytes)
                bytes != 0 -> disk.enableQualifiedStreaming(bytes)
            }
            return disk
        } catch (failure: Throwable) {
            disk.close()
            throw failure
        }
    }
}
