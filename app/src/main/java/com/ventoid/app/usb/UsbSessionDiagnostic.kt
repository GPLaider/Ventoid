package com.ventoid.app.usb

/**
 * Non-sensitive metadata for the most recent USB open attempt.
 * Used for diagnostics only; never contains filenames or user data.
 */
data class UsbSessionDiagnostic(
    val vidPidHex: String,
    val interfaceId: Int,
    val alternateSetting: Int,
    val interfaceCount: Int,
    val inMaxPacketSize: Int,
    val outMaxPacketSize: Int,
    val probeBeforeReset: Boolean,
    val blockSize: Int? = null,
    val blockCount: Long? = null,
    val openOutcome: String,
    val cacheSyncOutcome: String? = null,
) {
    /** Concise single-line transport summary for logs and the diagnostics report. */
    fun formatSummary(): String = buildString {
        append("USB transport: ")
        append("VID:PID ").append(vidPidHex)
        append(" iface=").append(interfaceId)
        append(" alt=").append(alternateSetting)
        append(" ifaces=").append(interfaceCount)
        append(" pktIn=").append(inMaxPacketSize)
        append(" pktOut=").append(outMaxPacketSize)
        append(" probeBeforeReset=").append(probeBeforeReset)
        if (blockSize != null) append(" blockSize=").append(blockSize)
        if (blockCount != null) append(" blocks=").append(blockCount)
        append(" open=").append(openOutcome)
        append(" cacheSync=").append(cacheSyncOutcome ?: "none")
    }
}
