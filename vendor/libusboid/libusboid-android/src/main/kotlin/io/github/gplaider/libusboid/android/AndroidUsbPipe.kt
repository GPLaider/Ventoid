package io.github.gplaider.libusboid.android

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.os.Build
import io.github.gplaider.libusboid.BulkReadLimit
import io.github.gplaider.libusboid.BulkReadQueue
import io.github.gplaider.libusboid.BulkReadQueueProvider
import io.github.gplaider.libusboid.BulkWriteLimit
import io.github.gplaider.libusboid.BulkWriteRequest
import io.github.gplaider.libusboid.BulkWriteRequestProvider
import io.github.gplaider.libusboid.UsbBulkPipe

/**
 * Android USB Host API implementation of [UsbBulkPipe].
 */
class AndroidUsbPipe(
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val inEndpoint: UsbEndpoint,
    private val outEndpoint: UsbEndpoint,
    override val label: String,
) : UsbBulkPipe, BulkReadLimit, BulkWriteLimit {
    /** Opt-in wrapper for a caller-qualified Android host, bridge and drive. */
    fun qualifiedStreamPipe(bytes: Int): UsbBulkPipe {
        require(Build.VERSION.SDK_INT >= 28) { "Large USB requests require API 28+" }
        require(bytes == 262144 || bytes == 1048576)
        return object : UsbBulkPipe by this, BulkReadLimit, BulkWriteLimit, BulkReadQueueProvider {
            override val maxReadRequestBytes = bytes
            override val maxWriteRequestBytes = bytes
            override fun openReadQueue(requestBytes: Int): BulkReadQueue? {
                require(requestBytes == bytes)
                return AndroidReadQueue.open(connection, inEndpoint, bytes)
            }
        }
    }

    /** Exclusive opt-in. Only the verified stream uses the single request endpoint. */
    fun directImagePipe(): UsbBulkPipe = directImagePipe(true)

    /** An explicit false retains four small slots and the per-request comparator. */
    fun directImagePipe(grouped: Boolean): UsbBulkPipe {
        require(Build.VERSION.SDK_INT >= 28)
        return object : UsbBulkPipe by this, BulkReadLimit, BulkWriteLimit,
            BulkReadQueueProvider, BulkWriteRequestProvider {
            override val maxReadRequestBytes = 2097152
            override val maxWriteRequestBytes = 4194304
            override fun openReadQueue(requestBytes: Int): BulkReadQueue? {
                require(requestBytes == maxReadRequestBytes)
                return AndroidReadQueue.open(connection, inEndpoint, requestBytes, grouped = grouped)
            }
            override fun openWriteRequest(): BulkWriteRequest? =
                AndroidWriteRequest.open(connection, outEndpoint)
        }
    }

    override val maxWriteRequestBytes: Int
        get() = if (Build.VERSION.SDK_INT < 28) 16 * 1024 else 64 * 1024

    override val maxReadRequestBytes: Int
        get() = if (Build.VERSION.SDK_INT < 28) 16 * 1024 else 128 * 1024

    constructor(
        connection: UsbDeviceConnection,
        device: UsbMassStorageDevice,
    ) : this(
        connection = connection,
        usbInterface = device.usbInterface,
        inEndpoint = device.inEndpoint,
        outEndpoint = device.outEndpoint,
        label = device.label,
    )

    override val interfaceId: Int
        get() = usbInterface.id

    override val alternateSetting: Int
        get() = usbInterface.alternateSetting

    override val inEndpointAddress: Int
        get() = inEndpoint.address

    override val outEndpointAddress: Int
        get() = outEndpoint.address

    override val inMaxPacketSize: Int
        get() = inEndpoint.maxPacketSize

    override val outMaxPacketSize: Int
        get() = outEndpoint.maxPacketSize

    override fun claimInterface(force: Boolean): Boolean =
        connection.claimInterface(usbInterface, force)

    override fun setInterface(): Boolean =
        connection.setInterface(usbInterface)

    override fun releaseInterface(): Boolean =
        connection.releaseInterface(usbInterface)

    override fun bulkIn(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int =
        connection.bulkTransfer(inEndpoint, buffer, offset, length, timeoutMs)

    override fun bulkOut(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int =
        connection.bulkTransfer(outEndpoint, buffer, offset, length, timeoutMs)

    override fun controlTransfer(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        buffer: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): Int = connection.controlTransfer(requestType, request, value, index, buffer, length, timeoutMs)

    override fun close() {
        connection.close()
    }
}
