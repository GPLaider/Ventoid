package io.github.gplaider.libusboid.android

import android.annotation.TargetApi
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbRequest
import io.github.gplaider.libusboid.BulkWriteRequest
import java.nio.ByteBuffer

/** One request on a dedicated connection. No other request can be pending during OUT. */
@TargetApi(28)
internal class AndroidWriteRequest private constructor(
    private val connection: UsbDeviceConnection,
    override val request: UsbRequest,
) : BulkWriteRequest {
    override fun submit(buffer: ByteBuffer): Boolean = request.queue(buffer)

    override fun waitFor(timeoutMs: Int): UsbRequest? = connection.requestWait(timeoutMs.toLong())

    override fun retire() {
        runCatching { request.cancel() }
        try {
            connection.close()
        } finally {
            request.close()
        }
    }

    override fun close() = request.close()

    companion object {
        fun open(connection: UsbDeviceConnection, endpoint: UsbEndpoint): AndroidWriteRequest? {
            require(endpoint.direction == UsbConstants.USB_DIR_OUT && endpoint.type == UsbConstants.USB_ENDPOINT_XFER_BULK)
            val request = UsbRequest()
            try {
                if (request.initialize(connection, endpoint)) return AndroidWriteRequest(connection, request)
            } catch (error: Throwable) {
                runCatching { request.close() }
                throw error
            }
            request.close()
            return null
        }
    }
}
