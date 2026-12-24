package io.github.gplaider.libusboid

import java.io.IOException

data class ScsiSense(
    val responseCode: Int,
    val senseKey: Int,
    val additionalSenseCode: Int,
    val additionalSenseQualifier: Int,
) {
    val senseKeyName: String
        get() = when (senseKey) {
            0x00 -> "No Sense"
            0x01 -> "Recovered Error"
            0x02 -> "Not Ready"
            0x03 -> "Medium Error"
            0x04 -> "Hardware Error"
            0x05 -> "Illegal Request"
            0x06 -> "Unit Attention"
            0x07 -> "Data Protect"
            0x08 -> "Blank Check"
            0x0b -> "Aborted Command"
            0x0e -> "Miscompare"
            else -> "Sense Key 0x${senseKey.toHex2()}"
        }

    val additionalDescription: String
        get() = when (additionalSenseCode to additionalSenseQualifier) {
            0x04 to 0x01 -> "device is becoming ready"
            0x04 to 0x02 -> "device needs initialization"
            0x20 to 0x00 -> "invalid command"
            0x21 to 0x00 -> "logical block address out of range"
            0x24 to 0x00 -> "invalid field in command"
            0x26 to 0x00 -> "invalid field in parameter list"
            0x27 to 0x00 -> "write protected"
            0x28 to 0x00 -> "media changed"
            0x29 to 0x00 -> "device reset"
            0x3a to 0x00 -> "medium not present"
            else -> "ASC/ASCQ 0x${additionalSenseCode.toHex2()}/0x${additionalSenseQualifier.toHex2()}"
        }

    companion object {
        /**
         * Parses both SCSI fixed-format (0x70/0x71) and descriptor-format (0x72/0x73) sense data.
         */
        fun parse(bytes: ByteArray): ScsiSense {
            val responseCode = bytes.getOrNull(0)?.toInt()?.and(0x7f) ?: 0
            return if (responseCode == 0x72 || responseCode == 0x73) {
                val senseKey = bytes.getOrNull(1)?.toInt()?.and(0x0f) ?: 0
                val asc = bytes.getOrNull(2)?.toInt()?.and(0xff) ?: 0
                val ascq = bytes.getOrNull(3)?.toInt()?.and(0xff) ?: 0
                ScsiSense(responseCode, senseKey, asc, ascq)
            } else {
                val senseKey = bytes.getOrNull(2)?.toInt()?.and(0x0f) ?: 0
                val asc = bytes.getOrNull(12)?.toInt()?.and(0xff) ?: 0
                val ascq = bytes.getOrNull(13)?.toInt()?.and(0xff) ?: 0
                ScsiSense(responseCode, senseKey, asc, ascq)
            }
        }
    }
}

/** The selected logical unit exists but currently has no medium. */
class MediumNotPresentException(
    val logicalUnit: Int,
    cause: ScsiCommandException,
) : IOException("No medium present on LUN $logicalUnit", cause)

class ScsiCommandException(
    val commandName: String,
    val status: Int,
    /** CSW dCSWDataResidue as unsigned 32-bit (0..0xFFFFFFFF). */
    val residue: Long,
    val sense: ScsiSense?,
) : IOException(
    buildString {
        append("$commandName failed: status=$status residue=$residue")
        if (sense != null) {
            append(", ${sense.senseKeyName}, ${sense.additionalDescription}")
        }
    },
)

/** Exact absolute device location. The enclosing write error still covers the entire batch. */
class ReadbackMismatchException @JvmOverloads constructor(
    val byteOffset: Long,
    val lba: Long,
    requestBytes: Int = 0,
) : IOException("Readback mismatch at byte $byteOffset · LBA $lba" +
    if (requestBytes > 0) " with ${requestBytes / 1024} KiB requests" else "")

/**
 * Thrown when a SCSI WRITE fails with an ambiguous completion state (for example, DATA OUT
 * may have reached the device while CSW was lost or the command reported an error).
 *
 * Callers must NOT silently replay the same WRITE; close, reopen, and verify the medium first.
 */
class WriteUncertainException(
    val byteOffset: Long,
    val lba: Long,
    val blocks: Int,
    cause: Throwable,
) : IOException(
    formatUsbWriteUnknownCompletionMessage(byteOffset, lba, blocks, cause),
    cause,
)

/**
 * Thrown when the transport or block device has entered a faulted state (failed BOT reset
 * recovery or a prior [WriteUncertainException]) and further commands are blocked.
 */
class TransportFaultedException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

internal fun ScsiCommandException.isUnsupportedSynchronizeCache(): Boolean =
    commandName.startsWith("SYNCHRONIZE CACHE") && sense?.isUnsupportedOrInvalidRequest() == true

internal fun ScsiCommandException.usbWriteFailureMessage(byteOffset: Long, lba: Long, blocks: Int): String =
    "USB data write failed at byte offset $byteOffset (LBA $lba, blocks $blocks): $message"

/**
 * Message for WRITE failures where CSW may have been lost after DATA OUT.
 * Callers must not re-issue the same WRITE; completion is unknown until media is verified.
 */
internal fun formatUsbWriteUnknownCompletionMessage(
    byteOffset: Long,
    lba: Long,
    blocks: Int,
    cause: Throwable,
): String {
    val detail = if (cause is ScsiCommandException) {
        cause.usbWriteFailureMessage(byteOffset, lba, blocks)
    } else {
        "USB data write failed at byte offset $byteOffset (LBA $lba, blocks $blocks): " +
            (cause.message ?: cause.toString())
    }
    return "$detail Completion is unknown; verify media before retrying."
}

internal fun ScsiCommandException.usbFlushFailureMessage(byteOffset: Long): String =
    "USB final cache sync failed after byte offset $byteOffset: $message"

private fun ScsiSense.isUnsupportedOrInvalidRequest(): Boolean {
    if (senseKey != 0x05) return false
    return (additionalSenseCode == 0x20 && additionalSenseQualifier == 0x00) ||
        (additionalSenseCode == 0x24 && additionalSenseQualifier == 0x00) ||
        (additionalSenseCode == 0x26 && additionalSenseQualifier == 0x00)
}

private fun Int.toHex2(): String = toString(16).uppercase().padStart(2, '0')
