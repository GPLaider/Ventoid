package io.github.gplaider.libusboid.android

import android.annotation.TargetApi
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbRequest
import io.github.gplaider.libusboid.BulkReadQueue
import io.github.gplaider.libusboid.ReadGroup
import java.io.IOException
import java.nio.ByteBuffer

/** A private IN queue on a dedicated USB connection. No writes or commands are queued. */
@TargetApi(28)
internal class AndroidReadQueue private constructor(
    private val connection: UsbDeviceConnection,
    bytes: Int,
    expand: Boolean,
    grouped: Boolean,
    deepWidth: Int,
) : BulkReadQueue {
    private val ring = ReadRequestRing(bytes, expand, grouped, deepWidth)
    private val requests = Array(ring.handles) { UsbRequest() }
    override val depth get() = ring.depth
    private var closed = false

    override fun enableSmallRequests(): Int {
        check(!closed)
        return ring.enableSmallRequests()
    }

    override fun beginReadGroup(bytes: Int): ReadGroup? {
        check(!closed)
        return ring.beginReadGroup(bytes)
    }

    override fun finishReadGroup() {
        check(!closed)
        ring.finishReadGroup()
    }

    override fun enqueue(length: Int) {
        check(!closed)
        val slot = ring.reserve(length)
        if (!requests[slot].queue(ring.buffer(slot))) throw IOException("USB IN submission failed")
    }

    override fun receive(timeoutMs: Int): ByteBuffer {
        check(!closed && ring.pending > 0)
        val completed = connection.requestWait(timeoutMs.toLong())
        if (completed !== requests[ring.reserved(0)]) throw IOException("Unexpected USB IN completion")
        return ring.complete()
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            if (ring.pending != 0) {
                for (i in 0 until ring.pending) runCatching { requests[ring.reserved(i)].cancel() }
                // The connection remains unusable after any ambiguous request.
                connection.close()
            }
        } finally {
            requests.forEach { runCatching { it.close() } }
        }
    }

    companion object {
        fun open(
            connection: UsbDeviceConnection,
            endpoint: UsbEndpoint,
            bytes: Int,
            expand: Boolean = bytes == 2097152,
            grouped: Boolean = expand,
            // Single tunable choice for the deep 64 KiB group: width four keeps
            // the existing compare granularity while using sixteen request slots.
            deepWidth: Int = if (grouped) 4 else 0,
        ): BulkReadQueue? {
            require(bytes == 262144 || bytes == 1048576 || bytes == 2097152)
            val result = AndroidReadQueue(connection, bytes, expand, grouped, deepWidth)
            var initialized = 0
            try {
                for (request in result.requests) {
                    if (!request.initialize(connection, endpoint)) break
                    initialized++
                }
                if (initialized == result.requests.size) return result
            } catch (failure: Throwable) {
                result.close()
                throw failure
            }
            result.close()
            // Only optional slots can be declined. No transfer has started.
            if (!expand || initialized < result.depth) return null
            // Deep initialization is optional: if slots 8..15 are declined, close
            // all partial requests and fall back to the ordinary eight-slot group.
            if (deepWidth != 0 && initialized >= 8) {
                return open(connection, endpoint, bytes, expand = true, grouped = true, deepWidth = 0)
            }
            return if (grouped && initialized >= 4)
                open(connection, endpoint, bytes, expand = true, grouped = false, deepWidth = 0)
            else open(connection, endpoint, bytes, expand = false, grouped = false, deepWidth = 0)
        }
    }
}
