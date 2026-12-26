package com.ventoid.app.usb

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.ventoid.app.util.VentoidFileLogger
import io.github.gplaider.libusboid.ScsiBlockDeviceConfig
import io.github.gplaider.libusboid.android.UsbDeviceOpener
import io.github.gplaider.libusboid.android.UsbMassStorageDevice
import java.io.Closeable
import java.io.IOException

/**
 * Discovers USB mass-storage devices and opens libusboid block-device sessions for them.
 */
object UsbMassStorageHelper {

    /** Production config for Ventoid opens. Probes BOT readiness before any class reset. */
    internal val ventoidUsbOpenConfig: ScsiBlockDeviceConfig =
        ScsiBlockDeviceConfig(probeBeforeReset = true)

    /** Returns connected USB mass-storage devices with user-friendly display names. */
    fun getMassStorageDevices(context: Context): List<UsbDeviceItem> {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        return discoverMassStorageDevices(usbManager).map { it.toDeviceItem() }
    }

    /**
     * Opens a block-device session for the selected USB drive.
     * Callers should always close the returned session after installation finishes.
     */
    @Throws(IOException::class)
    fun openBlockDevice(context: Context, item: UsbDeviceItem): BlockDeviceSession {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val matches = discoverMassStorageDevices(usbManager)
            .filter { it.connectionKey() == item.connectionKey }
        if (matches.size != 1) {
            VentoidFileLogger.log(
                "USB device match failed for ${item.displayName}: expected 1, found ${matches.size}"
            )
            throw IOException("USB device no longer uniquely matches the selected drive")
        }

        val matched = matches.single()
        if (!usbManager.hasPermission(matched.device)) {
            throw SecurityException("USB permission not granted")
        }

        val config = ventoidUsbOpenConfig
        VentoidFileLogger.log(
            "Opening USB mass storage device ${item.displayName} " +
                "(probeBeforeReset=${config.probeBeforeReset})"
        )
        val disk = UsbDeviceOpener.open(matched, config)

        return closeOnFailure(
            close = disk::close,
            operation = {
                VentoidFileLogger.log("UsbDeviceOpener.open OK")
                val device = LibusboidBlockDevice(disk)
                VentoidFileLogger.log(
                    "USB capacity: blockSize=${device.blockSize} blocks=${device.blocks}"
                )
                BlockDeviceSession(device, disk)
            },
        )
    }

    private fun discoverMassStorageDevices(usbManager: UsbManager): List<UsbMassStorageDevice> {
        val candidates = UsbMassStorageDevice.discover(usbManager)
            .filter { it.usbInterface.endpointCount == 2 }
        val keyCounts = candidates.groupingBy { it.connectionKey() }.eachCount()
        return candidates.filter { keyCounts.getValue(it.connectionKey()) == 1 }
    }

    private fun UsbMassStorageDevice.connectionKey(): String =
        connectionKeyOf(device, usbInterface, inEndpoint, outEndpoint)

    private fun UsbMassStorageDevice.toDeviceItem(): UsbDeviceItem {
        val product = runCatching {
            device.productName?.takeIf(String::isNotBlank) ?: "USB Storage"
        }.getOrDefault("USB Storage")
        val vidPid = "VID:PID ${device.vendorId}:${device.productId}"
        return UsbDeviceItem(
            displayName = "$product ($vidPid)",
            usbDevice = device,
            usbInterface = usbInterface,
            inEndpoint = inEndpoint,
            outEndpoint = outEndpoint,
        )
    }
}

private fun connectionKeyOf(
    usbDevice: UsbDevice,
    usbInterface: UsbInterface,
    inEndpoint: UsbEndpoint,
    outEndpoint: UsbEndpoint,
): String =
    "${usbDevice.deviceName}:${usbDevice.deviceId}:${usbDevice.vendorId}:" +
        "${usbDevice.productId}:${usbInterface.id}:${usbInterface.alternateSetting}:" +
        "${inEndpoint.address}:${inEndpoint.maxPacketSize}:" +
        "${outEndpoint.address}:${outEndpoint.maxPacketSize}"

internal inline fun <T> closeOnFailure(close: () -> Unit, operation: () -> T): T {
    try {
        return operation()
    } catch (error: Throwable) {
        try {
            close()
        } catch (closeError: Throwable) {
            if (closeError !== error) {
                error.addSuppressed(closeError)
            }
        }
        throw error
    }
}

/**
 * Wraps the open USB block device and its Closeable disk.
 */
class BlockDeviceSession(
    val blockDevice: BlockDeviceDriver,
    private val disk: Closeable,
) : Closeable {
    private var closed = false

    override fun close() {
        if (closed) return
        closed = true
        disk.close()
        VentoidFileLogger.log("USB connection closed")
    }
}

data class UsbDeviceItem(
    val displayName: String,
    val usbDevice: UsbDevice,
    val usbInterface: UsbInterface,
    val inEndpoint: UsbEndpoint,
    val outEndpoint: UsbEndpoint,
) {
    // Display names are not identities: identical drives can be attached together.
    val connectionKey: String
        get() = connectionKeyOf(usbDevice, usbInterface, inEndpoint, outEndpoint)
}
